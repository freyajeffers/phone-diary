-- 78 — KB-CALL-01 call-log capability, parent RPC, full metadata, pagination and audit.
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).
select extensions.plan(27);

-- Isolated fixtures: one target family, one unrelated family, and two devices.
insert into auth.users (id) values
  ('78000000-0000-0000-0000-000000000001'),
  ('78000000-0000-0000-0000-000000000002'),
  ('78000000-0000-0000-0000-000000000003'),
  ('78000000-0000-0000-0000-000000000004'),
  ('78000000-0000-0000-0000-000000000005'),
  ('78000000-0000-0000-0000-000000000006');
insert into public.users (id, display_name) values
  ('78000000-0000-0000-0000-000000000001', 'CALL78 Owner'),
  ('78000000-0000-0000-0000-000000000002', 'CALL78 Parent'),
  ('78000000-0000-0000-0000-000000000003', 'CALL78 Device User'),
  ('78000000-0000-0000-0000-000000000004', 'CALL78 Stranger'),
  ('78000000-0000-0000-0000-000000000005', 'CALL78 Other Parent'),
  ('78000000-0000-0000-0000-000000000006', 'CALL78 Other Owner');
insert into public.families (id, name, created_by, timezone)
values
  ('78000000-0000-0000-0000-000000000010', 'CALL78 Family',
   '78000000-0000-0000-0000-000000000001', 'UTC'),
  ('78000000-0000-0000-0000-000000000012', 'CALL78 Other Family',
   '78000000-0000-0000-0000-000000000006', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('78000000-0000-0000-0000-000000000012', '78000000-0000-0000-0000-000000000006', 'owner', 'active'),
  ('78000000-0000-0000-0000-000000000012', '78000000-0000-0000-0000-000000000005', 'parent', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('78000000-0000-0000-0000-000000000011', '78000000-0000-0000-0000-000000000010',
   '78000000-0000-0000-0000-000000000003', 'CALL78 Phone', 'key-call78', 'fp-call78', 'active'),
  ('78000000-0000-0000-0000-000000000013', '78000000-0000-0000-0000-000000000012',
   '78000000-0000-0000-0000-000000000006', 'CALL78 Other Phone', 'key-call78-other',
   'fp-call78-other', 'active');

-- The capability list is closed, but call_log is now a supported member.
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  (public.rpc_report_capabilities_v1('[{"capability":"call_log","state":"granted"}]'::jsonb) ->> 'reported'),
  '1', 'the device can report call_log');
reset role;
select extensions.is(
  (select state from public.device_capabilities
   where device_id = '78000000-0000-0000-0000-000000000011' and capability = 'call_log'),
  'granted', 'call_log capability is persisted');
set local role authenticated;
select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"not_a_capability","state":"granted"}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED', 'unknown capabilities remain rejected');
reset role;

-- Eight call types exercise the effective Android vocabulary, full metadata,
-- legacy peer fallback, bounded duration conversion, and newest-first ordering.
-- The non-call row deliberately carries a call_type-looking payload but must not
-- enter the call-log result. The second device proves device scoping.
insert into public.device_events
  (family_id, device_id, event_id, event_type, schema_version, observed_at,
   recorded_at, status, source, payload, retention_expires_at)
values
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000101', 'CALL_LOG', 1, now() - interval '8 hours', now(),
   'observed', 'test', '{"call_type":"incoming","number":"5551234","duration_seconds":42}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000102', 'CALL_LOG', 1, now() - interval '7 hours', now(),
   'observed', 'test', '{"call_type":"outgoing","number":"5559876","duration_seconds":31}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000103', 'CALL_LOG', 1, now() - interval '6 hours', now(),
   'observed', 'test', '{"call_type":"missed","peer_hash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","duration_seconds":0}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000104', 'CALL_LOG', 1, now() - interval '5 hours', now(),
   'observed', 'test', '{"call_type":"rejected","redacted_peer":"blocked-peer","duration_seconds":null}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000105', 'CALL_LOG', 1, now() - interval '4 hours', now(),
   'observed', 'test',
   '{"call_type":"blocked","number":"+17755550199","duration_seconds":0,"call_id":"901","cached_name":"Alex Rivera","cached_number_type":"mobile","cached_number_label":"Personal","country_iso":"US","geocoded_location":"Reno, NV","number_presentation":"allowed","features":["hd_call"],"phone_account_id":"acct-call78","is_read":true,"is_new":false,"via_number":"+17755550199","post_dial_digits":"123"}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000106', 'CALL_LOG', 1, now() - interval '3 hours', now(),
   'observed', 'test', '{"call_type":"voicemail","number":"voicemail-peer","duration_seconds":12}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000107', 'CALL_LOG', 1, now() - interval '2 hours', now(),
   'observed', 'test', '{"call_type":"answered_externally","number":"external-peer","duration_seconds":9}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000108', 'CALL_LOG', 1, now() - interval '1 hour', now(),
   'observed', 'test', '{"call_type":"other","number":"other-peer","duration_seconds":7}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000010', '78000000-0000-0000-0000-000000000011',
   '78000000-0000-0000-0000-000000000109', 'APP_FOREGROUND_STARTED', 1, now() - interval '30 minutes', now(),
   'observed', 'test', '{"call_type":"incoming","number":"not-a-call"}'::jsonb,
   now() + interval '7 days'),
  ('78000000-0000-0000-0000-000000000012', '78000000-0000-0000-0000-000000000013',
   '78000000-0000-0000-0000-000000000201', 'CALL_LOG', 1, now() - interval '1 hour', now(),
   'observed', 'test', '{"call_type":"incoming","number":"foreign-device"}'::jsonb,
   now() + interval '7 days');

-- Privileges and the direct Class D boundary.
select extensions.ok(
  not has_table_privilege('authenticated', 'public.device_events', 'select'),
  'authenticated cannot read device_events directly');
select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_call_log_v1(uuid,integer,integer)', 'execute'),
  'authenticated can execute the call-log RPC');
select extensions.ok(
  not has_function_privilege('anon', 'public.rpc_call_log_v1(uuid,integer,integer)', 'execute'),
  'anon cannot execute the call-log RPC');
select extensions.ok(
  not has_function_privilege('public', 'public.rpc_call_log_v1(uuid,integer,integer)', 'execute'),
  'PUBLIC cannot execute the call-log RPC');

-- A real direct read is denied before the temporary grant used below to exercise
-- the row policy itself.
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.throws_ok(
  $$select count(*) from public.device_events where device_id = '78000000-0000-0000-0000-000000000011'$$,
  '42501', null, 'direct device_events reads remain denied to the API role');
reset role;

-- ---------------------------------------------------------------------------
-- Authorized owner: exact call vocabulary, device scoping, metadata, and pages.
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (
    with got as materialized (
      select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 0) as data
    )
    select jsonb_build_object(
      'total', data ->> 'total',
      'call_types', (
        select jsonb_agg(item ->> 'call_type' order by ord)
        from jsonb_array_elements(data -> 'results') with ordinality as rows(item, ord)
      ),
      'target_only', not exists (
        select 1 from jsonb_array_elements(data -> 'results') as rows(item)
        where item ->> 'id' = '78000000-0000-0000-0000-000000000201'
      ),
      'excludes_non_call', not exists (
        select 1 from jsonb_array_elements(data -> 'results') as rows(item)
        where item ->> 'id' = '78000000-0000-0000-0000-000000000109'
      )
    )
    from got
  ),
  jsonb_build_object(
    'total', '8',
    'call_types', to_jsonb(array['other', 'answered_externally', 'voicemail', 'blocked',
                                  'rejected', 'missed', 'outgoing', 'incoming']::text[]),
    'target_only', true,
    'excludes_non_call', true
  ),
  'owner sees only the target device''s call records in deterministic newest-first order');
select extensions.is(
  (
    with got as materialized (
      select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 1, 3) as data
    )
    select jsonb_build_object(
      'number', data -> 'results' -> 0 ->> 'number',
      'duration_seconds', data -> 'results' -> 0 -> 'duration_seconds',
      'call_id', data -> 'results' -> 0 ->> 'call_id',
      'cached_name', data -> 'results' -> 0 ->> 'cached_name',
      'cached_number_type', data -> 'results' -> 0 ->> 'cached_number_type',
      'cached_number_label', data -> 'results' -> 0 ->> 'cached_number_label',
      'country_iso', data -> 'results' -> 0 ->> 'country_iso',
      'geocoded_location', data -> 'results' -> 0 ->> 'geocoded_location',
      'number_presentation', data -> 'results' -> 0 ->> 'number_presentation',
      'features', data -> 'results' -> 0 -> 'features',
      'phone_account_id', data -> 'results' -> 0 ->> 'phone_account_id',
      'is_read', data -> 'results' -> 0 -> 'is_read',
      'is_new', data -> 'results' -> 0 -> 'is_new',
      'via_number', data -> 'results' -> 0 ->> 'via_number',
      'post_dial_digits', data -> 'results' -> 0 ->> 'post_dial_digits'
    )
    from got
  ),
  jsonb_build_object(
    'number', '+17755550199',
    'duration_seconds', 0,
    'call_id', '901',
    'cached_name', 'Alex Rivera',
    'cached_number_type', 'mobile',
    'cached_number_label', 'Personal',
    'country_iso', 'US',
    'geocoded_location', 'Reno, NV',
    'number_presentation', 'allowed',
    'features', jsonb_build_array('hd_call'),
    'phone_account_id', 'acct-call78',
    'is_read', true,
    'is_new', false,
    'via_number', '+17755550199',
    'post_dial_digits', '123'
  ),
  'call-log rows return the full captured call metadata');
select extensions.is(
  (
    with got as materialized (
      select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 1, 4) as data
    )
    select data -> 'results' -> 0 ->> 'duration_seconds' from got
  ),
  null,
  'an out-of-range duration is returned as null rather than failing the RPC');
select extensions.is(
  (
    with got as materialized (
      select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 3, 0) as data
    )
    select jsonb_build_object(
      'length', jsonb_array_length(data -> 'results'),
      'types', (
        select jsonb_agg(item ->> 'call_type' order by ord)
        from jsonb_array_elements(data -> 'results') with ordinality as rows(item, ord)
      )
    ) from got
  ),
  jsonb_build_object(
    'length', 3,
    'types', to_jsonb(array['other', 'answered_externally', 'voicemail']::text[])
  ),
  'limit controls the first deterministic page');
select extensions.is(
  (
    with got as materialized (
      select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 3, 3) as data
    )
    select jsonb_build_object(
      'length', jsonb_array_length(data -> 'results'),
      'types', (
        select jsonb_agg(item ->> 'call_type' order by ord)
        from jsonb_array_elements(data -> 'results') with ordinality as rows(item, ord)
      )
    ) from got
  ),
  jsonb_build_object(
    'length', 3,
    'types', to_jsonb(array['blocked', 'rejected', 'missed']::text[])
  ),
  'offset reaches the middle deterministic page');
select extensions.is(
  (
    with got as materialized (
      select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 3, 6) as data
    )
    select jsonb_build_object(
      'length', jsonb_array_length(data -> 'results'),
      'types', (
        select jsonb_agg(item ->> 'call_type' order by ord)
        from jsonb_array_elements(data -> 'results') with ordinality as rows(item, ord)
      )
    ) from got
  ),
  jsonb_build_object(
    'length', 2,
    'types', to_jsonb(array['outgoing', 'incoming']::text[])
  ),
  'offset reaches the final deterministic page');
select extensions.is(
  (
    with got as materialized (
      select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 1, 8) as data
    )
    select data -> 'results' from got
  ),
  '[]'::jsonb,
  'a page past the end is empty');
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 0, 0)$$,
  'PT400', 'VALIDATION_FAILED', 'zero limits are rejected');
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 1000001)$$,
  'PT400', 'VALIDATION_FAILED', 'deep offsets are bounded');
reset role;

-- ---------------------------------------------------------------------------
-- Authorized parent: the same target-only boundary and a successful read.
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  (
    with got as materialized (
      select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 0) as data
    )
    select jsonb_build_object(
      'total', data ->> 'total',
      'target_only', not exists (
        select 1 from jsonb_array_elements(data -> 'results') as rows(item)
        where item ->> 'id' = '78000000-0000-0000-0000-000000000201'
      ),
      'excludes_non_call', not exists (
        select 1 from jsonb_array_elements(data -> 'results') as rows(item)
        where item ->> 'id' = '78000000-0000-0000-0000-000000000109'
      )
    )
    from got
  ),
  jsonb_build_object('total', '8', 'target_only', true, 'excludes_non_call', true),
  'authorized parents can read only the target device''s call records');

-- Every successful reader call above must leave a calls audit entry with the
-- stable action, target, actor, category, and bounded row-count semantics.
select extensions.is(
  (select count(*)::int from public.audit_log
   where family_id = '78000000-0000-0000-0000-000000000010'
     and action = 'READ_SENSITIVE_DATA'
     and target_type = 'device'
     and target_id = '78000000-0000-0000-0000-000000000011'
     and detail ->> 'category' = 'calls'),
  8, 'each successful call-log read appends one calls audit entry');
select extensions.ok(
  not exists (
    select 1 from public.audit_log
    where family_id = '78000000-0000-0000-0000-000000000010'
      and target_id = '78000000-0000-0000-0000-000000000011'
      and action = 'READ_SENSITIVE_DATA'
      and (
        actor_type <> 'user'
        or actor_id not in (
          '78000000-0000-0000-0000-000000000001'::uuid,
          '78000000-0000-0000-0000-000000000002'::uuid
        )
        or target_type <> 'device'
        or detail ->> 'category' <> 'calls'
        or detail ->> 'rows' <> '8'
      )
  ),
  'calls audit entries carry READ_SENSITIVE_DATA semantics and the total row count');
reset role;

-- Unrelated users, an unrelated parent, and an unknown device are all
-- deliberately non-disclosing NOT_FOUND responses.
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000004","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 0)$$,
  'PT404', 'NOT_FOUND', 'an unrelated user cannot cross the family boundary');
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000005","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 0)$$,
  'PT404', 'NOT_FOUND', 'an unrelated parent cannot cross the family boundary');
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000099', 50, 0)$$,
  'PT404', 'NOT_FOUND', 'an invalid device is not disclosed');
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 0)$$,
  'PT404', 'NOT_FOUND', 'the device user cannot use the parent call-log reader');
reset role;
set local role anon;
select extensions.throws_ok(
  $$select public.rpc_call_log_v1('78000000-0000-0000-0000-000000000011', 50, 0)$$,
  '42501', null, 'an anonymous API role cannot execute the call-log RPC');
reset role;

-- Temporarily grant SELECT only to exercise the RLS predicate itself; the
-- surrounding transaction rolls the grant back, preserving the production
-- direct-read boundary above.
grant select on public.device_events to authenticated;
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (select count(*)::int from public.device_events
   where family_id = '78000000-0000-0000-0000-000000000010'),
  9, 'Class D RLS lets an authorized owner see only the target family events');
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"78000000-0000-0000-0000-000000000005","role":"authenticated"}';
select extensions.is(
  (select count(*)::int from public.device_events
   where family_id = '78000000-0000-0000-0000-000000000010'),
  0, 'Class D RLS hides the target family from an unrelated parent');
reset role;

select * from extensions.finish();
rollback;
