-- S0-4A4 hardening: parent-authenticated recovery, auditable refusals, preservation.
--
-- KB-S0-4A4 shipped the first existing-device recovery
-- (20261213010000_s0_4a4_existing_device_recovery.sql, alphabet unified in
-- 20261218120000). It was a good flow but not yet an accountable one. This migration
-- closes the gaps without changing what recovery *is*:
--
--   * Issuance refuses anything but a signed-in, non-anonymous parent session:
--     `auth.role()` must say authenticated and the account must not be anonymous. Every
--     entry point is explicitly closed to PUBLIC, anon AND service_role -- the last one
--     by name, because "no service-role credential may reach it" is a requirement, not
--     an accident of role membership.
--   * One live code per device is a unique partial index, not a promise the RPC keeps.
--     Expired codes are revoked (and audited) before a new one is minted.
--   * Reuse, revocation, supersession and expiry are separate named audit events, each
--     carrying the recovery row's id and a reason.
--   * A *refused* code is audited with its family, device, code id and reason. That is
--     only possible on a path that RETURNS the refusal instead of raising it: a raised
--     exception rolls its own audit row back with everything else in the transaction.
--     `rpc_consume_device_recovery_v2` is that path. `rpc_consume_device_recovery_v1`
--     stays exactly as it was for phones that still call it.
--
-- Nothing here deletes or replaces a device row, and nothing here writes a policy, a
-- policy revision or an acknowledgement. Recovery re-binds session and key material on
-- the row that already exists; transfer/reset remains the separate, explicitly
-- co-signed `reset_device` command, which clears the *phone's* local state and leaves
-- the server row in place.

-- ---------------------------------------------------------------------------
-- 1. The code store learns how it ended
-- ---------------------------------------------------------------------------
alter table public.device_recovery_authorizations
  add column if not exists revoked_reason text,
  add column if not exists revoked_by uuid references public.users(id),
  add column if not exists reused_count integer not null default 0,
  add column if not exists last_reused_at timestamptz;

comment on column public.device_recovery_authorizations.revoked_reason is
  'Why this code stopped working: superseded | expired | parent-revoked | <free text>. '
  'NULL while it is live.';
comment on column public.device_recovery_authorizations.reused_count is
  'How many times a parent was shown this same code again instead of a new one.';

-- Existing duplicate live codes (there should be none: replacement revokes first) are
-- collapsed to the newest, so the index below can be created on a deployed database.
with ranked as (
  select id,
         row_number() over (partition by device_id order by created_at desc, id desc) as rn
  from public.device_recovery_authorizations
  where consumed_at is null and revoked_at is null
)
update public.device_recovery_authorizations a
   set revoked_at = now(), revoked_reason = 'superseded'
  from ranked r
 where r.id = a.id and r.rn > 1;

-- One live code per device. A live code is one nobody consumed and nobody revoked;
-- expired-but-open rows are revoked by the issuance RPC before it inserts.
create unique index if not exists device_recovery_authorizations_one_open
  on public.device_recovery_authorizations (device_id)
  where consumed_at is null and revoked_at is null;

-- ---------------------------------------------------------------------------
-- 2. Issuance: parent session only, reuse and supersession audited, TTL returned
-- ---------------------------------------------------------------------------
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
  v_user uuid := auth.uid();
  v_device public.devices;
  v_existing public.device_recovery_authorizations;
  v_expired record;
  v_code text;
  v_expires timestamptz;
  v_id uuid;
  v_old_id uuid;
begin
  -- The session, before the family: a service-role credential or an anonymous device
  -- session is refused even if its `sub` happens to be a member of the family.
  if v_user is null or coalesce(auth.role(), '') <> 'authenticated' then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED',
      detail = 'a recovery code is issued by a signed-in parent session';
  end if;
  if public.pd_is_anonymous() or public.pd_user_is_anonymous(v_user) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'an anonymous device session cannot issue recovery codes';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_minutes not between 5 and 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'minutes must be between 5 and 60';
  end if;

  -- The exact row, by id and family, under a lock: this serialises two parents pressing
  -- the button at once, so the "one live code" index is never the thing that decides.
  select * into v_device from public.devices where id = p_device for update;
  if not found or v_device.family_id <> p_family then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_device.enrollment_state in ('wiped', 'revoked') then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'a revoked or wiped device is re-paired deliberately, not recovered';
  end if;

  -- Expired codes are still "open" rows; retire them (with an audit entry each) before
  -- asking for a live one, so the partial unique index can hold.
  for v_expired in
    select id, expires_at
    from public.device_recovery_authorizations
    where device_id = p_device
      and consumed_at is null
      and revoked_at is null
      and expires_at <= now()
    for update
  loop
    update public.device_recovery_authorizations
       set revoked_at = now(), revoked_reason = 'expired', revoked_by = v_user
     where id = v_expired.id;
    perform public.append_audit(
      p_family, 'user', v_user, 'REVOKE_DEVICE_RECOVERY_CODE', 'device', p_device,
      jsonb_build_object('recovery_id', v_expired.id, 'reason', 'expired',
                         'expired_at', v_expired.expires_at));
  end loop;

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
    update public.device_recovery_authorizations
       set reused_count = reused_count + 1, last_reused_at = now()
     where id = v_existing.id;

    perform public.append_audit(
      p_family, 'user', v_user, 'REUSE_DEVICE_RECOVERY_CODE', 'device', p_device,
      jsonb_build_object('recovery_id', v_existing.id, 'expires_at', v_existing.expires_at,
                         'seconds_remaining',
                         greatest(0, extract(epoch from (v_existing.expires_at - now()))::int)));

    return jsonb_build_object(
      'code', extensions.pgp_sym_decrypt(v_existing.code_ciphertext,
                                        public.pd_host_secret('recovery_code_key')),
      'recovery_id', v_existing.id,
      'expires_at', v_existing.expires_at,
      'seconds_remaining',
        greatest(0, extract(epoch from (v_existing.expires_at - now()))::int),
      'family_id', p_family,
      'device_id', p_device,
      'model', v_device.model,
      'nickname', v_device.nickname,
      'reused', true);
  end if;

  if found then
    v_old_id := v_existing.id;
    update public.device_recovery_authorizations
       set revoked_at = now(), revoked_reason = 'superseded', revoked_by = v_user
     where id = v_existing.id;
    perform public.append_audit(
      p_family, 'user', v_user, 'REVOKE_DEVICE_RECOVERY_CODE', 'device', p_device,
      jsonb_build_object('recovery_id', v_existing.id, 'reason', 'superseded'));
  end if;

  v_code := public.pd_secure_code(8);
  v_expires := now() + make_interval(mins => p_minutes);
  insert into public.device_recovery_authorizations (
    family_id, device_id, code_hash, code_ciphertext, created_by, expires_at
  ) values (
    p_family, p_device, encode(extensions.digest(v_code, 'sha256'), 'hex'),
    extensions.pgp_sym_encrypt(v_code, public.pd_host_secret('recovery_code_key'),
                               'cipher-algo=aes256'),
    v_user, v_expires
  ) returning id into v_id;

  if v_old_id is not null then
    update public.device_recovery_authorizations
       set superseded_by = v_id
     where id = v_old_id;
  end if;

  perform public.append_audit(
    p_family, 'user', v_user, 'CREATE_DEVICE_RECOVERY_CODE', 'device', p_device,
    jsonb_build_object('recovery_id', v_id, 'expires_at', v_expires,
                       'minutes', p_minutes, 'replaced', v_old_id));

  return jsonb_build_object(
    'code', v_code,
    'recovery_id', v_id,
    'expires_at', v_expires,
    'seconds_remaining', p_minutes * 60,
    'family_id', p_family,
    'device_id', p_device,
    'model', v_device.model,
    'nickname', v_device.nickname,
    'reused', false);
end;
$$;

revoke all on function public.rpc_create_device_recovery_code_v1(uuid, uuid, integer, boolean)
  from public, anon, authenticated, service_role;
grant execute on function public.rpc_create_device_recovery_code_v1(uuid, uuid, integer, boolean)
  to authenticated;

comment on function public.rpc_create_device_recovery_code_v1(uuid, uuid, integer, boolean) is
  'Issues or re-displays one device-bound recovery code. Parent session only (never '
  'service_role, never an anonymous device session). Reuse returns the same code with '
  'seconds_remaining; p_replace revokes and supersedes the previous code first.';

-- ---------------------------------------------------------------------------
-- 3. An explicit revoke/supersede that does not also mint
-- ---------------------------------------------------------------------------
create or replace function public.rpc_revoke_device_recovery_code_v1(
  p_family uuid,
  p_device uuid,
  p_reason text default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := auth.uid();
  v_device public.devices;
  v_row record;
  v_ids uuid[] := '{}';
  v_reason text := left(coalesce(nullif(btrim(p_reason), ''), 'parent-revoked'), 120);
begin
  if v_user is null or coalesce(auth.role(), '') <> 'authenticated' then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;
  if public.pd_is_anonymous() or public.pd_user_is_anonymous(v_user) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select * into v_device from public.devices where id = p_device for update;
  if not found or v_device.family_id <> p_family then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  for v_row in
    select id from public.device_recovery_authorizations
    where device_id = p_device
      and consumed_at is null
      and revoked_at is null
    for update
  loop
    update public.device_recovery_authorizations
       set revoked_at = now(), revoked_reason = v_reason, revoked_by = v_user
     where id = v_row.id;
    v_ids := v_ids || v_row.id;
    perform public.append_audit(
      p_family, 'user', v_user, 'REVOKE_DEVICE_RECOVERY_CODE', 'device', p_device,
      jsonb_build_object('recovery_id', v_row.id, 'reason', v_reason));
  end loop;

  return jsonb_build_object(
    'device_id', p_device,
    'family_id', p_family,
    'revoked', cardinality(v_ids),
    'recovery_ids', to_jsonb(v_ids));
end;
$$;

revoke all on function public.rpc_revoke_device_recovery_code_v1(uuid, uuid, text)
  from public, anon, authenticated, service_role;
grant execute on function public.rpc_revoke_device_recovery_code_v1(uuid, uuid, text)
  to authenticated;

comment on function public.rpc_revoke_device_recovery_code_v1(uuid, uuid, text) is
  'Revokes every live recovery code for one device without issuing another. Parent '
  'session only; each revoked code is one REVOKE_DEVICE_RECOVERY_CODE audit entry.';

-- ---------------------------------------------------------------------------
-- 4. Consumption that can say "no" and still be remembered
-- ---------------------------------------------------------------------------
-- A refusal that raises cannot be audited: the exception rolls the audit entry back
-- with the rest of the transaction. So the v2 entry point returns an envelope and commits
-- the refusal's audit entry:
--
--   success  {ok: true, recovered: true, device_id, family_id, family_name,
--             enrollment_state, policy_state, policy_revision, recovery_id}
--   refusal  {ok: false, code, reason}
--
-- `code` is a stable machine token (the portal and the phone switch on it); `reason` is a
-- sentence for a human. The device row is never deleted or replaced, and no policy,
-- revision or acknowledgement is read for update or written.
create or replace function public.rpc_consume_device_recovery_v2(
  p_code text,
  p_nickname text,
  p_public_key_pem text,
  p_key_fingerprint text,
  p_install_id text
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_caller uuid := auth.uid();
  v_nickname text := btrim(coalesce(p_nickname, ''));
  v_install text := btrim(coalesce(p_install_id, ''));
  v_hash text;
  v_auth public.device_recovery_authorizations;
  v_device public.devices;
  v_reason text;
  v_code text;
begin
  -- No family is known yet, so this refusal cannot be attributed in an audit chain.
  if v_caller is null or coalesce(auth.role(), '') <> 'authenticated' then
    return jsonb_build_object('ok', false, 'code', 'UNAUTHENTICATED',
      'reason', 'an authenticated session is required');
  end if;

  if btrim(coalesce(p_code, '')) = '' then
    return jsonb_build_object('ok', false, 'code', 'VALIDATION_FAILED',
      'reason', 'a recovery code is required');
  end if;

  v_hash := encode(extensions.digest(upper(btrim(p_code)), 'sha256'), 'hex');

  -- One statement: lock the code row (or find nothing). A second caller waits here and
  -- then observes the first one's committed state instead of racing it.
  select * into v_auth
    from public.device_recovery_authorizations
   where code_hash = v_hash
   for update;
  if not found then
    -- Nothing to attribute: no family, no device, no code id exists for this hash.
    return jsonb_build_object('ok', false, 'code', 'UNKNOWN_CODE',
      'reason', 'that code was never issued, or it has already been replaced');
  end if;

  if length(v_nickname) not between 1 and 60
     or p_public_key_pem is null or length(p_public_key_pem) < 32
     or p_public_key_pem not like '-----BEGIN PUBLIC KEY-----%'
     or p_key_fingerprint is null or length(p_key_fingerprint) < 16
     or length(v_install) < 8 then
    v_reason := 'invalid_request';
  elsif v_auth.revoked_at is not null then
    v_reason := case when v_auth.superseded_by is not null then 'superseded' else 'revoked' end;
  elsif v_auth.consumed_at is not null then
    v_reason := 'consumed';
  elsif v_auth.expires_at <= now() then
    v_reason := 'expired';
  else
    select * into v_device from public.devices where id = v_auth.device_id for update;
    if not found or v_device.family_id <> v_auth.family_id then
      v_reason := 'device_missing';
    elsif v_device.install_id is null then
      v_reason := 'install_id_missing';
    elsif v_device.install_id is distinct from v_install then
      -- The identifier is continuity evidence, never an adoption selector. Name the
      -- most specific fact about the identifier that was presented.
      if exists (select 1 from public.devices d
                  where d.install_id = v_install
                    and d.id <> v_device.id
                    and d.family_id <> v_device.family_id) then
        v_reason := 'cross_family_install_id';
      elsif exists (select 1 from public.devices d
                     where d.install_id = v_install and d.id <> v_device.id) then
        v_reason := 'ambiguous_install_id';
      else
        v_reason := 'install_id_mismatch';
      end if;
    elsif exists (select 1 from public.devices d
                   where d.install_id = v_install and d.id <> v_device.id) then
      v_reason := 'ambiguous_install_id';
    elsif exists (select 1 from public.devices d
                   where d.family_id = v_device.family_id
                     and d.key_fingerprint = p_key_fingerprint
                     and d.id <> v_device.id) then
      v_reason := 'key_conflict';
    elsif exists (select 1 from public.devices d
                   where d.user_id = v_caller and d.id <> v_device.id) then
      -- `devices.user_id` is unique: re-binding would raise a raw 23505 after the code
      -- was already spent. Refuse first, and say why.
      v_reason := 'caller_already_bound';
    end if;
  end if;

  if v_reason is not null then
    v_code := upper(v_reason);
    -- The refusal is the interesting half of a recovery attempt, so it is in the
    -- family's chain with the code it named -- not only the successes.
    perform public.append_audit(
      v_auth.family_id, 'device', v_caller, 'RECOVER_DEVICE_REJECTED', 'device',
      v_auth.device_id,
      jsonb_build_object('recovery_id', v_auth.id, 'reason', v_reason,
                         'install_id', nullif(v_install, '')));
    return jsonb_build_object('ok', false, 'code', v_code, 'reason', v_reason);
  end if;

  -- Re-bind the session/key material on the existing row. Deliberately absent from this
  -- UPDATE: family_id, id, install_id, policy_state, last_policy_revision, child_profile_id.
  update public.devices
     set user_id = v_caller,
         nickname = v_nickname,
         nickname_set_by = 'child',
         public_key_pem = p_public_key_pem,
         key_fingerprint = p_key_fingerprint,
         enrollment_state = 'active',
         revoked_at = null,
         revoked_by = null
   where id = v_device.id;

  update public.device_recovery_authorizations
     set consumed_at = now(), consumed_by = v_caller
   where id = v_auth.id;

  perform public.append_audit(
    v_auth.family_id, 'device', v_caller, 'RECOVER_DEVICE', 'device', v_device.id,
    jsonb_build_object('recovery_id', v_auth.id, 'install_id', v_install));

  return jsonb_build_object(
    'ok', true,
    'recovered', true,
    'device_id', v_device.id,
    'family_id', v_device.family_id,
    'family_name', (select f.name from public.families f where f.id = v_device.family_id),
    'enrollment_state', 'active',
    'policy_state', v_device.policy_state,
    'policy_revision', v_device.last_policy_revision,
    'recovery_id', v_auth.id);
end;
$$;

revoke all on function public.rpc_consume_device_recovery_v2(text, text, text, text, text)
  from public, anon, authenticated, service_role;
grant execute on function public.rpc_consume_device_recovery_v2(text, text, text, text, text)
  to authenticated;

comment on function public.rpc_consume_device_recovery_v2(text, text, text, text, text) is
  'Consumes one device-bound recovery code and re-binds the caller to that exact device. '
  'Returns {ok:false, code, reason} instead of raising so refusals can be audited; the '
  'device row, its policy, policy history and acknowledgements are preserved.';

notify pgrst, 'reload schema';
