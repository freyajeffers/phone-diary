-- S0-2A2 (R12-CR-03): the attestation verdict becomes single-use and key-bound.
--
-- The portal already verified a certificate chain and signed a `pda1` token; the database
-- checked the MAC, the expiry and the package. Three things were missing, and each of them
-- let a verdict mean more than it had proved:
--
--   1. the challenge token could be presented repeatedly for its whole ten-minute life;
--   2. a verdict token could be replayed at a second enrollment;
--   3. the token did not say *which key* the host had verified.
--
-- This migration adds one table, `consumed_attestation_jtis`, and spends an identifier in
-- it for each of those two tokens. The insert is the atomic step (`on conflict do
-- nothing`), so two requests racing with the same token cannot both win.
--
-- Why a table and not the token's expiry alone: a stateless verifier has no memory, so
-- "used once" is a fact only a store can hold. The store is small and self-pruning —
-- identifiers live only as long as the token they belong to.
--
-- What the `key_fp` binding does and does not do: it names the *attested* key (the EC key
-- Android's keystore created for the challenge), which is a different key from the
-- device's software identity key in `devices.key_fingerprint` — Android cannot hold
-- Ed25519 in the Keystore, so attestation uses a separate key by construction. The token
-- therefore binds the verdict to the hardware key it was issued for, and enrollment
-- records that key beside the verdict; it does not (and cannot) claim the enrolled
-- identity key is itself hardware-backed. An endorsement signature over the identity key
-- is the next step (R6-04 custody work), not a thing this migration pretends to have.

-- ---------------------------------------------------------------------------
-- The store
-- ---------------------------------------------------------------------------
create table if not exists public.consumed_attestation_jtis (
  jti text primary key check (jti ~ '^[A-Za-z0-9_-]{16,64}$'),
  kind text not null check (kind in ('challenge', 'verdict')),
  expires_at timestamptz not null,
  consumed_at timestamptz not null default now()
);

comment on table public.consumed_attestation_jtis is
  'Single-use identifiers for attestation challenges and pda1 verdicts. No grants to any API role: written only by the definer functions beside it. Rows are pruned an hour after the token they guard has expired.';

create index if not exists consumed_attestation_jtis_expiry_idx
  on public.consumed_attestation_jtis (expires_at);

revoke all on public.consumed_attestation_jtis from public, anon, authenticated;
alter table public.consumed_attestation_jtis enable row level security;

-- ---------------------------------------------------------------------------
-- Reading a verdict: pure, so callers can ask twice
-- ---------------------------------------------------------------------------
-- Rebuilt from the current definition (20261209210000). Differences: `jti` and `kfp` are
-- now required, and the result is the whole claim rather than just the level.
create or replace function public.pd_attestation_token(p_token text)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_secret text := public.pd_host_secret('attestation_secret');
  v_parts text[];
  v_actual bytea;
  v_expected bytea;
  v_payload jsonb;
  v_level text;
  v_jti text;
  v_kfp text;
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

  -- A verdict minted before this migration carries neither field. It is not upgraded and
  -- it is not trusted: it proves a chain was verified but not which key or which
  -- enrollment, which is exactly the gap this closes. It expires within fifteen minutes.
  v_jti := v_payload ->> 'jti';
  v_kfp := v_payload ->> 'kfp';
  if v_jti is null or v_jti !~ '^[A-Za-z0-9_-]{16,64}$' then
    return null;
  end if;
  if v_kfp is null or v_kfp !~ '^[0-9a-f]{64}$' then
    return null;
  end if;

  v_level := v_payload ->> 'lvl';
  return jsonb_build_object(
    'lvl', case when v_level in ('strongbox', 'tee', 'software') then v_level else 'unknown' end,
    'key_fp', v_kfp,
    'jti', v_jti,
    'exp', (v_payload ->> 'exp')::numeric
  );
exception
  when others then
    -- Any decoding failure is "no attestation", never a failed enrollment.
    return null;
end;
$$;

revoke all on function public.pd_attestation_token(text) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Spending a verdict: the single-use half
-- ---------------------------------------------------------------------------
create or replace function public.pd_attestation_claim(p_token text)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_claim jsonb := public.pd_attestation_token(p_token);
  v_inserted text;
begin
  if v_claim is null then
    return null;
  end if;

  -- Rows that guard an expired token block nothing; keeping them is a storage leak with
  -- no benefit, so they go before the insert rather than in a job nobody scheduled.
  delete from public.consumed_attestation_jtis
   where expires_at < now() - interval '1 hour';

  insert into public.consumed_attestation_jtis (jti, kind, expires_at)
  values (
    v_claim ->> 'jti',
    'verdict',
    to_timestamp((v_claim ->> 'exp')::double precision)
  )
  on conflict (jti) do nothing
  returning jti into v_inserted;

  -- Somebody already spent it: the same verdict cannot authorize a second enrollment.
  if v_inserted is null then
    return null;
  end if;
  return v_claim;
end;
$$;

revoke all on function public.pd_attestation_claim(text) from public, anon, authenticated;

-- `pd_attestation_level` keeps its name and its non-consuming contract: it answers "what
-- did this token claim", and the caller decides whether to spend it. Enrollment spends it.
create or replace function public.pd_attestation_level(p_token text)
returns text
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select public.pd_attestation_token(p_token) ->> 'lvl';
$$;

revoke all on function public.pd_attestation_level(text) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Burning a challenge: the one unauthenticated write in this file
-- ---------------------------------------------------------------------------
-- A phone has no account before it enrolls, so `POST /attest` reaches this with the anon
-- key. What protects it is that the identifier is unguessable: burning one burns the
-- challenge of whoever asked for it, which is what that phone is about to do anyway, and
-- cannot be used to deny service to a random caller.
create or replace function public.rpc_attestation_challenge_burn_v1(
  p_jti text,
  p_expires_at timestamptz
)
returns boolean
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_inserted text;
  v_expires timestamptz;
begin
  if p_jti is null or p_jti !~ '^[A-Za-z0-9_-]{16,64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'challenge identifier must be 16..64 url-safe characters';
  end if;

  -- The caller chooses the expiry, so it is clamped. A row living for a year is a
  -- storage attack; one already in the past would be pruned before it blocked anything.
  v_expires := least(coalesce(p_expires_at, now()), now() + interval '15 minutes');
  if v_expires <= now() then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'challenge expiry is in the past';
  end if;

  delete from public.consumed_attestation_jtis
   where expires_at < now() - interval '1 hour';

  insert into public.consumed_attestation_jtis (jti, kind, expires_at)
  values (p_jti, 'challenge', v_expires)
  on conflict (jti) do nothing
  returning jti into v_inserted;

  -- true: spent now. false: it was already spent, which is a replayed challenge.
  return v_inserted is not null;
end;
$$;

revoke all on function public.rpc_attestation_challenge_burn_v1(text, timestamptz) from public;
grant execute on function public.rpc_attestation_challenge_burn_v1(text, timestamptz)
  to anon, authenticated;

-- ---------------------------------------------------------------------------
-- The redacted row now names the attested key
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
declare
  v_claim jsonb := public.pd_attestation_token(p_token);
begin
  if p_token is null or length(btrim(p_token)) = 0 then
    return;
  end if;

  insert into public.device_attestations (family_id, device_id, kind, security_level, verdict)
  values (
    p_family, p_device, 'key_attestation', coalesce(p_level, 'unknown'),
    jsonb_build_object('verified', p_level is not null)
    || case
         when v_claim ? 'key_fp' then jsonb_build_object('key_fp', v_claim ->> 'key_fp')
         else '{}'::jsonb
       end
  );
end;
$$;

revoke all on function public.record_attestation_verdict(uuid, uuid, text, text)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Enrollment: spend the verdict as the last guard before the write
-- ---------------------------------------------------------------------------
-- Rebuilt from the current definition (20261209203000). The only behavioural change is
-- the `pd_attestation_claim` call in each branch: a refusal above it (wrong code, custody
-- conflict, a key swap under split custody) leaves the phone's verdict unspent, so the
-- phone can fix the problem and enroll without asking for a fresh attestation.
drop function if exists public.rpc_enroll_device_v1(text, text, text, text, text, text);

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
  v_claim jsonb;
  v_existing public.devices;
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
    select d.* into v_existing
    from public.devices d
    where d.install_id = v_install
    order by d.created_at
    limit 1
    for update;
    v_device := v_existing.id;
  end if;

  -- R9-SM-03. An `install_id` is a claim, not a credential: it travels in bug reports and
  -- backups, so learning one must not hand over the row it names. Only two adoptions are
  -- allowed — the row is already this account's, or it is in the household the pairing code
  -- came from (a reinstall that made a fresh anonymous account, the duplicate this function
  -- exists to prevent). Anything else is a live device in another household, and moving it
  -- is a custody change: the old household authorises it, or removes the phone first.
  if v_device is not null then
    if v_existing.user_id is distinct from v_user
       and v_existing.family_id <> v_session.family_id
       and v_existing.enrollment_state = 'active'
       and public.pd_take_two_of_two(
             v_existing.family_id, 'device_transfer', null, v_device) is null then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'this installation is enrolled in another household; remove it there first';
    end if;

    -- A different public key on a live row is a K_device swap. A household that has not
    -- registered two custody keys cannot produce a second signature, and the phone must be
    -- able to re-pair after losing its Keystore entry — so the strict rule applies where it
    -- can be satisfied: under split custody, a swap needs a verdict from this call or both
    -- parents' keys.
    if v_existing.enrollment_state = 'active'
       and v_existing.key_fingerprint <> p_key_fingerprint
       and v_level is null
       and public.pd_family_latched(v_existing.family_id)
       and public.pd_take_two_of_two(
             v_existing.family_id, 'device_key_swap', null, v_device,
             p_key_fingerprint) is null then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'replacing the device key needs attested re-enrolment or a second parent';
    end if;

    -- R12-CR-03: the verdict is single use, and this is the last guard before the write,
    -- so a refusal above does not burn the attestation the phone brought.
    v_claim := public.pd_attestation_claim(p_attestation_token);
    if v_claim is null and v_level is not null then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'this attestation verdict has already been used';
    end if;
    v_level := coalesce(v_claim ->> 'lvl', v_level);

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
                         'attestation', coalesce(v_level, 'unverified'),
                         'key_swapped', v_existing.key_fingerprint <> p_key_fingerprint,
                         'previous_fingerprint',
                         case when v_existing.key_fingerprint <> p_key_fingerprint
                              then v_existing.key_fingerprint end));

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

  -- Same rule on the fresh-enrollment path: spend the verdict just before it is used.
  v_claim := public.pd_attestation_claim(p_attestation_token);
  if v_claim is null and v_level is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this attestation verdict has already been used';
  end if;
  v_level := coalesce(v_claim ->> 'lvl', v_level);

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

-- PostgREST caches the function catalogue; a deployment that migrates before restarting
-- it would otherwise answer 404 for the burn RPC until the next restart.
do $$
begin
  perform pg_notify('pgrst', 'reload schema');
exception
  when others then
    null;
end;
$$;
