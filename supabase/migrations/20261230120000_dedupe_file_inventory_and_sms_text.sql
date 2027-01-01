-- Deduplicate file inventory rows across daily scans and include legacy SMS_TEXT
-- plus fallback peer identifiers in SMS/MMS thread & message RPCs.

begin;

-- ---------------------------------------------------------------------------
-- 1. rpc_file_inventory_v1 — return the latest scan row per relative_path
-- ---------------------------------------------------------------------------
create or replace function public.rpc_file_inventory_v1(
  p_device uuid,
  p_path text default null,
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
  v_path text := nullif(btrim(coalesce(p_path, '')), '');
  v_limit integer;
  v_result jsonb;
begin
  v_limit := greatest(1, least(coalesce(p_limit, 50), 200));

  if p_offset is null or p_offset < 0 or p_offset > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'offset must be between 0 and 1000000';
  end if;

  select d.family_id into v_family
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  with latest_files as (
    select distinct on (
             f.relative_path,
             coalesce(f.sha256, ''),
             coalesce(f.size_bytes, -1),
             coalesce(f.modified_at, 'epoch'::timestamptz)
           )
           f.file_name,
           f.relative_path,
           f.size_bytes,
           f.mime_type,
           f.sha256,
           f.modified_at,
           f.is_directory,
           f.event_row_id
    from public.file_inventory f
    where f.device_id = p_device
      and f.relative_path is not null
      and (v_path is null or pg_catalog.starts_with(f.relative_path, v_path))
    order by f.relative_path,
             coalesce(f.sha256, ''),
             coalesce(f.size_bytes, -1),
             coalesce(f.modified_at, 'epoch'::timestamptz),
             f.observed_at desc,
             f.event_row_id desc
  ), page as (
    select *
    from latest_files
    order by is_directory desc, relative_path asc, event_row_id desc
    limit v_limit offset p_offset
  )
  select coalesce(
           jsonb_agg(jsonb_build_object(
             'file_name', t.file_name,
             'relative_path', t.relative_path,
             'size_bytes', t.size_bytes,
             'mime_type', t.mime_type,
             'sha256', t.sha256,
             'modified_at', t.modified_at,
             'is_directory', t.is_directory
           ) order by t.is_directory desc, t.relative_path asc, t.event_row_id desc),
           '[]'::jsonb)
    into v_result
  from page t;

  perform public.append_audit(
    v_family, 'user', auth.uid(), 'READ_SENSITIVE_DATA', 'device', p_device,
    jsonb_build_object(
      'category', 'files',
      'path', v_path,
      'limit', v_limit,
      'offset', p_offset,
      'rows', jsonb_array_length(coalesce(v_result, '[]'::jsonb))));

  return jsonb_build_object('results', v_result);
end;
$function$;

revoke all on function public.rpc_file_inventory_v1(uuid, text, integer, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_file_inventory_v1(uuid, text, integer, integer)
  to authenticated;

comment on function public.rpc_file_inventory_v1(uuid, text, integer, integer) is
  'Owner/parent-only audited paginated file inventory metadata for one device, '
  'deduplicated to the latest scan row per relative_path with directories first.';

-- ---------------------------------------------------------------------------
-- 2. rpc_sms_threads_v1 — include SMS_TEXT and fallback peer identifiers
-- ---------------------------------------------------------------------------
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
           coalesce(
             nullif(btrim(e.payload ->> 'address'), ''),
             nullif(btrim(e.payload ->> 'from'), ''),
             case
               when nullif(btrim(e.payload ->> 'thread_id'), '') is not null
                 then 'thread:' || btrim(e.payload ->> 'thread_id')
               else null
             end
           ) as peer_address,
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
      and e.event_type in ('SMS_MESSAGE', 'SMS_METADATA', 'SMS_TEXT', 'MMS_MESSAGE', 'MMS_METADATA')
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

-- ---------------------------------------------------------------------------
-- 3. rpc_sms_messages_v1 — include SMS_TEXT and fallback peer matching
-- ---------------------------------------------------------------------------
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
           coalesce(nullif(btrim(e.payload ->> 'address'), ''), nullif(btrim(e.payload ->> 'from'), '')) as address,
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
      and e.event_type in ('SMS_MESSAGE', 'SMS_METADATA', 'SMS_TEXT', 'MMS_MESSAGE', 'MMS_METADATA')
      and (
        coalesce(
          nullif(btrim(e.payload ->> 'address'), ''),
          nullif(btrim(e.payload ->> 'from'), ''),
          case
            when nullif(btrim(e.payload ->> 'thread_id'), '') is not null
              then 'thread:' || btrim(e.payload ->> 'thread_id')
            else ''
          end
        ) = v_peer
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

commit;
