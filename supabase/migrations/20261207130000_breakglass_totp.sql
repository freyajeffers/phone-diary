-- §19.4 — offline break-glass: an eight-digit code a parent can read out while the
-- child's phone is in aeroplane mode.
--
-- The phone is the verifier. It holds a per-device 256-bit master seed, wrapped by an
-- Android Keystore key, and derives one HMAC-SHA256 RFC 6238 subkey per action:
--
--   HKDF-SHA256(master, salt = device_id, info = 'pd:bg:v1:' || scope)
--
-- so a code for "pause for fifteen minutes" cannot be spent as "unenroll this phone",
-- even by someone who watches it being typed.
--
-- This migration is the other half: the seed has to survive the phone being lost,
-- wiped, or simply in another room when a parent needs the code. The database keeps a
-- copy sealed with a key that exists only on the host — never in the repository, never
-- in a client, never in a backup of this table alone:
--
--   app.breakglass_kek   a passphrase of at least 32 characters, set per environment
--                        (`alter database postgres set app.breakglass_kek = '…'`).
--                        Unset means break-glass is *unavailable*, not unencrypted:
--                        registration and derivation both refuse (PT500) rather than
--                        storing a seed in the clear.
--
-- Two honest limits, stated here because a comment is where they can be found later:
--
--   * The phone sends its seed once, over TLS, inside its own authenticated session.
--     The KEK protects the table at rest (a dump, a replica, a support snapshot); it
--     does not protect the wire, and it cannot, because the phone must be able to
--     choose its own seed rather than trust one the server picked.
--   * Anyone who can run SQL as the owner can read the KEK and the seed. That is the
--     same operator who can already read every event, and §17.11 says so plainly. What
--     this design does add is that reading a *code* cannot be done quietly: every
--     derivation is an append-only audit entry in the family chain.
begin;

-- ---------------------------------------------------------------------------
-- The registry: one row per device, ciphertext only
-- ---------------------------------------------------------------------------
create table if not exists public.device_breakglass_keys (
  device_id uuid primary key references public.devices(id) on delete cascade,
  family_id uuid not null references public.families(id) on delete cascade,
  -- pgp_sym_encrypt_bytea(seed, KEK, 'cipher-algo=aes256'). The plaintext seed is never
  -- a column, a log line, or a return value on any path in this file.
  seed_ciphertext bytea not null,
  kdf text not null default 'hkdf-sha256' check (kdf in ('hkdf-sha256')),
  -- 8 digits, 30-second steps. Stored so a future change of period is visible beside the
  -- rows it applies to rather than only in code.
  digits smallint not null default 8 check (digits between 6 and 10),
  period_seconds smallint not null default 30 check (period_seconds between 15 and 300),
  created_at timestamptz not null default now(),
  rotated_at timestamptz
);

alter table public.device_breakglass_keys enable row level security;

-- No policies and no grants: this table is reachable only through the security-definer
-- functions below. A select grant would hand a parent the ciphertext, and a select on
-- ciphertext beside a host-only key is one backup away from being a select on the seed.
revoke all on public.device_breakglass_keys from anon, authenticated;

-- ---------------------------------------------------------------------------
-- Primitives
-- ---------------------------------------------------------------------------

-- HKDF-SHA256 (RFC 5869), extract + one expand block. One block is 32 bytes, which is
-- all a TOTP key needs; a second block would be code that nothing exercises.
create or replace function public.pd_hkdf_sha256(
  p_ikm bytea,
  p_salt bytea,
  p_info bytea
)
returns bytea
language sql
immutable
set search_path = public, pg_temp
as $$
  -- An absent salt is HashLen zero bytes, per RFC 5869 §2.2 — not the empty string,
  -- which HMAC would pad differently.
  with prk as (
    select extensions.hmac(
      p_ikm,
      coalesce(nullif(p_salt, ''::bytea), decode(repeat('00', 32), 'hex')),
      'sha256'
    ) as key
  )
  select extensions.hmac(p_info || '\x01'::bytea, prk.key, 'sha256')
  from prk;
$$;

revoke all on function public.pd_hkdf_sha256(bytea, bytea, bytea) from public, anon, authenticated;

-- The RFC 6238 code for one counter value: HMAC-SHA256, dynamic truncation, zero-padded.
create or replace function public.pd_totp_sha256(
  p_key bytea,
  p_counter bigint,
  p_digits int default 8
)
returns text
language plpgsql
immutable
set search_path = public, pg_temp
as $$
declare
  v_mac bytea;
  v_offset int;
  v_binary bigint;
  v_mod bigint;
begin
  if p_key is null or length(p_key) = 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a TOTP key is required';
  end if;
  if p_digits < 6 or p_digits > 10 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'digits must be 6..10';
  end if;

  v_mac := extensions.hmac(int8send(coalesce(p_counter, 0)), p_key, 'sha256');
  -- Dynamic truncation (RFC 4226 §5.3): the low nibble of the last byte is the offset.
  v_offset := get_byte(v_mac, length(v_mac) - 1) & 15;
  v_binary :=
      ((get_byte(v_mac, v_offset) & 127)::bigint << 24)
    | (get_byte(v_mac, v_offset + 1)::bigint << 16)
    | (get_byte(v_mac, v_offset + 2)::bigint << 8)
    | get_byte(v_mac, v_offset + 3)::bigint;
  v_mod := v_binary % power(10, p_digits)::bigint;
  return lpad(v_mod::text, p_digits, '0');
end;
$$;

revoke all on function public.pd_totp_sha256(bytea, bigint, int) from public, anon, authenticated;

-- The action-scoped subkey. The device id is the salt, so two phones that somehow drew
-- the same seed would still not share codes; the scope is the info, so the four actions
-- are four independent keys.
create or replace function public.pd_breakglass_key(
  p_seed bytea,
  p_device uuid,
  p_scope text
)
returns bytea
language sql
immutable
set search_path = public, pg_temp
as $$
  select public.pd_hkdf_sha256(
    p_seed,
    convert_to(p_device::text, 'utf8'),
    convert_to('pd:bg:v1:' || p_scope, 'utf8')
  );
$$;

revoke all on function public.pd_breakglass_key(bytea, uuid, text) from public, anon, authenticated;

-- The scopes a code may be derived for. A closed list, because an open one would let a
-- caller invent an action whose meaning nothing enforces.
create or replace function public.pd_breakglass_scopes()
returns text[]
language sql
immutable
set search_path = public, pg_temp
as $$
  select array['dns_pause_15m', 'exit_focus', 'bonus_30m', 'unenroll']::text[];
$$;

revoke all on function public.pd_breakglass_scopes() from public, anon, authenticated;

-- Host-only key material. Fail closed: no KEK means no registration and no code, never
-- a plaintext seed and never a predictable one.
create or replace function public.pd_breakglass_kek()
returns text
language plpgsql
stable
set search_path = public, pg_temp
as $$
declare
  v_kek text := nullif(btrim(current_setting('app.breakglass_kek', true)), '');
begin
  if v_kek is null or length(v_kek) < 32 then
    raise exception using errcode = 'PT500', message = 'BREAKGLASS_KEK_MISSING',
      detail = 'app.breakglass_kek is not configured on this database';
  end if;
  return v_kek;
end;
$$;

revoke all on function public.pd_breakglass_kek() from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The phone registers the seed it just generated
-- ---------------------------------------------------------------------------
-- Device-scoped: `current_device_id()` is the phone's own row, so one device cannot
-- register a seed against another. Re-registering replaces the row and stamps
-- `rotated_at`, which is what a reinstall or a deliberate rotation looks like.
create or replace function public.rpc_register_breakglass_seed_v1(p_seed text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_seed bytea;
  v_rotated boolean;
begin
  if v_device is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED',
      detail = 'a device session is required';
  end if;

  select d.family_id into v_family from public.devices d where d.id = v_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- base64url is how the phone hands over binary (same helper the attestation token
  -- uses). A seed that does not decode to exactly 32 bytes is not a seed.
  v_seed := public.pd_b64url_decode(p_seed);
  if v_seed is null or length(v_seed) <> 32 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'seed must be 32 base64url-encoded bytes';
  end if;

  select exists (select 1 from public.device_breakglass_keys where device_id = v_device)
    into v_rotated;

  insert into public.device_breakglass_keys (device_id, family_id, seed_ciphertext)
  values (
    v_device,
    v_family,
    extensions.pgp_sym_encrypt_bytea(v_seed, public.pd_breakglass_kek(), 'cipher-algo=aes256')
  )
  on conflict (device_id) do update
     set seed_ciphertext = excluded.seed_ciphertext,
         family_id = excluded.family_id,
         rotated_at = now();

  perform public.append_audit(
    v_family, 'device', v_device, 'BREAKGLASS_SEED_SET', 'device', v_device,
    jsonb_build_object('rotated', v_rotated)
  );

  return jsonb_build_object('registered', true, 'rotated', v_rotated);
end;
$$;

revoke all on function public.rpc_register_breakglass_seed_v1(text) from public, anon;
grant execute on function public.rpc_register_breakglass_seed_v1(text) to authenticated;

-- ---------------------------------------------------------------------------
-- What the device page may say about it
-- ---------------------------------------------------------------------------
-- Available to the phone itself and to the family's parents and owners. It answers
-- whether a seed exists, never what it is.
create or replace function public.rpc_breakglass_status_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_device public.devices;
  v_row public.device_breakglass_keys;
  v_self boolean;
begin
  select * into v_device from public.devices d where d.id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_self := v_device.user_id = (select auth.uid());
  if not v_self then
    perform public.require_family_role(v_device.family_id, array['owner', 'parent']);
  end if;

  select * into v_row from public.device_breakglass_keys k where k.device_id = p_device;

  return jsonb_build_object(
    'device_id', p_device,
    'registered', found,
    'created_at', v_row.created_at,
    'rotated_at', v_row.rotated_at,
    'digits', coalesce(v_row.digits, 8),
    'period_seconds', coalesce(v_row.period_seconds, 30),
    'scopes', to_jsonb(public.pd_breakglass_scopes())
  );
end;
$$;

revoke all on function public.rpc_breakglass_status_v1(uuid) from public, anon;
grant execute on function public.rpc_breakglass_status_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- The code a parent reads out
-- ---------------------------------------------------------------------------
-- Parents and owners may derive; `unenroll` is owner-only, because that code removes the
-- phone's management entirely. Every successful derivation is appended to the family's
-- audit chain *before* its code is returned: a code that exists but left no trace would
-- be the one thing this feature must not offer.
--
-- Rate-limited by counting those audit entries, not by a counter table: the same row that
-- proves the derivation happened is the row that bounds the next one. Twenty codes in
-- five minutes is far above a parent correcting a mistyped digit and far below anyone
-- brute-forcing an eight-digit space.
create or replace function public.rpc_derive_breakglass_code_v1(
  p_device uuid,
  p_scope text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_scope text := btrim(coalesce(p_scope, ''));
  v_device public.devices;
  v_row public.device_breakglass_keys;
  v_role text;
  v_seed bytea;
  v_key bytea;
  v_period int;
  v_digits int;
  v_step bigint;
  v_code text;
  v_recent int;
begin
  if not (v_scope = any (public.pd_breakglass_scopes())) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown break-glass scope';
  end if;

  select * into v_device from public.devices d where d.id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_role := public.require_family_role(
    v_device.family_id,
    case when v_scope = 'unenroll' then array['owner'] else array['owner', 'parent'] end
  );

  select * into v_row from public.device_breakglass_keys k where k.device_id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'BREAKGLASS_NOT_SET_UP',
      detail = 'this phone has not registered a break-glass seed yet';
  end if;

  select count(*) into v_recent
  from public.audit_log a
  where a.family_id = v_device.family_id
    and a.action = 'BREAKGLASS_CODE'
    and a.actor_id = (select auth.uid())
    and a.created_at > now() - interval '5 minutes';
  if v_recent >= 20 then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'too many break-glass codes requested in five minutes';
  end if;

  v_seed := extensions.pgp_sym_decrypt_bytea(v_row.seed_ciphertext, public.pd_breakglass_kek());
  v_key := public.pd_breakglass_key(v_seed, p_device, v_scope);
  v_period := v_row.period_seconds;
  v_digits := v_row.digits;
  v_step := floor(extract(epoch from now()) / v_period)::bigint;
  v_code := public.pd_totp_sha256(v_key, v_step, v_digits);

  perform public.append_audit(
    v_device.family_id, 'user', (select auth.uid()), 'BREAKGLASS_CODE', 'device', p_device,
    jsonb_build_object('scope', v_scope, 'step', v_step, 'role', v_role)
  );

  return jsonb_build_object(
    'device_id', p_device,
    'scope', v_scope,
    'code', v_code,
    'digits', v_digits,
    'period_seconds', v_period,
    'step', v_step,
    'expires_at', to_timestamp((v_step + 1) * v_period)
  );
end;
$$;

revoke all on function public.rpc_derive_breakglass_code_v1(uuid, text) from public, anon;
grant execute on function public.rpc_derive_breakglass_code_v1(uuid, text) to authenticated;

comment on table public.device_breakglass_keys is
  'Per-device break-glass master seed, sealed with the host-only app.breakglass_kek. No '
  'client grant exists; only rpc_register_breakglass_seed_v1 writes and only '
  'rpc_derive_breakglass_code_v1 reads it.';
comment on function public.rpc_derive_breakglass_code_v1(uuid, text) is
  'Derives one action-scoped RFC 6238 code for a parent, appends BREAKGLASS_CODE to the '
  'family audit chain, and refuses when the phone has no seed or the KEK is unset.';

commit;
