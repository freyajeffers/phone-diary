-- §23.6 — zero-touch provisioning: one scan of a parent's QR pairs the phone.
--
-- A Device Owner phone is set up from a factory reset, before the parent has a browser in
-- front of them and before the app has an account. Typing an eight-character pairing code
-- on the setup wizard's keyboard is the step this removes: the Enterprise QR already
-- carries `PROVISIONING_ADMIN_EXTRAS_BUNDLE`, so the same scan that makes this app the
-- Device Owner can hand it a secret.
--
-- The secret is not the pairing code. A pairing code is short enough to read aloud
-- (~40 bits) and lives for fifteen minutes; a provisioning token is 256 bits of
-- `gen_random_bytes`, so guessing it is not a threat model and the value can sit in a
-- photograph of a screen. Only its SHA-256 is stored, exactly like a pairing code, so a
-- dump of this table is not a set of working tokens.
--
-- What one redemption buys is a pairing code for one family. The token is:
--
--   * single-use    `redeemed_at` is set inside the same row lock that validates it, so a
--                   second redemption — a retry, a second phone, a screenshot from last
--                   week — answers PT409 rather than minting a second code.
--   * short-lived   fifteen minutes by default, five to sixty allowed.
--   * revocable     the portal's "Revoke" button sets `revoked_at`; a phone that scans the
--                   old square after that finds nothing.
--
-- Anything wrong with a token answers the same way it answers for a token that never
-- existed: PT404. Distinguishing "expired" from "never issued" would tell someone holding
-- a random string whether they had found a real one.
begin;

-- ---------------------------------------------------------------------------
-- The registry
-- ---------------------------------------------------------------------------
create table if not exists public.provisioning_tokens (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  -- sha256(raw token), never the token. 32 random bytes encode to 43 url-safe characters,
  -- which is what the QR carries and what this hashes.
  token_hash bytea not null unique,
  -- Shown on the portal and written by the phone into its own nickname, so a parent who
  -- generated two squares can tell which one is on the bench in front of them.
  nickname text not null check (char_length(btrim(nickname)) between 1 and 60),
  -- The provisioning profile the QR asked for. One value today; a column rather than a
  -- constant because a managed-profile handset is a different row of the same table later,
  -- not a different table.
  profile text not null default 'fully_managed'
    check (profile in ('fully_managed', 'managed_profile')),
  -- Set when this square replaces a dead handset: the new phone inherits that device's
  -- name and policy rather than appearing beside it in the family's device list.
  replaces_device_id uuid references public.devices(id) on delete set null,
  created_by uuid not null references public.users(id),
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  revoked_at timestamptz,
  redeemed_at timestamptz,
  -- Who redeemed it. A device row does not exist yet at redemption time — the whole point
  -- is that the redeem call is the step *before* enrollment — so this is the anonymous
  -- account, and the device that eventually enrolls with the issued code is the same
  -- account. `redeemed_device_id` is filled by rpc_enroll_device_v1 when it recognises a
  -- pending provisioning row for the caller.
  redeemed_by uuid references public.users(id) on delete set null,
  redeemed_device_id uuid references public.devices(id) on delete set null
);

create index if not exists provisioning_tokens_family_idx
  on public.provisioning_tokens (family_id, created_at desc);

alter table public.provisioning_tokens enable row level security;

-- No policies and no grants: reachable only through the security-definer functions below.
-- A select grant would hand a parent the hash, and a hash beside a token is a token.
revoke all on public.provisioning_tokens from anon, authenticated;

-- ---------------------------------------------------------------------------
-- Issue: a parent asks for a square
-- ---------------------------------------------------------------------------
create or replace function public.rpc_create_provisioning_token_v1(
  p_family uuid,
  p_nickname text,
  p_ttl_seconds integer default 900,
  p_profile text default 'fully_managed',
  p_replaces_device uuid default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_nickname text := btrim(coalesce(p_nickname, ''));
  v_token text;
  v_id uuid;
  v_expires timestamptz;
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if char_length(v_nickname) < 1 or char_length(v_nickname) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'nickname must be 1..60 characters';
  end if;

  if p_ttl_seconds not between 300 and 3600 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 300 and 3600 seconds';
  end if;

  if p_profile not in ('fully_managed', 'managed_profile') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown provisioning profile';
  end if;

  -- A replacement square names a phone in this family, or it names nothing. RLS would let
  -- a parent name another household's device id and only fail at enrollment; this fails
  -- where the mistake was made.
  if p_replaces_device is not null and not exists (
    select 1 from public.devices d
    where d.id = p_replaces_device and d.family_id = p_family
  ) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'no such device in this family';
  end if;

  -- Newest square wins, the same rule §23.11 settled for pairing codes: a parent who
  -- pressed "Show QR code" twice must not be left holding a square the page has already
  -- replaced. Only this caller's own live rows are retired, and only by moving their
  -- expiry forward, so the record of what was issued survives.
  update public.provisioning_tokens
     set expires_at = least(expires_at, now())
   where family_id = p_family
     and created_by = v_user
     and redeemed_at is null
     and revoked_at is null
     and expires_at > now();

  -- 32 bytes -> 43 characters, url-safe and unpadded, so it can be a JSON string, a QR
  -- payload and a query parameter without another encoding step anywhere.
  v_token := rtrim(
    translate(encode(extensions.gen_random_bytes(32), 'base64'), '+/', '-_'),
    '='
  );
  v_expires := now() + make_interval(secs => p_ttl_seconds);

  insert into public.provisioning_tokens
    (family_id, token_hash, nickname, profile, replaces_device_id, created_by, expires_at)
  values
    (p_family, extensions.digest(v_token, 'sha256'), v_nickname, p_profile,
     p_replaces_device, v_user, v_expires)
  returning id into v_id;

  perform public.append_audit(
    p_family, 'user', v_user, 'PROVISION_TOKEN_ISSUED', 'provisioning_token', v_id,
    jsonb_build_object('expires_at', v_expires, 'profile', p_profile,
                       'replaces_device_id', p_replaces_device));

  -- The raw token is returned once, here, and never stored. A caller that loses it asks
  -- for another square; there is no path that reads it back.
  return jsonb_build_object('token', v_token, 'id', v_id, 'expires_at', v_expires);
end;
$$;

revoke all on function public.rpc_create_provisioning_token_v1(uuid, text, integer, text, uuid)
  from public, anon;
grant execute on function public.rpc_create_provisioning_token_v1(uuid, text, integer, text, uuid)
  to authenticated;

-- ---------------------------------------------------------------------------
-- Revoke: the square on screen stops working
-- ---------------------------------------------------------------------------
create or replace function public.rpc_revoke_provisioning_token_v1(p_token_id uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_row public.provisioning_tokens;
begin
  v_user := public.ensure_user();

  select * into v_row from public.provisioning_tokens where id = p_token_id for update;

  -- Not found, and not this family, are one answer: RLS's own rule, restated here because
  -- this function is security definer and does not inherit it.
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_row.family_id, array['owner', 'parent']);

  if v_row.redeemed_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'already redeemed';
  end if;

  update public.provisioning_tokens
     set revoked_at = coalesce(revoked_at, now())
   where id = p_token_id;

  perform public.append_audit(
    v_row.family_id, 'user', v_user, 'PROVISION_TOKEN_REVOKED', 'provisioning_token',
    p_token_id, '{}'::jsonb);

  return jsonb_build_object('id', p_token_id, 'revoked', true);
end;
$$;

revoke all on function public.rpc_revoke_provisioning_token_v1(uuid) from public, anon;
grant execute on function public.rpc_revoke_provisioning_token_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- Redeem: the phone, holding only its anonymous account, trades the token for a code
-- ---------------------------------------------------------------------------
create or replace function public.rpc_redeem_provisioning_token_v1(p_token text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_row public.provisioning_tokens;
  v_code text;
  v_expires timestamptz;
begin
  v_user := public.ensure_user('Device');

  if p_token is null or char_length(btrim(p_token)) < 32 then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into v_row
  from public.provisioning_tokens
  where token_hash = extensions.digest(btrim(p_token), 'sha256')
  for update;

  -- One answer for every refusal that is not a live token: unknown, expired, revoked and
  -- already redeemed all read PT404 to a caller who cannot otherwise tell them apart.
  if not found
     or v_row.revoked_at is not null
     or v_row.expires_at <= now()
     or v_row.redeemed_at is not null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- The pairing code is the token's own currency: same eight-character alphabet, same
  -- fifteen-minute life, same single-use session row. Issuing it here means enrollment
  -- needs no new path, and a code that leaks out of a log is worth exactly what a typed
  -- one is worth.
  select string_agg(
           substr('ABCDEFGHJKLMNPQRSTUVWXYZ23456789',
                  (get_byte(bytes, i) % 32) + 1, 1), '')
    into v_code
  from extensions.gen_random_bytes(8) as bytes,
       generate_series(0, 7) as i;

  v_expires := now() + interval '15 minutes';

  insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
  values (v_row.family_id, extensions.digest(v_code, 'sha256'), v_row.created_by, v_expires);

  update public.provisioning_tokens
     set redeemed_at = now(), redeemed_by = v_user
   where id = v_row.id;

  -- The redeemed row is audit, not a detail: whoever holds the phone can now pair it, so
  -- the family record says when that permission was spent.
  perform public.append_audit(
    v_row.family_id, 'device', v_user, 'PROVISION_TOKEN_REDEEMED', 'provisioning_token',
    v_row.id, jsonb_build_object('nickname', v_row.nickname));

  return jsonb_build_object(
    'family_id', v_row.family_id,
    'code', v_code,
    'expires_at', v_expires,
    'nickname', v_row.nickname,
    'profile', v_row.profile,
    'replaces_device_id', v_row.replaces_device_id);
end;
$$;

revoke all on function public.rpc_redeem_provisioning_token_v1(text) from public, anon;
grant execute on function public.rpc_redeem_provisioning_token_v1(text) to authenticated;

-- ---------------------------------------------------------------------------
-- Attribute the enrollment back to the token that authorised it
-- ---------------------------------------------------------------------------
-- rpc_enroll_device_v1 creates the device row; this runs after it, from the same caller,
-- and is a no-op for every phone that paired with a typed code. Kept separate rather than
-- edited into the enrollment function because that one is 200 lines of v0.5.3 invariants
-- (non-destructive pairing-code consumption, announce, attestation) and a provisioning
-- detail has no business inside it.
create or replace function public.rpc_attribute_provisioning_v1(p_device uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_device public.devices;
begin
  v_user := (select auth.uid());
  if v_user is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  select * into v_device from public.devices d where d.id = p_device for update;
  if not found or v_device.user_id is null or v_device.user_id <> v_user then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  update public.provisioning_tokens
     set redeemed_device_id = p_device
   where family_id = v_device.family_id
     and redeemed_by = v_user
     and redeemed_at is not null
     and redeemed_device_id is null
     and redeemed_at > now() - interval '1 hour';

  return jsonb_build_object('attributed', found);
end;
$$;

revoke all on function public.rpc_attribute_provisioning_v1(uuid) from public, anon;
grant execute on function public.rpc_attribute_provisioning_v1(uuid) to authenticated;

commit;
