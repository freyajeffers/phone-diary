-- 90 — Hardware-key device session recovery (Variant B).
-- pgTAP: run with `tools/migrate/run.sh` or `npx supabase test db`.

begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
select extensions.plan(8);

-- Fixtures: one human parent, one active device user (upgraded to @device.invalid),
-- and one revoked device.
insert into auth.users (id, email) values
  ('90000000-0000-4000-8000-000000000001', 'parent90@example.test'),
  ('90000000-0000-4000-8000-000000000002', 'device-90000000-0000-4000-8000-000000000002@device.invalid'),
  ('90000000-0000-4000-8000-000000000003', 'device-90000000-0000-4000-8000-000000000003@device.invalid')
on conflict (id) do nothing;

insert into public.users (id, display_name) values
  ('90000000-0000-4000-8000-000000000001', 'Parent 90'),
  ('90000000-0000-4000-8000-000000000002', 'Active Device 90'),
  ('90000000-0000-4000-8000-000000000003', 'Revoked Device 90')
on conflict (id) do nothing;

insert into public.families (id, name, created_by, timezone) values
  ('9f000000-0000-4000-8000-000000000001', 'House 90', '90000000-0000-4000-8000-000000000001', 'UTC')
on conflict (id) do nothing;

insert into public.devices (
  id, family_id, user_id, nickname, model, install_id,
  public_key_pem, key_fingerprint, device_key_algorithm, enrollment_state
) values (
  '9d000000-0000-4000-8000-000000000001',
  '9f000000-0000-4000-8000-000000000001',
  '90000000-0000-4000-8000-000000000002',
  'Active Phone',
  'Model 90',
  'install-active-90',
  E'-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAtestkey900000000000000000000000000000000000=\n-----END PUBLIC KEY-----\n',
  'fp-90-active',
  'Ed25519',
  'active'
), (
  '9d000000-0000-4000-8000-000000000002',
  '9f000000-0000-4000-8000-000000000001',
  '90000000-0000-4000-8000-000000000003',
  'Revoked Phone',
  'Model 90',
  'install-revoked-90',
  E'-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAtestkey900000000000000000000000000000000001=\n-----END PUBLIC KEY-----\n',
  'fp-90-revoked',
  'Ed25519',
  'revoked'
)
on conflict (id) do nothing;

-- 1-2. Synthetic @device.invalid accounts still register as anonymous/non-parent.
select extensions.is(
  public.pd_user_is_anonymous('90000000-0000-4000-8000-000000000002'),
  true,
  'synthetic @device.invalid device user is treated as anonymous'
);

select extensions.is(
  public.pd_user_is_anonymous('90000000-0000-4000-8000-000000000001'),
  false,
  'normal parent email user is not treated as anonymous'
);

-- 3. Fresh nonce claim succeeds for active device with matching install_id.
select extensions.is(
  (select user_id from public.rpc_claim_device_session_nonce_v1(
    '9d000000-0000-4000-8000-000000000001',
    'install-active-90',
    'nonce-fresh-1234567890abcdef',
    300
  )),
  '90000000-0000-4000-8000-000000000002'::uuid,
  'active device with fresh nonce returns user_id'
);

-- 4. Replaying the same nonce fails with PT409.
select extensions.throws_ok(
  $$select * from public.rpc_claim_device_session_nonce_v1(
      '9d000000-0000-4000-8000-000000000001',
      'install-active-90',
      'nonce-fresh-1234567890abcdef',
      300
    )$$,
  'PT409',
  'NONCE_REPLAYED',
  'replaying a previously claimed nonce fails with PT409'
);

-- 5. Mismatched install_id fails with PT403.
select extensions.throws_ok(
  $$select * from public.rpc_claim_device_session_nonce_v1(
      '9d000000-0000-4000-8000-000000000001',
      'install-wrong-90',
      'nonce-fresh-2234567890abcdef',
      300
    )$$,
  'PT403',
  'DEVICE_REVOKED',
  'mismatched install_id fails with PT403'
);

-- 6. Revoked device fails with PT403.
select extensions.throws_ok(
  $$select * from public.rpc_claim_device_session_nonce_v1(
      '9d000000-0000-4000-8000-000000000002',
      'install-revoked-90',
      'nonce-fresh-3234567890abcdef',
      300
    )$$,
  'PT403',
  'DEVICE_REVOKED',
  'revoked device fails with PT403'
);

-- 7-8. API roles cannot execute the internal nonce-claim RPC or read nonces.
select extensions.is(
  pg_catalog.has_function_privilege(
    'authenticated',
    'public.rpc_claim_device_session_nonce_v1(uuid, text, text, integer)',
    'EXECUTE'
  ),
  false,
  'authenticated role cannot execute rpc_claim_device_session_nonce_v1'
);

select extensions.is(
  pg_catalog.has_function_privilege(
    'anon',
    'public.rpc_claim_device_session_nonce_v1(uuid, text, text, integer)',
    'EXECUTE'
  ),
  false,
  'anon role cannot execute rpc_claim_device_session_nonce_v1'
);

select * from extensions.finish();
rollback;
