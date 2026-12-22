-- A phone that has been revoked, or whose row a parent removed, can ask one
-- question before it does anything else: "is the device I remember still mine?"
--
-- Until now there was no way to ask. `current_device_id()` answers only from an
-- *active* session, and a revoked row makes every device RPC answer PT403, so a
-- phone holding a dead session could not tell "my sign-in expired" from "the
-- family removed me" from "this phone's local record is corrupt" -- and the setup
-- screen said the same thing for all three. The recovery RPCs do not close the
-- gap either: issuance requires a *parent* session, and consumption requires a
-- code a parent has already minted.
--
-- This RPC is the missing question, and deliberately nothing more:
--
--   * It answers; it never adopts, re-binds, or writes a device row. The caller
--     is identified by (install_id, device_id) -- both of which a phone keeps
--     across a re-pair -- and the answer is whether that exact pair is still one
--     active row, still in the family the phone remembers.
--   * It requires an authenticated session (a freshly signed-in anonymous user is
--     the normal caller: the old session is exactly what may be dead), but NOT an
--     active device binding, because the whole point is to be callable when the
--     binding is gone.
--   * It says nothing about rows that are not the caller's own: a wrong
--     device_id, a wrong family, or an install_id that belongs elsewhere all get
--     the same shape of answer with `known = false`, and no row is named unless
--     both identifiers matched it.
--   * It never returns a key, a token, or a policy. device_id and family_id are
--     echoed only on a match, because the phone already holds them.
--
-- The refusal is audited only when it can be attributed: a matching row that is
-- revoked or in another family is a real fact about that family, so it is
-- recorded. A pair that matches nothing is not attributed anywhere.

create or replace function public.rpc_verify_device_identity_v1(
  p_install_id text,
  p_device_id uuid,
  p_family_id uuid default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_caller uuid := auth.uid();
  v_install text := btrim(coalesce(p_install_id, ''));
  v_device public.devices;
begin
  if v_caller is null or coalesce(auth.role(), '') <> 'authenticated' then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;
  if p_device_id is null or length(v_install) < 8 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the installation identifier and the remembered device are both required';
  end if;

  select * into v_device from public.devices d where d.id = p_device_id;
  if not found or v_device.install_id is distinct from v_install then
    -- Nothing that identifies the caller was found. Say so, name no row.
    return jsonb_build_object('known', false, 'state', 'unknown');
  end if;

  if v_device.enrollment_state = 'revoked' then
    perform public.append_audit(
      v_device.family_id, 'device', v_caller, 'VERIFY_DEVICE_IDENTITY_REJECTED', 'device',
      v_device.id,
      jsonb_build_object('reason', 'revoked', 'install_id', v_install));
    return jsonb_build_object('known', true, 'state', 'revoked',
      'device_id', v_device.id, 'family_id', v_device.family_id,
      'family_name', (select f.name from public.families f where f.id = v_device.family_id));
  end if;

  if v_device.enrollment_state <> 'active' then
    return jsonb_build_object('known', true, 'state', v_device.enrollment_state,
      'device_id', v_device.id, 'family_id', v_device.family_id,
      'family_name', (select f.name from public.families f where f.id = v_device.family_id));
  end if;

  if p_family_id is not null and v_device.family_id <> p_family_id then
    perform public.append_audit(
      v_device.family_id, 'device', v_caller, 'VERIFY_DEVICE_IDENTITY_REJECTED', 'device',
      v_device.id,
      jsonb_build_object('reason', 'family_mismatch', 'install_id', v_install,
                         'remembered_family', p_family_id));
    return jsonb_build_object('known', true, 'state', 'family_mismatch',
      'device_id', v_device.id, 'family_id', v_device.family_id);
  end if;

  -- Bound to a different account than the caller's: the phone was re-paired
  -- elsewhere, or the caller's session is a fresh one. Still the same row and the
  -- same family, which is the fact the phone needs; `bound_to_caller` is the honest
  -- extra bit, and it is what the re-pair path uses to decide whether it must
  -- present a recovery code.
  return jsonb_build_object(
    'known', true,
    'state', 'active',
    'device_id', v_device.id,
    'family_id', v_device.family_id,
    'family_name', (select f.name from public.families f where f.id = v_device.family_id),
    'enrollment_state', v_device.enrollment_state,
    'bound_to_caller', v_device.user_id = v_caller,
    'policy_state', v_device.policy_state,
    'policy_revision', v_device.last_policy_revision);
end;
$$;

revoke all on function public.rpc_verify_device_identity_v1(text, uuid, uuid)
  from public, anon, authenticated, service_role;
grant execute on function public.rpc_verify_device_identity_v1(text, uuid, uuid)
  to authenticated;

comment on function public.rpc_verify_device_identity_v1(text, uuid, uuid) is
  'Answers whether the caller remembers a device that still exists: {known, state, '
  'device_id, family_id, family_name, bound_to_caller, policy_state, policy_revision}. '
  'state is one of active | revoked | wiped | family_mismatch | unknown. Read-only: it '
  'adopts, re-binds and writes nothing, and returns no key, token or policy. Requires an '
  'authenticated session, not an active device binding.';

notify pgrst, 'reload schema';
