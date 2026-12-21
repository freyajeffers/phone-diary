-- Round 12 / Packet 26 Part B5 — R12-A8-04
-- Per-device Keystore HMAC labels, crisis-helpline exclusion, and child-revocable
-- comms consent. The label identifies the Keystore-held salt; the salt itself is
-- never stored in Postgres.
begin;

-- ---------------------------------------------------------------------------
-- Per-device HMAC salt label
-- ---------------------------------------------------------------------------
alter table public.devices
  add column if not exists comms_salt_label text not null default '';

-- Existing devices receive a deterministic, device-specific label. It is only a
-- label/claim: the Keystore salt remains on the phone and is not recoverable here.
update public.devices
   set comms_salt_label = md5(id::text)
 where comms_salt_label is null or comms_salt_label = '';

alter table public.devices
  drop constraint if exists devices_comms_salt_label_check;
alter table public.devices
  add constraint devices_comms_salt_label_check
  check (comms_salt_label ~ '^[a-z0-9-]{1,32}$' and comms_salt_label <> 'family-v1');
-- pd-backfill: every existing row was filled above (md5(id)); the column also has a
-- default '' and a before-insert/update trigger, so no row can reach this step empty.
alter table public.devices
  alter column comms_salt_label set not null;

create unique index if not exists devices_comms_salt_label_key
  on public.devices (comms_salt_label);

create or replace function public.pd_default_comms_salt_label(p_device uuid)
returns text
language sql
immutable
as $$ select md5(p_device::text) $$;

revoke all on function public.pd_default_comms_salt_label(uuid) from public, anon, authenticated;

-- New enrollment rows also get a distinct label even when the enrollment writer
-- does not know this round's column yet.
create or replace function public.devices_fill_comms_salt_v1()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if new.comms_salt_label is null or new.comms_salt_label = '' then
    new.comms_salt_label := public.pd_default_comms_salt_label(new.id);
  end if;
  if new.comms_salt_label = 'family-v1'
     or new.comms_salt_label !~ '^[a-z0-9-]{1,32}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  return new;
end;
$$;

drop trigger if exists trg_devices_fill_comms_salt_v1 on public.devices;
create trigger trg_devices_fill_comms_salt_v1
  before insert or update of comms_salt_label on public.devices
  for each row execute function public.devices_fill_comms_salt_v1();

revoke all on function public.devices_fill_comms_salt_v1() from public, anon, authenticated;

create or replace function public.rpc_register_comms_salt_v1(p_label text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_label text := lower(btrim(coalesce(p_label, '')));
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if v_label = 'family-v1' or v_label !~ '^[a-z0-9-]{1,32}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;

  update public.devices
     set comms_salt_label = v_label
   where id = v_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  return jsonb_build_object('label', v_label);
end;
$$;

revoke all on function public.rpc_register_comms_salt_v1(text) from public, anon;
grant execute on function public.rpc_register_comms_salt_v1(text) to authenticated;

-- ---------------------------------------------------------------------------
-- Metadata-only comms rows: never store crisis helplines or a family-wide hash
-- ---------------------------------------------------------------------------
alter table public.comms_metadata
  add column if not exists peer_class text not null default 'person';

alter table public.comms_metadata
  drop constraint if exists comms_metadata_peer_class_check;
alter table public.comms_metadata
  add constraint comms_metadata_peer_class_check
  check (peer_class in ('person', 'service', 'unknown', 'crisis_helpline'));

-- `viewer` is not an exception to the Class-D read gate. Some hosted/local
-- installations do not create that role, so keep this additive migration portable.
do $guard$
begin
  execute 'revoke all on public.comms_metadata from viewer';
exception when undefined_object then
  null;
end;
$guard$;

create or replace function public.comms_metadata_strip_bodies_v1()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_label text;
begin
  if new.peer_class = 'crisis_helpline'
     or new.meta::text ~ '(^|[^0-9])(911|988|741741)([^0-9]|$)' then
    raise exception using errcode = 'PT400', message = 'HELPLINE_EXCLUDED';
  end if;

  select d.comms_salt_label into v_label
    from public.devices d where d.id = new.device_id;
  if new.peer_hash_key is null or new.peer_hash_key = 'family-v1'
     or v_label is null or new.peer_hash_key <> v_label then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;

  if new.peer_hash is null or new.peer_hash !~* '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  new.peer_hash := lower(new.peer_hash);
  new.meta := public.comms_metadata_clean_meta(new.meta);
  if octet_length(new.meta::text) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if new.occurred_at > now() + interval '5 minutes' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  return new;
end;
$$;

drop trigger if exists trg_comms_metadata_strip_bodies_v1 on public.comms_metadata;
create trigger trg_comms_metadata_strip_bodies_v1
  before insert or update on public.comms_metadata
  for each row execute function public.comms_metadata_strip_bodies_v1();
revoke all on function public.comms_metadata_strip_bodies_v1() from public, anon, authenticated;

-- This is the only consent-table reader used by the comms path. It returns one
-- boolean and is not executable by API roles; callers cannot SELECT consent rows.
create or replace function public.pd_comms_consent_enabled(p_device uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce((
    select c.enabled
      from public.permission_consents c
     where c.device_id = p_device and c.category = 'comms'
     order by c.created_at desc, c.id desc
     limit 1
  ), false)
$$;

revoke all on function public.pd_comms_consent_enabled(uuid) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Child consent: only comms may be revoked; all other categories stay
-- enable-only. Every transition remains append-only and audited.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_record_consent_v1(
  p_category text,
  p_enabled boolean,
  p_disclosure_version integer default 1,
  p_source text default 'settings',
  p_native_state text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_id uuid;
  v_category text := btrim(p_category);
  v_capability text;
  v_now timestamptz := clock_timestamp();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if p_category is null or length(v_category) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if not public.policy_category_allowed(v_category) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if p_enabled is distinct from true and v_category <> 'comms' then
    raise exception using errcode = 'PT409', message = 'CONSENT_REVOCATION_NOT_ALLOWED';
  end if;

  v_capability := case v_category
    when 'usage' then 'usage_access'
    when 'screen' then 'accessibility'
    when 'screen_text' then 'accessibility'
    when 'notifications' then 'notification_access'
    when 'notification_text' then 'notification_access'
    when 'location' then 'location'
    when 'location_coarse' then 'location'
    when 'location_precise' then 'location_precise'
    else null
  end;

  if p_enabled and v_capability is not null and not exists (
    select 1 from public.device_capabilities c
     where c.device_id = v_device and c.capability = v_capability
       and c.state = 'granted' and c.checked_at >= now() - interval '24 hours'
  ) then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED';
  end if;

  select family_id into v_family from public.devices where id = v_device;
  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source,
    native_state, granted_at, revoked_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, p_enabled, p_source,
    p_native_state, case when p_enabled then v_now else null end,
    case when not p_enabled then v_now else null end, v_now
  ) returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    case when p_enabled then 'CONSENT_GRANTED' else 'CONSENT_REVOKED' end,
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object(
    'consent_id', v_id, 'category', v_category, 'enabled', p_enabled,
    'revoked', (not p_enabled)
  );
end;
$function$;

grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

-- ---------------------------------------------------------------------------
-- Rebuild the comms writer from its latest definition, changing only the
-- salt/helpline/consent gates. No direct SELECT privilege is introduced.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_report_comms_metadata_v1(
  p_rows jsonb,
  p_permission text default 'unavailable'
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_policy jsonb;
  v_required jsonb;
  v_row jsonb;
  v_kind text;
  v_direction text;
  v_occurred timestamptz;
  v_duration integer;
  v_peer text;
  v_key text;
  v_label text;
  v_package text;
  v_meta jsonb;
  v_peer_class text;
  v_count int;
  v_accepted int := 0;
  v_duplicate int := 0;
  v_excluded int := 0;
  v_hourly int;
  v_recent int;
begin
  if v_device is null then raise exception using errcode = 'PT403', message = 'FORBIDDEN'; end if;
  if jsonb_typeof(p_rows) is distinct from 'array' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
  v_count := jsonb_array_length(p_rows);
  if v_count = 0 then return jsonb_build_object('accepted', 0, 'duplicate', 0, 'helpline_excluded', 0); end if;
  if v_count > 50 then raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE'; end if;

  select d.family_id, d.comms_salt_label into v_family, v_label
    from public.devices d where d.id = v_device;
  v_hourly := coalesce(nullif(current_setting('app.hourly_comms_budget', true), '')::int, 200);
  v_hourly := greatest(1, least(v_hourly, 100000));
  select count(*) into v_recent from public.comms_metadata
   where device_id = v_device and received_at > now() - interval '1 hour';
  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED';
  end if;
  select pr.body into v_policy from public.policy_revisions pr
   where pr.device_id = v_device order by pr.revision desc limit 1;
  if v_policy is null then raise exception using errcode = 'PT409', message = 'POLICY_REQUIRED'; end if;
  v_required := coalesce(v_policy #> '{rules,collection,required}', '[]'::jsonb);
  if not (coalesce((v_policy #>> '{rules,comms,enabled}')::boolean, false) or v_required ? 'comms') then
    raise exception using errcode = 'PT403', message = 'POLICY_DENIES_CATEGORY';
  end if;
  if not public.pd_comms_consent_enabled(v_device) then
    raise exception using errcode = 'PT409', message = 'CONSENT_REQUIRED';
  end if;
  if coalesce(p_permission, '') <> 'granted' then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED';
  end if;

  for v_row in select value from jsonb_array_elements(p_rows) loop
    if jsonb_typeof(v_row) is distinct from 'object' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_peer_class := coalesce(nullif(v_row ->> 'peer_class', ''), 'unknown');
    if v_peer_class = 'crisis_helpline' then
      v_excluded := v_excluded + 1;
      continue;
    end if;
    if v_peer_class not in ('person', 'unknown') then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_kind := v_row ->> 'kind';
    if v_kind is null or v_kind not in ('CALL_LIFECYCLE', 'SMS_METADATA', 'MEDIA_SESSION') then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_direction := coalesce(nullif(v_row ->> 'direction', ''), 'unknown');
    if v_direction not in ('incoming', 'outgoing', 'missed', 'unknown') then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    begin v_occurred := (v_row ->> 'occurred_at')::timestamptz; exception when others then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end;
    if v_occurred is null or v_occurred > now() + interval '5 minutes' or v_occurred < now() - interval '30 days' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_duration := nullif(v_row ->> 'duration_seconds', '')::int;
    if v_duration is not null and (v_duration < 0 or v_duration > 86400) then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_peer := lower(coalesce(v_row ->> 'peer_hash', ''));
    if v_peer !~ '^[0-9a-f]{64}$' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_key := coalesce(nullif(v_row ->> 'peer_hash_key', ''), v_label);
    if v_key is null or v_key = 'family-v1' or v_key <> v_label then raise exception using errcode = 'PT409', message = 'SALT_NOT_REGISTERED'; end if;
    v_package := nullif(v_row ->> 'package_name', '');
    if v_package is not null and v_package !~ '^[A-Za-z0-9_.]{1,128}$' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    if v_kind = 'MEDIA_SESSION' and v_package is null then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_meta := coalesce(v_row -> 'meta', '{}'::jsonb);
    if jsonb_typeof(v_meta) is distinct from 'object' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    if v_meta::text ~ '(^|[^0-9])(911|988|741741)([^0-9]|$)' then v_excluded := v_excluded + 1; continue; end if;

    insert into public.comms_metadata (
      family_id, device_id, kind, direction, occurred_at, duration_seconds,
      peer_hash, peer_hash_key, peer_class, package_name, meta, expires_at)
    values (v_family, v_device, v_kind, v_direction, v_occurred, v_duration,
      v_peer, v_key, v_peer_class, v_package, v_meta, now() + interval '90 days')
    on conflict (device_id, kind, occurred_at, peer_hash) do nothing;
    if found then v_accepted := v_accepted + 1; else v_duplicate := v_duplicate + 1; end if;
  end loop;
  return jsonb_build_object('accepted', v_accepted, 'duplicate', v_duplicate, 'helpline_excluded', v_excluded);
end;
$$;

revoke all on function public.rpc_report_comms_metadata_v1(jsonb, text) from public, anon;
grant execute on function public.rpc_report_comms_metadata_v1(jsonb, text) to authenticated;

commit;
