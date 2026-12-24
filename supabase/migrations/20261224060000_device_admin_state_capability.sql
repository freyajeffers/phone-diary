-- device_admin is a state observation, not a grant
--
-- The phone already computes the user-space device-admin answer in
-- android/feature-admin/src/main/java/com/jeffers/phonediary/admin/UserSpaceAdminOffer.kt:
-- isDeviceOwner, adminActive (DevicePolicyManager.isAdminActive) and whether a policy has
-- been published. The deactivation time is what the admin receiver records locally
-- (ADMIN_DEACTIVATED) but never sends. Nothing the portal can read sees any of it, so the
-- child's guard card and the parent's device page can disagree about whether removal
-- deterrence is on.
--
-- Design: one new closed-list capability name on rpc_report_capabilities_v1, sent in the
-- same second call as location_background and envelope_v2 (CapabilityReporter's
-- OPTIONAL_CAPABILITIES). That is the shape this server already uses for a name an old
-- server does not know: the base report lands, and an older server refuses only the second
-- call. A new event type would not have that property — the sync envelope is one call, and
-- a type the server does not know would take the batch with it.
--
-- The server derives the state from the payload, so the booleans are the single source of
-- truth and the portal cannot show a state the phone did not report:
--   owner     isDeviceOwner is true. Android does not ask before removal; ownership blocks
--             removal instead of asking. Not the same thing as an active admin.
--   active    not a device owner and adminActive is true. Android will ask before the app
--             is removed or switched off — deterrence, not enforcement: the child can still
--             deactivate it, and the deactivation is what deactivatedAt records.
--   inactive  neither: no active admin and not a device owner. The offer may still exist.
--
-- Payload (exactly these four keys, all present on every device_admin report):
--   isDeviceOwner       boolean  DeviceOwnerGuard.isOwner(context)
--   adminActive         boolean  DevicePolicyManager.isAdminActive(UserSpaceAdmin.component)
--   hasPublishedPolicy  boolean  PolicyStore(context).load() != null
--   deactivatedAt       string|null  ISO-8601 UTC time of the deactivation the phone
--                          observed. Set only when adminActive is false, and null when
--                          adminActive is true: a phone that never had the admin active
--                          sends null, and a report that claims an active admin with a
--                          deactivation time is refused rather than stored.
--
-- Additive: payload is a nullable new column, the state check gains the three admin values
-- for this capability only, and the function is rebuilt from its newest body
-- (20261219140000_file_system_capability.sql) with the closed list and payload handling
-- below. No existing name, state or column changes meaning. An old phone that never sends
-- the name, and an old server that refuses the second call, both behave exactly as before:
-- every capability it already knows still lands.

alter table public.device_capabilities
  add column if not exists payload jsonb;

comment on column public.device_capabilities.payload is
  'Optional per-capability detail. Only device_admin carries one: an object with '
  'isDeviceOwner, adminActive, hasPublishedPolicy and deactivatedAt (see '
  '20261224060000_device_admin_state_capability.sql). Every other capability is NULL.';

do $$
begin
  if exists (
    select 1
    from pg_constraint
    where conrelid = 'public.device_capabilities'::regclass
      and conname = 'device_capabilities_state_check'
  ) then
    alter table public.device_capabilities drop constraint device_capabilities_state_check;
  end if;
end
$$;

-- The three admin values belong to this capability and nothing else: 'active' on a
-- location row is still a typo, not a state the server understands.
alter table public.device_capabilities
  add constraint device_capabilities_state_check check (
    (capability = 'device_admin' and state in ('active', 'inactive', 'owner'))
    or state in ('granted', 'denied', 'limited', 'unavailable', 'not_requested', 'policy_restricted')
  );

-- The detail travels with the row that needs it, and only that row; and it is an object.
alter table public.device_capabilities
  add constraint device_capabilities_admin_payload_only check (
    (capability = 'device_admin' and payload is not null)
    or (capability <> 'device_admin' and payload is null)
  );
alter table public.device_capabilities
  add constraint device_capabilities_admin_payload_is_object check (
    payload is null or jsonb_typeof(payload) = 'object'
  );

create or replace function public.rpc_report_capabilities_v1(p_capabilities jsonb)
returns jsonb
language plpgsql
security definer
set search_path to 'pg_catalog', 'public'
as $function$
declare
  v_device uuid := public.current_device_id();
  v_item jsonb;
  v_name text;
  v_state text;
  v_payload jsonb;
  v_count integer := 0;
  v_known constant text[] := array[
    'location', 'location_precise', 'location_background',
    'usage_access', 'notification_access', 'accessibility', 'envelope_v2',
    'call_log', 'sms', 'sms_metadata',
    'file_system', 'device_admin'
  ];
  v_states constant text[] := array[
    'granted', 'denied', 'limited', 'unavailable', 'not_requested', 'policy_restricted'
  ];
  v_admin_states constant text[] := array['active', 'inactive', 'owner'];
  v_admin_payload_keys constant text[] := array[
    'isDeviceOwner', 'adminActive', 'hasPublishedPolicy', 'deactivatedAt'
  ];
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_capabilities is null or jsonb_typeof(p_capabilities) <> 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'capabilities must be an array';
  end if;

  for v_item in select * from jsonb_array_elements(p_capabilities) loop
    v_name := v_item ->> 'capability';
    v_state := v_item ->> 'state';
    v_payload := null;

    if v_name is null or not (v_name = any (v_known)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown capability: %s', coalesce(v_name, '(null)'));
    end if;

    if v_name = 'device_admin' then
      if v_state is null or not (v_state = any (v_admin_states)) then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = format('unknown state for %s: %s', v_name, coalesce(v_state, '(null)'));
      end if;

      v_payload := v_item -> 'payload';
      if v_payload is null or jsonb_typeof(v_payload) <> 'object' then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = 'device_admin requires an object payload';
      end if;

      if (select count(*) from jsonb_object_keys(v_payload))
          <> array_length(v_admin_payload_keys, 1)
        or not (
          v_payload ? 'isDeviceOwner'
          and v_payload ? 'adminActive'
          and v_payload ? 'hasPublishedPolicy'
          and v_payload ? 'deactivatedAt'
        )
      then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = 'device_admin payload must carry exactly isDeviceOwner, adminActive, '
                   'hasPublishedPolicy and deactivatedAt';
      end if;

      if jsonb_typeof(v_payload -> 'isDeviceOwner') is distinct from 'boolean'
        or jsonb_typeof(v_payload -> 'adminActive') is distinct from 'boolean'
        or jsonb_typeof(v_payload -> 'hasPublishedPolicy') is distinct from 'boolean'
        or (v_payload ->> 'deactivatedAt' is not null
            and jsonb_typeof(v_payload -> 'deactivatedAt') is distinct from 'string'
            and jsonb_typeof(v_payload -> 'deactivatedAt') is distinct from 'null')
      then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = 'device_admin payload booleans must be booleans and deactivatedAt a string or null';
      end if;

      if (v_payload ->> 'adminActive')::boolean
        and coalesce(v_payload ->> 'deactivatedAt', '') <> ''
      then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = 'deactivatedAt must be null when adminActive is true';
      end if;

      if v_payload ->> 'deactivatedAt' is not null then
        begin
          perform (v_payload ->> 'deactivatedAt')::timestamptz;
        exception when others then
          raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
            detail = 'deactivatedAt must be an ISO-8601 timestamp';
        end;
      end if;

      -- The payload is authoritative; the state field only has to be a legal admin state.
      -- A client that guesses wrong cannot make the portal show a state the phone did not
      -- report, and it cannot lose the second call over a label it got wrong.
      v_state := case
        when (v_payload ->> 'isDeviceOwner')::boolean then 'owner'
        when (v_payload ->> 'adminActive')::boolean then 'active'
        else 'inactive'
      end;
    else
      if v_state is null or not (v_state = any (v_states)) then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = format('unknown state for %s: %s', v_name, coalesce(v_state, '(null)'));
      end if;

      if v_item ? 'payload' then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = 'only device_admin carries a payload';
      end if;
    end if;

    insert into public.device_capabilities as c (device_id, capability, state, checked_at, payload)
    values (v_device, v_name, v_state, now(), v_payload)
    on conflict (device_id, capability) do update
      set state = excluded.state,
          checked_at = excluded.checked_at,
          payload = excluded.payload;

    v_count := v_count + 1;
  end loop;

  return jsonb_build_object('reported', v_count);
end;
$function$;

comment on function public.rpc_report_capabilities_v1(jsonb) is
  'Capabilities the device reports as grants: location, location_precise, location_background, '
  'usage_access, notification_access, accessibility, envelope_v2, call_log, sms, sms_metadata, '
  'file_system. device_admin is a state observation, not a grant: its payload is '
  '{isDeviceOwner, adminActive, hasPublishedPolicy, deactivatedAt} and the server derives '
  'owner/active/inactive from it. Device ownership also travels in devices.info.';

grant execute on function public.rpc_report_capabilities_v1(jsonb) to authenticated;