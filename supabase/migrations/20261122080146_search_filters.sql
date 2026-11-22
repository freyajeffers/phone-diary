-- search_filters — more ways to narrow, and approximate matching (§22.3)
--
-- Two additions:
--   1. Filters a parent actually reaches for: a date bounds pair, a channel, "has
--      text", negation, and OR-mode for when one word is enough.
--   2. Fuzzy matching via pg_trgm, so "homewrk" and "deliveries" still find the
--      right row.
--
-- Semantic search is included, with one constraint that shapes it: the embedding
-- runs on our own host (Ollama, local model) and never at a provider. Sending a
-- child's notification text to an embedding API is a third-party disclosure, and
-- it is the one thing a product with this threat model cannot do quietly (§22.13).

create extension if not exists pg_trgm;
create extension if not exists vector;

-- The vector is already generated from this expression; keeping the text itself
-- is what makes trigram similarity possible without recomputing it per row.
alter table public.device_events
  add column if not exists search_text text
  generated always as (public.event_search_text(payload)) stored;

create index if not exists device_events_text_trgm_idx
  on public.device_events using gin (search_text gin_trgm_ops);

-- Vectors live beside the diary, not in it: device_events is append-only
-- (an APPEND_ONLY trigger), and an embedding is derived data that a new model
-- should be able to replace without rewriting an immutable record.
-- 768 dimensions: nomic-embed-text, running on our own host.
create table if not exists public.event_embeddings (
  -- References the row, not the device's event id: event_id is only unique per
  -- device, so the diary's own primary key is the honest target.
  event_row_id uuid primary key references public.device_events (id) on delete cascade,
  embedding vector(768) not null,
  model text not null default 'nomic-embed-text',
  created_at timestamptz not null default now()
);

create index if not exists event_embeddings_hnsw_idx
  on public.event_embeddings using hnsw (embedding vector_cosine_ops);

alter table public.event_embeddings enable row level security;

drop policy if exists event_embeddings_parent_read on public.event_embeddings;
create policy event_embeddings_parent_read on public.event_embeddings
  for select to authenticated
  using (exists (
    select 1
    from public.device_events e
    join public.devices d on d.id = e.device_id
    where e.id = event_embeddings.event_row_id
      and public.is_family_member(d.family_id)));

grant select on public.event_embeddings to authenticated;
revoke insert, update, delete on public.event_embeddings from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- What still needs embedding, and how to store the result
--
-- service_role only: these are back-office functions, not client API. A device or
-- parent must never be able to write a vector, or ranking becomes forgeable.
-- ---------------------------------------------------------------------------
create or replace function public.job_unembedded_events_v1(p_limit int default 200)
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(jsonb_agg(row_to_json(t)::jsonb), '[]'::jsonb)
  from (
    select e.id as event_row_id, e.event_id, e.device_id, e.search_text
    from public.device_events e
    left join public.event_embeddings m on m.event_row_id = e.id
    where m.event_row_id is null
      and e.search_text is not null
      and length(e.search_text) > 0
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 1000))
  ) t;
$$;

revoke all on function public.job_unembedded_events_v1(int) from public, anon, authenticated;
grant execute on function public.job_unembedded_events_v1(int) to service_role;

create or replace function public.job_set_event_embedding_v1(
  p_event_row_id uuid, p_embedding vector(768))
returns boolean
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  insert into public.event_embeddings (event_row_id, embedding)
  values (p_event_row_id, p_embedding)
  on conflict (event_row_id) do update
    set embedding = excluded.embedding,
        model = excluded.model,
        created_at = now();
  return true;
end;
$$;

revoke all on function public.job_set_event_embedding_v1(uuid, vector) from public, anon, authenticated;
grant execute on function public.job_set_event_embedding_v1(uuid, vector) to service_role;

-- ---------------------------------------------------------------------------
-- Search, with filters and modes
--
-- p_mode:
--   'all'   every term must match (default)
--   'any'   any term may match; more matched terms rank higher
--   'fuzzy' trigram similarity, for when the spelling is wrong
-- ---------------------------------------------------------------------------
create or replace function public.rpc_search_events_v2(
  p_device uuid,
  p_query text default null,
  p_package text default null,
  p_type text default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_limit int default 50,
  p_offset int default 0,
  p_negate text[] default '{}',
  p_channel text default null,
  p_has_text boolean default null,
  p_mode text default 'all',
  p_embedding vector(768) default null
)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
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
  v_semantic boolean := false;
  -- Hybrid requires the words AND a vector; semantic requires only the vector.
  -- Conflating them made semantic search return nothing whenever the query's
  -- words did not literally appear, which is the one thing it must not do.
  v_hybrid boolean := false;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- Punctuation is stripped before it reaches to_tsquery: a search box is not a
  -- place to be careful, and a stray bracket must not be a 500.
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

  -- A semantic query without a query vector is a caller error, not an empty
  -- result: silently returning everything would look like a working search.
  if v_mode in ('semantic', 'hybrid') then
    if p_embedding is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'semantic search needs p_embedding';
    end if;
    v_semantic := true;
    v_hybrid := v_mode = 'hybrid';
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

  return jsonb_build_object(
    'mode', v_mode,
    'results', coalesce((
      select jsonb_agg(row_to_json(t)::jsonb order by t.score desc, t.observed_at desc)
      from (
        select e.event_id,
               e.event_type,
               e.observed_at,
               coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
               e.payload ->> 'label' as label,
               e.payload ->> 'title' as title,
               e.payload ->> 'channel_id' as channel,
               case
                 when v_tsq is null then null
                 else ts_headline('english', e.search_text, v_tsq,
                                  'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
               end as snippet,
               case
                 when v_hybrid and v_tsq is not null then
                   -- Hybrid: 0.6 semantic, 0.4 text. Text ranking is unbounded, so
                   -- it is squashed first; the blend must not be dominated by one
                   -- long document.
                   0.6 * (1 - (m.embedding <=> p_embedding))
                   + 0.4 * (ts_rank_cd(e.search_vector, v_tsq) / (1 + ts_rank_cd(e.search_vector, v_tsq)))
                 when v_semantic then 1 - (m.embedding <=> p_embedding)
                 when v_tsq is not null then ts_rank_cd(e.search_vector, v_tsq)
                 when v_fuzzy is not null and v_fuzzy <> ''
                   then word_similarity(v_fuzzy, e.search_text)
                 else 0
               end as score
        from public.device_events e
        left join public.event_embeddings m on m.event_row_id = e.id
        where e.device_id = p_device
          and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
          and (p_has_text is null or (e.payload ? 'text') = p_has_text)
          and (p_package is null
               or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
          and (p_type is null or e.event_type = p_type)
          and (p_from is null or e.observed_at >= p_from)
          and (p_to is null or e.observed_at < p_to)
          and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
          and (
            case
              when v_hybrid and v_tsq is not null
                then m.embedding is not null and e.search_vector @@ v_tsq
              when v_semantic
                then m.embedding is not null
              when v_tsq is not null then e.search_vector @@ v_tsq
              when v_fuzzy is not null and v_fuzzy <> ''
                then word_similarity(v_fuzzy, e.search_text) > 0.35
              else true
            end)
        order by score desc, observed_at desc
        limit greatest(1, least(p_limit, 200))
        offset greatest(0, p_offset)
      ) t
    ), '[]'::jsonb),
    'total', coalesce((
      select count(*)
      from public.device_events e
      left join public.event_embeddings m on m.event_row_id = e.id
      where e.device_id = p_device
        and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
        and (p_has_text is null or (e.payload ? 'text') = p_has_text)
        and (p_package is null
             or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
        and (p_type is null or e.event_type = p_type)
        and (p_from is null or e.observed_at >= p_from)
        and (p_to is null or e.observed_at < p_to)
        and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
        and (
          case
            when v_semantic and v_tsq is not null
              then m.embedding is not null and e.search_vector @@ v_tsq
            when v_semantic
              then m.embedding is not null
            when v_tsq is not null then e.search_vector @@ v_tsq
            when v_fuzzy is not null and v_fuzzy <> ''
              then word_similarity(v_fuzzy, e.search_text) > 0.35
            else true
          end)
    ), 0)
  );
end;
$$;

revoke all on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, int, int, text[], text, boolean, text, vector)
  from public, anon;
grant execute on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, int, int, text[], text, boolean, text, vector)
  to authenticated;
