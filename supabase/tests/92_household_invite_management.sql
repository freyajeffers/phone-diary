-- Household invite management RPCs: rpc_list_invites_v1 and rpc_revoke_invite_v1
begin;
select plan(8);

-- Seed owner, viewer, and family
insert into auth.users (id, email, email_confirmed_at)
values
  ('11111111-1111-4111-8111-000000000001', 'owner-inv@example.com', now()),
  ('11111111-1111-4111-8111-000000000002', 'viewer-inv@example.com', now()),
  ('11111111-1111-4111-8111-000000000003', 'joiner-inv@example.com', now())
on conflict (id) do nothing;

select set_config('request.jwt.claims', json_build_object(
  'sub', '11111111-1111-4111-8111-000000000001',
  'role', 'authenticated',
  'email', 'owner-inv@example.com'
)::text, true);
set local role authenticated;

-- Create family and invite a viewer + a parent
do $$
declare
  v_fam jsonb;
  v_fam_id uuid;
  v_viewer_inv jsonb;
  v_parent_inv jsonb;
begin
  v_fam := public.rpc_create_family_v1('Invite Test Family');
  v_fam_id := (v_fam ->> 'family_id')::uuid;
  perform set_config('pd.test_fam_id', v_fam_id::text, true);

  v_viewer_inv := public.rpc_create_invite_v1(v_fam_id, 'viewer', 'viewer-inv@example.com');
  perform set_config('pd.test_viewer_token', v_viewer_inv ->> 'token', true);

  v_parent_inv := public.rpc_create_invite_v1(v_fam_id, 'parent', 'joiner-inv@example.com');
  perform set_config('pd.test_parent_inv_id', v_parent_inv ->> 'invite_id', true);
  perform set_config('pd.test_parent_token', v_parent_inv ->> 'token', true);
end $$;

-- 1. Owner lists non-accepted invites
select is(
  jsonb_array_length(public.rpc_list_invites_v1(current_setting('pd.test_fam_id')::uuid) -> 'invites'),
  2,
  'rpc_list_invites_v1 returns both non-accepted invites'
);

-- 2. Listed invites never expose token_hash or token
select is(
  (public.rpc_list_invites_v1(current_setting('pd.test_fam_id')::uuid) -> 'invites' -> 0) ? 'token_hash',
  false,
  'rpc_list_invites_v1 never returns token_hash'
);

select is(
  (public.rpc_list_invites_v1(current_setting('pd.test_fam_id')::uuid) -> 'invites' -> 0) ? 'token',
  false,
  'rpc_list_invites_v1 never returns plaintext token'
);

-- 3. Viewer accepts their invite, then cannot list or revoke invites
select set_config('request.jwt.claims', json_build_object(
  'sub', '11111111-1111-4111-8111-000000000002',
  'role', 'authenticated',
  'email', 'viewer-inv@example.com'
)::text, true);

select is(
  public.rpc_accept_invite_v1(current_setting('pd.test_viewer_token')) ->> 'role',
  'viewer',
  'viewer invite accepted'
);

select throws_ok(
  $$select public.rpc_list_invites_v1(current_setting('pd.test_fam_id')::uuid)$$,
  'PT403',
  null,
  'viewer cannot list household invites'
);

-- 4. Owner revokes pending parent invite
select set_config('request.jwt.claims', json_build_object(
  'sub', '11111111-1111-4111-8111-000000000001',
  'role', 'authenticated',
  'email', 'owner-inv@example.com'
)::text, true);

select is(
  (public.rpc_revoke_invite_v1(
    current_setting('pd.test_fam_id')::uuid,
    current_setting('pd.test_parent_inv_id')::uuid
  ) ->> 'changed')::boolean,
  true,
  'owner revokes pending invite'
);

-- 5. Audit entry recorded for REVOKE_INVITE
reset role;
select is(
  (select count(*)::integer from public.audit_log
   where family_id = current_setting('pd.test_fam_id')::uuid
     and action = 'REVOKE_INVITE'
     and target_type = 'invite'
     and target_id = current_setting('pd.test_parent_inv_id')::uuid),
  1,
  'REVOKE_INVITE audit entry written'
);

-- 6. Accepting the revoked invite token fails with PT410
set local role authenticated;
select set_config('request.jwt.claims', json_build_object(
  'sub', '11111111-1111-4111-8111-000000000003',
  'role', 'authenticated',
  'email', 'joiner-inv@example.com'
)::text, true);

select throws_ok(
  $$select public.rpc_accept_invite_v1(current_setting('pd.test_parent_token'))$$,
  'PT410',
  null,
  'rpc_accept_invite_v1 rejects revoked invite token'
);

select * from finish();
rollback;
