-- activity_search — find something the diary recorded (§22.3)
--
-- A diary nobody can search is a log. The events are already stored; what was
-- missing was a way to ask "when did that message arrive".
--
-- Postgres full-text, not an extension: one generated column, one GIN index, one
-- RPC. The query language is parsed in the portal (§22.3) so SQL never contains a
-- parser, and the plan stays legible.

-- ---------------------------------------------------------------------------
-- The text an event can be found by
--
-- A helper rather than an inline expression: a generated column cannot reference
-- another generated column, so the same expression is needed here and in
-- ts_headline, where it must produce identical output.
-- ---------------------------------------------------------------------------
create or replace function public.event_search_text(p_payload jsonb)
returns text
language sql
immutable
as $$
  select btrim(
    coalesce(p_payload ->> 'title', '') || ' ' ||
    coalesce(p_payload ->> 'text', '') || ' ' ||
    coalesce(p_payload ->> 'big_text', '') || ' ' ||
    coalesce(p_payload ->> 'label', '') || ' ' ||
    coalesce(p_payload ->> 'package_name', p_payload ->> 'package', '')
  );
$$;

alter table public.device_events
  add column if not exists search_vector tsvector
  generated always as (to_tsvector('english', public.event_search_text(payload))) stored;

create index if not exists device_events_search_idx
  on public.device_events using gin (search_vector);

-- ---------------------------------------------------------------------------
-- Search
--
-- Every word becomes a prefix term, ANDed: a parent typing "whats" should find
-- WhatsApp, and typing "track" should find tracking numbers. Punctuation is
-- stripped before it reaches to_tsquery, because a stray bracket in a search box
-- must not be a 500.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_search_events_v1(
  p_device uuid,
  p_query text default null,
  p_package text default null,
  p_type text default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_limit int default 50,
  p_offset int default 0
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
  v_term text;
  v_terms text[] := '{}';
  v_result jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_query is not null and btrim(p_query) <> '' then
    foreach v_term in array regexp_split_to_array(btrim(p_query), '\s+') loop
      v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
      if v_term <> '' then
        v_terms := v_terms || (v_term || ':*');
      end if;
    end loop;

    if array_length(v_terms, 1) is not null then
      v_tsq := to_tsquery('english', array_to_string(v_terms, ' & '));
    end if;
  end if;

  with filtered as (
    select e.event_id,
           e.event_type,
           e.observed_at,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           case
             when v_tsq is null then null
             else ts_headline(
               'english',
               public.event_search_text(e.payload),
               v_tsq,
               'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
           end as snippet,
           case when v_tsq is null then 0 else ts_rank_cd(e.search_vector, v_tsq) end as score,
           count(*) over () as total
    from public.device_events e
    where e.device_id = p_device
      and (v_tsq is null or e.search_vector @@ v_tsq)
      and (p_package is null or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
      and (p_type is null or e.event_type = p_type)
      and (p_from is null or e.observed_at >= p_from)
      and (p_to is null or e.observed_at < p_to)
  )
  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.score desc, t.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select event_id, event_type, observed_at, package, label, title, snippet, score
    from filtered
    order by score desc, observed_at desc
    limit greatest(1, least(p_limit, 200))
    offset greatest(0, p_offset)
  ) t;

  return jsonb_build_object(
    'results', v_result,
    'total', coalesce((
      select count(*)
      from public.device_events e
      where e.device_id = p_device
        and (v_tsq is null or e.search_vector @@ v_tsq)
        and (p_package is null or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
        and (p_type is null or e.event_type = p_type)
        and (p_from is null or e.observed_at >= p_from)
        and (p_to is null or e.observed_at < p_to)
    ), 0)
  );
end;
$$;

revoke all on function public.rpc_search_events_v1(uuid, text, text, text, timestamptz, timestamptz, int, int)
  from public, anon;
grant execute on function public.rpc_search_events_v1(uuid, text, text, text, timestamptz, timestamptz, int, int)
  to authenticated;
