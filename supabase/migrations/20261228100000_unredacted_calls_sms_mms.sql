-- Unredacted, full-metadata call log, SMS, and MMS capture and audited readers.
--
-- 1. Expand public.event_type_allowed(text) with MMS_MESSAGE and MMS_METADATA.
-- 2. Extend public.pd_content_should_strip and public.device_events_enforce_consent
--    so MMS_MESSAGE / MMS_METADATA honor the same sms_text consent + sms capability
--    backstop as SMS_MESSAGE / SMS_METADATA (stripping text, body, and subject when
--    consent is off).
-- 3. Update public.rpc_call_log_v1 to read from public.all_device_events, accept all
--    Android call types (including voicemail, blocked, answered_externally, other),
--    return unredacted phone numbers (with legacy peer/redacted_peer/peer_hash
--    fallback), and project all captured call metadata fields.
-- 4. Update public.rpc_sms_threads_v1 and public.rpc_sms_messages_v1 to include
--    MMS_MESSAGE / MMS_METADATA alongside SMS_MESSAGE / SMS_METADATA and project
--    full SMS/MMS metadata (message_kind, message_id, thread_id, subject, date_sent,
--    read, seen, status, service_center, subscription_id, from/to/cc/bcc,
--    attachments, attachment_count, content_type, message_size, m_type, creator).

begin;

create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
set search_path = pg_catalog, public
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED', 'LIMIT_REACHED',
    'GUARD_ENABLED', 'GUARD_DISABLED',
    'SMS_METADATA', 'SMS_MESSAGE', 'SMS_TEXT',
    'MMS_METADATA', 'MMS_MESSAGE', 'CALL_LOG',
    'VOICE_CHECK_IN', 'CAMERA_CHECK_IN', 'QUEUE_OVERFLOW', 'QUEUE_QUARANTINED',
    'EMERGENCY_STOP_COLLECTION', 'ADMIN_ACTIVATED',
    'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED',
    'COLLECTION_RESUMED', 'REMOTE_LOCK_EXECUTED', 'REMOTE_WIPE_SCHEDULED',
    'REMOTE_WIPE_EXECUTED', 'REMOTE_WIPE_CANCELLED',
    -- File metadata: the inventory a policy can require, and per-path activity.
    'FILE_INVENTORY', 'FILE_ACTIVITY',
    -- Android guard-access, cellular usage, policy rollback, and user check-in events.
    'COLLECTION_ACCESS_REVOKED', 'CELLULAR_USAGE', 'POLICY_AUTO_ROLLBACK',
    'USER_CHECK_IN_PHOTO', 'USER_VOICE_NOTE'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary accepted by device_events_known_type, including SMS/MMS metadata and messages, call logs, file-system metadata, and Android guard/check-in events.';

create or replace function public.pd_content_should_strip(
  p_device uuid,
  p_event_type text,
  p_payload jsonb,
  p_consent_category text default null
)
returns boolean
language plpgsql
stable
security definer
set search_path = pg_catalog, public
as $$
declare
  v_category text;
  v_granted boolean;
  v_capability text;
  v_state text;
  v_checked_at timestamptz;
begin
  if p_device is null or p_payload is null then
    return false;
  end if;

  v_category := case
    when p_event_type = 'SCREEN_TEXT' then 'screen_text'
    when p_event_type = 'NOTIFICATION_POSTED'
      and (p_payload ?| array['title', 'text', 'big_text', 'sub_text'])
      then 'notification_text'
    when p_event_type in ('SMS_MESSAGE', 'SMS_METADATA', 'MMS_MESSAGE', 'MMS_METADATA')
      and (p_payload ?| array['text', 'body', 'subject'])
      then 'sms_text'
    else p_consent_category
  end;

  if v_category is null
     or v_category not in ('notification_text', 'screen_text', 'sms_text') then
    return false;
  end if;

  select c.enabled into v_granted
  from public.permission_consents c
  where c.device_id = p_device
    and c.category = v_category
  order by c.created_at desc, c.id desc
  limit 1;

  if not coalesce(v_granted, false) then
    return true;
  end if;

  v_capability := case v_category
    when 'screen_text' then 'accessibility'
    when 'notification_text' then 'notification_access'
    when 'sms_text' then 'sms'
  end;

  if v_capability is not null then
    select c.state, c.checked_at into v_state, v_checked_at
    from public.device_capabilities c
    where c.device_id = p_device
      and c.capability = v_capability
    order by c.checked_at desc
    limit 1;

    if v_state is not null then
      if v_state <> 'granted'
         or v_checked_at < now() - interval '24 hours' then
        return true;
      end if;
    end if;
  end if;

  return false;
end;
$$;

revoke all on function public.pd_content_should_strip(uuid, text, jsonb, text)
  from public, anon, authenticated;

comment on function public.pd_content_should_strip(uuid, text, jsonb, text) is
  'True when content for a sensitive event category (screen_text, notification_text, sms_text including MMS) must be redacted: consent off, or a reported capability that is not granted within 24h.';

create or replace function public.device_events_enforce_consent()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
begin
  if public.pd_content_should_strip(
       new.device_id, new.event_type, new.payload, new.consent_category) then
    new.payload := coalesce(new.payload, '{}'::jsonb)
      - 'title' - 'text' - 'big_text' - 'sub_text'
      - 'screen_text' - 'snapshot' - 'screen_snapshot'
      - 'snapshot_json' - 'has_snapshot' - 'body' - 'subject';
  end if;
  return new;
end;
$$;

create or replace function public.rpc_call_log_v1(
  p_device uuid,
  p_limit integer default 50,
  p_offset integer default 0
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_family uuid;
  v_result jsonb;
  v_total integer;
begin
  if p_limit is null or p_limit < 1 or p_limit > 500
     or p_offset is null or p_offset < 0 or p_offset > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 500 and offset must be between 0 and 1000000';
  end if;

  select d.family_id into v_family
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select count(*)::integer into v_total
  from public.all_device_events e
  where e.device_id = p_device
    and e.event_type = 'CALL_LOG'
    and coalesce(e.payload ->> 'call_type', e.payload ->> 'direction')
      in ('incoming', 'outgoing', 'missed', 'voicemail', 'rejected',
          'blocked', 'answered_externally', 'other');

  select coalesce(jsonb_agg(row_to_json(page)::jsonb order by page.observed_at desc, page.id desc), '[]'::jsonb)
    into v_result
  from (
    select e.id,
           e.observed_at,
           coalesce(e.payload ->> 'call_type', e.payload ->> 'direction') as call_type,
           coalesce(
             nullif(btrim(e.payload ->> 'number'), ''),
             nullif(btrim(e.payload ->> 'peer'), ''),
             nullif(btrim(e.payload ->> 'redacted_peer'), ''),
             nullif(btrim(e.payload ->> 'peer_hash'), '')
           ) as number,
           case
             when e.payload ->> 'duration_seconds' ~ '^[0-9]{1,10}$'
               then case
                 when (e.payload ->> 'duration_seconds')::bigint <= 2147483647
                   then (e.payload ->> 'duration_seconds')::integer
                 else null
               end
             else null
           end as duration_seconds,
           nullif(btrim(e.payload ->> 'call_id'), '') as call_id,
           nullif(btrim(e.payload ->> 'cached_name'), '') as cached_name,
           nullif(btrim(e.payload ->> 'cached_number_type'), '') as cached_number_type,
           nullif(btrim(e.payload ->> 'cached_number_label'), '') as cached_number_label,
           nullif(btrim(e.payload ->> 'country_iso'), '') as country_iso,
           nullif(btrim(e.payload ->> 'geocoded_location'), '') as geocoded_location,
           nullif(btrim(e.payload ->> 'number_presentation'), '') as number_presentation,
           case
             when jsonb_typeof(e.payload -> 'features') = 'array'
               then e.payload -> 'features'
             else null
           end as features,
           nullif(btrim(e.payload ->> 'phone_account_id'), '') as phone_account_id,
           case
             when jsonb_typeof(e.payload -> 'is_read') = 'boolean'
               then (e.payload ->> 'is_read')::boolean
             else null
           end as is_read,
           case
             when jsonb_typeof(e.payload -> 'is_new') = 'boolean'
               then (e.payload ->> 'is_new')::boolean
             else null
           end as is_new,
           nullif(btrim(e.payload ->> 'via_number'), '') as via_number,
           nullif(btrim(e.payload ->> 'post_dial_digits'), '') as post_dial_digits
    from public.all_device_events e
    where e.device_id = p_device
      and e.event_type = 'CALL_LOG'
      and coalesce(e.payload ->> 'call_type', e.payload ->> 'direction')
        in ('incoming', 'outgoing', 'missed', 'voicemail', 'rejected',
            'blocked', 'answered_externally', 'other')
    order by e.observed_at desc, e.id desc
    limit p_limit offset p_offset
  ) page;

  perform public.pd_audit_sensitive_read(v_family, p_device, 'calls', v_total, null);
  return jsonb_build_object('results', v_result, 'total', v_total);
end;
$function$;

revoke all on function public.rpc_call_log_v1(uuid, integer, integer) from public, anon;
grant execute on function public.rpc_call_log_v1(uuid, integer, integer) to authenticated;

comment on function public.rpc_call_log_v1(uuid, integer, integer) is
  'Owner/parent-only, audited paginated full-metadata call log including unredacted phone numbers (with legacy peer_hash/redacted_peer fallback) and all Android call types. Offset is bounded at 1000000.';

create or replace function public.rpc_sms_threads_v1(
  p_device uuid, p_limit integer default 50, p_offset integer default 0
)
returns jsonb language plpgsql volatile security definer
set search_path = pg_catalog, public
as $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);
  if p_limit is null or p_limit < 1 or p_limit > 500
     or p_offset is null or p_offset < 0 or p_offset > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be 1..500 and offset must be 0..1000000';
  end if;
  with sms as (
    select e.id, e.observed_at, e.event_type,
           nullif(btrim(e.payload ->> 'address'), '') as peer_address,
           coalesce(nullif(e.payload ->> 'direction', ''), 'unknown') as direction,
           coalesce(nullif(e.payload ->> 'text', ''), nullif(e.payload ->> 'body', '')) as body,
           coalesce(
             nullif(btrim(e.payload ->> 'message_kind'), ''),
             case when e.event_type in ('MMS_MESSAGE', 'MMS_METADATA') then 'mms' else 'sms' end
           ) as message_kind,
           nullif(btrim(e.payload ->> 'subject'), '') as subject,
           nullif(btrim(e.payload ->> 'thread_id'), '') as thread_id,
           coalesce(
             jsonb_typeof(e.payload -> 'attachments') = 'array'
             and jsonb_array_length(e.payload -> 'attachments') > 0,
             false
           ) as has_attachments
    from public.all_device_events e
    where e.device_id = p_device
      and e.event_type in ('SMS_MESSAGE', 'SMS_METADATA', 'MMS_MESSAGE', 'MMS_METADATA')
  ), grouped as (
    select peer_address,
           count(*)::integer as message_count,
           max(observed_at) as last_observed_at,
           bool_or(has_attachments) as has_attachments
    from sms where peer_address is not null group by peer_address
  ), latest as (
    select distinct on (peer_address)
           peer_address, observed_at, direction,
           left(body, 160) as snippet,
           message_kind, subject, thread_id
    from sms where peer_address is not null
    order by peer_address, observed_at desc, id desc
  ), rows as (
    select jsonb_build_object(
      'peer_address', g.peer_address,
      'last_observed_at', g.last_observed_at,
      'message_count', g.message_count,
      'last_direction', l.direction,
      'last_snippet', l.snippet,
      'last_message_kind', l.message_kind,
      'last_subject', l.subject,
      'has_attachments', g.has_attachments,
      'thread_id', l.thread_id
    ) as item
    from grouped g join latest l using (peer_address)
    order by g.last_observed_at desc, g.peer_address
    limit p_limit offset p_offset
  )
  select coalesce(jsonb_agg(item), '[]'::jsonb) into v_result from rows;
  perform public.pd_audit_sensitive_read(v_family, p_device, 'sms', jsonb_array_length(v_result), null);
  return v_result;
end;
$function$;

revoke all on function public.rpc_sms_threads_v1(uuid, integer, integer) from public, anon, authenticated;
grant execute on function public.rpc_sms_threads_v1(uuid, integer, integer) to authenticated;
comment on function public.rpc_sms_threads_v1(uuid, integer, integer) is
  'Audited owner/parent SMS and MMS conversation summaries; direct event-table reads remain closed.';

create or replace function public.rpc_sms_messages_v1(
  p_device uuid, p_peer text, p_limit integer default 50, p_offset integer default 0
)
returns jsonb language plpgsql volatile security definer
set search_path = pg_catalog, public
as $function$
declare
  v_family uuid;
  v_peer text := nullif(btrim(p_peer), '');
  v_result jsonb;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);
  if v_peer is null or p_limit is null or p_limit < 1 or p_limit > 500
     or p_offset is null or p_offset < 0 or p_offset > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'peer is required; limit must be 1..500 and offset must be 0..1000000';
  end if;
  select coalesce(jsonb_agg(jsonb_build_object(
    'id', x.id,
    'event_type', x.event_type,
    'message_kind', x.message_kind,
    'direction', x.direction,
    'observed_at', x.observed_at,
    'body', x.body,
    'metadata_only', x.body is null,
    'message_id', x.message_id,
    'thread_id', x.thread_id,
    'address', x.address,
    'subject', x.subject,
    'date_sent', x.date_sent,
    'read', x.read,
    'seen', x.seen,
    'status', x.status,
    'service_center', x.service_center,
    'subscription_id', x.subscription_id,
    'from', x.from_addr,
    'to', x.to_addrs,
    'cc', x.cc_addrs,
    'bcc', x.bcc_addrs,
    'attachments', x.attachments,
    'attachment_count', x.attachment_count,
    'content_type', x.content_type,
    'message_size', x.message_size,
    'm_type', x.m_type,
    'creator', x.creator
    ) order by x.observed_at asc, x.id asc), '[]'::jsonb)
  into v_result
  from (
    select e.id,
           e.event_type,
           e.observed_at,
           coalesce(
             nullif(btrim(e.payload ->> 'message_kind'), ''),
             case when e.event_type in ('MMS_MESSAGE', 'MMS_METADATA') then 'mms' else 'sms' end
           ) as message_kind,
           coalesce(nullif(e.payload ->> 'direction', ''), 'unknown') as direction,
           coalesce(nullif(e.payload ->> 'text', ''), nullif(e.payload ->> 'body', '')) as body,
           nullif(btrim(e.payload ->> 'message_id'), '') as message_id,
           nullif(btrim(e.payload ->> 'thread_id'), '') as thread_id,
           nullif(btrim(e.payload ->> 'address'), '') as address,
           nullif(btrim(e.payload ->> 'subject'), '') as subject,
           nullif(btrim(e.payload ->> 'date_sent'), '') as date_sent,
           case when jsonb_typeof(e.payload -> 'read') = 'boolean'
                then (e.payload ->> 'read')::boolean else null end as read,
           case when jsonb_typeof(e.payload -> 'seen') = 'boolean'
                then (e.payload ->> 'seen')::boolean else null end as seen,
           nullif(btrim(e.payload ->> 'status'), '') as status,
           nullif(btrim(e.payload ->> 'service_center'), '') as service_center,
           nullif(btrim(e.payload ->> 'subscription_id'), '') as subscription_id,
           nullif(btrim(e.payload ->> 'from'), '') as from_addr,
           case when jsonb_typeof(e.payload -> 'to') = 'array'
                then e.payload -> 'to' else null end as to_addrs,
           case when jsonb_typeof(e.payload -> 'cc') = 'array'
                then e.payload -> 'cc' else null end as cc_addrs,
           case when jsonb_typeof(e.payload -> 'bcc') = 'array'
                then e.payload -> 'bcc' else null end as bcc_addrs,
           case when jsonb_typeof(e.payload -> 'attachments') = 'array'
                then e.payload -> 'attachments' else null end as attachments,
           case when jsonb_typeof(e.payload -> 'attachments') = 'array'
                then jsonb_array_length(e.payload -> 'attachments')
                else null end as attachment_count,
           nullif(btrim(e.payload ->> 'content_type'), '') as content_type,
           case when e.payload ->> 'message_size' ~ '^[0-9]{1,12}$'
                then (e.payload ->> 'message_size')::bigint else null end as message_size,
           nullif(btrim(e.payload ->> 'm_type'), '') as m_type,
           nullif(btrim(e.payload ->> 'creator'), '') as creator
    from public.all_device_events e
    where e.device_id = p_device
      and e.event_type in ('SMS_MESSAGE', 'SMS_METADATA', 'MMS_MESSAGE', 'MMS_METADATA')
      and (
        btrim(coalesce(e.payload ->> 'address', '')) = v_peer
        or (
          v_peer like 'thread:%'
          and btrim(coalesce(e.payload ->> 'thread_id', '')) = substr(v_peer, 8)
          and coalesce((e.payload ->> 'is_group')::boolean, false)
        )
      )
    order by e.observed_at asc, e.id asc limit p_limit offset p_offset
  ) x;
  perform public.pd_audit_sensitive_read(v_family, p_device, 'sms', jsonb_array_length(v_result), null);
  return v_result;
end;
$function$;

revoke all on function public.rpc_sms_messages_v1(uuid, text, integer, integer) from public, anon, authenticated;
grant execute on function public.rpc_sms_messages_v1(uuid, text, integer, integer) to authenticated;
comment on function public.rpc_sms_messages_v1(uuid, text, integer, integer) is
  'Audited owner/parent chronological SMS and MMS messages with full metadata; metadata_only is true when text was not captured.';

commit;
