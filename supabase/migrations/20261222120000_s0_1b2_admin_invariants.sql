-- S0-1B2 (continued) — the three admin invariants, enforced where they can actually fail.
--
--   1. A break-glass seed is write-once. The previous round locked the *update* path
--      (`pd_guard_breakglass_seed` on `before update`), which left the cheapest rewrite of
--      all open: `delete` the row and `insert` a fresh one, or `truncate` the table. Both
--      succeeded on the live schema. The row now refuses delete and truncate as well, and a
--      seed is revocable only through the explicit `revoked_at` column, which keeps the
--      ciphertext (and the paper copy's fingerprint) readable in the audit trail instead of
--      erasing the evidence that a seed ever existed.
--
--   2. An `unenroll` authorization is 2-of-2. `pd_take_two_of_two` trusted `state =
--      'approved'`, and nothing constrained that column: one approval row plus a manual
--      `update ... set state = 'approved'` was enough (proven on the live schema). The take
--      now also requires two *distinct approver rows* whose fingerprints are active custody
--      keys of the household: one person holding two keys, or two rows carrying one key,
--      is one signature and is refused.
--
--   3. The last owner cannot be removed. `pd_guard_last_owner` covered UPDATE and DELETE
--      but was an ORIGIN trigger, so under `session_replication_role = replica` a demotion
--      of the only owner committed and left the household with none; the same row could
--      also be moved to another family by an UPDATE of `family_id`, which the guard read as
--      `new.family_id`. It is now ENABLE ALWAYS and compares both sides of the row.
--
-- The pgTAP coverage for all three lives in 63e (the sweep suite this card is a part of);
-- this file only enforces.

begin;

-- ---------------------------------------------------------------------------
-- 1. Break-glass: write once, revoke explicitly, never delete or truncate
-- ---------------------------------------------------------------------------
alter table public.device_breakglass_keys
  add column if not exists revoked_at timestamptz,
  add column if not exists revoked_reason text;

comment on column public.device_breakglass_keys.revoked_at is
  'Set when the seed stops being usable. The seed row is never deleted: a revocation is a mark, so the paper copy can still be matched to its fingerprint.';
comment on column public.device_breakglass_keys.revoked_reason is
  'Why it was revoked (device_lost, keystore_reset, ...). Free text; never the seed.';

-- The guard's answer depends on the trigger event, and a row-level DELETE is only half of
-- "the row cannot go away": TRUNCATE is a statement-level event, so both triggers below
-- run the same function.
create or replace function public.pd_guard_breakglass_seed()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if tg_op = 'TRUNCATE' then
    raise exception using errcode = 'PT403', message = 'BREAKGLASS_SEED_LOCKED',
      detail = 'a break-glass seed is written once per enrollment and never truncated away';
  end if;

  if tg_op = 'DELETE' then
    -- A household being purged takes its devices with it; that cascade is the end of the
    -- household, authorised by the running deletion job, not a silent rewrite of a seed.
    if public.pd_purge_permitted(old.family_id) then
      return old;
    end if;
    raise exception using errcode = 'PT403', message = 'BREAKGLASS_SEED_LOCKED',
      detail = 'a break-glass seed is written once per enrollment; revoke it with revoked_at';
  end if;

  -- UPDATE. A revocation is the one allowed change, and it never touches the material.
  if new.revoked_at is not null and old.revoked_at is null then
    if (new.seed_ciphertext, new.key_fingerprint, new.device_id, new.family_id)
         is distinct from (old.seed_ciphertext, old.key_fingerprint, old.device_id, old.family_id) then
      raise exception using errcode = 'PT403', message = 'BREAKGLASS_SEED_LOCKED',
        detail = 'revoking a seed does not rewrite it';
    end if;
    return new;
  end if;

  if old.revoked_at is not null then
    raise exception using errcode = 'PT403', message = 'BREAKGLASS_SEED_LOCKED',
      detail = 'a revoked break-glass seed stays revoked';
  end if;

  if coalesce(current_setting('app.breakglass_seed_rotation', true), '') <> 'on' then
    raise exception using errcode = 'PT403', message = 'BREAKGLASS_SEED_LOCKED',
      detail = 'a break-glass seed is written once per enrollment';
  end if;
  return new;
end;
$$;

revoke all on function public.pd_guard_breakglass_seed() from public, anon, authenticated;

drop trigger if exists device_breakglass_keys_write_once on public.device_breakglass_keys;
create trigger device_breakglass_keys_write_once
  before update or delete on public.device_breakglass_keys
  for each row execute function public.pd_guard_breakglass_seed();

drop trigger if exists device_breakglass_keys_no_truncate on public.device_breakglass_keys;
create trigger device_breakglass_keys_no_truncate
  before truncate on public.device_breakglass_keys
  for each statement execute function public.pd_guard_breakglass_seed();

alter table public.device_breakglass_keys
  enable always trigger device_breakglass_keys_write_once;

alter table public.device_breakglass_keys
  enable always trigger device_breakglass_keys_no_truncate;

-- Revocation is a product action, so it gets a product door rather than an owner-only
-- update: the household's parent may retire a lost phone's seed, and the change is audited.
create or replace function public.rpc_revoke_breakglass_seed_v1(
  p_device uuid,
  p_reason text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_family uuid;
  v_row public.device_breakglass_keys;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_family, array['owner', 'parent']);

  select * into v_row from public.device_breakglass_keys k
  where k.device_id = p_device for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'BREAKGLASS_NOT_SET_UP';
  end if;
  if v_row.revoked_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this break-glass seed is already revoked';
  end if;

  update public.device_breakglass_keys
     set revoked_at = now(),
         revoked_reason = nullif(btrim(coalesce(p_reason, '')), '')
   where device_id = p_device;

  perform public.append_audit(
    v_family, 'user', v_actor, 'BREAKGLASS_SEED_REVOKED', 'device', p_device,
    jsonb_build_object('reason', nullif(btrim(coalesce(p_reason, '')), '')));

  return jsonb_build_object('device_id', p_device, 'revoked', true);
end;
$$;

revoke all on function public.rpc_revoke_breakglass_seed_v1(uuid, text) from public, anon;
grant execute on function public.rpc_revoke_breakglass_seed_v1(uuid, text) to authenticated;

-- A revoked seed derives no codes: the row is evidence now, not material. Rebuilt from the
-- live definition with only that refusal added.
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

  if v_scope = 'unenroll' then
    if v_device.enrollment_state <> 'active' then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'this phone is not enrolled; there is nothing for an unenroll code to open';
    end if;
    -- W12-02G / ADV-7: once a household is in split custody, the server must not be able to
    -- mint the code that removes management. The recovery identity for that step lives on
    -- the parent's offline Recovery Sheet; a host-only KEK plus a TOTP for `unenroll` would
    -- let VPS root bypass the 2-of-2 signature the rest of the offboarding requires.
    if public.pd_custody_enforced(v_device.family_id) then
      raise exception using errcode = 'PT403', message = 'SCOPE_RETIRED',
        detail = 'server-held unenroll codes are disabled under split custody; use the parent''s offline recovery key';
    end if;
    -- A single-parent household that is not latched keeps the per-scope two-of-two check.
    perform public.pd_require_two_of_two(v_device.family_id, 'unenroll', null, p_device);
  end if;

  select * into v_row from public.device_breakglass_keys k where k.device_id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'BREAKGLASS_NOT_SET_UP',
      detail = 'this phone has not registered a break-glass seed yet';
  end if;
  if v_row.revoked_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this break-glass seed has been revoked';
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
    jsonb_build_object('scope', v_scope, 'step', v_step, 'role', v_role,
                       'seed_fingerprint', v_row.key_fingerprint)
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

-- ---------------------------------------------------------------------------
-- 2. Unenroll: approved means two distinct custody keys, not a column
-- ---------------------------------------------------------------------------
create or replace function public.pd_take_two_of_two(
  p_family uuid,
  p_action text,
  p_target_user uuid default null,
  p_target_device uuid default null,
  p_target_fingerprint text default null
)
returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_id uuid;
begin
  select a.id into v_id
  from public.family_authorizations a
  where a.family_id = p_family
    and a.action = p_action
    and a.state = 'approved'
    and a.expires_at > now()
    and a.target_user is not distinct from p_target_user
    and a.target_device is not distinct from p_target_device
    and a.target_fingerprint is not distinct from p_target_fingerprint
    -- `approved` is a claim the row makes about itself. What it must rest on is two
    -- distinct people, each signing with an active custody key of this household; an
    -- authorization that only carries the column is not one, and is skipped rather than
    -- selected (so the non-raising form still returns NULL and each caller keeps its own
    -- refusal sentence).
    and (
      select count(distinct ap.user_id)
      from public.family_authorization_approvals ap
      join public.family_parent_keys k
        on k.family_id = ap.family_id
       and k.user_id = ap.user_id
       and k.key_fingerprint = ap.key_fingerprint
       and k.status = 'active'
      where ap.authorization_id = a.id
        and ap.family_id = a.family_id
    ) >= 2
    -- and two different keys: one key held by two people is one signature.
    and (
      select count(distinct ap.key_fingerprint)
      from public.family_authorization_approvals ap
      where ap.authorization_id = a.id
    ) >= 2
  order by a.approved_at
  limit 1
  for update;

  if v_id is null then
    return null;
  end if;

  update public.family_authorizations
     set state = 'consumed', consumed_at = now()
   where id = v_id;

  return v_id;
end;
$$;

revoke all on function public.pd_take_two_of_two(uuid, text, uuid, uuid, text)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 3. The last owner cannot be demoted, deleted, or moved away
-- ---------------------------------------------------------------------------
-- Rebuilt from the live definition with three changes:
--   * UPDATE compares the household the row is leaving (old.family_id), so moving the last
--     owner to another family is the same refusal as deleting it (previously the guard
--     looked at new.family_id and found the moved-to household's memberships);
--   * a statement that demotes every owner is refused on its last row (each row's guard
--     runs after the previous rows of the same statement have already changed), so the
--     whole statement rolls back instead of leaving the household empty;
--   * the trigger is ENABLE ALWAYS, so a replica-mode session cannot do it either.
create or replace function public.pd_guard_last_owner()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_old_family uuid := old.family_id;
  v_new_family uuid := case when tg_op = 'DELETE' then old.family_id else new.family_id end;
  v_was_owner boolean := old.role = 'owner' and old.status = 'active';
  v_is_owner boolean;
  v_remaining int;
begin
  perform pg_catalog.pg_advisory_xact_lock(
    pg_catalog.hashtextextended('pd_family_owner:' || v_old_family::text, 0));
  if v_new_family is distinct from v_old_family then
    perform pg_catalog.pg_advisory_xact_lock(
      pg_catalog.hashtextextended('pd_family_owner:' || v_new_family::text, 0));
  end if;

  if tg_op = 'DELETE' then
    -- A household being deleted takes its memberships with it, and that is the end of the
    -- household rather than a lockout. By the time this fires the `families` row is gone
    -- (the cascade runs after the parent delete), and a deletion job that is mid-flight is
    -- authorised the same way `guard_tenant_delete()` authorises its own deletes.
    if not exists (select 1 from public.families f where f.id = v_old_family)
       or public.pd_purge_permitted(v_old_family) then
      return old;
    end if;
    if not v_was_owner then
      return old;
    end if;
    if exists (
      select 1 from public.family_memberships m
      where m.family_id = v_old_family
        and m.id <> old.id
        and m.role = 'owner'
        and m.status = 'active'
    ) then
      return old;
    end if;
    raise exception using errcode = 'PT409', message = 'LAST_OWNER',
      detail = 'a family must keep one active owner';
  end if;

  -- UPDATE. Is this row still an active owner of the household it names afterwards?
  v_is_owner := new.role = 'owner' and new.status = 'active';

  if v_was_owner and v_is_owner and v_new_family = v_old_family then
    return new;
  end if;

  -- Either the row stopped being an owner, or it left the household. Both need a
  -- remaining owner in the household it left.
  if not v_was_owner then
    return new;
  end if;

  -- Row triggers fire in order within one statement, and each row is already changed when
  -- the next row's trigger runs: demoting two owners in one statement passes on the first
  -- row and raises here on the second, which rolls the statement back.
  select count(*) into v_remaining
  from public.family_memberships m
  where m.family_id = v_old_family
    and m.id <> old.id
    and m.role = 'owner'
    and m.status = 'active';

  if v_remaining > 0 then
    return new;
  end if;

  raise exception using errcode = 'PT409', message = 'LAST_OWNER',
    detail = 'a family must keep one active owner';
end;
$$;

drop trigger if exists family_memberships_last_owner on public.family_memberships;
create trigger family_memberships_last_owner
  before update or delete on public.family_memberships
  for each row execute function public.pd_guard_last_owner();

alter table public.family_memberships
  enable always trigger family_memberships_last_owner;

commit;
