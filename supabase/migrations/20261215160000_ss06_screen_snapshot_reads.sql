-- SS-06 — audited screen-snapshot reads and activity metadata.
--
-- Screen snapshots are short-lived derived records. Activity exposes only their
-- presence; the single-event readers return the bounded snapshot after checking
-- consent, expiry, and the live/archive event metadata.

-- The consent trigger is also the direct-write backstop. Keep inline snapshot
-- material beside screen text so a writer that bypasses the ingest RPC cannot
-- preserve a second copy of withheld content.
create or replace function public.device_events_enforce_consent()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  v_category text;
  v_granted boolean;
begin
  v_category := case
    when new.event_type = 'SCREEN_TEXT' then 'screen_text'
    when new.event_type = 'NOTIFICATION_POSTED'
      and (coalesce(new.payload, '{}'::jsonb) ?| array['title', 'text', 'big_text', 'sub_text'])
      then 'notification_text'
    else new.consent_category
  end;
  if v_category is null or v_category not in ('notification_text', 'screen_text') then
    return new;
  end if;
  select c.enabled into v_granted
  from public.permission_consents c
  where c.device_id = new.device_id and c.category = v_category
  order by c.created_at desc
  limit 1;
  if coalesce(v_granted, false) then
    return new;
  end if;
  new.payload := new.payload
    - 'title' - 'text' - 'big_text' - 'sub_text' - 'screen_text'
    - 'snapshot' - 'screen_snapshot' - 'snapshot_json';
  return new;
end;
$function$;

create table if not exists public.screen_snapshots (
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  event_id uuid not null,
  observed_at timestamptz not null,
  received_at timestamptz not null default now(),
  snapshot jsonb not null,
  expires_at timestamptz not null default (now() + interval '72 hours'),
  primary key (device_id, event_id),
  constraint screen_snapshots_object check (jsonb_typeof(snapshot) = 'object'),
  constraint screen_snapshots_version check (snapshot ->> 'v' = 'pd.screen_snapshot.v1'),
  constraint screen_snapshots_size check (octet_length(snapshot::text) <= 32768),
  constraint screen_snapshots_expiry check (expires_at <= received_at + interval '7 days')
);

create index if not exists screen_snapshots_expiry_idx
  on public.screen_snapshots (expires_at);

alter table public.screen_snapshots enable row level security;
revoke all on public.screen_snapshots from public, anon, authenticated;

-- The shared builder is deliberately not executable by API roles. Both public
-- wrappers call it, so parent and child single-event responses cannot drift.
create or replace function public.pd_screen_snapshot_json_v1(
  p_device uuid,
  p_event uuid
)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $function$
declare
  v_result jsonb;
  v_allowed boolean;
begin
  select coalesce(c.enabled, false)
    into v_allowed
  from public.permission_consents c
  where c.device_id = p_device
    and c.category = 'screen_text'
  order by c.created_at desc
  limit 1;

  if not coalesce(v_allowed, false) then
    return null;
  end if;

  -- all_device_events is the retention-preserving live/archive read model. The
  -- observed_at equality prevents a snapshot from being paired with another
  -- event that happens to reuse the same client event id.
  select jsonb_build_object(
           'event_id', e.event_id,
           'observed_at', e.observed_at,
           'expires_at', s.expires_at,
           'package', coalesce(e.payload ->> 'package_name', e.payload ->> 'package'),
           'label', e.payload ->> 'label',
           'screen_text', left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048),
           'truncated', case
             when e.payload ->> 'truncated' in ('true', 'false')
               then (e.payload ->> 'truncated')::boolean
             else false
           end,
           'snapshot', s.snapshot)
    into v_result
  from public.all_device_events e
  join public.screen_snapshots s
    on s.device_id = e.device_id
   and s.event_id = e.event_id
   and s.family_id = e.family_id
   and s.observed_at = e.observed_at
  where e.device_id = p_device
    and e.event_id = p_event
    and e.event_type = 'SCREEN_TEXT'
    and s.expires_at > now();

  return v_result;
end;
$function$;

revoke all on function public.pd_screen_snapshot_json_v1(uuid, uuid)
  from public, anon, authenticated;

-- Activity retains its existing owner/parent boundary and audit side effect.
-- `had_snapshot` is the event's durable, payload-derived marker; `has_snapshot`
-- is a live existence check and therefore turns false after expiry/shed.
create or replace function public.rpc_activity_v1(
  p_device uuid,
  p_limit integer default 100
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
           case
             when e.payload ->> 'has_snapshot' in ('true', 'false')
               then (e.payload ->> 'has_snapshot')::boolean
             else false
           end as had_snapshot,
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
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
        'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
        'NOTIFICATION_POSTED', 'SCREEN_TEXT',
        'SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK', 'BOOT',
        'LIMIT_REACHED')
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  perform public.pd_audit_sensitive_read(
    v_family, p_device, 'diary', jsonb_array_length(v_result), null);

  return v_result;
end;
$function$;

revoke all on function public.rpc_activity_v1(uuid, integer) from public, anon;
grant execute on function public.rpc_activity_v1(uuid, integer) to authenticated;

-- Parent read. The device is an explicit target, so an unknown or foreign target
-- is indistinguishable from an absent device to a non-member (PT404).
create or replace function public.rpc_read_screen_snapshot_v1(
  p_device uuid,
  p_event uuid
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

  v_result := public.pd_screen_snapshot_json_v1(p_device, p_event);
  if v_result is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- Audit before returning the sensitive body. The helper repeats the role check,
  -- which keeps the audit invariant intact if its implementation changes later.
  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', 1, null);
  return v_result;
end;
$function$;

revoke all on function public.rpc_read_screen_snapshot_v1(uuid, uuid)
  from public, anon, authenticated;
grant execute on function public.rpc_read_screen_snapshot_v1(uuid, uuid) to authenticated;

-- Child list: current_device_id is the only target selector and the function never
-- accepts a device id supplied by the caller.
create or replace function public.rpc_my_screen_snapshots_v1(
  p_limit integer default 30
)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_result jsonb;
  v_allowed boolean;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select coalesce(c.enabled, false)
    into v_allowed
  from public.permission_consents c
  where c.device_id = v_device
    and c.category = 'screen_text'
  order by c.created_at desc
  limit 1;
  if not coalesce(v_allowed, false) then
    return '[]'::jsonb;
  end if;

  select coalesce(jsonb_agg(public.pd_screen_snapshot_json_v1(e.device_id, e.event_id)
                            order by e.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select e.device_id, e.event_id, e.observed_at
    from public.all_device_events e
    join public.screen_snapshots s
      on s.device_id = e.device_id
     and s.event_id = e.event_id
     and s.family_id = e.family_id
     and s.observed_at = e.observed_at
    where e.device_id = v_device
      and e.event_type = 'SCREEN_TEXT'
      and s.expires_at > now()
    order by e.observed_at desc, e.event_id desc
    limit greatest(1, least(p_limit, 100))
  ) e;

  return v_result;
end;
$function$;

revoke all on function public.rpc_my_screen_snapshots_v1(integer)
  from public, anon, authenticated;
grant execute on function public.rpc_my_screen_snapshots_v1(integer) to authenticated;

-- Child single-event read. Its JSON is built by the same helper as the parent
-- path, but an authenticated parent cannot use this child endpoint because it has
-- no current device and receives PT403.
create or replace function public.rpc_my_screen_snapshot_v1(p_event uuid)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_result jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  v_result := public.pd_screen_snapshot_json_v1(v_device, p_event);
  if v_result is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  return v_result;
end;
$function$;

revoke all on function public.rpc_my_screen_snapshot_v1(uuid)
  from public, anon, authenticated;
grant execute on function public.rpc_my_screen_snapshot_v1(uuid) to authenticated;

comment on function public.rpc_read_screen_snapshot_v1(uuid, uuid) is
  'Parent/owner audited read of one active consented screen snapshot.';
comment on function public.rpc_my_screen_snapshots_v1(integer) is
  'Current-device list of active consented screen snapshots.';
comment on function public.rpc_my_screen_snapshot_v1(uuid) is
  'Current-device read of one active consented screen snapshot.';
