-- §19.4 capacity: the embedding is half of every stored row
--
-- Measured at 19.1 MB per device, of which event_embeddings is ~85%: an 8.1 KB row made
-- of a 5 KB HNSW entry and a 3 KB float32 vector. That is the product's tightest limit —
-- ~27 devices on a 500 MB free-tier database.
--
-- `halfvec` keeps all 768 dimensions at float16. The vector payload and its index both
-- halve, and cosine ranking barely moves: a direction in 768 dimensions survives a
-- 10-bit mantissa. The other levers in §19.4 (fewer embeddings per device, or no index)
-- trade away the feature; this one does not.
--
-- Two things make this more than a one-line alter. `all_device_events` unions the live
-- and archived tables and carries `embedding` through both, so a view has to come down
-- and go back up, and the archived column has to change with it or the union has no
-- common type. Function signatures keep `vector` parameters, so the embedder and the
-- portal need no change: the cast happens once, at the boundary.

drop view if exists public.all_device_events;

-- The indexes come down first: an ALTER TYPE rebuilds every index on the column, and a
-- `vector_cosine_ops` index cannot be rebuilt over halfvec — it fails with "operator
-- class does not accept data type halfvec", which reads like a type error but is really
-- an index one.
drop index if exists public.event_embeddings_hnsw_idx;
drop index if exists public.archived_device_events_hnsw_idx;

alter table public.event_embeddings
  alter column embedding type halfvec(768) using embedding::halfvec;

-- The archived table changes with it: `all_device_events` unions both, and a union
-- needs one common type for the column.
alter table public.archived_device_events
  alter column embedding type halfvec(768) using embedding::halfvec;

create index event_embeddings_hnsw_idx
  on public.event_embeddings using hnsw (embedding halfvec_cosine_ops);

create index archived_device_events_hnsw_idx
  on public.archived_device_events using hnsw (embedding halfvec_cosine_ops);

comment on column public.event_embeddings.embedding is
  '768 dimensions as float16. Halves this row and its HNSW index; see §19.4 for the capacity ceiling this addresses.';

create view public.all_device_events as
SELECT e.id,
    e.family_id,
    e.device_id,
    e.event_id,
    e.event_type,
    e.schema_version,
    e.observed_at,
    e.recorded_at,
    e.received_at,
    e.timezone,
    e.status,
    e.source,
    e.consent_category,
    e.consent_version,
    e.policy_revision,
    e.payload,
    e.prev_hash,
    e.entry_hash,
    e.retention_expires_at,
    e.search_text,
    e.search_vector,
    m.embedding,
    false AS archived
   FROM device_events e
     LEFT JOIN event_embeddings m ON m.event_row_id = e.id
UNION ALL
 SELECT a.id,
    a.family_id,
    a.device_id,
    a.event_id,
    a.event_type,
    a.schema_version,
    a.observed_at,
    a.recorded_at,
    a.received_at,
    a.timezone,
    a.status,
    a.source,
    a.consent_category,
    a.consent_version,
    a.policy_revision,
    a.payload,
    a.prev_hash,
    a.entry_hash,
    a.retention_expires_at,
    a.search_text,
    a.search_vector,
    a.embedding,
    true AS archived
   FROM archived_device_events a;

grant select on public.all_device_events to authenticated;

CREATE OR REPLACE FUNCTION public.job_set_event_embedding_v1(p_event_row_id uuid, p_embedding vector)
 RETURNS boolean
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
begin
  insert into public.event_embeddings (event_row_id, embedding)
  values (p_event_row_id, p_embedding::halfvec)
  on conflict (event_row_id) do update
    set embedding = excluded.embedding,
        model = excluded.model,
        created_at = now();
  return true;
end;
$function$;

CREATE OR REPLACE FUNCTION public.rpc_search_events_v2(p_device uuid, p_query text DEFAULT NULL::text, p_package text DEFAULT NULL::text, p_type text DEFAULT NULL::text, p_from timestamp with time zone DEFAULT NULL::timestamp with time zone, p_to timestamp with time zone DEFAULT NULL::timestamp with time zone, p_limit integer DEFAULT 50, p_offset integer DEFAULT 0, p_negate text[] DEFAULT '{}'::text[], p_channel text DEFAULT NULL::text, p_has_text boolean DEFAULT NULL::boolean, p_mode text DEFAULT 'all'::text, p_embedding vector DEFAULT NULL::vector)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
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
                   0.6 * (1 - (e.embedding <=> (p_embedding::halfvec)))
                   + 0.4 * (ts_rank_cd(e.search_vector, v_tsq) / (1 + ts_rank_cd(e.search_vector, v_tsq)))
                 when v_semantic then 1 - (e.embedding <=> (p_embedding::halfvec))
                 when v_tsq is not null then ts_rank_cd(e.search_vector, v_tsq)
                 when v_fuzzy is not null and v_fuzzy <> ''
                   then word_similarity(v_fuzzy, e.search_text)
                 else 0
               end as score
        from public.all_device_events e
        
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
                then e.embedding is not null and e.search_vector @@ v_tsq
              when v_semantic
                then e.embedding is not null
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
      from public.all_device_events e
      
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
              then e.embedding is not null and e.search_vector @@ v_tsq
            when v_semantic
              then e.embedding is not null
            when v_tsq is not null then e.search_vector @@ v_tsq
            when v_fuzzy is not null and v_fuzzy <> ''
              then word_similarity(v_fuzzy, e.search_text) > 0.35
            else true
          end)
    ), 0)
  );
end;
$function$;
