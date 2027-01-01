-- Scope event_embeddings by device_id for direct HNSW search
--
-- Default parent diary searches run rpc_search_events_v2 in hybrid mode over
-- public.all_device_events (a security_barrier UNION ALL view). Sorting by a
-- blended score over that view and counting in a second scan bypassed both HNSW
-- indexes, and public.event_embeddings lacked device_id so a global HNSW scan
-- had to join back to public.device_events before isolating one device.
--
-- This migration:
--   1. Adds device_id uuid not null to public.event_embeddings, backfills it
--      from public.device_events, adds a supporting btree index on
--      (device_id, dead_lettered), and enforces parent-event parity via a
--      BEFORE INSERT OR UPDATE trigger.
--   2. Updates job_set_event_embedding_v1 and job_note_embedding_failure_v1 to
--      derive and store device_id from public.device_events.
--   3. Rewrites public.rpc_search_events_v2 to bypass public.all_device_events
--      for semantic and hybrid modes using bounded HNSW scans directly on
--      public.event_embeddings and public.archived_device_events, unioning
--      bounded GIN lexical candidates in hybrid mode, computing ts_rank_cd at
--      most once per row, and replacing the second count(*) scan with a
--      single-pass count(*) over() across all modes.

-- ---------------------------------------------------------------------------
-- 1. Add device_id to public.event_embeddings, backfill, and index
-- ---------------------------------------------------------------------------
alter table public.event_embeddings
  add column if not exists device_id uuid;

update public.event_embeddings m
   set device_id = e.device_id
  from public.device_events e
 where e.id = m.event_row_id
   and m.device_id is null;

-- pd-backfill: backfilled from public.device_events.device_id via event_row_id in the preceding statement; BEFORE INSERT OR UPDATE trigger populates device_id for any legacy insert
alter table public.event_embeddings
  alter column device_id set not null;

create index if not exists event_embeddings_device_dead_idx
  on public.event_embeddings (device_id, dead_lettered);

comment on column public.event_embeddings.device_id is
  'Denormalized from public.device_events.device_id so HNSW candidate scans can filter one device directly without joining device_events across tenants.';

-- ---------------------------------------------------------------------------
-- 2. Trigger preventing event_embeddings.device_id from drifting
-- ---------------------------------------------------------------------------
create or replace function public.event_embeddings_sync_device_id()
returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
declare
  v_device_id uuid;
begin
  select e.device_id into v_device_id
  from public.device_events e
  where e.id = new.event_row_id;

  if v_device_id is null then
    raise exception 'event_embeddings.event_row_id % does not reference a device_events row',
      new.event_row_id
      using errcode = '23503';
  end if;

  if new.device_id is null then
    new.device_id := v_device_id;
  elsif new.device_id <> v_device_id then
    raise exception 'event_embeddings.device_id (%) must match device_events.device_id (%)',
      new.device_id, v_device_id
      using errcode = '23514';
  end if;

  return new;
end;
$$;

revoke all on function public.event_embeddings_sync_device_id() from public, anon, authenticated;

drop trigger if exists event_embeddings_sync_device_id_trg on public.event_embeddings;
create trigger event_embeddings_sync_device_id_trg
  before insert or update on public.event_embeddings
  for each row
  execute function public.event_embeddings_sync_device_id();

-- ---------------------------------------------------------------------------
-- 3. Update embedding write jobs to derive and store device_id
-- ---------------------------------------------------------------------------
create or replace function public.job_note_embedding_failure_v1(p_event_row_id uuid)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_device_id uuid;
  v_attempts integer;
begin
  select e.device_id into v_device_id
  from public.device_events e
  where e.id = p_event_row_id;

  if v_device_id is null then
    raise exception 'event_row_id % not found in device_events', p_event_row_id
      using errcode = '23503';
  end if;

  insert into public.event_embeddings (event_row_id, device_id, embedding, dead_lettered, embed_attempts)
  values (p_event_row_id, v_device_id, array_fill(0, array[768])::vector::halfvec, false, 1)
  on conflict (event_row_id) do update
    set embed_attempts = event_embeddings.embed_attempts + 1
  returning embed_attempts into v_attempts;

  if v_attempts >= 3 then
    update public.event_embeddings
       set dead_lettered = true
     where event_row_id = p_event_row_id;
  end if;
  return jsonb_build_object('attempts', v_attempts, 'dead_lettered', v_attempts >= 3);
end;
$$;

revoke all on function public.job_note_embedding_failure_v1(uuid) from public, anon, authenticated;
grant execute on function public.job_note_embedding_failure_v1(uuid) to pd_embed_worker, service_role;

create or replace function public.job_set_event_embedding_v1(
  p_event_row_id uuid,
  p_embedding vector(768),
  p_model text)
returns boolean
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_device_id uuid;
  v_norm double precision;
  v_values double precision[];
begin
  if p_embedding is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'embedding is required';
  end if;

  select array_agg(v), sum(v * v) into v_values, v_norm
  from unnest(p_embedding::real[]) v;
  if array_length(v_values, 1) <> 768
     or exists (select 1 from unnest(v_values) x where x is null or x = 'NaN'::float8
                                                    or x = 'Infinity'::float8 or x = '-Infinity'::float8) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'embedding must be 768 finite numbers';
  end if;
  v_norm := sqrt(v_norm);
  if v_norm < 0.1 or v_norm > 100 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = format('embedding norm %s is outside [0.1, 100]', v_norm);
  end if;

  select e.device_id into v_device_id
  from public.device_events e
  where e.id = p_event_row_id;

  if v_device_id is null then
    raise exception 'event_row_id % not found in device_events', p_event_row_id
      using errcode = '23503';
  end if;

  -- Write once: an embedding already stored is not replaced (a second model cannot
  -- overwrite the first one's result; re-embedding is an explicit delete first).
  insert into public.event_embeddings (event_row_id, device_id, embedding, model)
  values (
    p_event_row_id,
    v_device_id,
    p_embedding::halfvec,
    coalesce(nullif(btrim(coalesce(p_model, '')), ''), 'nomic-embed-text')
  )
  on conflict (event_row_id) do nothing;
  return true;
end;
$$;

revoke all on function public.job_set_event_embedding_v1(uuid, vector, text) from public, anon, authenticated;
grant execute on function public.job_set_event_embedding_v1(uuid, vector, text) to pd_embed_worker, service_role;

create or replace function public.job_set_event_embedding_v1(
  p_event_row_id uuid,
  p_embedding vector(768))
returns boolean
language sql
security definer
set search_path = pg_catalog, public
as $$
  select public.job_set_event_embedding_v1(p_event_row_id, p_embedding, 'nomic-embed-text');
$$;

revoke all on function public.job_set_event_embedding_v1(uuid, vector) from public, anon, authenticated;
grant execute on function public.job_set_event_embedding_v1(uuid, vector) to pd_embed_worker, service_role;

-- ---------------------------------------------------------------------------
-- 4. Rewrite public.rpc_search_events_v2 for direct HNSW scans and single-pass count
-- ---------------------------------------------------------------------------
create or replace function public.rpc_search_events_v2(
  p_device uuid,
  p_query text default null,
  p_package text default null,
  p_type text default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_limit integer default 50,
  p_offset integer default 0,
  p_negate text[] default '{}',
  p_channel text default null,
  p_has_text boolean default null,
  p_mode text default 'all',
  p_embedding vector default null,
  p_types text[] default null,
  p_has_snapshot boolean default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_family uuid;
  v_tsq tsquery;
  v_neg_tsq tsquery;
  v_terms text[] := '{}';
  v_neg_terms text[] := '{}';
  v_term text;
  v_joiner text;
  v_mode text := coalesce(p_mode, 'all');
  v_fuzzy text;
  v_limit integer := greatest(1, least(coalesce(p_limit, 50), 200));
  v_offset integer := greatest(0, coalesce(p_offset, 0));
  v_vec_limit integer;
  v_lex_limit integer;
  v_emb halfvec(768);
  v_rows jsonb := '[]'::jsonb;
  v_total integer := 0;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- Punctuation is stripped before it reaches to_tsquery: a search box is not a place to be
  -- careful, and a stray bracket must not be a 500.
  if p_query is not null and btrim(p_query) <> '' then
    foreach v_term in array regexp_split_to_array(btrim(p_query), '\s+') loop
      v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
      if v_term <> '' then
        v_terms := v_terms || (v_term || ':*');
      end if;
    end loop;
  end if;

  foreach v_term in array coalesce(p_negate, '{}') loop
    v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
    if v_term <> '' then
      v_neg_terms := v_neg_terms || (v_term || ':*');
    end if;
  end loop;

  -- A semantic query without a query vector is a caller error, not an empty result:
  -- silently returning everything would look like a working search.
  if v_mode in ('semantic', 'hybrid') then
    if p_embedding is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'semantic search needs p_embedding';
    end if;
    v_emb := p_embedding::halfvec;
  end if;

  if v_mode = 'fuzzy' then
    v_fuzzy := array_to_string(v_terms, ' ');
    v_fuzzy := replace(replace(v_fuzzy, ':*', ''), '&', ' ');
  elsif array_length(v_terms, 1) is not null then
    v_joiner := case when v_mode = 'any' then ' | ' else ' & ' end;
    v_tsq := to_tsquery('english', array_to_string(v_terms, v_joiner));
  end if;

  if array_length(v_neg_terms, 1) is not null then
    v_neg_tsq := to_tsquery('english', array_to_string(v_neg_terms, ' | '));
  end if;

  v_vec_limit := greatest(200, least((v_limit + v_offset) * 4, 2000));
  v_lex_limit := greatest(200, least((v_limit + v_offset) * 4, 2000));

  if v_mode = 'semantic' then
    -- Iterative HNSW scan ensures multi-tenant filtering by device_id expands
    -- until v_vec_limit matching tuples are found without scanning other tenants'
    -- device_events rows.
    perform set_config('hnsw.iterative_scan', 'relaxed_order', true);

    with live_vec as (
      select m.event_row_id, m.embedding, (m.embedding <=> v_emb) as dist
      from public.event_embeddings m
      where m.device_id = p_device
        and not m.dead_lettered
      order by m.embedding <=> v_emb
      limit v_vec_limit
    ),
    live_rows as (
      select e.id, false as archived,
             e.event_id, e.event_type, e.observed_at, e.payload, e.search_text,
             case
               when lv.dist = 'NaN'::float8 then 0::double precision
               else 1 - lv.dist
             end as score
      from live_vec lv
      join public.device_events e on e.id = lv.event_row_id
      where e.device_id = p_device
        and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (e.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
        and (p_type is null or e.event_type = p_type)
        and (p_types is null or e.event_type = any(p_types))
        and (
          p_has_snapshot is null
          or (
            p_has_snapshot
            and exists (
              select 1
              from public.screen_snapshots s
              where s.device_id = e.device_id
                and s.event_id = e.event_id
                and s.family_id = e.family_id
                and s.observed_at = e.observed_at
                and s.expires_at > now())
          )
          or (
            not p_has_snapshot
            and not exists (
              select 1
              from public.screen_snapshots s
              where s.device_id = e.device_id
                and s.event_id = e.event_id
                and s.family_id = e.family_id
                and s.observed_at = e.observed_at
                and s.expires_at > now())
          )
        )
        and (p_from is null or e.observed_at >= p_from)
        and (p_to is null or e.observed_at < p_to)
        and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
    ),
    arch_vec as (
      select a.id, a.family_id, a.device_id, a.event_id, a.event_type, a.observed_at,
             a.payload, a.search_text, a.search_vector, (a.embedding <=> v_emb) as dist
      from public.archived_device_events a
      where a.device_id = p_device
        and a.embedding is not null
      order by a.embedding <=> v_emb
      limit v_vec_limit
    ),
    arch_rows as (
      select a.id, true as archived,
             a.event_id, a.event_type, a.observed_at, a.payload, a.search_text,
             case
               when a.dist = 'NaN'::float8 then 0::double precision
               else 1 - a.dist
             end as score
      from arch_vec a
      where (p_channel is null or a.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (a.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(a.payload ->> 'package_name', a.payload ->> 'package') = p_package)
        and (p_type is null or a.event_type = p_type)
        and (p_types is null or a.event_type = any(p_types))
        and (
          p_has_snapshot is null
          or (
            p_has_snapshot
            and exists (
              select 1
              from public.screen_snapshots s
              where s.device_id = a.device_id
                and s.event_id = a.event_id
                and s.family_id = a.family_id
                and s.observed_at = a.observed_at
                and s.expires_at > now())
          )
          or (
            not p_has_snapshot
            and not exists (
              select 1
              from public.screen_snapshots s
              where s.device_id = a.device_id
                and s.event_id = a.event_id
                and s.family_id = a.family_id
                and s.observed_at = a.observed_at
                and s.expires_at > now())
          )
        )
        and (p_from is null or a.observed_at >= p_from)
        and (p_to is null or a.observed_at < p_to)
        and (v_neg_tsq is null or not (a.search_vector @@ v_neg_tsq))
    ),
    combined as (
      select * from live_rows
      union all
      select * from arch_rows
    ),
    ranked as materialized (
      select c.event_id,
             c.event_type,
             c.observed_at,
             coalesce(c.payload ->> 'package_name', c.payload ->> 'package') as package,
             c.payload ->> 'label' as label,
             c.payload ->> 'title' as title,
             c.payload ->> 'channel_id' as channel,
             c.search_text,
             c.score,
             count(*) over() as total_count
      from combined c
    ),
    page as (
      select r.event_id,
             r.event_type,
             r.observed_at,
             r.package,
             r.label,
             r.title,
             r.channel,
             case
               when v_tsq is null then null
               else ts_headline('english', r.search_text, v_tsq,
                                'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
             end as snippet,
             r.score
      from ranked r
      order by r.score desc, r.observed_at desc
      limit v_limit
      offset v_offset
    )
    select coalesce(
             (select jsonb_agg(row_to_json(p)::jsonb order by p.score desc, p.observed_at desc) from page p),
             '[]'::jsonb),
           coalesce(
             (select r.total_count::integer from ranked r limit 1),
             0)
    into v_rows, v_total;

  elsif v_mode = 'hybrid' then
    perform set_config('hnsw.iterative_scan', 'relaxed_order', true);

    with live_vec as (
      select m.event_row_id, m.embedding
      from public.event_embeddings m
      where m.device_id = p_device
        and not m.dead_lettered
      order by m.embedding <=> v_emb
      limit v_vec_limit
    ),
    live_vec_rows as (
      select e.id, false as archived,
             e.family_id, e.device_id, e.event_id, e.event_type, e.observed_at,
             e.payload, e.search_text, e.search_vector,
             lv.embedding,
             null::real as lex_rank
      from live_vec lv
      join public.device_events e on e.id = lv.event_row_id
      where e.device_id = p_device
        and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (e.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
        and (p_type is null or e.event_type = p_type)
        and (p_types is null or e.event_type = any(p_types))
        and (p_from is null or e.observed_at >= p_from)
        and (p_to is null or e.observed_at < p_to)
        and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
    ),
    arch_vec as (
      select a.id, a.family_id, a.device_id, a.event_id, a.event_type, a.observed_at,
             a.payload, a.search_text, a.search_vector, a.embedding
      from public.archived_device_events a
      where a.device_id = p_device
        and a.embedding is not null
      order by a.embedding <=> v_emb
      limit v_vec_limit
    ),
    arch_vec_rows as (
      select a.id, true as archived,
             a.family_id, a.device_id, a.event_id, a.event_type, a.observed_at,
             a.payload, a.search_text, a.search_vector,
             a.embedding,
             null::real as lex_rank
      from arch_vec a
      where (p_channel is null or a.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (a.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(a.payload ->> 'package_name', a.payload ->> 'package') = p_package)
        and (p_type is null or a.event_type = p_type)
        and (p_types is null or a.event_type = any(p_types))
        and (p_from is null or a.observed_at >= p_from)
        and (p_to is null or a.observed_at < p_to)
        and (v_neg_tsq is null or not (a.search_vector @@ v_neg_tsq))
    ),
    -- R7-05: hybrid unions bounded GIN lexical candidates so unembedded and
    -- dead-lettered rows still match on words while dead-lettered zero vectors
    -- stay excluded from semantic scoring.
    live_lex_rows as (
      select e.id, false as archived,
             e.family_id, e.device_id, e.event_id, e.event_type, e.observed_at,
             e.payload, e.search_text, e.search_vector,
             m.embedding,
             ts_rank_cd(e.search_vector, v_tsq) as lex_rank
      from public.device_events e
      left join public.event_embeddings m
        on m.event_row_id = e.id
       and not m.dead_lettered
      where v_tsq is not null
        and e.device_id = p_device
        and e.search_vector @@ v_tsq
        and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (e.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
        and (p_type is null or e.event_type = p_type)
        and (p_types is null or e.event_type = any(p_types))
        and (p_from is null or e.observed_at >= p_from)
        and (p_to is null or e.observed_at < p_to)
        and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
      order by lex_rank desc, e.observed_at desc
      limit v_lex_limit
    ),
    arch_lex_rows as (
      select a.id, true as archived,
             a.family_id, a.device_id, a.event_id, a.event_type, a.observed_at,
             a.payload, a.search_text, a.search_vector,
             a.embedding,
             ts_rank_cd(a.search_vector, v_tsq) as lex_rank
      from public.archived_device_events a
      where v_tsq is not null
        and a.device_id = p_device
        and a.search_vector @@ v_tsq
        and (p_channel is null or a.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (a.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(a.payload ->> 'package_name', a.payload ->> 'package') = p_package)
        and (p_type is null or a.event_type = p_type)
        and (p_types is null or a.event_type = any(p_types))
        and (p_from is null or a.observed_at >= p_from)
        and (p_to is null or a.observed_at < p_to)
        and (v_neg_tsq is null or not (a.search_vector @@ v_neg_tsq))
      order by lex_rank desc, a.observed_at desc
      limit v_lex_limit
    ),
    unioned as (
      select * from live_vec_rows
      union all
      select * from arch_vec_rows
      union all
      select * from live_lex_rows
      union all
      select * from arch_lex_rows
    ),
    deduped as (
      select distinct on (u.id, u.archived)
             u.id, u.archived, u.family_id, u.device_id,
             u.event_id, u.event_type, u.observed_at,
             u.payload, u.search_text, u.search_vector,
             u.embedding,
             coalesce(
               u.lex_rank,
               case
                 when v_tsq is not null and u.search_vector @@ v_tsq
                   then ts_rank_cd(u.search_vector, v_tsq)
                 else 0::real
               end
             ) as lex_rank
      from unioned u
      where (
        p_has_snapshot is null
        or (
          p_has_snapshot
          and exists (
            select 1
            from public.screen_snapshots s
            where s.device_id = u.device_id
              and s.event_id = u.event_id
              and s.family_id = u.family_id
              and s.observed_at = u.observed_at
              and s.expires_at > now())
        )
        or (
          not p_has_snapshot
          and not exists (
            select 1
            from public.screen_snapshots s
            where s.device_id = u.device_id
              and s.event_id = u.event_id
              and s.family_id = u.family_id
              and s.observed_at = u.observed_at
              and s.expires_at > now())
        )
      )
      order by u.id, u.archived, u.lex_rank desc nulls last, (u.embedding is null)
    ),
    ranked as materialized (
      select d.event_id,
             d.event_type,
             d.observed_at,
             coalesce(d.payload ->> 'package_name', d.payload ->> 'package') as package,
             d.payload ->> 'label' as label,
             d.payload ->> 'title' as title,
             d.payload ->> 'channel_id' as channel,
             d.search_text,
             (case
                when d.embedding is not null
                     and not ((d.embedding <=> v_emb) = 'NaN'::float8)
                  then 0.6 * (1 - (d.embedding <=> v_emb))
                else 0::double precision
              end)
             + (case
                  when d.lex_rank > 0
                    then 0.4 * (d.lex_rank / (1 + d.lex_rank))
                  else 0::double precision
                end) as score,
             count(*) over() as total_count
      from deduped d
    ),
    page as (
      select r.event_id,
             r.event_type,
             r.observed_at,
             r.package,
             r.label,
             r.title,
             r.channel,
             case
               when v_tsq is null then null
               else ts_headline('english', r.search_text, v_tsq,
                                'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
             end as snippet,
             r.score
      from ranked r
      order by r.score desc, r.observed_at desc
      limit v_limit
      offset v_offset
    )
    select coalesce(
             (select jsonb_agg(row_to_json(p)::jsonb order by p.score desc, p.observed_at desc) from page p),
             '[]'::jsonb),
           coalesce(
             (select r.total_count::integer from ranked r limit 1),
             0)
    into v_rows, v_total;

  else
    -- Lexical, fuzzy, or unfiltered browse: single pass over live and archived
    -- events without joining event_embeddings or running a second count(*) scan.
    with base as (
      select e.family_id, e.device_id, e.event_id, e.event_type, e.observed_at,
             e.payload, e.search_text, e.search_vector
      from public.device_events e
      where e.device_id = p_device
        and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (e.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
        and (p_type is null or e.event_type = p_type)
        and (p_types is null or e.event_type = any(p_types))
        and (p_from is null or e.observed_at >= p_from)
        and (p_to is null or e.observed_at < p_to)
        and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
        and (
          case
            when v_tsq is not null then e.search_vector @@ v_tsq
            when v_fuzzy is not null and v_fuzzy <> ''
              then word_similarity(v_fuzzy, e.search_text) > 0.35
            else true
          end)
      union all
      select a.family_id, a.device_id, a.event_id, a.event_type, a.observed_at,
             a.payload, a.search_text, a.search_vector
      from public.archived_device_events a
      where a.device_id = p_device
        and (p_channel is null or a.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (a.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(a.payload ->> 'package_name', a.payload ->> 'package') = p_package)
        and (p_type is null or a.event_type = p_type)
        and (p_types is null or a.event_type = any(p_types))
        and (p_from is null or a.observed_at >= p_from)
        and (p_to is null or a.observed_at < p_to)
        and (v_neg_tsq is null or not (a.search_vector @@ v_neg_tsq))
        and (
          case
            when v_tsq is not null then a.search_vector @@ v_tsq
            when v_fuzzy is not null and v_fuzzy <> ''
              then word_similarity(v_fuzzy, a.search_text) > 0.35
            else true
          end)
    ),
    ranked as materialized (
      select b.event_id,
             b.event_type,
             b.observed_at,
             coalesce(b.payload ->> 'package_name', b.payload ->> 'package') as package,
             b.payload ->> 'label' as label,
             b.payload ->> 'title' as title,
             b.payload ->> 'channel_id' as channel,
             b.search_text,
             case
               when v_tsq is not null then ts_rank_cd(b.search_vector, v_tsq)::double precision
               when v_fuzzy is not null and v_fuzzy <> ''
                 then word_similarity(v_fuzzy, b.search_text)::double precision
               else 0::double precision
             end as score,
             count(*) over() as total_count
      from base b
      where (
        p_has_snapshot is null
        or (
          p_has_snapshot
          and exists (
            select 1
            from public.screen_snapshots s
            where s.device_id = b.device_id
              and s.event_id = b.event_id
              and s.family_id = b.family_id
              and s.observed_at = b.observed_at
              and s.expires_at > now())
        )
        or (
          not p_has_snapshot
          and not exists (
            select 1
            from public.screen_snapshots s
            where s.device_id = b.device_id
              and s.event_id = b.event_id
              and s.family_id = b.family_id
              and s.observed_at = b.observed_at
              and s.expires_at > now())
        )
      )
    ),
    page as (
      select r.event_id,
             r.event_type,
             r.observed_at,
             r.package,
             r.label,
             r.title,
             r.channel,
             case
               when v_tsq is null then null
               else ts_headline('english', r.search_text, v_tsq,
                                'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
             end as snippet,
             r.score
      from ranked r
      order by r.score desc, r.observed_at desc
      limit v_limit
      offset v_offset
    )
    select coalesce(
             (select jsonb_agg(row_to_json(p)::jsonb order by p.score desc, p.observed_at desc) from page p),
             '[]'::jsonb),
           coalesce(
             (select r.total_count::integer from ranked r limit 1),
             0)
    into v_rows, v_total;
  end if;

  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', v_total, null);

  return jsonb_build_object(
    'mode', v_mode,
    'results', v_rows,
    'total', v_total
  );
end;
$function$;

revoke all on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector, text[], boolean)
  from public, anon;
grant execute on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector, text[], boolean)
  to authenticated;
