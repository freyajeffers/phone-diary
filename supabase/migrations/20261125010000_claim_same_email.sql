-- One person, one account.
--
-- Supabase treats a magic-link account and a Google account as separate users unless it
-- links the identities, and whether it does depends on project settings a parent cannot
-- see. The result is the worst possible one: a parent signs in with Google "to make it
-- easier", lands on an empty portal, and concludes their diary is gone. The family is
-- still there — it is attached to the other user row.
--
-- This claims it back. Both addresses have to be confirmed, and the current account's own
-- email is the one matched, so the only thing a caller can claim is data that already
-- belongs to the address they just proved they own.

create or replace function public.rpc_claim_same_email_v1()
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid := auth.uid();
  v_email text;
  v_confirmed timestamptz;
  v_old uuid;
  v_moved int := 0;
begin
  if v_user is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  select lower(u.email), u.email_confirmed_at into v_email, v_confirmed
  from auth.users u where u.id = v_user;

  -- An unconfirmed address proves nothing, so nothing may be claimed with it.
  if v_email is null or v_confirmed is null then
    return jsonb_build_object('linked', false, 'reason', 'unconfirmed');
  end if;

  -- The oldest confirmed account with the same address, other than this one.
  select u.id into v_old
  from auth.users u
  where lower(u.email) = v_email
    and u.id <> v_user
    and u.email_confirmed_at is not null
  order by u.created_at
  limit 1;

  if v_old is null then
    return jsonb_build_object('linked', false, 'reason', 'no-duplicate');
  end if;

  -- Nothing left to move: report that, rather than "linked" on every later sign-in.
  if not exists (select 1 from public.family_memberships where user_id = v_old)
     and not exists (select 1 from public.families where created_by = v_old)
     and not exists (select 1 from public.devices where user_id = v_old) then
    return jsonb_build_object('linked', false, 'reason', 'nothing-to-claim');
  end if;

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

  -- Anything attributed to the old row follows the person who now owns the address.
  update public.families f set created_by = v_user where f.created_by = v_old;
  update public.devices d set user_id = v_user where d.user_id = v_old;

  delete from public.family_memberships where user_id = v_old;

  -- The old row is left in place, deliberately: it may still hold sessions, and deleting
  -- an auth user is not something a sign-in may do as a side effect.
  return jsonb_build_object('linked', true, 'moved', v_moved, 'from', v_old::text);
end;
$function$;

comment on function public.rpc_claim_same_email_v1() is
  'Moves a duplicate account''s family memberships to the caller when both accounts have '
  'the same confirmed email, so Google and magic-link sign-in land on one account.';

grant execute on function public.rpc_claim_same_email_v1() to authenticated;
