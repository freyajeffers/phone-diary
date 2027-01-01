-- Household co-parent invite management RPCs:
--   * rpc_list_invites_v1: list non-accepted invites for a family without exposing token hashes
--   * rpc_revoke_invite_v1: mark an active invite revoked and record an audit entry

begin;

-- ---------------------------------------------------------------------------
-- 1. rpc_list_invites_v1 — list non-accepted invites for owner/parent
-- ---------------------------------------------------------------------------
create or replace function public.rpc_list_invites_v1(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_invites jsonb;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select coalesce(
           jsonb_agg(
             jsonb_build_object(
               'id', i.id,
               'role', i.role,
               'email', i.email,
               'created_at', i.created_at,
               'expires_at', i.expires_at,
               'revoked_at', i.revoked_at
             )
             order by i.created_at desc
           ),
           '[]'::jsonb
         )
    into v_invites
  from public.family_invites i
  where i.family_id = p_family
    and i.accepted_at is null;

  return jsonb_build_object('invites', v_invites);
end;
$function$;

revoke all on function public.rpc_list_invites_v1(uuid) from public, anon;
grant execute on function public.rpc_list_invites_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 2. rpc_revoke_invite_v1 — revoke an unaccepted invite with audit entry
-- ---------------------------------------------------------------------------
create or replace function public.rpc_revoke_invite_v1(
  p_family uuid,
  p_invite uuid
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_actor uuid;
  v_invite public.family_invites;
  v_now timestamptz;
begin
  v_actor := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select * into v_invite
  from public.family_invites
  where id = p_invite
    and family_id = p_family
  for update;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_invite.accepted_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'invite has already been accepted';
  end if;

  if v_invite.revoked_at is not null then
    return jsonb_build_object(
      'invite_id', v_invite.id,
      'revoked_at', v_invite.revoked_at,
      'changed', false
    );
  end if;

  v_now := now();
  update public.family_invites
     set revoked_at = v_now
   where id = v_invite.id;

  perform public.append_audit(
    p_family, 'user', v_actor, 'REVOKE_INVITE', 'invite', v_invite.id,
    jsonb_build_object('role', v_invite.role, 'revoked_at', v_now)
  );

  return jsonb_build_object(
    'invite_id', v_invite.id,
    'revoked_at', v_now,
    'changed', true
  );
end;
$function$;

revoke all on function public.rpc_revoke_invite_v1(uuid, uuid) from public, anon;
grant execute on function public.rpc_revoke_invite_v1(uuid, uuid) to authenticated;

commit;
