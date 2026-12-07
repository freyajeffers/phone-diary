-- Device attestation: the verdict a phone brings back from POST /attest (§19.3).
--
-- The portal host verifies the certificate chain — Postgres has no X.509 parser, Node
-- does — and answers with a short-lived HMAC token. This migration is the other half:
-- enrollment accepts that token, checks its MAC and expiry, records the security level it
-- names, and stores a redacted verdict beside the device.
--
-- Two settings decide how strict this is, both read with `current_setting(..., true)` so
-- an unconfigured database is a working one:
--
--   app.attestation_secret    the HMAC key the portal signs with. Unset means a token
--                             cannot be checked, so a phone that sends one is recorded as
--                             `unknown` rather than trusted or refused.
--   app.attestation_required  'on' refuses enrollment without a valid verdict. Off by
--                             default: the released APKs and every Waydroid/de-Googled
--                             test device would otherwise stop pairing the moment this
--                             migration ran, and §19.3 asks for that opt-in explicitly.
--
-- Nothing here can be *proved* by the database: the MAC says the portal verified a chain,
-- and only the portal can do that. That is the same trust the policy-signing key already
-- asks for, and the reason the verdict row says `verified`, not `trusted`.

-- ---------------------------------------------------------------------------
-- The record the device page and the audit trail read
-- ---------------------------------------------------------------------------
create table if not exists public.device_attestations (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  kind text not null check (kind in ('key_attestation', 'play_integrity', 'boot_state')),
  security_level text check (security_level in ('strongbox', 'tee', 'software', 'unknown')),
  -- Redacted on purpose: no chain, no challenge, no serial, no IMEI. What a parent may
  -- need is the level and whether the claim was verified.
  verdict jsonb not null default '{}'::jsonb,
  app_version text,
  observed_at timestamptz not null default now()
);

create index if not exists device_attestations_device_idx
  on public.device_attestations (device_id, observed_at desc);

alter table public.device_attestations enable row level security;

drop policy if exists device_attestations_read on public.device_attestations;
create policy device_attestations_read on public.device_attestations
  for select to authenticated
  using (
    public.is_family_member(family_id)
    or exists (
      select 1 from public.devices d
      where d.id = public.device_attestations.device_id
        and d.user_id = (select auth.uid())
    )
  );

revoke all on public.device_attestations from anon, authenticated;
grant select on public.device_attestations to authenticated;

-- ---------------------------------------------------------------------------
-- base64url, which Postgres does not have
-- ---------------------------------------------------------------------------
create or replace function public.pd_b64url_decode(p_value text)
returns bytea
language sql
immutable
set search_path = public, pg_temp
as $$
  -- `encode(..., 'base64')` wraps at 76 characters, and its newlines are not part of the
  -- alphabet: stripping them first is what makes the padding count correct for anything
  -- longer than a MAC.
  select decode(
    translate(replace(p_value, chr(10), ''), '-_', '+/')
      || repeat('=', (4 - length(translate(replace(p_value, chr(10), ''), '-_', '+/')) % 4) % 4),
    'base64'
  );
$$;

revoke all on function public.pd_b64url_decode(text) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The token the portal issued: `pda1.<payload>.<hmac>`.
--
-- Returns the security level the portal verified, or null when the token is absent,
-- malformed, signed with another key, or expired. Null is not an error: it means "this
-- phone did not prove anything", which the caller records.
--
-- The MAC is compared with `=` rather than in constant time. That is deliberate and
-- bounded: a timing side channel against an HMAC over a payload the caller already knows
-- lets a forger learn how many leading bytes matched, and Postgres offers no
-- constant-time byte comparison short of a PL/pgSQL loop. The alternative — no token at
-- all — would be worse.
-- ---------------------------------------------------------------------------
create or replace function public.pd_attestation_level(p_token text)
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_secret text := nullif(current_setting('app.attestation_secret', true), '');
  v_parts text[];
  v_actual bytea;
  v_expected bytea;
  v_payload jsonb;
  v_level text;
begin
  if p_token is null or length(p_token) = 0 then
    return null;
  end if;
  -- A token is ~300 bytes. Anything far larger is not one, and must not be hashed.
  if length(p_token) > 4096 then
    return null;
  end if;
  if v_secret is null then
    -- No secret configured: a token exists that this database cannot verify.
    return null;
  end if;

  v_parts := string_to_array(p_token, '.');
  if coalesce(array_length(v_parts, 1), 0) <> 3 or v_parts[1] <> 'pda1' then
    return null;
  end if;

  v_expected := extensions.hmac(
    convert_to(v_parts[1] || '.' || v_parts[2], 'utf8'),
    convert_to(v_secret, 'utf8'),
    'sha256'
  );
  v_actual := public.pd_b64url_decode(v_parts[3]);
  if v_actual is null or v_actual <> v_expected then
    return null;
  end if;

  v_payload := convert_from(public.pd_b64url_decode(v_parts[2]), 'utf8')::jsonb;

  if coalesce((v_payload ->> 'exp')::numeric, 0) <= extract(epoch from now()) then
    return null;
  end if;
  -- The verdict names the package it attested. A token for another app is not this
  -- server's token, however well it verifies.
  if coalesce(v_payload ->> 'app', '') <> 'com.jeffers.phonediary' then
    return null;
  end if;

  v_level := v_payload ->> 'lvl';
  return case when v_level in ('strongbox', 'tee', 'software') then v_level else 'unknown' end;
exception
  when others then
    -- Any decoding failure is "no attestation", never a failed enrollment.
    return null;
end;
$$;

revoke all on function public.pd_attestation_level(text) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The redacted row the device page reads. Written only when a phone sent a token, so an
-- unattested enrollment adds nothing to the table.
-- ---------------------------------------------------------------------------
create or replace function public.record_attestation_verdict(
  p_family uuid,
  p_device uuid,
  p_level text,
  p_token text
)
returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if p_token is null or length(btrim(p_token)) = 0 then
    return;
  end if;

  insert into public.device_attestations (family_id, device_id, kind, security_level, verdict)
  values (
    p_family, p_device, 'key_attestation', coalesce(p_level, 'unknown'),
    jsonb_build_object('verified', p_level is not null)
  );
end;
$$;

revoke all on function public.record_attestation_verdict(uuid, uuid, text, text)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Enrollment, rebuilt from its current definition (20261123060000) with the verdict.
-- ---------------------------------------------------------------------------
drop function if exists public.rpc_enroll_device_v1(text, text, text, text, text);

create or replace function public.rpc_enroll_device_v1(
  p_code text,
  p_nickname text,
  p_public_key_pem text,
  p_key_fingerprint text,
  p_install_id text DEFAULT NULL::text,
  p_attestation_token text DEFAULT NULL::text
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
  v_level text := public.pd_attestation_level(p_attestation_token);
  v_required text := coalesce(current_setting('app.attestation_required', true), 'off');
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

  -- Fail closed only where an operator asked for it. A phone that cannot attest — an
  -- emulator, a vendor without keymaster attestation, a build with no portal URL — then
  -- cannot enroll at all, which is the point of turning it on.
  if v_level is null and v_required in ('on', 'true', '1') then
    raise exception using errcode = 'PT422', message = 'ATTESTATION_REQUIRED',
      detail = 'this deployment requires a hardware attestation verdict';
  end if;

  select * into v_session
  from public.enrollment_sessions
  where code_hash = extensions.digest(public.normalise_pairing_code(p_code), 'sha256')
  for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_session.consumed_at is not null or v_session.expires_at <= now() then
    raise exception using errcode = 'PT410', message = 'EXPIRED';
  end if;

  select f.name into v_family_name from public.families f where f.id = v_session.family_id;

  -- A phone belongs to one household at a time, and `devices.user_id` is unique, so the
  -- same installation enrolling again must *adopt* its row wherever that row currently is.
  if v_install is not null then
    select d.id into v_device
    from public.devices d
    where d.install_id = v_install
    for update;
  end if;

  if v_device is not null then
    update public.devices
       set user_id = v_user,
           family_id = v_session.family_id,
           nickname = v_nickname,
           public_key_pem = p_public_key_pem,
           key_fingerprint = p_key_fingerprint,
           enrollment_state = 'active',
           policy_state = 'none',
           -- A re-enrollment without a token keeps what was known before rather than
           -- erasing a StrongBox verdict because the portal was unreachable.
           attestation_level = coalesce(v_level, attestation_level),
           revoked_at = null,
           revoked_by = null
     where id = v_device;

    update public.enrollment_sessions
       set consumed_at = now(), device_id = v_device
     where id = v_session.id;

    perform public.append_audit(
      v_session.family_id, 'device', v_user, 'REENROLL_DEVICE', 'device', v_device,
      jsonb_build_object('nickname', v_nickname, 'install_id', v_install,
                         'attestation', coalesce(v_level, 'unverified')));

    perform public.record_attestation_verdict(
      v_session.family_id, v_device, v_level, p_attestation_token);

    return jsonb_build_object(
      'device_id', v_device,
      'family_id', v_session.family_id,
      'family_name', v_family_name,
      'enrollment_state', 'active',
      'reused', true);
  end if;

  -- Only an *active* binding blocks a new one.
  if exists (
    select 1 from public.devices
    where user_id = v_user and enrollment_state = 'active'
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this account is already bound to a device';
  end if;

  insert into public.devices (
    family_id, user_id, nickname, public_key_pem, key_fingerprint,
    enrollment_state, policy_state, install_id, attestation_level
  ) values (
    v_session.family_id, v_user, v_nickname, p_public_key_pem, p_key_fingerprint,
    'active', 'none', v_install, v_level
  )
  returning id into v_device;

  update public.enrollment_sessions
     set consumed_at = now(), device_id = v_device
   where id = v_session.id;

  perform public.append_audit(
    v_session.family_id, 'device', v_user, 'ENROLL_DEVICE', 'device', v_device,
    jsonb_build_object('nickname', v_nickname, 'fingerprint', p_key_fingerprint,
                       'attestation', coalesce(v_level, 'unverified')));

  perform public.record_attestation_verdict(
    v_session.family_id, v_device, v_level, p_attestation_token);

  return jsonb_build_object(
    'device_id', v_device,
    'family_id', v_session.family_id,
    'family_name', v_family_name,
    'enrollment_state', 'active',
    'reused', false);
end;
$function$;

revoke all on function public.rpc_enroll_device_v1(text, text, text, text, text, text)
  from public, anon;
grant execute on function public.rpc_enroll_device_v1(text, text, text, text, text, text)
  to authenticated;
