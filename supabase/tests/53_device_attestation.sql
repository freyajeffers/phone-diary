-- 53 — device attestation: the verdict token enrollment accepts (§19.3, R12-CR-03)
-- pgTAP: run with `supabase test db`
--
-- What is under test is the database half only: the MAC, the expiry, the package binding,
-- the single-use identifier, the attested key, the recorded level, and the opt-in that
-- makes a verdict mandatory. The chain itself is verified on the portal host and is
-- covered by portal/test/attest.test.mjs.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(33);

-- ---------------------------------------------------------------------------
-- fixtures: one family, and one pairing code per case
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('b1000000-0000-0000-0000-000000000001'),
  ('b1000000-0000-0000-0000-000000000002'),
  ('b1000000-0000-0000-0000-000000000006'),
  ('b1000000-0000-0000-0000-000000000007'),
  ('b1000000-0000-0000-0000-000000000008'),
  ('b9000000-0000-0000-0000-00000000000a');

insert into public.users (id, display_name) values
  ('b1000000-0000-0000-0000-000000000001', 'No token'),
  ('b1000000-0000-0000-0000-000000000002', 'Good token'),
  ('b1000000-0000-0000-0000-000000000006', 'Required, no token'),
  ('b1000000-0000-0000-0000-000000000007', 'Required, good token'),
  ('b1000000-0000-0000-0000-000000000008', 'No secret'),
  ('b9000000-0000-0000-0000-00000000000a', 'Parent');

insert into public.families (id, name, created_by) values
  ('c9000000-0000-0000-0000-00000000000a', 'Attestation House',
   'b9000000-0000-0000-0000-00000000000a');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c9000000-0000-0000-0000-00000000000a', 'b9000000-0000-0000-0000-00000000000a',
   'owner', 'active');

insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at) values
  ('c9000000-0000-0000-0000-00000000000a', extensions.digest('NOTOKEN1', 'sha256'),
   'b9000000-0000-0000-0000-00000000000a', now() + interval '15 minutes'),
  ('c9000000-0000-0000-0000-00000000000a', extensions.digest('GOODTKN1', 'sha256'),
   'b9000000-0000-0000-0000-00000000000a', now() + interval '15 minutes'),
  ('c9000000-0000-0000-0000-00000000000a', extensions.digest('AGAIN001', 'sha256'),
   'b9000000-0000-0000-0000-00000000000a', now() + interval '15 minutes'),
  ('c9000000-0000-0000-0000-00000000000a', extensions.digest('REQUIRED', 'sha256'),
   'b9000000-0000-0000-0000-00000000000a', now() + interval '15 minutes'),
  ('c9000000-0000-0000-0000-00000000000a', extensions.digest('REQUIRE2', 'sha256'),
   'b9000000-0000-0000-0000-00000000000a', now() + interval '15 minutes');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

create temporary table pem as select
  E'-----BEGIN PUBLIC KEY-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAtest\n-----END PUBLIC KEY-----'::text as body;
grant select on pem to authenticated;

-- ---------------------------------------------------------------------------
-- Mint a token exactly as portal/src/lib/attest.js does: `pda1.<payload>.<mac>`, both
-- segments base64url without padding, the MAC over `pda1.<payload>`.
--
-- The payload now carries `jti` (single use) and `kfp` (the attested key), which is what
-- makes a verdict spendable once and about one key rather than about "a chain".
-- ---------------------------------------------------------------------------
create function pg_temp.attestation_token(
  p_level text,
  p_expires_in bigint,
  p_app text default 'com.jeffers.phonediary',
  p_jti text default 'jti0000000000000001',
  p_kfp text default repeat('ab', 32),
  p_secret text default 'test-attestation-secret-0123456789abcdef'
)
returns text
language sql
as $$
  with payload as (
    select rtrim(
      translate(
        replace(
          encode(
            convert_to(
              jsonb_build_object(
                'v', 2,
                'lvl', p_level,
                'app', p_app,
                'jti', p_jti,
                'kfp', p_kfp,
                'exp', (extract(epoch from now())::bigint + p_expires_in)
              )::text,
              'utf8'
            ),
            'base64'
          ),
          chr(10),
          ''
        ),
        '+/', '-_'
      ),
      '='
    ) as body
  )
  select 'pda1.' || payload.body || '.'
       || rtrim(
            translate(
              replace(
                encode(
                  extensions.hmac(
                    convert_to('pda1.' || payload.body, 'utf8'),
                    convert_to(p_secret, 'utf8'),
                    'sha256'
                  ),
                  'base64'
                ),
                chr(10),
                ''
              ),
              '+/', '-_'
            ),
            '='
          )
  from payload;
$$;
grant execute on function pg_temp.attestation_token(text, bigint, text, text, text, text)
  to authenticated;

-- The portal and the database are configured with the same secret. KB-S0-1B1 (R12-PG-02):
-- it lives in `host_secrets`, not in a session-overridable GUC.
insert into public.host_secrets (name, secret)
values ('attestation_secret', 'test-attestation-secret-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;

-- The strongbox verdict used by more than one case below.
create temporary table token_strongbox as
  select pg_temp.attestation_token('strongbox', 600) as body;
grant select on token_strongbox to authenticated;

-- ---------------------------------------------------------------------------
-- no token: an unattested enrollment is allowed, recorded as nothing at all
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('NOTOKEN1', 'Old handset', (select body from pem),
                               'fp-attest-nokey-0001', 'install-attest-0001')) ->> 'reused',
  'false',
  'a phone that sends no token still enrolls');

reset role;
select extensions.is(
  (select attestation_level from public.devices where install_id = 'install-attest-0001'),
  null::text,
  'no token means no claimed attestation level');

select extensions.is(
  (select count(*)::int from public.device_attestations da
   join public.devices d on d.id = da.device_id
   where d.install_id = 'install-attest-0001'),
  0,
  'and no verdict row is written');

-- ---------------------------------------------------------------------------
-- a valid strongbox verdict is recorded, and names the key it attested
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.lives_ok(
  format(
    $$select public.rpc_enroll_device_v1('GOODTKN1', 'Pixel 8', %L, 'fp-attest-good-0002', 'install-attest-0002', %L)$$,
    (select body from pem),
    (select body from token_strongbox)
  ),
  'a phone that brings a strongbox verdict enrolls');

reset role;
select extensions.is(
  (select attestation_level from public.devices where install_id = 'install-attest-0002'),
  'strongbox',
  'the device row carries the level the portal verified');

select extensions.ok(
  (select (verdict ->> 'verified')::boolean
     from public.device_attestations da
     join public.devices d on d.id = da.device_id
     where d.install_id = 'install-attest-0002'
       and da.security_level = 'strongbox'),
  'a redacted verdict row says the claim was verified');

select extensions.is(
  (select verdict ->> 'key_fp' from public.device_attestations da
   join public.devices d on d.id = da.device_id
   where d.install_id = 'install-attest-0002'),
  repeat('ab', 32),
  'and records which attested key the verdict was about');

select extensions.is(
  (select verdict ? 'chain' from public.device_attestations da
   join public.devices d on d.id = da.device_id
   where d.install_id = 'install-attest-0002'),
  false,
  'the row keeps no chain, challenge or hardware serial');

-- ---------------------------------------------------------------------------
-- the verdict is single use: the same token cannot enroll a second time
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  format(
    $$select public.rpc_enroll_device_v1('AGAIN001', 'Pixel 8', %L, 'fp-attest-good-0002', 'install-attest-0002', %L)$$,
    (select body from pem),
    (select body from token_strongbox)
  ),
  'PT409', 'CONFLICT_STATE',
  'replaying a verdict at a second enrollment is refused');

reset role;
select extensions.is(
  (select count(*)::int from public.consumed_attestation_jtis where kind = 'verdict'),
  1,
  'the identifier was spent exactly once');

-- A refusal above the claim must not burn the verdict, or a phone with a typo in its
-- nickname would need a fresh attestation to retry.
select extensions.ok(
  (select consumed_at from public.enrollment_sessions
   where code_hash = extensions.digest('AGAIN001', 'sha256')) is null,
  'and the refused attempt left its pairing code unspent');

-- ---------------------------------------------------------------------------
-- the claim is the single-use step, and it says so by returning nothing the second time
-- ---------------------------------------------------------------------------
create temporary table token_claim as
  select pg_temp.attestation_token('tee', 600, 'com.jeffers.phonediary', 'jti0000000000000099')
    as body;

select extensions.is(
  (public.pd_attestation_claim((select body from token_claim)) ->> 'lvl'),
  'tee',
  'a fresh verdict can be claimed once');

select extensions.is(
  public.pd_attestation_claim((select body from token_claim)),
  null::jsonb,
  'and not twice');

-- ---------------------------------------------------------------------------
-- a verdict minted before this migration (no jti, no kfp) is not upgraded, it is refused
-- ---------------------------------------------------------------------------
select extensions.is(
  public.pd_attestation_level(
    pg_temp.attestation_token('strongbox', 600, 'com.jeffers.phonediary', null, null)
  ),
  null::text,
  'a verdict with no single-use identifier and no attested key proves nothing');

-- ---------------------------------------------------------------------------
-- a tampered payload, an expired token and another app's token are all "unverified"
-- ---------------------------------------------------------------------------
select extensions.is(
  public.pd_attestation_level(
    -- A valid `tee` token with its payload rewritten to claim `strongbox`: the MAC now
    -- covers different bytes.
    'pda1.'
    || rtrim(translate(replace(encode(convert_to(
         jsonb_build_object('v', 2, 'lvl', 'strongbox', 'app', 'com.jeffers.phonediary',
                            'jti', 'jti0000000000000002', 'kfp', repeat('ab', 32),
                            'exp', extract(epoch from now())::bigint + 600)::text, 'utf8'),
         'base64'), chr(10), ''), '+/', '-_'), '=')
    || '.' || (string_to_array(pg_temp.attestation_token('tee', 600), '.'))[3]
  ),
  null::text,
  'editing the payload breaks the MAC');

select extensions.is(
  public.pd_attestation_level(pg_temp.attestation_token('tee', -60)),
  null::text,
  'an expired token is refused');

select extensions.is(
  public.pd_attestation_level(pg_temp.attestation_token('tee', 600, 'com.example.repackaged')),
  null::text,
  'a token attested for another package is refused');

select extensions.is(
  public.pd_attestation_level('pda1.not.a.number'),
  null::text,
  'a token that is not a token is refused, not raised');

-- ---------------------------------------------------------------------------
-- The opt-in for a mandatory verdict was retired with the app.* GUC plumbing
-- (20261220050000): attestation is optional and a verdict is recorded as
-- verified or unverified from public.host_secrets alone, never from a session
-- setting. A phone with no verdict therefore enrolls, and the level is what says
-- whether it could attest. (An earlier version of this file set the GUC and
-- expected ATTESTATION_REQUIRED; nothing reads it any more.)
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000006","role":"authenticated"}';

select extensions.lives_ok(
  format(
    $$select public.rpc_enroll_device_v1('REQUIRED', 'No verdict', %L, 'fp-attest-req-0006', 'install-attest-0006')$$,
    (select body from pem)
  ),
  'an unattested phone enrolls: attestation is optional, not a session setting');

reset role;
select extensions.is(
  (select consumed_at is not null from public.enrollment_sessions
   where code_hash = extensions.digest('REQUIRED', 'sha256')),
  true,
  'and its pairing code is spent');

set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000007","role":"authenticated"}';

select extensions.lives_ok(
  format(
    $$select public.rpc_enroll_device_v1('REQUIRE2', 'Attested', %L, 'fp-attest-req-0007', 'install-attest-0007', %L)$$,
    (select body from pem),
    pg_temp.attestation_token('tee', 600, 'com.jeffers.phonediary', 'jti0000000000000007')
  ),
  'the same deployment accepts a phone that brought a verdict');

reset role;
reset app.attestation_required;
select extensions.is(
  (select attestation_level from public.devices where install_id = 'install-attest-0007'),
  'tee',
  'and records the level it verified');

-- ---------------------------------------------------------------------------
-- burning a challenge: the one unauthenticated write, and its limits
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_attestation_challenge_burn_v1('challenge-jti-0001', now() + interval '10 minutes'),
  true,
  'a fresh challenge identifier is burned');

select extensions.is(
  public.rpc_attestation_challenge_burn_v1('challenge-jti-0001', now() + interval '10 minutes'),
  false,
  'and the second presentation of the same one says so');

select extensions.throws_ok(
  $$ select public.rpc_attestation_challenge_burn_v1('short', now() + interval '10 minutes') $$,
  'PT400', 'VALIDATION_FAILED',
  'an identifier that is not an identifier is refused');

select extensions.throws_ok(
  $$ select public.rpc_attestation_challenge_burn_v1('challenge-jti-0002', now() - interval '1 minute') $$,
  'PT400', 'VALIDATION_FAILED',
  'a challenge that has already expired is refused');

select extensions.is(
  (select expires_at <= now() + interval '16 minutes'
     from public.consumed_attestation_jtis
    where jti = 'challenge-jti-0001'),
  true,
  'an identifier is never stored past the token it guards');

-- The phone calls the burn before it has an account, so the anon role must be able to
-- execute it; the table itself must stay invisible to every API role.
set local role anon;
select extensions.is(
  public.rpc_attestation_challenge_burn_v1('challenge-jti-0003', now() + interval '10 minutes'),
  true,
  'an unauthenticated caller can spend a challenge it holds');
reset role;

select extensions.throws_ok(
  $$ set local role authenticated; select count(*) from public.consumed_attestation_jtis $$,
  '42501', null,
  'but no API role can read the ledger of spent identifiers');

-- ---------------------------------------------------------------------------
-- a database with no shared secret cannot verify a token, and says so by ignoring it
-- ---------------------------------------------------------------------------
-- KB-S0-1B1: absent from `host_secrets` is what "no secret configured" now means. A
-- session `set app.*` cannot substitute one, which is the whole point of the move.
delete from public.host_secrets where name = 'attestation_secret';
select extensions.is(
  public.pd_attestation_level(pg_temp.attestation_token('strongbox', 600, 'com.jeffers.phonediary', 'jti0000000000000008')),
  null::text,
  'without a host secret a token is unverifiable, not trusted');

select extensions.is(
  (set_config('app.attestation_secret', 'test-attestation-secret', true)
     is not null)::boolean
  and public.pd_attestation_level(
        pg_temp.attestation_token('strongbox', 600, 'com.jeffers.phonediary', 'jti0000000000000009')
      ) is null,
  true,
  'a session-level app.attestation_secret cannot stand in for the host secret');

-- ---------------------------------------------------------------------------
-- re-enrollment without a token does not erase what was already known
-- ---------------------------------------------------------------------------
insert into public.host_secrets (name, secret)
values ('attestation_secret', 'test-attestation-secret-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('AGAIN001', 'Pixel 8', (select body from pem),
                               'fp-attest-good-0002', 'install-attest-0002')) ->> 'reused',
  'true',
  'the same installation pairing again adopts its row');

reset role;
select extensions.is(
  (select attestation_level from public.devices where install_id = 'install-attest-0002'),
  'strongbox',
  'and a re-enrollment with no token keeps the level already verified');

select * from extensions.finish();
rollback;
