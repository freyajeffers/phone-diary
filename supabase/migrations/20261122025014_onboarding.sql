-- onboarding — family creation, co-parent invites, device pairing
--
-- §13.7: everything a new install needs before it can sync. Three entry points:
--
--   parent signs up      -> rpc_create_family_v1        -> owner membership
--   co-parent joins      -> rpc_create_invite_v1/accept -> parent membership
--   child device pairs   -> rpc_create_pairing_code_v1
--                           rpc_enroll_device_v1        -> active device row
--
-- Invite and pairing tokens are bearer credentials: only their SHA-256 is
-- stored, the plaintext is returned once and never recoverable.

-- Invites are link-based: the parent shares the token out of band, and this
-- backend does not send mail yet. Requiring an address would therefore mean
-- storing a value nobody verifies, so the column becomes optional. Widening a
-- constraint, not dropping data.
alter table public.family_invites alter column email drop not null;

-- ---------------------------------------------------------------------------
-- Family creation
-- ---------------------------------------------------------------------------
create or replace function public.rpc_create_family_v1(p_name text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_name text := btrim(coalesce(p_name, ''));
  v_family uuid;
begin
  v_user := public.ensure_user('Parent');

  if length(v_name) < 1 or length(v_name) > 80 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'family name must be 1..80 characters';
  end if;

  insert into public.families (name, created_by)
  values (v_name, v_user)
  returning id into v_family;

  insert into public.family_memberships (family_id, user_id, role, status)
  values (v_family, v_user, 'owner', 'active');

  perform public.append_audit(
    v_family, 'user', v_user, 'CREATE_FAMILY', 'family', v_family,
    jsonb_build_object('name', v_name));

  return jsonb_build_object('family_id', v_family, 'role', 'owner');
end;
$$;

revoke all on function public.rpc_create_family_v1(text) from public, anon;
grant execute on function public.rpc_create_family_v1(text) to authenticated;

-- ---------------------------------------------------------------------------
-- Co-parent invite (§13.7): returns the token once
-- ---------------------------------------------------------------------------
create or replace function public.rpc_create_invite_v1(
  p_family uuid,
  p_role text default 'parent',
  p_email text default '',
  p_ttl_seconds integer default 604800
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_token text;
  v_id uuid;
  v_expires timestamptz;
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_role not in ('parent', 'viewer') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'role must be parent or viewer';
  end if;

  if p_ttl_seconds not between 300 and 2592000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 300 and 2592000 seconds';
  end if;

  -- 32 random bytes, url-safe, ~43 characters
  v_token := translate(rtrim(encode(extensions.gen_random_bytes(32), 'base64'), '='),
                       '+/', '-_');
  v_expires := now() + make_interval(secs => p_ttl_seconds);

  insert into public.family_invites (family_id, email, role, token_hash, expires_at, created_by)
  values (p_family,
          nullif(btrim(coalesce(p_email, '')), ''),
          p_role,
          extensions.digest(v_token, 'sha256'),
          v_expires,
          v_user)
  returning id into v_id;

  perform public.append_audit(
    p_family, 'user', v_user, 'CREATE_INVITE', 'invite', v_id,
    jsonb_build_object('role', p_role, 'expires_at', v_expires));

  return jsonb_build_object('invite_id', v_id, 'token', v_token, 'expires_at', v_expires);
end;
$$;

revoke all on function public.rpc_create_invite_v1(uuid, text, text, integer) from public, anon;
grant execute on function public.rpc_create_invite_v1(uuid, text, text, integer) to authenticated;

create or replace function public.rpc_accept_invite_v1(p_token text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_invite public.family_invites;
begin
  v_user := public.ensure_user();

  if p_token is null or length(p_token) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'token required';
  end if;

  select * into v_invite
  from public.family_invites
  where token_hash = extensions.digest(p_token, 'sha256')
  for update;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_invite.revoked_at is not null then
    raise exception using errcode = 'PT410', message = 'EXPIRED',
      detail = 'invite revoked';
  end if;

  if v_invite.accepted_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'invite already accepted';
  end if;

  if v_invite.expires_at <= now() then
    raise exception using errcode = 'PT410', message = 'EXPIRED';
  end if;

  if exists (select 1 from public.family_memberships
              where family_id = v_invite.family_id and user_id = v_user) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'already a member of this family';
  end if;

  insert into public.family_memberships (family_id, user_id, role, status)
  values (v_invite.family_id, v_user, v_invite.role, 'active');

  update public.family_invites set accepted_at = now() where id = v_invite.id;

  perform public.append_audit(
    v_invite.family_id, 'user', v_user, 'ACCEPT_INVITE', 'invite', v_invite.id,
    jsonb_build_object('role', v_invite.role));

  return jsonb_build_object('family_id', v_invite.family_id, 'role', v_invite.role);
end;
$$;

revoke all on function public.rpc_accept_invite_v1(text) from public, anon;
grant execute on function public.rpc_accept_invite_v1(text) to authenticated;

-- ---------------------------------------------------------------------------
-- Device pairing code (§13.7): short, single-use, typed by the parent
--
-- 8 characters from a 32-symbol alphabet with no I, O, 0 or 1, so it can be
-- read aloud without ambiguity. 32^8 is ~40 bits, which is why the TTL is
-- short and the guess rate is capped by the caller needing to be enrolled.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_create_pairing_code_v1(
  p_family uuid,
  p_ttl_seconds integer default 900
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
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

  select string_agg(
           substr('ABCDEFGHJKLMNPQRSTUVWXYZ23456789',
                  (get_byte(bytes, i) % 32) + 1, 1), '')
    into v_code
  from extensions.gen_random_bytes(8) as bytes,
       generate_series(0, 7) as i;

  v_expires := now() + make_interval(secs => p_ttl_seconds);

  insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
  values (p_family, extensions.digest(v_code, 'sha256'), v_user, v_expires);

  perform public.append_audit(
    p_family, 'user', v_user, 'CREATE_PAIRING_CODE', 'family', p_family,
    jsonb_build_object('expires_at', v_expires));

  return jsonb_build_object('code', v_code, 'expires_at', v_expires);
end;
$$;

revoke all on function public.rpc_create_pairing_code_v1(uuid, integer) from public, anon;
grant execute on function public.rpc_create_pairing_code_v1(uuid, integer) to authenticated;

-- ---------------------------------------------------------------------------
-- Device enrollment: the device is already signed in anonymously
-- ---------------------------------------------------------------------------
create or replace function public.rpc_enroll_device_v1(
  p_code text,
  p_nickname text,
  p_public_key_pem text,
  p_key_fingerprint text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_session public.enrollment_sessions;
  v_device uuid;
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

  if exists (select 1 from public.devices where user_id = v_user) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this account is already bound to a device';
  end if;

  insert into public.devices (
    family_id, user_id, nickname, public_key_pem, key_fingerprint,
    enrollment_state, policy_state
  ) values (
    v_session.family_id, v_user, v_nickname, p_public_key_pem, p_key_fingerprint,
    'active', 'none'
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
    'enrollment_state', 'active');
end;
$$;

revoke all on function public.rpc_enroll_device_v1(text, text, text, text) from public, anon;
grant execute on function public.rpc_enroll_device_v1(text, text, text, text) to authenticated;

-- ---------------------------------------------------------------------------
-- Token tables are reachable only through these functions
-- ---------------------------------------------------------------------------
revoke all on public.enrollment_sessions from anon, authenticated;
revoke all on public.family_invites from anon, authenticated;
