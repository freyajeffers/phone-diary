-- S0-1 A2: serialize same-email claims and device identity swaps.
--
-- The sync readers take devices FOR SHARE through pd_require_active_device().  Claim and
-- re-enrolment therefore take the same device row FOR UPDATE before changing user_id,
-- family_id, install_id, or K_device fields.  Locks are acquired in stable device/family
-- order so concurrent claims cannot deadlock while transferring several rows.

create or replace function public.rpc_claim_same_email_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := auth.uid();
  v_email text;
  v_confirmed timestamptz;
  v_old uuid;
  v_moved int := 0;
  v_device uuid;
  v_family uuid;
  v_latched_family uuid;
begin
  if v_user is null or coalesce(auth.role(), '') <> 'authenticated' then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;
  if public.pd_is_anonymous() or public.pd_user_is_anonymous(v_user) then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED',
      detail = 'an anonymous account cannot claim another account';
  end if;

  select lower(u.email), u.email_confirmed_at into v_email, v_confirmed
  from auth.users u
  where u.id = v_user;
  if v_email is null or v_confirmed is null then
    return jsonb_build_object('linked', false, 'reason', 'unconfirmed');
  end if;

  -- Lock the selected source account before inspecting its household.  A second identical
  -- claim waits here and then observes the already-moved state instead of racing it.
  select u.id into v_old
  from auth.users u
  where lower(u.email) = v_email
    and u.id <> v_user
    and u.email_confirmed_at is not null
  order by u.created_at, u.id
  limit 1
  for update;

  if v_old is null then
    return jsonb_build_object('linked', false, 'reason', 'no-duplicate');
  end if;

  -- Lock every device owned by the source account before any identity write.  This is the
  -- writer side of the FOR SHARE contract used by sync and ingest.  The explicit second
  -- SELECT keeps the lock visible to static and catalog-level migration checks.
  for v_device in
    select d.id from public.devices d where d.user_id = v_old order by d.id
  loop
    perform 1 from public.devices d where d.id = v_device for update;
  end loop;

  -- Take family locks only after device locks, in UUID order.  This makes multi-device
  -- claims deterministic and avoids a family/device lock inversion with enrolment.
  for v_family in
    select x.family_id
    from (
      select m.family_id from public.family_memberships m where m.user_id = v_old
      union
      select f.id from public.families f where f.created_by = v_old
      union
      select d.family_id from public.devices d where d.user_id = v_old
    ) x
    order by x.family_id
  loop
    perform 1 from public.families f where f.id = v_family for update;
  end loop;

  if not exists (select 1 from public.family_memberships where user_id = v_old)
     and not exists (select 1 from public.families where created_by = v_old)
     and not exists (select 1 from public.devices where user_id = v_old) then
    return jsonb_build_object('linked', false, 'reason', 'nothing-to-claim');
  end if;

  -- A latched family consumes one previously approved, exact-target authorization.  The
  -- helper locks and marks that authorization consumed in this transaction.
  for v_family in
    select x.family_id
    from (
      select m.family_id from public.family_memberships m where m.user_id = v_old
      union
      select f.id from public.families f where f.created_by = v_old
      union
      select d.family_id from public.devices d where d.user_id = v_old
    ) x
    order by x.family_id
  loop
    if public.pd_family_latched(v_family)
       and public.pd_take_two_of_two(v_family, 'claim_same_email', v_user, null) is null then
      v_latched_family := v_family;
      exit;
    end if;
  end loop;

  if v_latched_family is not null then
    perform public.append_audit(
      v_latched_family, 'user', v_user, 'CLAIM_SAME_EMAIL', 'user', v_old,
      jsonb_build_object('outcome', 'refused', 'reason', 'second-parent-required'));
    return jsonb_build_object('linked', false, 'reason', 'second-parent-required');
  end if;

  for v_family in
    select x.family_id
    from (
      select m.family_id from public.family_memberships m where m.user_id = v_old
      union
      select f.id from public.families f where f.created_by = v_old
      union
      select d.family_id from public.devices d where d.user_id = v_old
    ) x
    order by x.family_id
  loop
    perform public.append_audit(
      v_family, 'user', v_user, 'CLAIM_SAME_EMAIL', 'user', v_old,
      jsonb_build_object('outcome', 'linked', 'email', v_email));
  end loop;

  with ins as (
    insert into public.family_memberships
      (family_id, user_id, role, status, invited_by, accepted_at)
    select m.family_id, v_user, m.role, m.status, m.invited_by, m.accepted_at
    from public.family_memberships m
    where m.user_id = v_old
      and not exists (
        select 1 from public.family_memberships c
        where c.family_id = m.family_id and c.user_id = v_user
      )
    returning 1
  )
  select count(*) into v_moved from ins;

  update public.families set created_by = v_user where created_by = v_old;
  update public.devices set user_id = v_user where user_id = v_old;
  delete from public.family_memberships where user_id = v_old;

  return jsonb_build_object('linked', true, 'moved', v_moved, 'from', v_old::text);
end;
$$;

comment on function public.rpc_claim_same_email_v1() is
  'Claims same-email household state under deterministic device and family row locks; '
  'anonymous callers and unconfirmed addresses are refused, and split custody requires 2-of-2.';

revoke all on function public.rpc_claim_same_email_v1() from public, anon;
grant execute on function public.rpc_claim_same_email_v1() to authenticated;

-- Keep the invite acceptance contract explicit: an invite is only accepted by a real,
-- authenticated account whose confirmed address matches an addressed invite.  Parent invite
-- issuance already calls pd_require_two_of_two(add_parent) before the invite is created;
-- acceptance never bypasses that gate by directly inserting an active parent membership.
create or replace function public.rpc_accept_invite_v1(p_token text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := auth.uid();
  v_invite public.family_invites;
  v_email text;
  v_confirmed timestamptz;
begin
  if v_user is null or coalesce(auth.role(), '') <> 'authenticated' then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;
  if public.pd_is_anonymous() or public.pd_user_is_anonymous(v_user) then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED',
      detail = 'sign in before accepting an invite';
  end if;
  perform public.ensure_user();

  if p_token is null or length(p_token) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'token required';
  end if;

  select * into v_invite
  from public.family_invites
  where token_hash = extensions.digest(p_token, 'sha256')
  for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_invite.revoked_at is not null or v_invite.expires_at <= now() then
    raise exception using errcode = 'PT410', message = 'EXPIRED';
  end if;
  if v_invite.accepted_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE';
  end if;

  select lower(coalesce(u.email, '')), u.email_confirmed_at
    into v_email, v_confirmed
  from auth.users u where u.id = v_user;

  if btrim(coalesce(v_invite.email, '')) <> ''
     and (v_confirmed is null or v_email <> lower(btrim(v_invite.email))) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this invite is addressed to a different email address';
  end if;

  if exists (select 1 from public.family_memberships
             where family_id = v_invite.family_id and user_id = v_user) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE';
  end if;

  insert into public.family_memberships (family_id, user_id, role, status, accepted_at)
  values (v_invite.family_id, v_user, v_invite.role, 'active', now());
  update public.family_invites set accepted_at = now() where id = v_invite.id;
  perform public.append_audit(
    v_invite.family_id, 'user', v_user, 'ACCEPT_INVITE', 'invite', v_invite.id,
    jsonb_build_object('role', v_invite.role));
  return jsonb_build_object('family_id', v_invite.family_id, 'role', v_invite.role);
end;
$$;

revoke all on function public.rpc_accept_invite_v1(text) from public, anon;
grant execute on function public.rpc_accept_invite_v1(text) to authenticated;

-- Normalize addresses written by the creator RPC without invalidating legacy blank invites.
alter table public.family_invites
  drop constraint if exists family_invites_email_normalized;
alter table public.family_invites
  add constraint family_invites_email_normalized
  check (email is null or email = lower(btrim(email)));
