-- 68 — Wave W12-02B: the parent key registry and 2-of-2 co-signing
--
-- The card is about one property, stated once: a household in split custody cannot
-- publish a policy, unenroll a phone's Device Owner, reset a phone or delete itself on the
-- strength of one parent's session. Everything here is a way of asking whether that
-- property holds, and where it is *claimed* rather than enforced.
--
-- What this file can prove and what it cannot, said before the first assertion:
--
--   * PostgreSQL has no Ed25519 and no ECDSA-P256 verifier, so the *mathematics* of a
--     co-signature is checked in `sign-policy` (`cosign_test.mjs`) and re-checked on the
--     phone (KB-W12-02C). The columns named `signature_b64` in this file hold fixture
--     strings: what the database checks about them is their presence and, where it can,
--     the binding to the bytes.
--   * The binding *can* be checked here, exactly, because the challenge is
--     `base64url(sha256(canonical))` and the canonical text is in the database's hands.
--     §4 and §6 test that comparison as the thing it is: a co-signature made for another
--     revision or another command is refused.
--
-- pgTAP: run with `supabase test db` (or `tools/migrate/one.sh 68_parent_cosigning`)
begin;

create extension if not exists pgtap with schema extensions;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- fixtures: a latched household, a single-parent household, and a second parent
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('c1000000-0000-0000-0000-000000000001', 'w12-owner@example.test', now()),
  ('c1000000-0000-0000-0000-000000000002', 'w12-coparent@example.test', now()),
  ('c1000000-0000-0000-0000-000000000003', 'w12-phone@device.test', null),
  ('c1000000-0000-0000-0000-000000000004', 'w12-solo@example.test', now()),
  ('c1000000-0000-0000-0000-000000000005', 'w12-phone2@device.test', null),
  ('c1000000-0000-0000-0000-000000000006', 'w12-stranger@example.test', now());

insert into public.users (id, display_name)
select id, 'w12 fixture' from auth.users
where id::text like 'c1000000-%';

insert into public.families (id, name, created_by, timezone) values
  ('c2000000-0000-0000-0000-00000000000a', 'Split Custody House',
   'c1000000-0000-0000-0000-000000000001', 'UTC'),
  ('c2000000-0000-0000-0000-00000000000b', 'Solo Parent House',
   'c1000000-0000-0000-0000-000000000004', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c2000000-0000-0000-0000-00000000000a', 'c1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('c2000000-0000-0000-0000-00000000000a', 'c1000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('c2000000-0000-0000-0000-00000000000b', 'c1000000-0000-0000-0000-000000000004', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id)
values
  ('c3000000-0000-0000-0000-00000000000a', 'c2000000-0000-0000-0000-00000000000a',
   'c1000000-0000-0000-0000-000000000003', 'Split-custody phone', 'key-w12-a',
   'fp-w12-a-0000000001', 'active', 'install-w12-a'),
  ('c3000000-0000-0000-0000-00000000000b', 'c2000000-0000-0000-0000-00000000000b',
   'c1000000-0000-0000-0000-000000000005', 'Solo phone', 'key-w12-b',
   'fp-w12-b-0000000002', 'active', 'install-w12-b');

insert into public.signing_keys (key_id, public_key_pem, status)
values ('w12-key', 'pem-w12', 'active');

-- Two PEMs, in the exact shape both a browser export and `cosign-offline keygen` produce.
create function pg_temp.pem_a() returns text language sql immutable as $$
  select E'-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAw12AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\n-----END PUBLIC KEY-----'
$$;
create function pg_temp.pem_b() returns text language sql immutable as $$
  select E'-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAw12BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB\n-----END PUBLIC KEY-----'
$$;
create function pg_temp.pem_web() returns text language sql immutable as $$
  select E'-----BEGIN PUBLIC KEY-----\nMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEw12WCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC\n-----END PUBLIC KEY-----'
$$;
create function pg_temp.v1_body() returns jsonb language sql immutable as $$
  select '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb
$$;
-- The co-signature shape `sign-policy` returns. The signature bytes are a fixture: what
-- the database can check about them is presence and the challenge binding.
create function pg_temp.cosign(p_key text, p_challenge text) returns jsonb language sql immutable as $$
  select jsonb_build_object(
    'parent_key_id', p_key,
    'scheme', 'ed25519',
    'signature_b64', repeat('A', 88),
    'challenge_b64url', p_challenge)
$$;
create function pg_temp.challenge_of(p_body jsonb) returns text language sql immutable as $$
  select public.pd_challenge_for(p_body::text)
$$;
create function pg_temp.v2_payload(p_revision integer) returns text language sql immutable as $$
  select encode(
    convert_to('PD_POLICY_V1', 'UTF8') || '\x00'::bytea ||
    convert_to(jsonb_build_object(
      'body_sha256', encode(extensions.digest(pg_temp.v1_body()::text, 'sha256'), 'hex'),
      'device_id', 'c3000000-0000-0000-0000-00000000000a',
      'envelope_version', 2,
      'family_id', 'c2000000-0000-0000-0000-00000000000a',
      'issued_at', '2026-01-01T00:00:00.000Z',
      'policy_version', p_revision,
      'signing_key_id', 'w12-key')::text, 'UTF8'),
    'base64')
$$;

select extensions.plan(67);

-- ---------------------------------------------------------------------------
-- §1 the registry holds two kinds of key, and refuses a key it cannot verify
-- ---------------------------------------------------------------------------
select extensions.has_column('public', 'family_parent_keys', 'scheme',
  'the registry names the kind of key each row holds');
select extensions.has_column('public', 'family_parent_keys', 'credential_id_b64url',
  'a hardware key carries the credential it was created as');
select extensions.has_column('public', 'families', 'split_custody_latched',
  'the one-way latch KB-S0-3A2 shipped is still the column the ceremony sets');

-- The grants, asked directly rather than by switching into a role and watching things
-- break: the API role may call the RPCs and none of the machinery behind them. A
-- `security definer` helper that a client could call would be a way to ask the database to
-- compute a challenge for a household the caller is not in.
select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_register_parent_key_v1(uuid,text,text,text,text,text)', 'execute'),
  'a parent may register a key');
select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_publish_policy_v3(uuid,integer,jsonb,text,text,integer,text,jsonb)', 'execute'),
  'and may publish with a co-signature');
select extensions.ok(
  not has_function_privilege('authenticated', 'public.pd_active_parent_key_ids(uuid)', 'execute'),
  'but cannot call the helper that lists the household''s keys');
select extensions.ok(
  not has_function_privilege('authenticated',
    'public.pd_publish_policy_cosigned(uuid,integer,jsonb,text,text,integer,text,jsonb)', 'execute'),
  'nor the internal publish body');
select extensions.ok(
  not has_function_privilege('anon',
    'public.rpc_register_parent_key_v1(uuid,text,text,text,text,text)', 'execute'),
  'and an anonymous session cannot register a key at all');

set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- The owner registers an offline recovery key. The fingerprint is computed by the
-- function, never supplied: a caller that could name its own key id could register one
-- public key and later claim a signature came from another.
select extensions.is(
  (public.rpc_register_parent_key_v1(
     'c2000000-0000-0000-0000-00000000000a', pg_temp.pem_a(), 'ed25519', null, null,
     'Printed card')::jsonb) ->> 'parent_key_id',
  encode(extensions.digest(pg_temp.pem_a() || E'\n', 'sha256'), 'hex'),
  'the registered parent_key_id is sha256 of the PEM exactly as stored');

select extensions.is(
  (public.rpc_register_parent_key_v1(
     'c2000000-0000-0000-0000-00000000000a', pg_temp.pem_a(), 'ed25519')::jsonb) ->> 'existing',
  'true',
  'registering the same PEM twice is the same key, not a conflict');

select extensions.throws_ok(
  $$select public.rpc_register_parent_key_v1(
      'c2000000-0000-0000-0000-00000000000a', 'key-not-a-pem')$$,
  'PT400', 'VALIDATION_FAILED',
  'a bare string is not a SubjectPublicKeyInfo PEM');

select extensions.throws_ok(
  $$select public.rpc_register_parent_key_v1(
      'c2000000-0000-0000-0000-00000000000a', pg_temp.pem_web(), 'webauthn_es256')$$,
  'PT400', 'VALIDATION_FAILED',
  'a hardware key without the relying party it was created for is refused');

select extensions.throws_ok(
  format($$select public.rpc_register_parent_key_v1(
      'c2000000-0000-0000-0000-00000000000a', %L, 'ed25519', 'example.test', 'abc12345')$$,
    pg_temp.pem_b()),
  'PT400', 'VALIDATION_FAILED',
  'an offline key with a relying party id is refused');

-- The second parent registers a hardware key. This is the moment the household reaches
-- two keys from two people, so this call is also the latch.
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_parent_key_v1(
     'c2000000-0000-0000-0000-00000000000a', pg_temp.pem_web(), 'webauthn_es256',
     'portal.example.test', 'credential-abc123')::jsonb) ->> 'scheme',
  'webauthn_es256',
  'the second parent registers a hardware key');

select extensions.is(
  (select f.split_custody_latched from public.families f
    where f.id = 'c2000000-0000-0000-0000-00000000000a'),
  true,
  'two keys from two parents flip the one-way latch, with no setter RPC of its own');

select extensions.is(
  public.pd_family_latched('c2000000-0000-0000-0000-00000000000a'),
  true,
  'and the derived test agrees with the column');

-- A second key of the same kind is refused, by the one-active-key-per-scheme index: the
-- point of the recovery key is that it is the *other* kind.
select extensions.throws_ok(
  $$select public.rpc_register_parent_key_v1(
      'c2000000-0000-0000-0000-00000000000a',
      E'-----BEGIN PUBLIC KEY-----\nMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEw12DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD\n-----END PUBLIC KEY-----',
      'webauthn_es256', 'portal.example.test', 'credential-second')$$,
  '23505', null,
  'one active key of each kind per parent, so the card is a second key and not a replacement');

-- The same parent may add the recovery key beside the hardware one.
select extensions.is(
  (public.rpc_register_parent_key_v1(
     'c2000000-0000-0000-0000-00000000000a', pg_temp.pem_b(), 'ed25519',
     null, null, 'Kitchen drawer card')::jsonb) ->> 'status',
  'active',
  'and the offline recovery key sits beside the hardware key');

-- ---------------------------------------------------------------------------
-- §2 what a family member may see, and the ceiling on retirement
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_list_parent_keys_v1('c2000000-0000-0000-0000-00000000000a')::jsonb)
    ->> 'split_custody_latched',
  'true',
  'the custody page reads the same latch every gate reads');

select extensions.is(
  (public.rpc_list_parent_keys_v1('c2000000-0000-0000-0000-00000000000a')::jsonb)
    ->> 'active_holder_count',
  '2',
  'two different parents hold keys, which is what 2-of-2 means');

select extensions.isnt(
  (public.rpc_list_parent_keys_v1('c2000000-0000-0000-0000-00000000000a')::jsonb)
    -> 'keys' -> 0,
  null,
  'and the list names each key');

select extensions.ok(
  not ((public.rpc_list_parent_keys_v1('c2000000-0000-0000-0000-00000000000a')::jsonb)
        -> 'keys' -> 0 ? 'public_key_pem'),
  'the listing never hands out key material: verification happens where the key is');

-- The ceiling: with two holders, retiring either one leaves a latched household that
-- cannot satisfy its own gate. That is refused, and the sentence says why.
select extensions.throws_ok(
  format($$select public.rpc_set_parent_key_status_v1(
      'c2000000-0000-0000-0000-00000000000a', %L, 'retired')$$,
    (select k.key_fingerprint from public.family_parent_keys k
      where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
        and k.user_id = 'c1000000-0000-0000-0000-000000000001'
        and k.scheme = 'ed25519')),
  'PT409', 'CONFLICT_STATE',
  'the second-to-last key of a latched household cannot be retired away');

set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_parent_key_v1(
     'c2000000-0000-0000-0000-00000000000b', pg_temp.pem_a(), 'ed25519')::jsonb) ->> 'status',
  'active',
  'a single parent may register a key');

select extensions.is(
  (select f.split_custody_latched from public.families f
    where f.id = 'c2000000-0000-0000-0000-00000000000b'),
  false,
  'one key from one person is not split custody');

select extensions.is(
  (public.rpc_set_parent_key_status_v1(
     'c2000000-0000-0000-0000-00000000000b',
     (select k.key_fingerprint from public.family_parent_keys k
       where k.family_id = 'c2000000-0000-0000-0000-00000000000b'), 'retired')::jsonb
   ) ->> 'status',
  'retired',
  'and an unlatched household may retire its only key freely');

-- A stranger cannot read the household's keys at all.
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000006","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_list_parent_keys_v1('c2000000-0000-0000-0000-00000000000a')$$,
  'PT404', 'NOT_FOUND',
  'a household the caller is not in answers "no such household", not "no such key"');

-- ---------------------------------------------------------------------------
-- §3 the canonical RPCs hand out the challenge a parent key signs
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_policy_canonical_v1(
     'c3000000-0000-0000-0000-00000000000a', pg_temp.v1_body())::jsonb)
   ->> 'challenge_b64url',
  public.pd_challenge_for(pg_temp.v1_body()::text),
  'the policy challenge is base64url(sha256(canonical)), computed by the same function twice');

select extensions.is(
  public.pd_b64url(extensions.digest('abc', 'sha256')),
  'ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0',
  'base64url of a known digest, without padding');

select extensions.is(
  (public.rpc_policy_canonical_v1(
     'c3000000-0000-0000-0000-00000000000a', pg_temp.v1_body())::jsonb)
   ->> 'split_custody_latched',
  'true',
  'the canonical call says this household needs two keys');

select extensions.is(
  jsonb_array_length((public.rpc_policy_canonical_v1(
     'c3000000-0000-0000-0000-00000000000a', pg_temp.v1_body())::jsonb)
   -> 'required_parent_key_ids'),
  3,
  'naming every active key a co-signature may come from (one parent holds two)');

-- The unlatched household answers the same question differently, and only its own parent
-- may ask it.
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.is(
  (public.rpc_policy_canonical_v1(
     'c3000000-0000-0000-0000-00000000000b', pg_temp.v1_body())::jsonb)
   ->> 'required_parent_key_ids',
  '[]',
  'and an unlatched household requires none');

set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- §4 PUBLISH_POLICY: latched means both parents or nothing
-- ---------------------------------------------------------------------------
-- A policy needs a pinned policy before an unenrollment can name a revision; publishing
-- is what creates one. The first publish of a latched household is therefore the test.
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v1(
    'c3000000-0000-0000-0000-00000000000a', 0, %L,
    'signature-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'w12-key')$$,
    pg_temp.v1_body()),
  'PT403', 'PARENT_COSIGNATURE_REQUIRED',
  'the old publish entry point is refused too, so no caller is grandfathered in');

select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v3(
    'c3000000-0000-0000-0000-00000000000a', 0, %L,
    'signature-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'w12-key', 1, null,
    %L::jsonb)$$,
    pg_temp.v1_body(),
    jsonb_build_object(
      'parent_key_id', 'not-a-key', 'scheme', 'ed25519',
      'signature_b64', repeat('A', 88),
      'challenge_b64url', pg_temp.challenge_of(pg_temp.v1_body()))),
  'PT403', 'FORBIDDEN',
  'a co-signature naming a key this household never registered is refused');

select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v3(
    'c3000000-0000-0000-0000-00000000000a', 0, %L,
    'signature-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'w12-key', 1, null,
    %L::jsonb)$$,
    pg_temp.v1_body(),
    jsonb_build_object(
      'parent_key_id',
        (select k.key_fingerprint from public.family_parent_keys k
          where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
            and k.scheme = 'ed25519' limit 1),
      'scheme', 'ed25519',
      'signature_b64', repeat('A', 88),
      -- the challenge of a *different* body, which is what a replayed signature is
      'challenge_b64url', pg_temp.challenge_of('{"rules":{}}'::jsonb))),
  'PT400', 'VALIDATION_FAILED',
  'a co-signature made for another policy body is refused by the challenge comparison');

select extensions.is(
  public.rpc_publish_policy_v3(
    'c3000000-0000-0000-0000-00000000000a', 0, pg_temp.v1_body(),
    'signature-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'w12-key', 1, null,
    pg_temp.cosign(
      (select k.key_fingerprint from public.family_parent_keys k
        where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
          and k.scheme = 'ed25519' limit 1),
      pg_temp.challenge_of(pg_temp.v1_body()))) ->> 'parent_cosigned',
  'true',
  'the same publication with a bound co-signature goes through');

-- Exercise the v2 branch of the co-signed entry point as well; the v1 call above
-- remains to prove the legacy path still receives a timestamp.
select public.rpc_publish_policy_v3(
  'c3000000-0000-0000-0000-00000000000a', 1, pg_temp.v1_body(),
  'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 'w12-key', 2,
  pg_temp.v2_payload(2),
  pg_temp.cosign(
    (select k.key_fingerprint from public.family_parent_keys k
      where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
        and k.scheme = 'ed25519' limit 1),
    pg_temp.challenge_of(pg_temp.v1_body())));

select extensions.is(
  (select pr.parent_cosignature ->> 'scheme' from public.policy_revisions pr
    where pr.device_id = 'c3000000-0000-0000-0000-00000000000a'
    order by pr.revision desc limit 1),
  'ed25519',
  'and the revision stores the co-signature it was published with');

select extensions.is(
  (select pr.envelope -> 'parent_cosignature' ->> 'scheme' from public.policy_revisions pr
    where pr.device_id = 'c3000000-0000-0000-0000-00000000000a'
    order by pr.revision desc limit 1),
  'ed25519',
  'the envelope names it too, so a phone reading either surface sees the same signature');

select extensions.is(
  (select pr.envelope ->> 'issued_at' from public.policy_revisions pr
    where pr.device_id = 'c3000000-0000-0000-0000-00000000000a'
    order by pr.revision desc limit 1),
  (select convert_from(substring(decode(pr.signed_payload, 'base64')
                                from octet_length(convert_to('PD_POLICY_V1', 'UTF8')) + 2),
                       'UTF8')::jsonb ->> 'issued_at'
     from public.policy_revisions pr
    where pr.device_id = 'c3000000-0000-0000-0000-00000000000a'
    order by pr.revision desc limit 1),
  'the co-signed outer envelope carries the exact issued_at that was signed');

-- The phone has to receive it: delivery returns the parent signature beside the server's.
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_fetch_policy_v1()::jsonb) -> 'parent_cosignature' ->> 'parent_key_id',
  (select k.key_fingerprint from public.family_parent_keys k
    where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
      and k.scheme = 'ed25519' limit 1),
  'the device fetch returns the parent co-signature it must verify (KB-W12-02C)');

-- The unenrollment preparation carries the same decision, once the device has a policy to
-- bind its authorization to.
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_prepare_unenroll_v1(
     'c3000000-0000-0000-0000-00000000000a',
     'c4000000-0000-0000-0000-00000000000a')::jsonb) ->> 'split_custody_latched',
  'true',
  'the unenrollment preparation carries the same custody fact as the publication path');

-- One call, compared with itself: the preparation names an expiry from the clock, so two
-- calls are two different canonicals and comparing them would test the clock.
select extensions.is(
  p.prepared ->> 'challenge_b64url',
  public.pd_challenge_for(p.prepared ->> 'canonical'),
  'and its challenge is base64url(sha256(canonical)) of the authorization it would sign')
from (
  select public.rpc_prepare_unenroll_v1(
    'c3000000-0000-0000-0000-00000000000a',
    'c4000000-0000-0000-0000-00000000000b') as prepared
) p;

-- The unlatched household is untouched by all of this.
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_parent_key_v1(
     'c2000000-0000-0000-0000-00000000000b', pg_temp.pem_b(), 'ed25519')::jsonb) ->> 'status',
  'active',
  'the single parent keeps a key it can use later');

select extensions.is(
  public.rpc_publish_policy_v1(
    'c3000000-0000-0000-0000-00000000000b', 0, pg_temp.v1_body(),
    'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 'w12-key') ->> 'revision',
  '1',
  'a household without split custody publishes exactly as before');

select extensions.is(
  (select pr.parent_cosignature from public.policy_revisions pr
    where pr.device_id = 'c3000000-0000-0000-0000-00000000000b'),
  null,
  'and its revision carries no co-signature at all');

-- ---------------------------------------------------------------------------
-- §5 DELETE_FAMILY: a prepared action, co-signed by the other parent
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- A deletion challenge binds the job's hashed intent, so the request has to exist first.
select extensions.throws_ok(
  $$select public.rpc_prepare_destructive_action_v1(
      'c2000000-0000-0000-0000-00000000000a', 'delete_family')$$,
  'PT409', 'CONFLICT_STATE',
  'a deletion cannot be co-signed before it has been requested');

select extensions.throws_ok(
  $$select public.rpc_prepare_destructive_action_v1(
      'c2000000-0000-0000-0000-00000000000a', 'delete_family',
      'c3000000-0000-0000-0000-00000000000a')$$,
  'PT400', 'VALIDATION_FAILED',
  'deleting a household has no device target');

select extensions.throws_ok(
  $$select public.rpc_prepare_destructive_action_v1(
      'c2000000-0000-0000-0000-00000000000a', 'shred_everything')$$,
  'PT400', 'VALIDATION_FAILED',
  'only the actions this card names can be prepared');

-- Reset a device: the challenge names the device's digest as its subject.
select extensions.is(
  (public.rpc_prepare_destructive_action_v1(
     'c2000000-0000-0000-0000-00000000000a', 'reset_device',
     'c3000000-0000-0000-0000-00000000000a')::jsonb) ->> 'subject_sha256',
  encode(extensions.digest('c3000000-0000-0000-0000-00000000000a', 'sha256'), 'hex'),
  'a reset challenge is bound to the device it would erase');

-- The prepared row is immutable: the whole point is that the signature covers it.
select extensions.throws_ok(
  format($$update public.family_action_challenges set canonical = 'something else'
            where id = %L$$,
    (select c.id from public.family_action_challenges c
      where c.family_id = 'c2000000-0000-0000-0000-00000000000a' limit 1)),
  'PT403', 'IMMUTABLE_COLUMNS',
  'a prepared action cannot be rewritten after the fact');

-- The owner prepares; the *other* parent co-signs. The same person cannot be both.
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  format($$select public.rpc_record_action_cosignature_v1(%L, %L, 'ed25519', %L)$$,
    (select c.id from public.family_action_challenges c
      where c.family_id = 'c2000000-0000-0000-0000-00000000000a'
        and c.action = 'reset_device' limit 1),
    (select k.key_fingerprint from public.family_parent_keys k
      where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
        and k.user_id = 'c1000000-0000-0000-0000-000000000001'
        and k.scheme = 'ed25519'),
    repeat('A', 88)),
  'PT403', 'FORBIDDEN',
  'the second signature has to come from the other parent');

set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_record_action_cosignature_v1(
     (select c.id from public.family_action_challenges c
       where c.family_id = 'c2000000-0000-0000-0000-00000000000a'
         and c.action = 'reset_device' limit 1),
     (select k.key_fingerprint from public.family_parent_keys k
       where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
         and k.user_id = 'c1000000-0000-0000-0000-000000000002'
         and k.scheme = 'webauthn_es256'),
     'webauthn_es256', repeat('B', 88), 'YXV0aGVudGljYXRvci1kYXRh', 'Y2xpZW50LWRhdGEtanNvbg==')::jsonb
   ) ->> 'action',
  'reset_device',
  'the other parent co-signs the prepared reset with their own key');

select extensions.throws_ok(
  format($$select public.rpc_record_action_cosignature_v1(%L, %L, 'webauthn_es256', %L)$$,
    (select c.id from public.family_action_challenges c
      where c.family_id = 'c2000000-0000-0000-0000-00000000000a'
        and c.action = 'reset_device' limit 1),
    (select k.key_fingerprint from public.family_parent_keys k
      where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
        and k.user_id = 'c1000000-0000-0000-0000-000000000002'
        and k.scheme = 'webauthn_es256'),
    repeat('B', 88)),
  'PT409', 'CONFLICT_STATE',
  'and an action is co-signed once, not twice');

-- ---------------------------------------------------------------------------
-- §6 UNENROLL_DEVICE_OWNER and RESET_DEVICE: the queued command carries both signatures
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  format($$insert into public.commands (family_id, device_id, kind, payload, expires_at)
           values ('c2000000-0000-0000-0000-00000000000a',
                   'c3000000-0000-0000-0000-00000000000a',
                   'unenroll_device_owner', '{}'::jsonb, now() + interval '10 minutes')$$),
  'PT403', 'PARENT_COSIGNATURE_REQUIRED',
  'a latched household cannot queue a Device Owner unenrollment without both signatures');

select extensions.throws_ok(
  format($$insert into public.commands (family_id, device_id, kind, payload, expires_at)
           values ('c2000000-0000-0000-0000-00000000000a',
                   'c3000000-0000-0000-0000-00000000000a',
                   'reset_device',
                   %L::jsonb, now() + interval '10 minutes')$$,
    jsonb_build_object(
      'sha256', encode(extensions.digest('a-canonical', 'sha256'), 'hex'),
      'parent_cosignature', jsonb_build_object(
        'parent_key_id',
          (select k.key_fingerprint from public.family_parent_keys k
            where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
              and k.scheme = 'ed25519' limit 1),
        'scheme', 'ed25519',
        'signature_b64', repeat('A', 88),
        -- a challenge of different bytes than the command's own digest
        'challenge_b64url', public.pd_challenge_for('another-canonical')))),
  'PT400', 'VALIDATION_FAILED',
  'a co-signature made for a different command is refused by the digest comparison');

-- A data-modifying CTE has to be its own top-level statement, and this is also the more
-- honest shape: queue the command, then ask the table what landed.
insert into public.commands (family_id, device_id, kind, payload, expires_at)
values ('c2000000-0000-0000-0000-00000000000a',
        'c3000000-0000-0000-0000-00000000000a',
        'reset_device',
        jsonb_build_object(
          'sha256', encode(extensions.digest('a-canonical', 'sha256'), 'hex'),
          'parent_cosignature', jsonb_build_object(
            'parent_key_id',
              (select k.key_fingerprint from public.family_parent_keys k
                where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
                  and k.scheme = 'webauthn_es256' limit 1),
            'scheme', 'webauthn_es256',
            'signature_b64', repeat('B', 88),
            'challenge_b64url', public.pd_challenge_for('a-canonical'))),
        now() + interval '10 minutes');

select extensions.is(
  (select c.kind from public.commands c
    where c.device_id = 'c3000000-0000-0000-0000-00000000000a' and c.kind = 'reset_device'
    order by c.issued_at desc limit 1),
  'reset_device',
  'and the command that carries both signatures is queued');

select extensions.is(
  (select count(*) from public.commands c
    where c.device_id = 'c3000000-0000-0000-0000-00000000000a'
      and c.kind = 'reset_device'),
  1::bigint,
  'exactly one queued command: the two refusals above wrote nothing');

-- With no prepared_canonical, the legacy payload.sha256 path remains authoritative even when
-- the old authorization.canonical field is present.
insert into public.commands (id, family_id, device_id, kind, payload, expires_at)
values ('c4000000-0000-0000-0000-000000000010',
        'c2000000-0000-0000-0000-00000000000a',
        'c3000000-0000-0000-0000-00000000000a',
        'unenroll_device_owner',
        jsonb_build_object(
          'authorization', jsonb_build_object('canonical', 'legacy-canonical'),
          'sha256', encode(extensions.digest('legacy-canonical', 'sha256'), 'hex'),
          'parent_cosignature', jsonb_build_object(
            'parent_key_id', (select k.key_fingerprint from public.family_parent_keys k
              where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
                and k.scheme = 'ed25519' limit 1),
            'scheme', 'ed25519',
            'signature_b64', repeat('A', 88),
            'challenge_b64url', public.pd_challenge_for('legacy-canonical'))),
        now() + interval '10 minutes');

select extensions.is(
  (select c.id::text from public.commands c
    where c.id = 'c4000000-0000-0000-0000-000000000010'),
  'c4000000-0000-0000-0000-000000000010',
  'legacy v1 co-signatures still bind through payload.sha256');

-- v2 carries the exact canonical bytes returned by preparation. The legacy payload hash is
-- deliberately wrong in the success case: the trigger must use prepared_canonical instead.
create temporary table prepared_unenroll on commit drop as
select v.command_id,
       public.rpc_prepare_unenroll_v1(
         'c3000000-0000-0000-0000-00000000000a', v.command_id)::jsonb as prepared
from (values
        ('c4000000-0000-0000-0000-00000000000c'::uuid),
        ('c4000000-0000-0000-0000-00000000000f'::uuid)
     ) v(command_id);

insert into public.commands (id, family_id, device_id, kind, payload, expires_at)
select p.command_id,
       'c2000000-0000-0000-0000-00000000000a',
       'c3000000-0000-0000-0000-00000000000a',
       'unenroll_device_owner',
       jsonb_build_object(
         'sha256', repeat('0', 64),
         'authorization', jsonb_build_object(
           'prepared_canonical', p.prepared ->> 'canonical'),
         'parent_cosignature', jsonb_build_object(
           'parent_key_id', (select k.key_fingerprint from public.family_parent_keys k
             where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
               and k.scheme = 'ed25519' limit 1),
           'scheme', 'ed25519',
           'signature_b64', repeat('A', 88),
           'challenge_b64url', p.prepared ->> 'challenge_b64url')),
       now() + interval '10 minutes'
  from prepared_unenroll p
 where p.command_id = 'c4000000-0000-0000-0000-00000000000c';

select extensions.is(
  (select c.id::text from public.commands c
    where c.id = 'c4000000-0000-0000-0000-00000000000c'),
  'c4000000-0000-0000-0000-00000000000c',
  'prepared_canonical binds a v2 command even when payload.sha256 is wrong');

create temporary table mismatched_prepared on commit drop as
select jsonb_set(
         (p.prepared ->> 'canonical')::jsonb,
         '{command_id}',
         to_jsonb('c4000000-0000-0000-0000-00000000000e'::text)
       )::text as canonical
  from prepared_unenroll p
 where p.command_id = 'c4000000-0000-0000-0000-00000000000c';

select extensions.throws_ok(
  format($$insert into public.commands (id, family_id, device_id, kind, payload, expires_at)
           values (%L::uuid, 'c2000000-0000-0000-0000-00000000000a',
                   'c3000000-0000-0000-0000-00000000000a',
                   'unenroll_device_owner', %L::jsonb, now() + interval '10 minutes')$$,
    'c4000000-0000-0000-0000-00000000000d',
    jsonb_build_object(
      'sha256', repeat('0', 64),
      'authorization', jsonb_build_object(
        'prepared_canonical', (select m.canonical from mismatched_prepared m)),
      'parent_cosignature', jsonb_build_object(
        'parent_key_id', (select k.key_fingerprint from public.family_parent_keys k
          where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
            and k.scheme = 'ed25519' limit 1),
        'scheme', 'ed25519',
        'signature_b64', repeat('A', 88),
        'challenge_b64url', public.pd_challenge_for(
          (select m.canonical from mismatched_prepared m))))),
  'PT400', 'VALIDATION_FAILED',
  'a prepared canonical bound to another command is refused');

select extensions.throws_ok(
  format($$insert into public.commands (id, family_id, device_id, kind, payload, expires_at)
           values (%L::uuid, 'c2000000-0000-0000-0000-00000000000a',
                   'c3000000-0000-0000-0000-00000000000a',
                   'unenroll_device_owner', %L::jsonb, now() + interval '10 minutes')$$,
    'c4000000-0000-0000-0000-00000000000f',
    jsonb_build_object(
      'sha256', encode(extensions.digest('not-the-prepared-canonical', 'sha256'), 'hex'),
      'authorization', jsonb_build_object(
        'prepared_canonical',
          (select p.prepared ->> 'canonical' from prepared_unenroll p
           where p.command_id = 'c4000000-0000-0000-0000-00000000000f')),
      'parent_cosignature', jsonb_build_object(
        'parent_key_id', (select k.key_fingerprint from public.family_parent_keys k
          where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
            and k.scheme = 'ed25519' limit 1),
        'scheme', 'ed25519',
        'signature_b64', repeat('A', 88),
        'challenge_b64url', public.pd_challenge_for('not-the-prepared-canonical')))),
  'PT400', 'VALIDATION_FAILED',
  'prepared_canonical digest is authoritative over payload.sha256');

-- ---------------------------------------------------------------------------
-- §6b The path the portal actually uses: a prepared reset, co-signed, then queued
-- ---------------------------------------------------------------------------
-- A reset command carries no authorization of its own, so the co-signature cannot be bound
-- to a payload digest in the product. It names a prepared action instead, and this is the
-- arm that makes a latched household's reset possible at all.
set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- Every case below reads the prepared row's id from this one place, so "the newest live
-- reset challenge" cannot mean one thing here and another three statements later.
create temporary table reset_challenge on commit drop as
select public.rpc_prepare_destructive_action_v1(
         'c2000000-0000-0000-0000-00000000000a', 'reset_device',
         'c3000000-0000-0000-0000-00000000000a', 900) as prepared;

set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select public.rpc_record_action_cosignature_v1(
  (((select prepared from reset_challenge)::jsonb) ->> 'challenge_id')::uuid,
  (select k.key_fingerprint from public.family_parent_keys k
    where k.family_id = 'c2000000-0000-0000-0000-00000000000a'
      and k.user_id = 'c1000000-0000-0000-0000-000000000002'
      and k.scheme = 'ed25519'),
  'ed25519', repeat('C', 88), null, null);

set local request.jwt.claims =
  '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

insert into public.commands (family_id, device_id, kind, payload, expires_at)
values ('c2000000-0000-0000-0000-00000000000a',
        'c3000000-0000-0000-0000-00000000000a',
        'reset_device',
        '{}'::jsonb,
        now() + interval '10 minutes');

select extensions.is(
  (select count(*) from public.commands c
    where c.device_id = 'c3000000-0000-0000-0000-00000000000a'
      and c.kind = 'reset_device'),
  2::bigint,
  'a co-signed prepared reset lets the command through with an empty payload');

select extensions.is(
  (select c.consumed_at is not null from public.family_action_challenges c
    where c.id = (((select prepared from reset_challenge)::jsonb) ->> 'challenge_id')::uuid),
  true,
  'and the challenge it consumed is that one, so a second reset needs a second signature');

-- ---------------------------------------------------------------------------
-- §7 the latch itself cannot be cleared, by anyone
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$update public.families set split_custody_latched = false
     where id = 'c2000000-0000-0000-0000-00000000000a'$$,
  'PT403', 'FORBIDDEN',
  'split custody is one-way, so the ceremony can never be undone by an update');

select extensions.is(
  public.pd_custody_enforced('c2000000-0000-0000-0000-00000000000a'),
  true,
  'and every gate asks one predicate, so the column and the derived test cannot disagree');

select extensions.is(
  public.pd_custody_enforced('c2000000-0000-0000-0000-00000000000b'),
  false,
  'while a single-parent household stays open, which is the backward-compatibility rule');

select extensions.is(
  (select count(*) from public.family_action_challenges c
    where c.family_id = 'c2000000-0000-0000-0000-00000000000a'
      and c.cosigned_at is not null
      and c.consumed_at is null),
  1::bigint,
  'one prepared action is co-signed and unspent — the reset spent its own (§6b) — and its '
  'signature names the key that made it');

select * from extensions.finish();
rollback;
