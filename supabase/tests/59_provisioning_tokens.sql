-- 59 — zero-touch provisioning tokens (§23.6)
-- pgTAP: run with `supabase test db`
--
-- What this covers is everything between a parent's QR code and a paired phone that the
-- phone cannot prove on its own: that the raw token is never stored, that only a parent in
-- the family can mint one, that it is single-use, short-lived and revocable, that every
-- refusal looks the same from outside, and that redeeming it really does produce a pairing
-- code the enrollment path accepts — with the audit chain intact afterwards.
--
-- The phone's half (parsing the extras bundle, staging the token, deciding whether to
-- retry) is JVM-tested in `ZeroTouchBundleTest` and `ZeroTouchPairingTest`.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(31);

insert into auth.users (id) values
  ('e2000000-0000-0000-0000-000000000001'), -- owner
  ('e2000000-0000-0000-0000-000000000002'), -- parent
  ('e2000000-0000-0000-0000-000000000003'), -- device account
  ('e2000000-0000-0000-0000-000000000004'), -- stranger, owner of another family
  ('e2000000-0000-0000-0000-000000000005'); -- someone with no family at all

insert into public.users (id, display_name) values
  ('e2000000-0000-0000-0000-000000000001', 'Zero-touch owner'),
  ('e2000000-0000-0000-0000-000000000002', 'Zero-touch parent'),
  ('e2000000-0000-0000-0000-000000000003', 'Zero-touch device'),
  ('e2000000-0000-0000-0000-000000000004', 'Stranger'),
  ('e2000000-0000-0000-0000-000000000005', 'Unrelated');

insert into public.families (id, name, created_by) values
  ('d2000000-0000-0000-0000-000000000001', 'Zero-touch House',
   'e2000000-0000-0000-0000-000000000001'),
  ('d2000000-0000-0000-0000-000000000002', 'Someone Else''s House',
   'e2000000-0000-0000-0000-000000000004');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('d2000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('d2000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('d2000000-0000-0000-0000-000000000002', 'e2000000-0000-0000-0000-000000000004', 'owner', 'active');

insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('f2000000-0000-0000-0000-000000000001', 'd2000000-0000-0000-0000-000000000001',
   'e2000000-0000-0000-0000-000000000003', 'Bench phone', 'k', 'fp-zt', 'active'),
  ('f2000000-0000-0000-0000-000000000002', 'd2000000-0000-0000-0000-000000000002',
   'e2000000-0000-0000-0000-000000000004', 'Someone else''s phone', 'k', 'fp-zt-2', 'active');

-- ---------------------------------------------------------------------------
-- The table is not readable
-- ---------------------------------------------------------------------------
select extensions.ok(
  (select relrowsecurity from pg_class where oid = 'public.provisioning_tokens'::regclass),
  'row level security is on for the token table');

select extensions.is(
  (select count(*)::int from information_schema.role_table_grants
    where table_name = 'provisioning_tokens' and grantee in ('anon', 'authenticated')),
  0,
  'no role holds a table grant; the RPCs are the only door');

-- ---------------------------------------------------------------------------
-- Issuing
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000001","role":"authenticated"}';

create temp table issued as
  select public.rpc_create_provisioning_token_v1(
    'd2000000-0000-0000-0000-000000000001', 'Casey''s phone') as j;

select extensions.matches(
  (select j ->> 'token' from issued), '^[A-Za-z0-9_-]{43}$',
  'the token is 32 random bytes, url-safe and unpadded');

-- Read as the owner: the point of the two assertions below is what the table holds, and
-- the role that may look at it is the one that does not go through the RPCs.
reset role;

select extensions.is(
  (select count(*)::int from public.provisioning_tokens pt
    where pt.token_hash = extensions.digest((select j ->> 'token' from issued), 'sha256')),
  1,
  'the table holds the hash of the token it issued');

select extensions.is(
  (select count(*)::int from public.provisioning_tokens pt
    where pt.token_hash::text like (select j ->> 'token' from issued) || '%'),
  0,
  'the raw token is not a column, a prefix, or anything a dump would reveal');

set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.ok(
  ((select (j ->> 'expires_at')::timestamptz from issued) between now() + interval '14 minutes'
                                                              and now() + interval '16 minutes'),
  'the default life is fifteen minutes');

-- A parent, not only the owner, may set up a phone: the second parent is the one holding
-- the bench handset while the owner is at work.
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.matches(
  (public.rpc_create_provisioning_token_v1(
     'd2000000-0000-0000-0000-000000000001', 'Spare phone') ->> 'token'),
  '^[A-Za-z0-9_-]{43}$',
  'a parent may mint a token');

-- §23.11's supersession rule, applied to squares: the newest one is the only live one.
reset role;

select extensions.is(
  (select count(*)::int from public.provisioning_tokens
    where family_id = 'd2000000-0000-0000-0000-000000000001'
      and created_by = 'e2000000-0000-0000-0000-000000000002'
      and expires_at > now()),
  1,
  'asking for a second square retires the first');

set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_create_provisioning_token_v1(
       'd2000000-0000-0000-0000-000000000001', 'Too short', 60) $$,
  'PT400', 'VALIDATION_FAILED', 'a one-minute token is refused');

select extensions.throws_ok(
  $$ select public.rpc_create_provisioning_token_v1(
       'd2000000-0000-0000-0000-000000000001', 'Too long', 7200) $$,
  'PT400', 'VALIDATION_FAILED', 'a two-hour token is refused');

select extensions.throws_ok(
  $$ select public.rpc_create_provisioning_token_v1(
       'd2000000-0000-0000-0000-000000000001', '   ') $$,
  'PT400', 'VALIDATION_FAILED', 'a blank nickname is refused');

select extensions.throws_ok(
  $$ select public.rpc_create_provisioning_token_v1(
       'd2000000-0000-0000-0000-000000000001', 'Odd profile', 900, 'carrot') $$,
  'PT400', 'VALIDATION_FAILED', 'an invented provisioning profile is refused');

select extensions.throws_ok(
  $$ select public.rpc_create_provisioning_token_v1(
       'd2000000-0000-0000-0000-000000000001', 'Replacement', 900, 'fully_managed',
       'f2000000-0000-0000-0000-000000000002') $$,
  'PT404', 'NOT_FOUND', 'a replacement square cannot name another household''s phone');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_create_provisioning_token_v1(
       'd2000000-0000-0000-0000-000000000001', 'Nope') $$,
  'PT404', 'NOT_FOUND', 'a stranger cannot mint a token for a family she is not in');

-- ---------------------------------------------------------------------------
-- Redeeming: the phone, with only its anonymous account
-- ---------------------------------------------------------------------------
-- User 005 owns nothing and belongs to no family: that is what a factory-reset handset
-- looks like at this point. The device account 003 already has a row, and `devices` is
-- unique per account, so reusing it would collide with the enrollment below.
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000005","role":"authenticated","is_anonymous":true}';

create temp table redeemed as
  select public.rpc_redeem_provisioning_token_v1(
    (select j ->> 'token' from issued)) as j;

select extensions.is(
  (select j ->> 'family_id' from redeemed), 'd2000000-0000-0000-0000-000000000001',
  'redeeming a token names the family it belongs to');

select extensions.matches(
  (select j ->> 'code' from redeemed), '^[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{8}$',
  'the token is traded for an eight-character pairing code');

select extensions.is(
  (select j ->> 'nickname' from redeemed), 'Casey''s phone',
  'the nickname travels with the code rather than being retyped on the phone');

reset role;

select extensions.ok(
  (select redeemed_at is not null and redeemed_by = 'e2000000-0000-0000-0000-000000000005'
     from public.provisioning_tokens
    where id = (select (j ->> 'id')::uuid from issued)),
  'the row records when and by whom it was spent');

set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000005","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$ select public.rpc_redeem_provisioning_token_v1(
       (select j ->> 'token' from issued)) $$,
  'PT404', 'NOT_FOUND', 'a token is single-use: the second redemption finds nothing');

select extensions.throws_ok(
  $$ select public.rpc_redeem_provisioning_token_v1('not-a-token-not-a-token-not-a-token-xx') $$,
  'PT404', 'NOT_FOUND', 'an invented token is refused as if it never existed');

-- The code the token bought is a real pairing code: enrollment consumes it.
select extensions.is(
  (public.rpc_enroll_device_v1(
     (select j ->> 'code' from redeemed),
     (select j ->> 'nickname' from redeemed),
     '-----BEGIN PUBLIC KEY-----MIIBzeroTouchPlaceholder-----END PUBLIC KEY-----',
     'aa:bb:cc:dd:ee:ff:00:11') ->> 'family_id'),
  'd2000000-0000-0000-0000-000000000001',
  'the issued code enrolls a phone into the right family');

create temp table enrolled as select public.current_device_id() as device_id;

select extensions.ok(
  (public.rpc_attribute_provisioning_v1((select device_id from enrolled)) ->> 'attributed') = 'true',
  'the enrollment is attributed back to the token that authorised it');

-- ---------------------------------------------------------------------------
-- Expiry and revocation
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000001","role":"authenticated"}';

create temp table expired as
  select public.rpc_create_provisioning_token_v1(
    'd2000000-0000-0000-0000-000000000001', 'Lapsed phone') as j;

reset role;
update public.provisioning_tokens
   set expires_at = now() - interval '1 second'
 where id = (select (j ->> 'id')::uuid from expired);

set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000005","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$ select public.rpc_redeem_provisioning_token_v1(
       (select j ->> 'token' from expired)) $$,
  'PT404', 'NOT_FOUND', 'an expired token is indistinguishable from an invented one');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000001","role":"authenticated"}';

create temp table revoked as
  select public.rpc_create_provisioning_token_v1(
    'd2000000-0000-0000-0000-000000000001', 'Withdrawn phone') as j;

select extensions.ok(
  (public.rpc_revoke_provisioning_token_v1((select (j ->> 'id')::uuid from revoked)) ->> 'revoked') = 'true',
  'a parent can withdraw a square before it is scanned');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000005","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$ select public.rpc_redeem_provisioning_token_v1(
       (select j ->> 'token' from revoked)) $$,
  'PT404', 'NOT_FOUND', 'a revoked token is spent, not merely expired');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_revoke_provisioning_token_v1((select (j ->> 'id')::uuid from issued)) $$,
  'PT409', 'CONFLICT_STATE', 'a token that was already redeemed cannot be revoked');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"e2000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_revoke_provisioning_token_v1((select (j ->> 'id')::uuid from revoked)) $$,
  'PT404', 'NOT_FOUND', 'another household cannot revoke this family''s square');

-- ---------------------------------------------------------------------------
-- What a stranger holds is not a session
-- ---------------------------------------------------------------------------
reset role;
set local role anon;

select extensions.throws_ok(
  $$ select public.rpc_redeem_provisioning_token_v1('x') $$,
  '42501', null, 'an unauthenticated caller cannot execute the redemption at all');

-- ---------------------------------------------------------------------------
-- The trace
-- ---------------------------------------------------------------------------
reset role;

select extensions.ok(
  (select count(*) from public.audit_log
    where family_id = 'd2000000-0000-0000-0000-000000000001'
      and action = 'PROVISION_TOKEN_ISSUED') >= 3,
  'every issued token is an audit entry');

select extensions.ok(
  (select count(*) from public.audit_log
    where family_id = 'd2000000-0000-0000-0000-000000000001'
      and action = 'PROVISION_TOKEN_REDEEMED') = 1,
  'the redemption is an audit entry');

select extensions.is(
  (public.verify_audit_chain('d2000000-0000-0000-0000-000000000001') ->> 'broken')::int,
  0,
  'the family chain still verifies with the provisioning rows in it');

select * from extensions.finish();
rollback;
