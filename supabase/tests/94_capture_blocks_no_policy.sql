-- 94 — The open capture-block window: no signed policy means the direct write still works;
-- the first signed revision turns the table into a projection that owns the list.
--
-- The transition this pins down is a state change, not a code path:
--
--   * no signed revision for the device  ->  app_capture_blocks is the only instruction
--     the phone has. A direct INSERT succeeds and leaves no provenance (there is nothing
--     signed to name), and a direct DELETE retires the row. The parent's RPCs work the
--     same way: rpc_block_app_v1 inserts, rpc_unblock_app_v1 deletes.
--   * a signed revision exists           ->  the table is a projection of it. An INSERT for
--     a package the newest signed revision does not list raises PT409 POLICY_NOT_SIGNED, and
--     a DELETE of a package that revision still raises PT403 POLICY_OWNS_CAPTURE_BLOCKS.
--     The row can only leave through a new policy revision that stops naming it, applied by
--     rpc_apply_capture_blocks_v1.
--
-- The direct writer in this suite is the table owner — the role the SECURITY DEFINER RPCs
-- run as. The parent's authenticated session has no INSERT/UPDATE/DELETE grant on the
-- table at all, so the RPCs are the only path from the portal; both are exercised here so
-- the window is covered the way the portal uses it, not just as superuser.
--
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
-- the suite switches to the authenticated role to drive the RPCs, and pgtap lives in
-- the extensions schema, so that role needs to reach it
grant usage on schema extensions to authenticated;
select extensions.plan(21);

-- ---------------------------------------------------------------------------
-- Fixtures: one household, two devices. d1 starts with no signed policy (the window
-- itself); d2 has one from the start (the steady state). The parent is the actor for the
-- RPC calls; the table owner is the actor for the direct writes.
-- ---------------------------------------------------------------------------

insert into auth.users (id, email, email_confirmed_at) values
  ('11111111-1111-1111-1111-111111111111', 'owner@example.test', now()),
  ('22222222-2222-2222-2222-222222222222', 'parent@example.test', now()),
  ('33333333-3333-3333-3333-333333333333', 'device@example.test', null),
  ('44444444-4444-4444-4444-444444444444', 'device-two@example.test', null);

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Owner'),
  ('22222222-2222-2222-2222-222222222222', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device'),
  ('44444444-4444-4444-4444-444444444444', 'Device Two');

insert into public.families (id, name, created_by) values
  ('f1000000-0000-0000-0000-000000000001', 'Capture Window Household',
   '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('f1000000-0000-0000-0000-000000000001', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('f1000000-0000-0000-0000-000000000001', '22222222-2222-2222-2222-222222222222', 'parent', 'active');

insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, timezone)
values
  ('d1000000-0000-0000-0000-000000000001', 'f1000000-0000-0000-0000-000000000001',
   '33333333-3333-3333-3333-333333333333', 'Open Window Device', 'key-d1', 'fp-d1',
   'active', 'America/Los_Angeles'),
  ('d2000000-0000-0000-0000-000000000002', 'f1000000-0000-0000-0000-000000000001',
   '44444444-4444-4444-4444-444444444444', 'Signed Policy Device', 'key-d2', 'fp-d2',
   'active', 'America/Los_Angeles');

-- A signed policy for one device. The signature is a fixture string, as elsewhere in this
-- suite: PostgreSQL cannot verify Ed25519, but pd_latest_signed_policy requires a
-- non-placeholder signature and a body digest, both of which this supplies.
create or replace function pg_temp.sign_policy(p_device uuid, p_blocked text[])
returns uuid
language plpgsql
as $$
declare
  v_family uuid;
  v_policy uuid;
  v_body jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  v_body := jsonb_build_object(
    'rules', jsonb_build_object(
      'apps', '[]'::jsonb,
      'exceptions', jsonb_build_array(jsonb_build_object('kind', 'emergency_calling')),
      'capture', jsonb_build_object('blocked_apps', to_jsonb(p_blocked))
    )
  );
  insert into public.policies (family_id, device_id, created_by, current_revision, status)
  values (v_family, p_device, '11111111-1111-1111-1111-111111111111', 1, 'published')
  returning id into v_policy;

  insert into public.policy_revisions (
    policy_id, family_id, device_id, revision, body, envelope, body_sha256,
    signature, signing_key_id, published_by)
  values (
    v_policy, v_family, p_device, 1, v_body, '{}'::jsonb,
    encode(extensions.digest(v_body::text, 'sha256'), 'hex'),
    repeat('a', 64), 'fixture-key', '11111111-1111-1111-1111-111111111111');
  return v_policy;
end;
$$;

-- The owner role this suite writes as. Asserted rather than assumed so the test says
-- what "appropriate role" means instead of silently relying on the runner's user.
select extensions.ok(
  has_table_privilege(current_user, 'public.app_capture_blocks', 'INSERT')
    and has_table_privilege(current_user, 'public.app_capture_blocks', 'DELETE'),
  'the suite writes as the table owner, the role the projection RPCs run as');

-- ===========================================================================
-- §1  No signed policy: the direct write and the RPC are both live
-- ===========================================================================

select extensions.lives_ok(
  $$insert into public.app_capture_blocks (device_id, package_name, blocked_by)
    values ('d1000000-0000-0000-0000-000000000001', 'com.legacy.one',
            '11111111-1111-1111-1111-111111111111')$$,
  'a device with no signed policy still accepts a direct capture-block insert');

select extensions.is(
  (select policy_revision from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.legacy.one'),
  null::integer,
  'the direct row carries no policy revision before the first publish');

select extensions.is(
  (select policy_sha256 from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.legacy.one'),
  null::text,
  'and no policy digest, because nothing was signed to name');

select extensions.lives_ok(
  $$insert into public.app_capture_blocks (device_id, package_name, blocked_by)
    values ('d1000000-0000-0000-0000-000000000001', 'com.legacy.two',
            '11111111-1111-1111-1111-111111111111')$$,
  'a second direct block is accepted while the window is open');

select extensions.lives_ok(
  $$delete from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.legacy.two'$$,
  'and the same device may retire a direct block with a plain DELETE');

select extensions.is(
  (select count(*)::int from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.legacy.two'),
  0,
  'the direct DELETE really removed the row');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.lives_ok(
  $$select public.rpc_block_app_v1(
      'd1000000-0000-0000-0000-000000000001', 'com.rpc.one')$$,
  'the parent''s block RPC still writes the projection while the window is open');

reset role;
select extensions.is(
  (select count(*)::int from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.rpc.one'),
  1,
  'and the RPC row is in the projection');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.lives_ok(
  $$select public.rpc_unblock_app_v1(
      'd1000000-0000-0000-0000-000000000001', 'com.rpc.one')$$,
  'and the parent''s unblock RPC retires it');

reset role;
select extensions.is(
  (select count(*)::int from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.rpc.one'),
  0,
  'the row is gone, so the window is a two-way door, not a one-way insert');

-- The parent session holds no direct grant; the RPC is the path, and the refusal is the
-- privilege boundary, not the policy trigger.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$insert into public.app_capture_blocks (device_id, package_name, blocked_by)
    values ('d1000000-0000-0000-0000-000000000001', 'com.direct.one',
            '11111111-1111-1111-1111-111111111111')$$,
  '42501',
  'permission denied for table app_capture_blocks',
  'an authenticated parent cannot write the projection directly; the RPC is the write path');

reset role;

-- ===========================================================================
-- §2  Transition: publish the first signed revision for the open device
-- ===========================================================================

select pg_temp.sign_policy(
  'd1000000-0000-0000-0000-000000000001',
  array['com.legacy.one']);

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.lives_ok(
  $$select public.rpc_apply_capture_blocks_v1(
      'd1000000-0000-0000-0000-000000000001')$$,
  'applying the signed policy materialises its block list');

reset role;

select extensions.is(
  (select policy_revision from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.legacy.one'),
  1,
  'the previously direct row now names the revision that carries it');

select extensions.is(
  (select policy_sha256 from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.legacy.one'),
  (select encode(extensions.digest(body::text, 'sha256'), 'hex')
     from public.policy_revisions
    where device_id = 'd1000000-0000-0000-0000-000000000001' and revision = 1),
  'and the digest of the signed body it came from');

reset role;

-- The two distinct refusals, each with its own SQLSTATE and message.
select extensions.throws_ok(
  $$insert into public.app_capture_blocks (device_id, package_name, blocked_by)
    values ('d1000000-0000-0000-0000-000000000001', 'com.legacy.three',
            '11111111-1111-1111-1111-111111111111')$$,
  'PT409',
  'POLICY_NOT_SIGNED',
  'a package the signed policy does not list cannot be inserted once a signed revision exists');

select extensions.throws_ok(
  $$delete from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.legacy.one'$$,
  'PT403',
  'POLICY_OWNS_CAPTURE_BLOCKS',
  'a block the signed policy still carries cannot be deleted by hand');

-- ===========================================================================
-- §3  A device that has had a policy from the start: same two refusals
-- ===========================================================================

select pg_temp.sign_policy(
  'd2000000-0000-0000-0000-000000000002',
  array['com.blocked.one']);

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.lives_ok(
  $$select public.rpc_apply_capture_blocks_v1(
      'd2000000-0000-0000-0000-000000000002')$$,
  'applying the second device''s signed policy materialises its block');

select extensions.throws_ok(
  $$select public.rpc_block_app_v1(
      'd2000000-0000-0000-0000-000000000002', 'com.not.in.policy')$$,
  'PT409',
  'POLICY_NOT_SIGNED',
  'the portal''s block RPC refuses an unlisted package too, so the portal cannot bypass the policy');

reset role;

select extensions.throws_ok(
  $$insert into public.app_capture_blocks (device_id, package_name, blocked_by)
    values ('d2000000-0000-0000-0000-000000000002', 'com.not.in.policy',
            '11111111-1111-1111-1111-111111111111')$$,
  'PT409',
  'POLICY_NOT_SIGNED',
  'the direct insert is refused on a device that has had a signed policy from the start');

select extensions.throws_ok(
  $$delete from public.app_capture_blocks
    where device_id = 'd2000000-0000-0000-0000-000000000002'
      and package_name = 'com.blocked.one'$$,
  'PT403',
  'POLICY_OWNS_CAPTURE_BLOCKS',
  'and the still-blocked row still cannot be deleted by hand');

select * from extensions.finish();

rollback;