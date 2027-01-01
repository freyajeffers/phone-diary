-- Rewrite public.rpc_search_events_v2 for direct HNSW + GIN candidate fusion.
--
-- Previously, rpc_search_events_v2 queried the security_barrier UNION ALL view
-- public.all_device_events twice (once for results, once for count(*)), which prevented
-- pgvector from pushing top-K HNSW scans down to event_embeddings_hnsw_idx and
-- archived_device_events_hnsw_idx and ran two O(N) full scans on every search.
--
-- This migration replaces rpc_search_events_v2 in place (keeping its exact signature,
-- grants, SECURITY DEFINER role check, error codes, filters, scoring, and audit logging)
-- to query the base tables directly in a single pass with count(*) over ().
-- public.all_device_events and all table schemas/indexes are left untouched.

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
  v_semantic boolean := false;
  v_hybrid boolean := false;
  v_embedding halfvec;
  v_limit integer := greatest(1, least(coalesce(p_limit, 50), 200));
  v_offset integer := greatest(0, coalesce(p_offset, 0));
  v_cand_limit integer;
  v_results jsonb := '[]'::jsonb;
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
    v_semantic := true;
    v_hybrid := v_mode = 'hybrid';
    v_embedding := p_embedding::halfvec;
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

  if v_semantic then
    -- Widen the per-branch candidate pool with page depth so filtered and paginated
    -- searches retain high recall while keeping HNSW and GIN scans bounded.
    v_cand_limit := greatest(200, least((v_limit + v_offset) * 4, 4000));

    -- Enable pgvector >= 0.8 iterative HNSW scanning when available so post-filtered
    -- device/attribute predicates still gather up to v_cand_limit matching rows.
    begin
      execute 'set local hnsw.iterative_scan = relaxed_order';
    exception
      when undefined_object then
        null;
    end;

    with live_vec as (
      select
        e.id,
        false as archived,
        e.event_id,
        e.event_type,
        e.observed_at,
        e.payload,
        e.search_text,
        e.search_vector,
        m.embedding
      from public.event_embeddings m
      join public.device_events e on e.id = m.event_row_id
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
      order by m.embedding <=> v_embedding
      limit v_cand_limit
    ),
    arch_vec as (
      select
        a.id,
        true as archived,
        a.event_id,
        a.event_type,
        a.observed_at,
        a.payload,
        a.search_text,
        a.search_vector,
        a.embedding
      from public.archived_device_events a
      where a.device_id = p_device
        and a.embedding is not null
        and (p_channel is null or a.payload ->> 'channel_id' = p_channel)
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
      order by a.embedding <=> v_embedding
      limit v_cand_limit
    ),
    -- R7-05: hybrid is a UNION of vector and lexical signals, never one masking the other.
    -- A row matching the words is retrieved here even if its embedding is absent, and if it
    -- does carry an embedding outside the vector top-K, the LEFT JOIN preserves it for fusion.
    live_lex as (
      select
        e.id,
        false as archived,
        e.event_id,
        e.event_type,
        e.observed_at,
        e.payload,
        e.search_text,
        e.search_vector,
        m.embedding
      from public.device_events e
      left join public.event_embeddings m on m.event_row_id = e.id
      where v_hybrid
        and v_tsq is not null
        and e.device_id = p_device
        and e.search_vector @@ v_tsq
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
      order by ts_rank_cd(e.search_vector, v_tsq) desc, e.observed_at desc
      limit v_cand_limit
    ),
    arch_lex as (
      select
        a.id,
        true as archived,
        a.event_id,
        a.event_type,
        a.observed_at,
        a.payload,
        a.search_text,
        a.search_vector,
        a.embedding
      from public.archived_device_events a
      where v_hybrid
        and v_tsq is not null
        and a.device_id = p_device
        and a.search_vector @@ v_tsq
        and (p_channel is null or a.payload ->> 'channel_id' = p_channel)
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
      order by ts_rank_cd(a.search_vector, v_tsq) desc, a.observed_at desc
      limit v_cand_limit
    ),
    candidates as (
      select distinct on (u.id, u.archived)
        u.id,
        u.archived,
        u.event_id,
        u.event_type,
        u.observed_at,
        u.payload,
        u.search_text,
        u.search_vector,
        u.embedding
      from (
        select * from live_vec
        union all
        select * from arch_vec
        union all
        select * from live_lex
        union all
        select * from arch_lex
      ) u
      order by u.id, u.archived
    ),
    scored as (
      select
        c.event_id,
        c.event_type,
        c.observed_at,
        c.payload,
        c.search_text,
        case
          when v_hybrid then
            (case when c.embedding is not null
                  then 0.6 * (1 - (c.embedding <=> v_embedding))
                  else 0 end)
            + (case when r.lex_rank > 0
                    then 0.4 * (r.lex_rank / (1 + r.lex_rank))
                    else 0 end)
          else
            1 - (c.embedding <=> v_embedding)
        end as score,
        count(*) over () as total_count
      from candidates c
      cross join lateral (
        select
          case
            when v_hybrid and v_tsq is not null and c.search_vector @@ v_tsq
              then ts_rank_cd(c.search_vector, v_tsq)
            else 0::real
          end as lex_rank
      ) r
    ),
    paged as (
      select
        s.event_id,
        s.event_type,
        s.observed_at,
        coalesce(s.payload ->> 'package_name', s.payload ->> 'package') as package,
        s.payload ->> 'label' as label,
        s.payload ->> 'title' as title,
        s.payload ->> 'channel_id' as channel,
        case
          when v_tsq is null then null
          else ts_headline('english', s.search_text, v_tsq,
                           'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
        end as snippet,
        s.score,
        s.total_count
      from scored s
      order by s.score desc, s.observed_at desc
      limit v_limit
      offset v_offset
    )
    select
      coalesce((
        select jsonb_agg(
          row_to_json(row_item)::jsonb
          order by row_item.score desc, row_item.observed_at desc
        )
        from (
          select
            p.event_id,
            p.event_type,
            p.observed_at,
            p.package,
            p.label,
            p.title,
            p.channel,
            p.snippet,
            p.score
          from paged p
        ) row_item
      ), '[]'::jsonb),
      coalesce(
        (select p.total_count from paged p limit 1),
        (select s.total_count from scored s limit 1),
        0
      )::integer
    into v_results, v_total;
  else
    with matched as (
      select
        e.event_id,
        e.event_type,
        e.observed_at,
        e.payload,
        e.search_text,
        e.search_vector
      from public.device_events e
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
        and (
          case
            when v_tsq is not null then e.search_vector @@ v_tsq
            when v_fuzzy is not null and v_fuzzy <> ''
              then word_similarity(v_fuzzy, e.search_text) > 0.35
            else true
          end)
      union all
      select
        a.event_id,
        a.event_type,
        a.observed_at,
        a.payload,
        a.search_text,
        a.search_vector
      from public.archived_device_events a
      where a.device_id = p_device
        and (p_channel is null or a.payload ->> 'channel_id' = p_channel)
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
        and (
          case
            when v_tsq is not null then a.search_vector @@ v_tsq
            when v_fuzzy is not null and v_fuzzy <> ''
              then word_similarity(v_fuzzy, a.search_text) > 0.35
            else true
          end)
    ),
    scored as (
      select
        m.event_id,
        m.event_type,
        m.observed_at,
        m.payload,
        m.search_text,
        case
          when v_tsq is not null then ts_rank_cd(m.search_vector, v_tsq)
          when v_fuzzy is not null and v_fuzzy <> ''
            then word_similarity(v_fuzzy, m.search_text)
          else 0
        end as score,
        count(*) over () as total_count
      from matched m
    ),
    paged as (
      select
        s.event_id,
        s.event_type,
        s.observed_at,
        coalesce(s.payload ->> 'package_name', s.payload ->> 'package') as package,
        s.payload ->> 'label' as label,
        s.payload ->> 'title' as title,
        s.payload ->> 'channel_id' as channel,
        case
          when v_tsq is null then null
          else ts_headline('english', s.search_text, v_tsq,
                           'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
        end as snippet,
        s.score,
        s.total_count
      from scored s
      order by s.score desc, s.observed_at desc
      limit v_limit
      offset v_offset
    )
    select
      coalesce((
        select jsonb_agg(
          row_to_json(row_item)::jsonb
          order by row_item.score desc, row_item.observed_at desc
        )
        from (
          select
            p.event_id,
            p.event_type,
            p.observed_at,
            p.package,
            p.label,
            p.title,
            p.channel,
            p.snippet,
            p.score
          from paged p
        ) row_item
      ), '[]'::jsonb),
      coalesce(
        (select p.total_count from paged p limit 1),
        (select s.total_count from scored s limit 1),
        0
      )::integer
    into v_results, v_total;
  end if;

  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', v_total, null);

  return jsonb_build_object(
    'mode', v_mode,
    'results', coalesce(v_results, '[]'::jsonb),
    'total', coalesce(v_total, 0)
  );
end;
$function$;

revoke all on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector, text[], boolean)
  from public, anon;
grant execute on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector, text[], boolean)
  to authenticated;
