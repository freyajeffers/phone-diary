-- KB-FILTER-01: the diary route filters its reads by event type.

-- Three readers grow an optional type filter, additive and default-null so every
-- existing caller — the notification digest alias, background callers, pgTAP —
-- keeps exactly the rows and grants it had:

--   rpc_read_diary_v1(p_types text[])      the digest narrows to NOTIFICATION_POSTED
--                                          entries whose latest payload carries one
--                                          of the named event types is NOT the
--                                          contract; the digest groups notifications
--                                          only, so a type filter here would be a
--                                          no-op lie. Instead the parameter filters
--                                          the groups by the type of the events
--                                          inside them — see the body.
--   rpc_activity_v1(p_types, p_has_snapshot) the timeline whitelist is replaced by the
--                                          caller's list when one is given, so a
--                                          parent can narrow the timeline to types
--                                          the feed never showed (CALL_LOG, SMS_TEXT).
--   rpc_search_events_v2(p_types, p_has_snapshot) the results list and the total
--                                          share the new predicate, so a filtered
--                                          page and its pager count the same rows.

-- The portal resolves the `?type=` parameter through the alias map in
-- portal/src/lib/search.js (resolveEventType) and passes canonical names only;
-- the database does not parse words.

-- ---------------------------------------------------------------------------
-- 1. The digest reader
-- ---------------------------------------------------------------------------

drop function if exists public.rpc_read_diary_v1(uuid, integer);
drop function if exists public.rpc_read_diary_v1(uuid, integer, text[]);

create or replace function public.rpc_read_diary_v1(
  p_device uuid,
  p_limit integer default 100,
  p_types text[] default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_entries jsonb;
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

  -- A type list replaces the digest's single-type contract only in the sense that
  -- the groups the parent sees are the groups of the asked-for events; the digest
  -- is a notification list and stays one.
  select coalesce(jsonb_agg(entry order by entry ->> 'latest_at' desc), '[]'::jsonb)
    into v_entries
  from (
    select jsonb_build_object(
             'notification_key', coalesce(e.payload ->> 'notification_key', e.event_id::text),
             'package', e.payload ->> 'package',
             'group_key', e.payload ->> 'group_key',
             'category', e.payload ->> 'category',
             'latest_at', max(e.observed_at),
             'updates', count(*),
             -- The newest payload wins; the earlier ones stay in the event stream for
             -- anyone who needs the history.
             'latest', (array_agg(e.payload order by e.observed_at desc))[1]
           ) as entry
    from public.device_events e
    where e.device_id = p_device
      and e.event_type = 'NOTIFICATION_POSTED'
      and (p_types is null or e.event_type = any(p_types))
    group by coalesce(e.payload ->> 'notification_key', e.event_id::text),
             e.payload ->> 'package',
             e.payload ->> 'group_key',
             e.payload ->> 'category'
    order by max(e.observed_at) desc
    limit p_limit
  ) grouped;

  perform public.pd_audit_sensitive_read(
    v_family, p_device, 'diary', jsonb_array_length(v_entries), null);

  return v_entries;
end;
$$;

revoke all on function public.rpc_read_diary_v1(uuid, integer, text[]) from public, anon;
grant execute on function public.rpc_read_diary_v1(uuid, integer, text[]) to authenticated;

-- ---------------------------------------------------------------------------
-- 2. The timeline reader
-- ---------------------------------------------------------------------------

drop function if exists public.rpc_activity_v1(uuid, integer);
drop function if exists public.rpc_activity_v1(uuid, integer, text[], boolean);

create or replace function public.rpc_activity_v1(
  p_device uuid,
  p_limit integer default 100,
  p_types text[] default null,
  p_has_snapshot boolean default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select d.family_id into v_family
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select e.event_id,
           e.event_type,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           e.payload ->> 'precision' as precision,
           (e.payload ->> 'duration_seconds')::int as duration_seconds,
           left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048) as text,
           case
             when e.payload ->> 'truncated' in ('true', 'false')
               then (e.payload ->> 'truncated')::boolean
             else false
           end as truncated,
           exists (
             select 1
             from public.screen_snapshots s
             where s.device_id = e.device_id
               and s.event_id = e.event_id
               and s.family_id = e.family_id
               and s.observed_at = e.observed_at
           ) as had_snapshot,
           exists (
             select 1
             from public.screen_snapshots s
             where s.device_id = e.device_id
               and s.event_id = e.event_id
               and s.family_id = e.family_id
               and s.observed_at = e.observed_at
               and s.expires_at > now()
           ) as has_snapshot,
           e.observed_at
    from public.all_device_events e
    where e.device_id = p_device
      and (
        case
          when p_types is not null then e.event_type = any(p_types)
          else e.event_type in (
            'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
            'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
            'NOTIFICATION_POSTED', 'SCREEN_TEXT',
            'SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK', 'BOOT',
            'LIMIT_REACHED')
        end)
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
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  perform public.pd_audit_sensitive_read(
    v_family, p_device, 'diary', jsonb_array_length(v_result), null);

  return v_result;
end;
$function$;

revoke all on function public.rpc_activity_v1(uuid, integer, text[], boolean) from public, anon;
grant execute on function public.rpc_activity_v1(uuid, integer, text[], boolean) to authenticated;

-- ---------------------------------------------------------------------------
-- 3. The search reader
-- ---------------------------------------------------------------------------

drop function if exists public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector);
drop function if exists public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector, text[], boolean);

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
set search_path = public, pg_temp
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
  v_result jsonb;
  v_total integer;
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

  v_result := jsonb_build_object(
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
                 when v_hybrid then
                   (case when e.embedding is not null
                         then 0.6 * (1 - (e.embedding <=> (p_embedding::halfvec)))
                         else 0 end)
                   + (case when v_tsq is not null and e.search_vector @@ v_tsq
                           then 0.4 * (ts_rank_cd(e.search_vector, v_tsq) /
                                       (1 + ts_rank_cd(e.search_vector, v_tsq)))
                           else 0 end)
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
              when v_hybrid
                then v_tsq is null
                     or e.embedding is not null
                     or (e.search_vector @@ v_tsq)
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
    ), '[]'::jsonb)
  );

  select count(*) into v_total
  from public.all_device_events e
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
        -- R7-05: hybrid is a UNION of the two signals, never one masking the other. A
        -- row matching the words is returned even if its vector is missing or the derived
        -- embedding table is tampered with; a row with a vector is ranked semantically even
        -- if the words do not appear. Result list and total share this predicate.
        when v_hybrid
          then v_tsq is null
               or e.embedding is not null
               or (e.search_vector @@ v_tsq)
        when v_semantic
          then e.embedding is not null
        when v_tsq is not null then e.search_vector @@ v_tsq
        when v_fuzzy is not null and v_fuzzy <> ''
          then word_similarity(v_fuzzy, e.search_text) > 0.35
        else true
      end);

  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', v_total, null);

  return v_result || jsonb_build_object('total', v_total);
end;
$function$;

revoke all on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector, text[], boolean)
  from public, anon;
grant execute on function public.rpc_search_events_v2(
  uuid, text, text, text, timestamptz, timestamptz, integer, integer, text[], text, boolean, text, vector, text[], boolean)
  to authenticated;

-- ---------------------------------------------------------------------------
-- 4. The closed event vocabulary admits FILE_INVENTORY
-- ---------------------------------------------------------------------------

-- `?type=files` resolves to FILE_INVENTORY in the portal's alias map, and the alias
-- map's canonical set mirrors this function. Admitting the type here keeps the two
-- vocabularies the same list; the storage/file-inventory capability task will create
-- the ingestion side separately.

create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED', 'LIMIT_REACHED',
    'GUARD_ENABLED', 'GUARD_DISABLED',
    'SMS_METADATA', 'SMS_MESSAGE', 'SMS_TEXT', 'CALL_LOG',
    'VOICE_CHECK_IN', 'CAMERA_CHECK_IN', 'QUEUE_OVERFLOW', 'QUEUE_QUARANTINED',
    'EMERGENCY_STOP_COLLECTION', 'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED',
    'COLLECTION_RESUMED', 'REMOTE_LOCK_EXECUTED', 'REMOTE_WIPE_SCHEDULED',
    'REMOTE_WIPE_EXECUTED', 'REMOTE_WIPE_CANCELLED', 'FILE_INVENTORY'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary, including SMS metadata/messages, call logs, and file inventory.';
