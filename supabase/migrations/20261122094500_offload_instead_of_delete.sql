-- offload_instead_of_delete — retention moves data out of the hot path, not out of reach
--
-- Deleting at expiry made "kept for 7 days" mean "gone after 7 days". It should mean
-- "no longer in the live window, still yours to look at". Expired events move to
-- archived_device_events and every read path unions the two, so search, the diary,
-- app digests and location all behave the same for old and new data.
--
-- Two things this had to respect:
--   * device_events is hash-chained; rows move, they are not rewritten, so the chain
--     stays verifiable across the boundary.
--   * event_embeddings cascades from device_events, so the vector is copied into the
--     archive row before the live row goes. Semantic search keeps working over
--     archived events.
--
-- Events belonging to a blocked app are not offloaded either — they stay exactly
-- where they are, per §22.4.

create table if not exists public.archived_device_events (
  like public.device_events including all
);

-- The live table's generated search_vector and its GIN index come with the LIKE;
-- the vector does not, because embeddings live in their own table.
alter table public.archived_device_events
  add column if not exists archived_at timestamptz not null default now(),
  add column if not exists embedding vector(768);

create index if not exists archived_device_events_hnsw_idx
  on public.archived_device_events using hnsw (embedding vector_cosine_ops);

create index if not exists archived_device_events_device_time_idx
  on public.archived_device_events (device_id, observed_at desc);

alter table public.archived_device_events enable row level security;

drop policy if exists archived_device_events_read on public.archived_device_events;
create policy archived_device_events_read on public.archived_device_events
  for select to authenticated
  using (public.is_family_member(family_id) or device_id = public.current_device_id());

revoke insert, update, delete on public.archived_device_events from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- One shape for readers: live and archived, with the vector alongside
-- ---------------------------------------------------------------------------
create or replace view public.all_device_events
with (security_invoker = true) as
select e.id, e.family_id, e.device_id, e.event_id, e.event_type, e.schema_version,
       e.observed_at, e.recorded_at, e.received_at, e.timezone, e.status, e.source,
       e.consent_category, e.consent_version, e.policy_revision, e.payload,
       e.prev_hash, e.entry_hash, e.retention_expires_at, e.search_text,
       e.search_vector, m.embedding, false as archived
from public.device_events e
left join public.event_embeddings m on m.event_row_id = e.id
union all
select a.id, a.family_id, a.device_id, a.event_id, a.event_type, a.schema_version,
       a.observed_at, a.recorded_at, a.received_at, a.timezone, a.status, a.source,
       a.consent_category, a.consent_version, a.policy_revision, a.payload,
       a.prev_hash, a.entry_hash, a.retention_expires_at, a.search_text,
       a.search_vector, a.embedding, true as archived
from public.archived_device_events a;

comment on view public.all_device_events is
  'Live and archived events in one shape. Every reader uses this so age is invisible to the portal.';

grant select on public.all_device_events to authenticated;

-- ---------------------------------------------------------------------------
-- The offload itself
-- ---------------------------------------------------------------------------
create or replace function public.job_offload_expired_v1(p_limit int default 5000)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_offloaded int := 0;
  v_retained int := 0;
begin
  with candidates as (
    select e.id
    from public.device_events e
    where e.retention_expires_at <= now()
      and not exists (
        select 1 from public.app_capture_blocks b
        where b.device_id = e.device_id
          and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'))
    order by e.observed_at
    limit greatest(1, least(p_limit, 50000))
  ), moved as (
    insert into public.archived_device_events (
      id, family_id, device_id, event_id, event_type, schema_version, observed_at,
      recorded_at, received_at, timezone, status, source, consent_category,
      consent_version, policy_revision, payload, prev_hash, entry_hash,
      retention_expires_at, archived_at, embedding)
    select e.id, e.family_id, e.device_id, e.event_id, e.event_type, e.schema_version,
           e.observed_at, e.recorded_at, e.received_at, e.timezone, e.status, e.source,
           e.consent_category, e.consent_version, e.policy_revision, e.payload,
           e.prev_hash, e.entry_hash, e.retention_expires_at, now(), m.embedding
    from public.device_events e
    join candidates c on c.id = e.id
    left join public.event_embeddings m on m.event_row_id = e.id
    on conflict (id) do nothing
    returning id
  )
  select count(*) into v_offloaded from moved;

  -- The vectors are now in the archive rows; the source rows go with their parent.
  delete from public.event_embeddings m
   where exists (select 1 from public.archived_device_events a where a.id = m.event_row_id);

  delete from public.device_events e
   where exists (select 1 from public.archived_device_events a where a.id = e.id);

  select count(*) into v_retained
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  return jsonb_build_object('offloaded', v_offloaded, 'retained_blocked', v_retained);
end;
$$;

revoke all on function public.job_offload_expired_v1(int) from public, anon, authenticated;
grant execute on function public.job_offload_expired_v1(int) to service_role;

CREATE OR REPLACE FUNCTION public.job_retention_v1()
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_events int := 0;
  v_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
  v_retained_blocked int := 0;
begin
  -- Expiry is an offload, not a delete: the row moves to archived_device_events and
  -- stays readable through the same search and diary. Events belonging to a blocked
  -- app are not even offloaded — they stay exactly where they are.
  v_events := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;

  select count(*) into v_retained_blocked
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  -- Terminal commands are kept a week so the portal can show what happened;
  -- anything still queued or delivered is left alone for the expiry sweep.
  delete from public.commands
   where state in ('applied', 'rejected', 'cancelled', 'expired')
     and coalesce(applied_at, expires_at) < now() - interval '7 days';
  get diagnostics v_commands = row_count;

  -- Pairing codes are single-use and short-lived; a day past expiry is enough.
  delete from public.enrollment_sessions
   where expires_at < now() - interval '1 day';
  get diagnostics v_sessions = row_count;

  -- Invite tokens likewise, but longer: a parent may generate one in advance.
  delete from public.family_invites
   where expires_at < now() - interval '7 days';
  get diagnostics v_invites = row_count;

  return jsonb_build_object(
    'device_events_offloaded', v_events,
    'retained_for_blocked_apps', v_retained_blocked,
    'commands', v_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites);
end;
$function$;

-- ---------------------------------------------------------------------------
-- rpc_search_events_v2: reads live and archived events as one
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
                   0.6 * (1 - (e.embedding <=> p_embedding))
                   + 0.4 * (ts_rank_cd(e.search_vector, v_tsq) / (1 + ts_rank_cd(e.search_vector, v_tsq)))
                 when v_semantic then 1 - (e.embedding <=> p_embedding)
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

-- ---------------------------------------------------------------------------
-- rpc_activity_v1: reads live and archived events as one
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.rpc_activity_v1(p_device uuid, p_limit integer DEFAULT 100)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select e.event_type,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           e.payload ->> 'precision' as precision,
           -- Bounded again on read: a row written before a limit changed must not
           -- be able to flood a page.
           left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048) as text,
           (e.payload ->> 'truncated')::boolean as truncated,
           e.observed_at
    from public.all_device_events e
    where e.device_id = p_device
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
        'NOTIFICATION_POSTED', 'SCREEN_TEXT')
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  return v_result;
end;
$function$;

-- ---------------------------------------------------------------------------
-- rpc_app_digest_v1: reads live and archived events as one
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.rpc_app_digest_v1(p_device uuid, p_days integer DEFAULT 7)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.opens desc, t.package), '[]'::jsonb)
    into v_result
  from (
    select coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           max(e.payload ->> 'label') as label,
           count(*) filter (where e.event_type = 'APP_FOREGROUND_STARTED') as opens,
           count(*) filter (where e.event_type = 'APP_INSTALLED') as installs,
           count(*) filter (where e.event_type = 'APP_UNINSTALLED') as removals,
           count(*) filter (where e.event_type = 'APP_UPDATED') as updates,
           max(e.observed_at) as last_seen_at
    from public.all_device_events e
    where e.device_id = p_device
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED')
      and e.observed_at > now() - make_interval(days => greatest(1, least(p_days, 90)))
    group by 1
    having coalesce(e.payload ->> 'package_name', e.payload ->> 'package') is not null
  ) t;

  return v_result;
end;
$function$;

-- ---------------------------------------------------------------------------
-- rpc_notification_digest_v1: reads live and archived events as one
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.rpc_notification_digest_v1(p_device uuid, p_limit integer DEFAULT 100)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_family uuid;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_limit is null or p_limit < 1 or p_limit > 500 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 500';
  end if;

  return coalesce((
    select jsonb_agg(entry order by entry ->> 'latest_at' desc)
    from (
      select jsonb_build_object(
               'notification_key', coalesce(e.payload ->> 'notification_key', e.event_id::text),
               'package', e.payload ->> 'package',
               'group_key', e.payload ->> 'group_key',
               'category', e.payload ->> 'category',
               'latest_at', max(e.observed_at),
               'updates', count(*),
               -- The newest payload wins; the earlier ones stay in the event
               -- stream for anyone who needs the history.
               'latest', (array_agg(e.payload order by e.observed_at desc))[1]
             ) as entry
      from public.all_device_events e
      where e.device_id = p_device
        and e.event_type = 'NOTIFICATION_POSTED'
      group by coalesce(e.payload ->> 'notification_key', e.event_id::text),
               e.payload ->> 'package',
               e.payload ->> 'group_key',
               e.payload ->> 'category'
      order by max(e.observed_at) desc
      limit p_limit
    ) grouped
  ), '[]'::jsonb);
end;
$function$;

-- ---------------------------------------------------------------------------
-- rpc_latest_location_v1: reads live and archived events as one
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.rpc_latest_location_v1(p_device uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_family uuid;
  r record;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select e.observed_at, e.payload
    into r
  from public.all_device_events e
  where e.device_id = p_device and e.event_type = 'LOCATION_SAMPLE'
  order by e.observed_at desc
  limit 1;

  if not found then
    return jsonb_build_object('available', false);
  end if;

  return jsonb_build_object(
    'available', true,
    'observed_at', r.observed_at,
    'latitude', r.payload ->> 'latitude',
    'longitude', r.payload ->> 'longitude',
    'accuracy_m', r.payload ->> 'accuracy_m',
    'provider', r.payload ->> 'provider',
    'precision', r.payload ->> 'precision',
    'altitude_m', r.payload ->> 'altitude_m',
    'speed_mps', r.payload ->> 'speed_mps',
    'bearing_deg', r.payload ->> 'bearing_deg',
    'is_mocked', (r.payload ->> 'is_mocked')::boolean
  );
end;
$function$;

