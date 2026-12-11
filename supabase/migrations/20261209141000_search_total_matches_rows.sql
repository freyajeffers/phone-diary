-- §22.14: the search envelope must count what it returns.
--
-- `rpc_search_events_v2` filters result rows on `v_hybrid` — words AND a vector — but the
-- `total` beside them on `v_semantic`. In semantic mode with query words present the list
-- therefore returned every embedded row while `total` counted only the rows whose words
-- matched: a page showing ten matches while claiming one, and a pager that could never
-- reach the rest. The two branches are one predicate apart, so this is that one predicate,
-- in both places.
--
-- Found by the retrieval benchmark (`tools/eval/search-bench.mjs`), which fails whenever
-- `total` is smaller than the number of rows it returned, and pinned by pgTAP `65`.

-- ---------------------------------------------------------------------------
-- rpc_search_events_v2: the total counts what the results list actually contains
--
-- The result rows switch on `v_hybrid`, the total on `v_semantic`. In semantic mode
-- with query words present, the list returned every embedded row while `total` counted
-- only the ones whose words matched: a page that shows ten matches while claiming one,
-- and a pager that cannot reach them. One predicate, both places.
-- ---------------------------------------------------------------------------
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
            when v_hybrid and v_tsq is not null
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
