-- §23.4 Enrollment that announces itself.
--
-- Two defects, one cause: pairing was a write with no identity.
--
-- 1. Every tap signs in a *new anonymous user*, so `rpc_enroll_device_v1`'s
--    "this account is already bound" guard could never fire. An impatient parent who
--    tapped twice produced two device rows for one phone — observed against the portal
--    as "Android phone" appearing twice.
-- 2. The phone had no way to say what it is: the app hardcoded the nickname
--    "Android phone", so a family with two children could not tell them apart.
--
-- The install id is what makes re-enrolling the same app installation idempotent, and
-- the nickname becomes something the app can set and the parent can correct. The
-- response carries the family's name so the phone can confirm who it just joined
-- instead of showing an unchanged screen.

alter table public.devices
  add column if not exists install_id text;

comment on column public.devices.install_id is
  'Opaque per-install identifier from the app. Scoped to a family so re-pairing the '
  'same installation reuses its device row instead of creating a second one.';

-- Partial: an older client that sends no install id must still be able to pair.
create unique index if not exists devices_family_install_id_key
  on public.devices (family_id, install_id)
  where install_id is not null;

-- `create or replace` with an extra defaulted parameter creates a *second* function,
-- not a replacement: every existing four-argument call then fails with
-- "function ... is not unique". Drop the old signature first; the new one keeps the
-- same call shape for clients that send no install id.
drop function if exists public.rpc_enroll_device_v1(text, text, text, text);

create or replace function public.rpc_enroll_device_v1(
  p_code text,
  p_nickname text,
  p_public_key_pem text,
  p_key_fingerprint text,
  p_install_id text default null
)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_session public.enrollment_sessions;
  v_device uuid;
  v_family_name text;
  v_install text := nullif(btrim(coalesce(p_install_id, '')), '');
  v_nickname text := btrim(coalesce(p_nickname, ''));
begin
  v_user := public.ensure_user('Device');

  if p_code is null or length(btrim(p_code)) = 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'pairing code required';
  end if;
  if length(v_nickname) < 1 or length(v_nickname) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'nickname must be 1..60 characters';
  end if;
  -- The public key is what later lets the family verify policy envelopes, so a
  -- placeholder must not be acceptable here.
  if p_public_key_pem is null or length(p_public_key_pem) < 32
     or p_public_key_pem not like '-----BEGIN PUBLIC KEY-----%' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'public key must be a PEM SubjectPublicKeyInfo';
  end if;
  if p_key_fingerprint is null or length(p_key_fingerprint) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'key fingerprint required';
  end if;
  if v_install is not null and length(v_install) < 8 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'install id must be at least 8 characters';
  end if;

  select * into v_session
  from public.enrollment_sessions
  where code_hash = extensions.digest(upper(btrim(p_code)), 'sha256')
  for update;
  if not found then
    -- Unknown is PT404; a code that existed but can no longer be used is
    -- PT410 (next check). The distinction tells a caller only whether the code
    -- was ever real, which a 40-bit single-use code can afford to reveal.
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_session.consumed_at is not null or v_session.expires_at <= now() then
    raise exception using errcode = 'PT410', message = 'EXPIRED';
  end if;

  select f.name into v_family_name from public.families f where f.id = v_session.family_id;

  -- Re-pairing the same installation adopts its row. Without this the parent's second
  -- tap became a second child in the list, which reads as a broken app rather than an
  -- impatient one.
  if v_install is not null then
    select d.id into v_device
    from public.devices d
    where d.family_id = v_session.family_id
      and d.install_id = v_install
    for update;
  end if;

  if v_device is not null then
    update public.devices
       set user_id = v_user,
           nickname = v_nickname,
           public_key_pem = p_public_key_pem,
           key_fingerprint = p_key_fingerprint,
           enrollment_state = 'active',
           policy_state = 'none',
           revoked_at = null,
           revoked_by = null
     where id = v_device;

    update public.enrollment_sessions
       set consumed_at = now(), device_id = v_device
     where id = v_session.id;

    perform public.append_audit(
      v_session.family_id, 'device', v_user, 'REENROLL_DEVICE', 'device', v_device,
      jsonb_build_object('nickname', v_nickname, 'install_id', v_install));

    return jsonb_build_object(
      'device_id', v_device,
      'family_id', v_session.family_id,
      'family_name', v_family_name,
      'enrollment_state', 'active',
      'reused', true);
  end if;

  if exists (select 1 from public.devices where user_id = v_user) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this account is already bound to a device';
  end if;

  insert into public.devices (
    family_id, user_id, nickname, public_key_pem, key_fingerprint,
    enrollment_state, policy_state, install_id
  ) values (
    v_session.family_id, v_user, v_nickname, p_public_key_pem, p_key_fingerprint,
    'active', 'none', v_install
  )
  returning id into v_device;

  update public.enrollment_sessions
     set consumed_at = now(), device_id = v_device
   where id = v_session.id;

  perform public.append_audit(
    v_session.family_id, 'device', v_user, 'ENROLL_DEVICE', 'device', v_device,
    jsonb_build_object('nickname', v_nickname, 'fingerprint', p_key_fingerprint));

  return jsonb_build_object(
    'device_id', v_device,
    'family_id', v_session.family_id,
    'family_name', v_family_name,
    'enrollment_state', 'active',
    'reused', false);
end;
$function$;

grant execute on function public.rpc_enroll_device_v1(text, text, text, text, text) to authenticated;

-- The phone decides its own name at enrollment ("Dad's Pixel"), and the parent may
-- want to correct it later ("Maya's phone"). Both actors are allowed; nobody else.
create or replace function public.rpc_rename_device_v1(p_device uuid, p_nickname text)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_device public.devices;
  v_nickname text := btrim(coalesce(p_nickname, ''));
begin
  v_user := public.ensure_user();

  if length(v_nickname) < 1 or length(v_nickname) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'nickname must be 1..60 characters';
  end if;

  select * into v_device from public.devices where id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_device.user_id <> v_user
     and not public.has_family_role(v_device.family_id, array['owner', 'parent']) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  update public.devices set nickname = v_nickname where id = p_device;

  perform public.append_audit(
    v_device.family_id, 'device', v_user, 'RENAME_DEVICE', 'device', p_device,
    jsonb_build_object('nickname', v_nickname));

  return jsonb_build_object('device_id', p_device, 'nickname', v_nickname);
end;
$function$;

grant execute on function public.rpc_rename_device_v1(uuid, text) to authenticated;
