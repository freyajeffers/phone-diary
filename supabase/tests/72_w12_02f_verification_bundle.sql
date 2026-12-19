-- 72 — Wave W12-02F: the symmetric verification bundle (rpc_verification_bundle_v1)
--
-- What this file proves
-- ---------------------
-- The offline verifier (`tools/verify-family-chain.mjs`) recomputes every hash from the
-- text this RPC exports. If the export renders anything differently from what Postgres
-- hashed — a timestamp in another timezone, a jsonb in another key order, an event
-- payload via JSON.stringify instead of `::text` — the verifier fails on honest data.
-- That is what most of this file is: take the exported text, recompute the hash the
-- database wrote, and require them to be equal.
--
-- The rest is access: every member (owner, parent, *viewer* — the child) may export,
-- a stranger gets PT404, there is no SELECT grant on the tables the bundle reads, and no
-- ingress metadata (ip_hash, request_id value) rides along.
--
-- pgTAP: run with `supabase test db` or `tools/migrate/run.sh`.
begin;

create extension if not exists pgtap with schema extensions;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

select extensions.plan(29);

-- A seeded developer stack already holds one active signing key and the table allows
-- only one; this transaction retires it and rolls the change back with everything else.
update public.signing_keys set status = 'retired', retired_at = now() where status = 'active';

-- ---------------------------------------------------------------------------
-- Fixtures: a household with an owner, a co-parent, a child (viewer) and a stranger
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('e1000000-0000-4000-8000-000000000001', 'w12f-owner@example.test', now()),
  ('e1000000-0000-4000-8000-000000000002', 'w12f-parent@example.test', now()),
  ('e1000000-0000-4000-8000-000000000003', 'w12f-child@example.test', now()),
  ('e1000000-0000-4000-8000-000000000004', 'w12f-stranger@example.test', now()),
  ('e1000000-0000-4000-8000-000000000005', 'w12f-other@example.test', now());

insert into public.users (id, display_name)
select id, 'w12f fixture' from auth.users where id::text like 'e1000000-%';

insert into public.families (id, name, created_by, timezone) values
  ('e2000000-0000-4000-8000-0000000000f1', 'Verification House',
   'e1000000-0000-4000-8000-000000000001', 'UTC'),
  ('e2000000-0000-4000-8000-0000000000f2', 'Quiet House',
   'e1000000-0000-4000-8000-000000000005', 'UTC'),
  ('e2000000-0000-4000-8000-0000000000f3', 'Other House',
   'e1000000-0000-4000-8000-000000000005', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e2000000-0000-4000-8000-0000000000f1', 'e1000000-0000-4000-8000-000000000001', 'owner', 'active'),
  ('e2000000-0000-4000-8000-0000000000f1', 'e1000000-0000-4000-8000-000000000002', 'parent', 'active'),
  ('e2000000-0000-4000-8000-0000000000f1', 'e1000000-0000-4000-8000-000000000003', 'viewer', 'active'),
  ('e2000000-0000-4000-8000-0000000000f2', 'e1000000-0000-4000-8000-000000000005', 'owner', 'active'),
  ('e2000000-0000-4000-8000-0000000000f3', 'e1000000-0000-4000-8000-000000000005', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id)
values
  ('e3000000-0000-4000-8000-0000000000d1', 'e2000000-0000-4000-8000-0000000000f1',
   'e1000000-0000-4000-8000-000000000003', 'Verification phone', 'key-w12f-pem',
   'fp-w12f-0000000001', 'active', 'install-w12f-1');

insert into public.signing_keys (key_id, public_key_pem, status)
values ('w12f-key', 'pem-w12f-server', 'active');

-- Three events on the phone (real hash chain via the insert trigger) and two audit
-- entries appended through the sanctioned writer, one of them a Class D read.
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  payload, retention_expires_at)
values
  ('e2000000-0000-4000-8000-0000000000f1', 'e3000000-0000-4000-8000-0000000000d1',
   'e4000000-0000-4000-8000-000000000001', 'NOTIFICATION_POSTED', now() - interval '3 minutes',
   now() - interval '2 minutes', '{"package_name":"com.example.chat","title":"hello"}'::jsonb,
   now() + interval '30 days'),
  ('e2000000-0000-4000-8000-0000000000f1', 'e3000000-0000-4000-8000-0000000000d1',
   'e4000000-0000-4000-8000-000000000002', 'NOTIFICATION_POSTED', now() - interval '2 minutes',
   now() - interval '1 minute', '{"package_name":"com.example.chat","title":"again"}'::jsonb,
   now() + interval '30 days'),
  -- No consent row for this phone, so the redaction trigger removes `title` before the
  -- row is stored. Its hash has to cover what is stored, not what arrived.
  ('e2000000-0000-4000-8000-0000000000f1', 'e3000000-0000-4000-8000-0000000000d1',
   'e4000000-0000-4000-8000-000000000003', 'NOTIFICATION_POSTED', now() - interval '1 minute',
   now(), '{"package_name":"com.example.chat","title":"redacted before storage"}'::jsonb,
   now() + interval '30 days');

-- An ingress header, so the bundle's "no metadata" assertion is about a real value.
select set_config('request.headers',
  '{"x-request-id":"req-w12f-must-not-leak","cf-connecting-ip":"203.0.113.77"}', true);
select public.append_audit(
  'e2000000-0000-4000-8000-0000000000f1', 'user', 'e1000000-0000-4000-8000-000000000001',
  'POLICY_PUBLISHED', 'device', 'e3000000-0000-4000-8000-0000000000d1',
  '{"revision": 1}'::jsonb);
select set_config('request.headers', '{}', true);
select public.append_audit(
  'e2000000-0000-4000-8000-0000000000f1', 'user', 'e1000000-0000-4000-8000-000000000001',
  'READ_SENSITIVE_DATA', 'device', 'e3000000-0000-4000-8000-0000000000d1',
  '{"category": "diary", "rows": 2}'::jsonb);
-- The other house gets an entry too, so "only this family's rows" can be checked.
select public.append_audit(
  'e2000000-0000-4000-8000-0000000000f3', 'user', 'e1000000-0000-4000-8000-000000000005',
  'OTHER_HOUSE_ACTION', null, null, '{}'::jsonb);

-- One policy revision carrying both signatures and the base64 signed payload.
insert into public.policies (id, family_id, device_id, status, current_revision, created_by)
values ('e5000000-0000-4000-8000-0000000000a1', 'e2000000-0000-4000-8000-0000000000f1',
        'e3000000-0000-4000-8000-0000000000d1', 'published', 1,
        'e1000000-0000-4000-8000-000000000001');
insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256,
  signature, signing_key_id, published_by, envelope_version, signed_payload, parent_cosignature)
values (
  'e5000000-0000-4000-8000-0000000000a1', 'e2000000-0000-4000-8000-0000000000f1',
  'e3000000-0000-4000-8000-0000000000d1', 1,
  '{"revision": 1, "rules": {"apps": []}}'::jsonb,
  '{"key_id": "w12f-key"}'::jsonb,
  encode(extensions.digest('{"revision": 1, "rules": {"apps": []}}', 'sha256'), 'hex'),
  repeat('A', 88), 'w12f-key', 'e1000000-0000-4000-8000-000000000001', 2,
  encode(decode('50445f504f4c4943595f563100', 'hex') || convert_to('{"policy_version":1}', 'UTF8'), 'base64'),
  jsonb_build_object(
    'parent_key_id', 'fp-w12f-parent-0001', 'scheme', 'ed25519',
    'signature_b64', repeat('B', 88), 'challenge_b64url', 'w12f-challenge',
    'authenticator_data_b64url', null, 'client_data_json_b64url', null));
insert into public.family_parent_keys (
  family_id, user_id, key_fingerprint, public_key_pem, scheme, status)
values ('e2000000-0000-4000-8000-0000000000f1', 'e1000000-0000-4000-8000-000000000002',
        'fp-w12f-parent-0001', 'pem-w12f-parent', 'ed25519', 'active');

-- A witness checkpoint written by the real job.
select public.job_witness_checkpoint_v1();

-- ---------------------------------------------------------------------------
-- Access: owner, parent and viewer; never a stranger
-- ---------------------------------------------------------------------------
-- One captured bundle, so every later assertion reads the same export the owner saw.
create temporary table owner_bundle (b jsonb);
grant insert, select on owner_bundle to authenticated;

set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-4000-8000-000000000001","role":"authenticated"}';
insert into owner_bundle select public.rpc_verification_bundle_v1('e2000000-0000-4000-8000-0000000000f1');

select extensions.is((select b->>'role' from owner_bundle), 'owner', 'the owner gets the bundle, named as owner');

set local request.jwt.claims = '{"sub":"e1000000-0000-4000-8000-000000000002","role":"authenticated"}';
select extensions.is(
  public.rpc_verification_bundle_v1('e2000000-0000-4000-8000-0000000000f1')->>'role',
  'parent', 'a parent gets the bundle');

set local request.jwt.claims = '{"sub":"e1000000-0000-4000-8000-000000000003","role":"authenticated"}';
select extensions.is(
  public.rpc_verification_bundle_v1('e2000000-0000-4000-8000-0000000000f1')->>'role',
  'viewer', 'a viewer (the child) gets the bundle too — symmetric verification');
select extensions.is(
  public.rpc_verification_bundle_v1('e2000000-0000-4000-8000-0000000000f1')
    #>> '{audit,chain,head_hash}',
  (select b #>> '{audit,chain,head_hash}' from owner_bundle),
  'the child sees the same audit head the owner sees');

set local request.jwt.claims = '{"sub":"e1000000-0000-4000-8000-000000000004","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_verification_bundle_v1('e2000000-0000-4000-8000-0000000000f1')$$,
  'PT404', 'NOT_FOUND', 'a stranger is told the household does not exist');

reset role;

select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_verification_bundle_v1(uuid, integer, integer)', 'execute'),
  'authenticated may execute the bundle RPC');
select extensions.ok(
  not has_function_privilege('anon', 'public.rpc_verification_bundle_v1(uuid, integer, integer)', 'execute'),
  'anon may not execute it');

-- ---------------------------------------------------------------------------
-- Link 1 — the exported audit text recomputes to the hashes the database wrote
-- ---------------------------------------------------------------------------
select extensions.is(
  jsonb_array_length((select b #> '{audit,entries}' from owner_bundle))::bigint,
  (select seq from public.family_chain where family_id = 'e2000000-0000-4000-8000-0000000000f1'),
  'every audit entry of the family is in the bundle (count == family_chain.seq)');

select extensions.is(
  (select b #>> '{audit,entries,0,prev_hash}' from owner_bundle),
  repeat('0', 64), 'the first exported entry links to genesis');

select extensions.is(
  (select b #>> '{audit,entries,-1,entry_hash}' from owner_bundle),
  (select head_hash from public.family_chain where family_id = 'e2000000-0000-4000-8000-0000000000f1'),
  'the last exported entry is family_chain.head_hash');

-- The bundle names the formula each entry was written with (R6-06): version 1 is the
-- historical payload, version 2 also covers actor_type and target_type. Recomputed here the way
-- an offline verifier does it — from the exported text, honouring the tag.
select extensions.is(
  (select encode(extensions.digest(
            case
              when coalesce((e->>'hash_version')::int, 1) >= 2 then
                'v2|' || (e->>'prev_hash') || '|' || coalesce(e->>'actor_type', '')
                || '|' || coalesce(e->>'actor_id', '') || '|' || (e->>'action')
                || '|' || coalesce(e->>'target_type', '')
                || '|' || coalesce(e->>'target_id', '') || '|' || (e->>'detail_text')
                || '|' || (e->>'created_text')
              else
                (e->>'prev_hash') || '|' || (e->>'action') || '|' || coalesce(e->>'actor_id', '')
                || '|' || coalesce(e->>'target_id', '') || '|' || (e->>'detail_text')
                || '|' || (e->>'created_text')
            end, 'sha256'), 'hex')
   from owner_bundle, jsonb_array_elements(b #> '{audit,entries}') e
   order by (e->>'created_text') desc
   limit 1),
  (select b #>> '{audit,entries,-1,entry_hash}' from owner_bundle),
  'recomputing the newest entry from the exported text reproduces entry_hash');

select extensions.is(
  (select count(*)::int from owner_bundle, jsonb_array_elements(b #> '{audit,entries}') e
    where e->>'entry_hash' <> encode(extensions.digest(
      case
        when coalesce((e->>'hash_version')::int, 1) >= 2 then
          'v2|' || (e->>'prev_hash') || '|' || coalesce(e->>'actor_type', '')
          || '|' || coalesce(e->>'actor_id', '') || '|' || (e->>'action')
          || '|' || coalesce(e->>'target_type', '')
          || '|' || coalesce(e->>'target_id', '') || '|' || (e->>'detail_text')
          || '|' || (e->>'created_text')
        else
          (e->>'prev_hash') || '|' || (e->>'action') || '|' || coalesce(e->>'actor_id', '')
          || '|' || coalesce(e->>'target_id', '') || '|' || (e->>'detail_text')
          || '|' || (e->>'created_text')
      end, 'sha256'), 'hex')),
  0, 'every exported audit entry recomputes from its exported text');

select extensions.is(
  (select bool_and(e->>'action' <> 'OTHER_HOUSE_ACTION')
   from owner_bundle, jsonb_array_elements(b #> '{audit,entries}') e),
  true, 'another household''s audit entries are not in the bundle');

select extensions.ok(
  (select position('req-w12f-must-not-leak' in b::text) = 0 and position('203.0.113.77' in b::text) = 0
   from owner_bundle),
  'no ingress metadata (request id value, client address) rides in the bundle');

select extensions.ok(
  (select position('"ip_hash"' in b::text) = 0 from owner_bundle),
  'the bundle has no ip_hash field');

select extensions.is(
  (select jsonb_array_length(b #> '{audit,sensitive_reads}') >= 1
      and exists (select 1 from jsonb_array_elements(b #> '{audit,sensitive_reads}') r
                   where r->>'action' = 'READ_SENSITIVE_DATA')
   from owner_bundle),
  true, 'the sensitive-read ledger is in the bundle, visible to the child');

select extensions.is(
  (select array_agg(e->>'entry_hash')
   from owner_bundle, jsonb_array_elements(b #> '{audit,entries}') e),
  (select array_agg(a.entry_hash order by a.created_at, a.id)
   from public.audit_log a where a.family_id = 'e2000000-0000-4000-8000-0000000000f1'),
  'entries are exported in chain order (created_at, id)');

-- ---------------------------------------------------------------------------
-- Link 2 — device chains
-- ---------------------------------------------------------------------------
select extensions.is(
  (select jsonb_array_length(b #> '{device_chains,0,rows}') from owner_bundle),
  3, 'all three device events are in the chain');

select extensions.is(
  (select count(*)::int
   from owner_bundle, jsonb_array_elements(b #> '{device_chains,0,rows}') r
   where (r->>'payload_text')::jsonb ? 'title'),
  0, 'the row whose title was withheld by consent carries no title in the export');

select extensions.is(
  (select count(*)::int
   from owner_bundle, jsonb_array_elements(b #> '{device_chains,0,rows}') r
   where r->>'entry_hash' = encode(extensions.digest(
     coalesce(r->>'prev_hash', '') || '|' || (r->>'event_id') || '|' || (r->>'payload_text'),
     'sha256'), 'hex')),
  3, 'every exported device event — including the redacted one — recomputes from its stored payload');

select extensions.is(
  (select b #>> '{device_chains,0,window,head_hash}' from owner_bundle),
  (select b #>> '{device_chains,0,rows,-1,entry_hash}' from owner_bundle),
  'the window head is the last row''s entry_hash');

select extensions.is(
  (select count(*)::int from (
     select t.r, lag(t.r->>'entry_hash') over (order by t.n) as prev_entry
     from owner_bundle,
          jsonb_array_elements(b #> '{device_chains,0,rows}') with ordinality as t(r, n)
   ) s where s.prev_entry is not null and (s.r->>'prev_hash') <> s.prev_entry),
  0, 'each exported device row links to the one before it (ties broken by event_id, as the trigger does)');

-- ---------------------------------------------------------------------------
-- Link 3 and 4 — proofs, policies and co-signatures
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from owner_bundle, jsonb_array_elements(b->'policies') p
    where p->>'revision' = '1' and p->'parent_cosignature' is not null),
  1, 'the policy revision carries its parent co-signature');

select extensions.ok(
  (select get_byte(decode(p->>'signed_payload', 'base64'), 12) = 0
      and encode(substring(decode(p->>'signed_payload', 'base64') from 1 for 12), 'escape') = 'PD_POLICY_V1'
   from owner_bundle, jsonb_array_elements(b->'policies') p
   where p->>'revision' = '1'),
  'signed_payload decodes to the domain tag plus a NUL (base64 because Postgres text cannot hold NUL)');

-- ---------------------------------------------------------------------------
-- Link 5 — the witness checkpoint recomputes from its exported fields
-- ---------------------------------------------------------------------------
select extensions.ok(
  (select jsonb_array_length(b #> '{witness,checkpoints}') >= 1 from owner_bundle),
  'the witness checkpoint written by job_witness_checkpoint_v1 is in the bundle');

select extensions.is(
  (select encode(extensions.digest(
            (c->>'previous_sha256') || '|' || (c->>'catalog_canonical') || '|' || (c->>'stamp'),
            'sha256'), 'hex')
   from owner_bundle, jsonb_array_elements(b #> '{witness,checkpoints}') c
   order by (c->>'seq')::bigint desc
   limit 1),
  (select c->>'checkpoint_sha256'
   from owner_bundle, jsonb_array_elements(b #> '{witness,checkpoints}') c
   order by (c->>'seq')::bigint desc
   limit 1),
  'the newest checkpoint hash recomputes from previous_sha256, catalog_canonical and stamp');

select extensions.is(
  (select c->>'catalog_canonical'
   from owner_bundle, jsonb_array_elements(b #> '{witness,checkpoints}') c
   order by (c->>'seq')::bigint desc
   limit 1),
  (select string_agg(e.key || '=' || e.value, '|' order by e.key)
   from public.witness_checkpoints w, jsonb_each_text(w.catalog_digest) e
   where w.seq = (select max(seq) from public.witness_checkpoints)),
  'catalog_canonical is the flattened digest the checkpoint hash was computed over');

-- ---------------------------------------------------------------------------
-- Truncation and the empty household
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-4000-8000-000000000001","role":"authenticated"}';
select extensions.ok(
  public.rpc_verification_bundle_v1('e2000000-0000-4000-8000-0000000000f1', 10, 1)
    #>> '{audit,truncated}' = 'true',
  'a capped export says so instead of pretending the window is the whole chain');

set local request.jwt.claims = '{"sub":"e1000000-0000-4000-8000-000000000005","role":"authenticated"}';
select extensions.ok(
  public.rpc_verification_bundle_v1('e2000000-0000-4000-8000-0000000000f2')
    #> '{audit,entries}' = '[]'::jsonb
  and public.rpc_verification_bundle_v1('e2000000-0000-4000-8000-0000000000f2')
    #>> '{audit,chain,head_hash}' = repeat('0', 64),
  'a household with no history exports an empty chain at genesis');

rollback;
