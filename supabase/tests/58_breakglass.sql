-- 58 — offline break-glass: HKDF-scoped TOTP codes with a host-only KEK (§19.4)
-- pgTAP: run with `supabase test db`
--
-- What this covers is the half a phone cannot prove on its own: that the seed is kept
-- sealed, that only a parent in the family can ask for a code, that the four scopes are
-- four independent keys, and that asking leaves a trace. The phone's own verification
-- (drift tolerance, replay, lockout) is JVM-tested in
-- `android/core-security/src/test/.../BreakGlassTest.kt`.
--
-- The RFC vectors are the point of the first two blocks. An HKDF or TOTP implementation
-- that is merely self-consistent passes every round-trip test ever written and still
-- refuses to interoperate with any other client; these constants come from RFC 5869 case
-- 1 and RFC 6238 appendix B (SHA-256), so they cannot drift.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(26);

insert into auth.users (id) values
  ('e1000000-0000-0000-0000-000000000001'), -- owner
  ('e1000000-0000-0000-0000-000000000002'), -- parent
  ('e1000000-0000-0000-0000-000000000003'), -- device account
  ('e1000000-0000-0000-0000-000000000004'); -- stranger

insert into public.users (id, display_name) values
  ('e1000000-0000-0000-0000-000000000001', 'Break-glass owner'),
  ('e1000000-0000-0000-0000-000000000002', 'Break-glass parent'),
  ('e1000000-0000-0000-0000-000000000003', 'Break-glass device'),
  ('e1000000-0000-0000-0000-000000000004', 'Stranger');

insert into public.families (id, name, created_by) values
  ('d1000000-0000-0000-0000-000000000001', 'Break-glass House',
   'e1000000-0000-0000-0000-000000000001'),
  ('d1000000-0000-0000-0000-000000000002', 'Someone Else''s House',
   'e1000000-0000-0000-0000-000000000004');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('d1000000-0000-0000-0000-000000000001', 'e1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('d1000000-0000-0000-0000-000000000001', 'e1000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('d1000000-0000-0000-0000-000000000002', 'e1000000-0000-0000-0000-000000000004', 'owner', 'active');

insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('f1000000-0000-0000-0000-000000000001', 'd1000000-0000-0000-0000-000000000001',
   'e1000000-0000-0000-0000-000000000003', 'Break-glass phone', 'k', 'fp-bg', 'active'),
  ('f1000000-0000-0000-0000-000000000002', 'd1000000-0000-0000-0000-000000000001',
   'e1000000-0000-0000-0000-000000000004', 'Never set up', 'k', 'fp-bg-2', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- The primitives against the RFCs
-- ---------------------------------------------------------------------------
select extensions.is(
  encode(
    public.pd_hkdf_sha256(
      decode(repeat('0b', 22), 'hex'),
      decode('000102030405060708090a0b0c', 'hex'),
      decode('f0f1f2f3f4f5f6f7f8f9', 'hex')
    ),
    'hex'
  ),
  '3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf',
  'HKDF-SHA256 matches RFC 5869 test case 1 (first 32 bytes)');

select extensions.is(
  (select array_agg(public.pd_totp_sha256(convert_to('12345678901234567890123456789012', 'utf8'),
                                         c, 8) order by c)
     from unnest(array[1, 37037036, 37037037, 41152263, 66666666, 666666666]::bigint[]) as c),
  array['46119246', '68084774', '67062674', '91819424', '90698825', '77737706'],
  'TOTP-SHA256 matches the six RFC 6238 vectors at eight digits');

-- The scope is the info string: two scopes must never share a key, or a pause code would
-- spend as a bonus code.
select extensions.isnt(
  public.pd_breakglass_key(decode(repeat('11', 32), 'hex'),
                           'f1000000-0000-0000-0000-000000000001', 'dns_pause_15m'),
  public.pd_breakglass_key(decode(repeat('11', 32), 'hex'),
                           'f1000000-0000-0000-0000-000000000001', 'bonus_30m'),
  'each scope derives its own subkey');

-- The salt is the device: the same seed on two phones is not the same code.
select extensions.isnt(
  public.pd_breakglass_key(decode(repeat('11', 32), 'hex'),
                           'f1000000-0000-0000-0000-000000000001', 'bonus_30m'),
  public.pd_breakglass_key(decode(repeat('11', 32), 'hex'),
                           'f1000000-0000-0000-0000-000000000002', 'bonus_30m'),
  'the device id salts the derivation');

-- ---------------------------------------------------------------------------
-- The table is closed
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from information_schema.role_table_grants
    where table_schema = 'public' and table_name = 'device_breakglass_keys'
      and grantee in ('anon', 'authenticated')),
  0,
  'no client holds a grant on the seed table');

select extensions.ok(
  (select relrowsecurity from pg_class where oid = 'public.device_breakglass_keys'::regclass),
  'row level security is on for the seed table');

-- ---------------------------------------------------------------------------
-- No KEK: nothing is stored, and the failure is named
-- ---------------------------------------------------------------------------
-- KB-S0-1B1 (R12-PG-02): the KEK lives in `host_secrets` now, so "unconfigured" is a
-- missing row rather than an empty setting. A session `set app.*` cannot stand in for it,
-- which is asserted below.
delete from public.host_secrets where name = 'breakglass_kek';

set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_register_breakglass_seed_v1(
       replace(encode(decode(repeat('22', 32), 'hex'), 'base64'), chr(10), '')) $$,
  'PT500',
  'BREAKGLASS_KEK_MISSING',
  'without app.breakglass_kek a seed is refused, never stored in the clear');

-- The test's own KEK. Long enough to satisfy the floor; obviously not a production one.
-- Written as the owner, because no API role has a grant on the secret table — that absence
-- is the control, so the test works around it the way an operator does.
reset role;
insert into public.host_secrets (name, secret)
values ('breakglass_kek', 'test-breakglass-kek-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;

select extensions.ok(
  (select set_config('app.breakglass_kek', 'a-session-substitute-0123456789abcdef', true)
     is not null)::boolean
  and (select public.pd_breakglass_kek()) = 'test-breakglass-kek-0123456789abcdef',
  'a session-level app.breakglass_kek cannot override the host secret');

set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_breakglass_seed_v1(
     replace(encode(decode(repeat('22', 32), 'hex'), 'base64'), chr(10), '')) ->> 'registered'),
  'true',
  'a device registers a 32-byte seed');

select extensions.is(
  (public.rpc_register_breakglass_seed_v1(
     replace(encode(decode(repeat('22', 32), 'hex'), 'base64'), chr(10), '')) ->> 'rotated'),
  'true',
  're-registering rotates the same row rather than adding a second');

select extensions.throws_ok(
  $$ select public.rpc_register_breakglass_seed_v1(
       replace(encode(decode(repeat('22', 31), 'hex'), 'base64'), chr(10), '')) $$,
  'PT400',
  'VALIDATION_FAILED',
  'a seed that is not 32 bytes is refused');

-- ---------------------------------------------------------------------------
-- A parent asks for a code
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000002","role":"authenticated"}';

create temp table derived as
  select public.rpc_derive_breakglass_code_v1(
    'f1000000-0000-0000-0000-000000000001', 'dns_pause_15m') as j;

select extensions.matches(
  (select j ->> 'code' from derived), '^[0-9]{8}$',
  'the code is eight digits');

select extensions.is(
  ((select j ->> 'step' from derived)::bigint),
  floor(extract(epoch from now()) / 30)::bigint,
  'the step is the current thirty-second counter');

select extensions.is((select j ->> 'period_seconds' from derived), '30',
  'the period travels with the code so the phone and the parent agree');

select extensions.throws_ok(
  $$ select public.rpc_derive_breakglass_code_v1(
       'f1000000-0000-0000-0000-000000000001', 'make_me_a_sandwich') $$,
  'PT400', 'VALIDATION_FAILED', 'an invented scope is refused');

select extensions.throws_ok(
  $$ select public.rpc_derive_breakglass_code_v1(
       'f1000000-0000-0000-0000-000000000001', 'unenroll') $$,
  'PT403', 'FORBIDDEN', 'a parent, but not an owner, cannot derive an unenroll code');

select extensions.throws_ok(
  $$ select public.rpc_derive_breakglass_code_v1(
       'f1000000-0000-0000-0000-000000000002', 'bonus_30m') $$,
  'PT404', 'BREAKGLASS_NOT_SET_UP', 'a phone with no seed says so by name');

-- A parent in another household cannot reach this phone at all.
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_derive_breakglass_code_v1(
       'f1000000-0000-0000-0000-000000000001', 'bonus_30m') $$,
  'PT404', 'NOT_FOUND', 'a stranger is told nothing about the phone');

-- ---------------------------------------------------------------------------
-- The code is the code: recompute it from the seed the device registered
-- ---------------------------------------------------------------------------
reset role;

select extensions.is(
  (select public.pd_totp_sha256(
            public.pd_breakglass_key(decode(repeat('22', 32), 'hex'),
                                     'f1000000-0000-0000-0000-000000000001',
                                     'dns_pause_15m'),
            (j ->> 'step')::bigint,
            8)
     from derived),
  (select j ->> 'code' from derived),
  'the served code is the one the phone will recompute locally');

select extensions.is(
  (select count(*)::int from public.device_breakglass_keys
    where device_id = 'f1000000-0000-0000-0000-000000000001'),
  1,
  'one seed row per device, however many codes were derived');

select extensions.ok(
  (select seed_ciphertext from public.device_breakglass_keys
    where device_id = 'f1000000-0000-0000-0000-000000000001')
    <> decode(repeat('22', 32), 'hex'),
  'the stored seed is not the plaintext seed');

-- ---------------------------------------------------------------------------
-- Timeline: the derivation is in the audit chain
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'd1000000-0000-0000-0000-000000000001'
      and action = 'BREAKGLASS_CODE'
      and target_id = 'f1000000-0000-0000-0000-000000000001'),
  1,
  'asking for a code appends one audit entry');

select extensions.ok(
  (select detail ->> 'scope' from public.audit_log
    where family_id = 'd1000000-0000-0000-0000-000000000001'
      and action = 'BREAKGLASS_CODE'
    limit 1) = 'dns_pause_15m',
  'the audit entry names the scope it was for');

select extensions.ok(
  public.verify_audit_chain('d1000000-0000-0000-0000-000000000001') ->> 'broken' = '0',
  'the chain still verifies after the break-glass entries');

-- ---------------------------------------------------------------------------
-- Rate limit: twenty codes in five minutes is the ceiling
-- ---------------------------------------------------------------------------
-- Seed the count with the same helper the RPC reads, so this tests the rule rather than
-- the arithmetic of a loop: twenty prior entries for this parent, then one more ask.
do $$
begin
  for i in 1..20 loop
    perform public.append_audit(
      'd1000000-0000-0000-0000-000000000001', 'user',
      'e1000000-0000-0000-0000-000000000002', 'BREAKGLASS_CODE', 'device',
      'f1000000-0000-0000-0000-000000000001', jsonb_build_object('scope', 'bonus_30m'));
  end loop;
end;
$$;

-- The host secret is written as the owner (no API role has a grant on the table), then the
-- session becomes the parent whose budget is being spent.
insert into public.host_secrets (name, secret)
values ('breakglass_kek', 'test-breakglass-kek-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;

set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_derive_breakglass_code_v1(
       'f1000000-0000-0000-0000-000000000001', 'bonus_30m') $$,
  'PT429', 'RATE_LIMITED', 'twenty-one codes in five minutes is refused');

-- The owner is not the parent who spent the budget: the count is per person.
reset role;
insert into public.host_secrets (name, secret)
values ('breakglass_kek', 'test-breakglass-kek-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_derive_breakglass_code_v1(
     'f1000000-0000-0000-0000-000000000001', 'unenroll') ->> 'scope'),
  'unenroll',
  'an owner can derive the unenroll scope, and is counted separately');

rollback;
