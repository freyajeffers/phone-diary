-- One alphabet for every code a parent reads off a screen and types into a phone.
--
-- Pairing codes, restore codes and existing-device recovery codes were three
-- alphabets: pairing drew from ABCDEFGHJKLMNPQRSTUVWXYZ23456789, restore from the
-- same 32 symbols but with a non-cryptographic random() loop, and recovery from
-- hex (ABCDEF0123456789) at 18 or 20 characters. Hex is the worst of the three to
-- read aloud: B/8, D/0, E/F and 6/G are all one squint apart, and a recovery code
-- is exactly the code read in a hurry from a phone screen to a phone in setup.
--
-- This migration does not change any length. A code issued before it stays
-- valid until it expires (the consume side hashes whatever was issued), and a
-- code issued after it has the same length but only the 32-symbol alphabet.
-- The client keeps accepting the hex form so an already-issued code still works.

create or replace function public.pd_code_alphabet()
returns text
language sql
immutable
as $$
  select 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'::text;
$$;

comment on function public.pd_code_alphabet() is
  'The 32 symbols every user-typed code uses: no I, O, 0 or 1, the four glyphs people confuse.';

revoke all on function public.pd_code_alphabet() from public, anon;
grant execute on function public.pd_code_alphabet() to authenticated;

-- Draws p_length symbols with the database's cryptographic generator, one byte
-- per symbol (modulo bias: 256 is exactly 8x32, so there is none).
create or replace function public.pd_secure_code(p_length integer)
returns text
language sql
volatile
as $$
  select string_agg(
           substr(public.pd_code_alphabet(), (get_byte(bytes, i) % 32) + 1, 1), '')
    from extensions.gen_random_bytes(p_length) as bytes,
         generate_series(0, p_length - 1) as i;
$$;

comment on function public.pd_secure_code(integer) is
  'A code of p_length symbols from pd_code_alphabet(), drawn from gen_random_bytes.';

revoke all on function public.pd_secure_code(integer) from public, anon;
grant execute on function public.pd_secure_code(integer) to authenticated;

-- ---------------------------------------------------------------------------
-- Existing-device recovery: same length (20), same column, new alphabet
-- ---------------------------------------------------------------------------

-- Recovery codes are the same shape as pairing codes now: eight symbols from the
-- pairing alphabet. The screen cannot tell the two apart by looking, so the client
-- tries pairing first and falls back to recovery on NOT_FOUND; this keeps the
-- consume-side contract unchanged (it hashes whatever was issued).
create or replace function public.rpc_create_device_recovery_code_v1(
  p_family uuid,
  p_device uuid,
  p_minutes integer default 15,
  p_replace boolean default false
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_device public.devices;
  v_existing public.device_recovery_authorizations;
  v_code text;
  v_expires timestamptz;
  v_id uuid;
  v_had_existing boolean := false;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);
  if p_minutes not between 5 and 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;

  select * into v_device from public.devices where id = p_device for update;
  if not found or v_device.family_id <> p_family then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_device.enrollment_state in ('wiped', 'revoked') then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE';
  end if;

  select * into v_existing
    from public.device_recovery_authorizations
   where device_id = p_device
     and consumed_at is null
     and revoked_at is null
     and expires_at > now()
   order by created_at desc
   limit 1
   for update;

  if found and not p_replace then
    return jsonb_build_object(
      'code', extensions.pgp_sym_decrypt(v_existing.code_ciphertext, public.pd_host_secret('recovery_code_key')),
      'expires_at', v_existing.expires_at,
      'family_id', p_family,
      'device_id', p_device,
      'model', v_device.model,
      'nickname', v_device.nickname,
      'reused', true);
  end if;

  if found then
    v_had_existing := true;
    update public.device_recovery_authorizations
       set revoked_at = now()
     where id = v_existing.id;
  end if;

  -- Eight symbols, the same alphabet and length as a pairing code. Still single-use,
  -- still bound to this device, still fifteen minutes by default.
  v_code := public.pd_secure_code(8);
  v_expires := now() + make_interval(mins => p_minutes);
  insert into public.device_recovery_authorizations (
    family_id, device_id, code_hash, code_ciphertext, created_by, expires_at
  ) values (
    p_family, p_device, encode(extensions.digest(v_code, 'sha256'), 'hex'),
    extensions.pgp_sym_encrypt(v_code, public.pd_host_secret('recovery_code_key'), 'cipher-algo=aes256'),
    v_user, v_expires
  ) returning id into v_id;

  if v_had_existing then
    update public.device_recovery_authorizations set superseded_by = v_id where id = v_existing.id;
  end if;

  perform public.append_audit(
    p_family, 'user', v_user, 'CREATE_DEVICE_RECOVERY_CODE', 'device', p_device,
    jsonb_build_object('expires_at', v_expires, 'replaced', p_replace and v_existing.id is not null));

  return jsonb_build_object(
    'code', v_code, 'expires_at', v_expires, 'family_id', p_family,
    'device_id', p_device, 'model', v_device.model, 'nickname', v_device.nickname,
    'reused', false);
end;
$$;

revoke all on function public.rpc_create_device_recovery_code_v1(uuid, uuid, integer, boolean) from public, anon;
grant execute on function public.rpc_create_device_recovery_code_v1(uuid, uuid, integer, boolean) to authenticated;

-- ---------------------------------------------------------------------------
-- Restore codes: same alphabet, cryptographic draw instead of random()
-- ---------------------------------------------------------------------------

create or replace function public.rpc_create_restore_code_v1(
  p_family uuid, p_device uuid, p_minutes int default 15)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_code text;
  v_device_family uuid;
  v_expiry timestamptz;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select family_id into v_device_family from public.devices where id = p_device;
  if v_device_family is null or v_device_family <> p_family then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_code := public.pd_secure_code(10);

  v_expiry := now() + make_interval(mins => greatest(1, least(p_minutes, 60)));

  insert into public.restore_authorizations
    (family_id, device_id, code_hash, created_by, expires_at)
  values
    (p_family, p_device, encode(sha256(upper(v_code)::bytea), 'hex'), auth.uid(), v_expiry);

  return jsonb_build_object('code', v_code, 'expires_at', v_expiry, 'device_id', p_device);
end;
$$;

revoke all on function public.rpc_create_restore_code_v1(uuid, uuid, int) from public, anon;
grant execute on function public.rpc_create_restore_code_v1(uuid, uuid, int) to authenticated;

-- ---------------------------------------------------------------------------
-- Pairing: same code, one generator instead of a fourth copy of the loop
-- ---------------------------------------------------------------------------

create or replace function public.rpc_create_pairing_code_v1(
  p_family uuid,
  p_ttl_seconds integer default 900
)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_code text;
  v_expires timestamptz;
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_ttl_seconds not between 300 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 300 and 86400 seconds';
  end if;

  update public.enrollment_sessions
     set expires_at = now()
   where family_id = p_family
     and created_by = v_user
     and consumed_at is null
     and expires_at > now();

  v_code := public.pd_secure_code(8);
  v_expires := now() + make_interval(secs => p_ttl_seconds);

  insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
  values (p_family, extensions.digest(v_code, 'sha256'), v_user, v_expires);

  perform public.append_audit(
    p_family, 'user', v_user, 'CREATE_PAIRING_CODE', 'family', p_family,
    jsonb_build_object('expires_at', v_expires));

  return jsonb_build_object('code', v_code, 'expires_at', v_expires);
end;
$function$;

comment on function public.rpc_create_pairing_code_v1(uuid, integer) is
  'Issues a single-use 8-character pairing code. The caller''s earlier unspent codes '
  'for the same family are retired, so a reloaded page cannot leave two live codes.';
