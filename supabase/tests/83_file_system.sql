-- 83 — KB-FS-01: file-system collection, file event types, and the audited reader.
-- pgTAP: run with `npx supabase test db`
--
-- Three changes meet here, and each one is only real when the next one works:
--
--   1. `file_system` is a policy collection category (`policy_category_allowed`), so a
--      policy may require the collection and a child may consent to it;
--   2. `FILE_INVENTORY` and `FILE_ACTIVITY` are device event types (`event_type_allowed`),
--      so the phone has words for the metadata it collected;
--   3. `rpc_file_inventory_v1` is the one read path: owner/parent only, paginated, and
--      every call appends a `READ_SENSITIVE_DATA` entry in the `files` category.
--
-- Every closed list is pinned at both ends (the new member is in, its neighbour is still
-- out), the gate is pinned by calling it as five different people, and the reader is
-- pinned by its exact response shape, its bounds, and the audit rows it leaves behind.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(55);

-- ---------------------------------------------------------------------------
-- fixtures: two households, one phone for the inventory and one for ingest,
-- and one member of every role
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('f9000000-0000-0000-0000-000000000001'),  -- household A owner
  ('f9000000-0000-0000-0000-000000000002'),  -- household A parent
  ('f9000000-0000-0000-0000-000000000003'),  -- household A viewer
  ('f9000000-0000-0000-0000-000000000004'),  -- the child's phone account
  ('f9000000-0000-0000-0000-000000000005');  -- household B owner
insert into public.users (id, display_name) values
  ('f9000000-0000-0000-0000-000000000001', 'Files A owner'),
  ('f9000000-0000-0000-0000-000000000002', 'Files A parent'),
  ('f9000000-0000-0000-0000-000000000003', 'Files A viewer'),
  ('f9000000-0000-0000-0000-000000000004', 'Files child phone'),
  ('f9000000-0000-0000-0000-000000000005', 'Files B owner');
insert into public.families (id, name, created_by) values
  ('f9100000-0000-0000-0000-000000000001', 'Files A household',
   'f9000000-0000-0000-0000-000000000001'),
  ('f9100000-0000-0000-0000-000000000002', 'Files B household',
   'f9000000-0000-0000-0000-000000000005');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('f9100000-0000-0000-0000-000000000001', 'f9000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('f9100000-0000-0000-0000-000000000001', 'f9000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('f9100000-0000-0000-0000-000000000001', 'f9000000-0000-0000-0000-000000000003', 'viewer', 'active'),
  ('f9100000-0000-0000-0000-000000000002', 'f9000000-0000-0000-0000-000000000005', 'owner', 'active');
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  -- The phone whose inventory is read: no user account of its own.
  ('f9200000-0000-0000-0000-000000000001', 'f9100000-0000-0000-0000-000000000001',
   null, 'Inventory phone', 'key-fs-a', 'fp-fs-a', 'active'),
  -- The child's phone, which reports events through the device ingest.
  ('f9200000-0000-0000-0000-000000000002', 'f9100000-0000-0000-0000-000000000001',
   'f9000000-0000-0000-0000-000000000004', 'Ingest phone', 'key-fs-b', 'fp-fs-b', 'active');

-- ---------------------------------------------------------------------------
-- §1 the two closed lists, at both ends
-- ---------------------------------------------------------------------------
select extensions.ok(
  public.policy_category_allowed('file_system'),
  'file_system is a collection category a policy may require');

select extensions.ok(
  not public.policy_category_allowed('file_system_ish'),
  'and the category list is still closed');

select extensions.ok(
  public.event_type_allowed('FILE_INVENTORY'),
  'FILE_INVENTORY is an admitted device event type');

select extensions.ok(
  public.event_type_allowed('FILE_ACTIVITY'),
  'FILE_ACTIVITY is an admitted device event type');

select extensions.ok(
  not public.event_type_allowed('FILE_INVENTORI'),
  'and the event vocabulary is still closed to near-misses');

-- Six ordinary entries under one prefix, zero-padded so the order is the same under
-- any collation.
insert into public.device_events
  (family_id, device_id, event_id, event_type, observed_at, recorded_at,
   consent_category, payload, retention_expires_at)
select 'f9100000-0000-0000-0000-000000000001', 'f9200000-0000-0000-0000-000000000001',
       ('f9300000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid,
       'FILE_INVENTORY', now() - (g || ' minutes')::interval, now(), 'file_system',
       jsonb_build_object(
         'file_name', 'f' || lpad(g::text, 2, '0'),
         'relative_path', 'Page/f' || lpad(g::text, 2, '0'),
         'size_bytes', (g * 100)::text,
         'mime_type', 'text/plain',
         'sha256', repeat('a', 64),
         'modified_at', '2026-12-18T10:00:00Z',
         'is_directory', false),
       now() + interval '7 days'
from generate_series(1, 6) g;

insert into public.device_events
  (family_id, device_id, event_id, event_type, observed_at, recorded_at,
   consent_category, payload, retention_expires_at)
values
  ('f9100000-0000-0000-0000-000000000001', 'f9200000-0000-0000-0000-000000000001',
   'f9300000-0000-0000-0000-000000000101', 'FILE_INVENTORY', now() - interval '30 minutes',
   now(), 'file_system',
   '{"file_name":"report.pdf","relative_path":"Download/report.pdf","size_bytes":"1200","mime_type":"application/pdf","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","modified_at":"2026-12-18T10:00:00Z","is_directory":false}',
   now() + interval '7 days'),
  ('f9100000-0000-0000-0000-000000000001', 'f9200000-0000-0000-0000-000000000001',
   'f9300000-0000-0000-0000-000000000102', 'FILE_INVENTORY', now() - interval '29 minutes',
   now(), 'file_system',
   '{"file_name":"notes.txt","relative_path":"Download/notes.txt","size_bytes":"42","mime_type":"text/plain","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","modified_at":"2026-12-18T10:00:00Z","is_directory":false}',
   now() + interval '7 days'),
  ('f9100000-0000-0000-0000-000000000001', 'f9200000-0000-0000-0000-000000000001',
   'f9300000-0000-0000-0000-000000000103', 'FILE_INVENTORY', now() - interval '28 minutes',
   now(), 'file_system',
   '{"file_name":"track01.mp3","relative_path":"Music/track01.mp3","size_bytes":"900","mime_type":"audio/mpeg","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","modified_at":"2026-12-18T10:00:00Z","is_directory":false}',
   now() + interval '7 days'),
  -- Metadata that cannot be trusted is nulled per field by the view, never passed
  -- through as text and never silently dropping the entry.
  ('f9100000-0000-0000-0000-000000000001', 'f9200000-0000-0000-0000-000000000001',
   'f9300000-0000-0000-0000-000000000104', 'FILE_INVENTORY', now() - interval '27 minutes',
   now(), 'file_system',
   '{"file_name":"odd.bin","relative_path":"Tmp/odd.bin","size_bytes":"huge","mime_type":null,"sha256":"NOT-A-SHA256","modified_at":"yesterday","is_directory":"maybe"}',
   now() + interval '7 days'),
  -- An activity event for a path that also has an inventory row: same payload shape
  -- plus an action, and it must not be double-reported as a second entry.
  ('f9100000-0000-0000-0000-000000000001', 'f9200000-0000-0000-0000-000000000001',
   'f9300000-0000-0000-0000-000000000105', 'FILE_ACTIVITY', now() - interval '26 minutes',
   now(), 'file_system',
   '{"file_name":"f01","relative_path":"Page/f01","size_bytes":"100","mime_type":"text/plain","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","modified_at":"2026-12-18T10:00:00Z","is_directory":false,"action":"deleted"}',
   now() + interval '7 days');

-- 210 more entries: more than the 200-row ceiling, so the clamp is provable by counting.
insert into public.device_events
  (family_id, device_id, event_id, event_type, observed_at, recorded_at,
   consent_category, payload, retention_expires_at)
select 'f9100000-0000-0000-0000-000000000001', 'f9200000-0000-0000-0000-000000000001',
       ('f9310000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid,
       'FILE_INVENTORY', now() - (g || ' seconds')::interval, now(), 'file_system',
       jsonb_build_object(
         'file_name', 'b' || lpad(g::text, 3, '0') || '.bin',
         'relative_path', 'Bulk/b' || lpad(g::text, 3, '0'),
         'size_bytes', (g * 10)::text,
         'mime_type', 'application/octet-stream',
         'sha256', repeat('9', 64),
         'modified_at', '2026-12-18T10:00:00Z',
         'is_directory', false),
       now() + interval '7 days'
from generate_series(1, 210) g;

-- ---------------------------------------------------------------------------
-- §2 the phone's side: the device ingest accepts both file types, and the
-- trigger keeps the vocabulary closed
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000004","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(
     jsonb_build_object(
       'event_id', 'f9320000-0000-0000-0000-000000000001',
       'event_type', 'FILE_INVENTORY',
       'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
       'consent_category', 'file_system',
       'payload', jsonb_build_object(
         'file_name', 'f01-from-D2', 'relative_path', 'Page/f01', 'size_bytes', '7',
         'mime_type', 'text/plain', 'sha256', repeat('b', 64),
         'modified_at', '2026-12-18T10:00:00Z', 'is_directory', false)),
     jsonb_build_object(
       'event_id', 'f9320000-0000-0000-0000-000000000002',
       'event_type', 'FILE_ACTIVITY',
       'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
       'consent_category', 'file_system',
       'payload', jsonb_build_object(
         'file_name', 'f01', 'relative_path', 'Page/f01', 'action', 'modified'))
   )) ->> 'accepted'),
  '2', 'the phone can report both file event types through the device ingest');

select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
      'event_id', 'f9320000-0000-0000-0000-000000000003',
      'event_type', 'MADE_UP_EVENT',
      'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
      'payload', '{}'::jsonb)))$$,
  'VALIDATION_FAILED',
  'an unknown event type is still refused through the device ingest');

reset role;

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'f9200000-0000-0000-0000-000000000002'
      and event_type in ('FILE_INVENTORY', 'FILE_ACTIVITY')),
  2, 'both events are stored under their own type');

select extensions.is(
  (select payload ->> 'relative_path' from public.device_events
    where event_id = 'f9320000-0000-0000-0000-000000000001'),
  'Page/f01', 'the file metadata reaches the payload untouched');

select extensions.throws_ok(
  $$insert into public.device_events
      (family_id, device_id, event_id, event_type, observed_at, recorded_at,
       payload, retention_expires_at)
    values ('f9100000-0000-0000-0000-000000000001', 'f9200000-0000-0000-0000-000000000001',
            'f9300000-0000-0000-0000-0000000000ff', 'MADE_UP_EVENT',
            now(), now(), '{}'::jsonb, now() + interval '1 day')$$,
  'PT422', 'VALIDATION_FAILED',
  'the table trigger keeps the vocabulary closed (the RPC path keeps its PT422 since 20261219073000_ingest_pt422_passthrough.sql)');

-- ---------------------------------------------------------------------------
-- §3 the policy validator and the consent writer read the same list
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_validate_policy_v1(
     'f9200000-0000-0000-0000-000000000001',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"collection":{"required":["file_system"]}}}'::jsonb
   )) ->> 'valid',
  'true',
  'a policy requiring file_system validates');

select extensions.is(
  (public.rpc_validate_policy_v1(
     'f9200000-0000-0000-0000-000000000001',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"collection":{"required":["file_system","telepathy"]}}}'::jsonb
   )) ->> 'valid',
  'false',
  'an unknown category is an error, not something ignored');

select extensions.ok(
  jsonb_path_exists(
    public.rpc_validate_policy_v1(
      'f9200000-0000-0000-0000-000000000001',
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"collection":{"required":["telepathy"]}}}'::jsonb
    ) -> 'issues',
    '$[*] ? (@.code == "UNKNOWN_CATEGORY")'),
  'and the validator names the offending category');

reset role;

set local role authenticated;
set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000004","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('file_system', true, 1, 'settings')$$,
  'PT409', 'PERMISSION_REQUIRED',
  'consent is refused until the phone reports the storage access as granted');

select extensions.is(
  (public.rpc_report_capabilities_v1(
     '[{"capability":"file_system","state":"granted"}]'::jsonb) ->> 'reported'),
  '1',
  'the file_system capability is a name the server accepts');

select extensions.is(
  public.rpc_record_consent_v1('file_system', true, 1, 'settings') ->> 'enabled',
  'true',
  'and then the child can consent to file_system collection');

reset role;

-- ---------------------------------------------------------------------------
-- §4 the reader's gate: who may call it
-- ---------------------------------------------------------------------------
select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_file_inventory_v1(uuid,text,integer,integer)', 'execute'),
  'authenticated may execute the inventory reader');

select extensions.ok(
  not has_function_privilege('anon',
    'public.rpc_file_inventory_v1(uuid,text,integer,integer)', 'execute'),
  'anonymous callers may not');

select extensions.ok(
  not has_table_privilege('authenticated', 'public.file_inventory', 'select'),
  'and the underlying view is granted to nobody: the RPC is the only read path');

set local role authenticated;
set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  jsonb_array_length(
    public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001') -> 'results'),
  50, 'the household owner reads a page (default limit 50)');

select extensions.is(
  (public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Music')
     -> 'results' -> 0 ->> 'relative_path'),
  'Music/track01.mp3', 'the owner reads by path prefix');

set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  jsonb_array_length(
    public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Page') -> 'results'),
  6, 'a parent of the household reads too');

set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001')$$,
  'PT403', 'FORBIDDEN', 'a viewer is a family member but not a reader');

set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000005","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001')$$,
  'PT404', 'NOT_FOUND', 'another household gets a bare not-found, not a page');

set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_file_inventory_v1('f9200000-0000-0000-0000-0000000000ff')$$,
  'PT404', 'NOT_FOUND', 'an unknown device is a not-found, not an empty page');

set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000004","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$select public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001')$$,
  'PT404', 'NOT_FOUND', 'the phone account itself cannot use the parent reader');

set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- §5 the response: exact shape, path prefix, order, and bounds
-- ---------------------------------------------------------------------------
select extensions.is(
  (select array_agg(key order by key)
   from jsonb_object_keys(
     public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001')
       -> 'results' -> 0) as t(key)),
  array['file_name', 'is_directory', 'mime_type', 'modified_at',
        'relative_path', 'sha256', 'size_bytes'],
  'each entry carries exactly the seven contract fields');

select extensions.is(
  (public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001')
     -> 'results' -> 0 ->> 'relative_path'),
  'Bulk/b001', 'entries are ordered by relative path');

select extensions.is(
  (select array_agg(r ->> 'relative_path' order by ord)
   from jsonb_array_elements(
     public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Download')
       -> 'results') with ordinality as t(r, ord)),
  array['Download/notes.txt', 'Download/report.pdf'],
  'a path prefix selects that subtree and nothing else, in order');

select extensions.is(
  jsonb_array_length(
    public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Page/f03')
      -> 'results'),
  1, 'a mid-tree prefix is still a prefix');

select extensions.is(
  public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', '   '),
  public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001'),
  'a whitespace-only path is no filter at all');

select extensions.is(
  public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Nope')
    -> 'results',
  '[]'::jsonb, 'a path that matches nothing is an empty page, never null');

select extensions.is(
  (select array_agg(r ->> 'relative_path' order by ord)
   from jsonb_array_elements(
     public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Page', 3, 3)
       -> 'results') with ordinality as t(r, ord)),
  array['Page/f04', 'Page/f05', 'Page/f06'],
  'limit and offset walk the ordered list');

select extensions.is(
  public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Page', 3, 999)
    -> 'results',
  '[]'::jsonb, 'an offset past the end is an empty page');

select extensions.is(
  jsonb_array_length(
    public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', null, 5000)
      -> 'results'),
  200, 'the limit is clamped to the 200-row ceiling');

select extensions.is(
  jsonb_array_length(
    public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', null, 0)
      -> 'results'),
  1, 'a zero limit clamps up to one row');

select extensions.is(
  jsonb_array_length(
    public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Page', 500)
      -> 'results'),
  6, 'FILE_ACTIVITY rows sharing the path are not double-reported as entries');

select extensions.is(
  public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Tmp')
    -> 'results' -> 0,
  '{"file_name": "odd.bin", "relative_path": "Tmp/odd.bin", "size_bytes": null,
    "mime_type": null, "sha256": null, "modified_at": null, "is_directory": false}'::jsonb,
  'untrusted metadata is nulled per field, and the entry is still listed');

select extensions.is(
  jsonb_array_length(
    public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Page/f01')
      -> 'results'),
  1, 'another device''s entry for the same path is not in this device''s page');

select extensions.throws_ok(
  $$select public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', null, 50, -1)$$,
  'PT400', 'VALIDATION_FAILED', 'a negative offset is refused');

select extensions.throws_ok(
  $$select public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', null, 50, null)$$,
  'PT400', 'VALIDATION_FAILED', 'a null offset is refused');

select extensions.is(
  public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Down_oad')
    -> 'results',
  '[]'::jsonb, 'underscores in p_path are treated literally, not as LIKE wildcards');

select extensions.is(
  public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', 'Down%')
    -> 'results',
  '[]'::jsonb, 'percent signs in p_path are treated literally, not as LIKE wildcards');

select extensions.throws_ok(
  $$select public.rpc_file_inventory_v1('f9200000-0000-0000-0000-000000000001', null, 50, 1000001)$$,
  'PT400', 'VALIDATION_FAILED', 'a deep offset is bounded');

reset role;

-- ---------------------------------------------------------------------------
-- §6 the audit trail: one entry per read, naming who, which device, and the
-- parameters of the page
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'files'),
  -- 19 successful reads above (the whitespace-path assertion is itself two calls),
  -- and the refused calls before this point wrote nothing.
  19, 'one entry per successful read, and none for the refused calls');

select extensions.is(
  (select detail from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'files'
      and detail ->> 'path' is null
      and detail ->> 'limit' = '50'
      and detail ->> 'offset' = '0'
    order by created_at
    limit 1),
  '{"category": "files", "path": null, "limit": 50, "offset": 0, "rows": 50}'::jsonb,
  'the entry carries the call parameters and the page size, never a total');

select extensions.is(
  (select actor_id from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'files'
    order by created_at
    limit 1),
  'f9000000-0000-0000-0000-000000000001'::uuid,
  'the entry names the person who read');

select extensions.is(
  (select target_id from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'files'
    order by created_at
    limit 1),
  'f9200000-0000-0000-0000-000000000001'::uuid,
  'and the device that was read');

select extensions.is(
  (select detail from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'files'
      and detail ->> 'limit' = '200'
    order by created_at
    limit 1),
  '{"category": "files", "path": null, "limit": 200, "offset": 0, "rows": 200}'::jsonb,
  'a clamped read is recorded with the clamped limit and the rows it returned');

select extensions.is(
  (select detail from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'files'
      and detail ->> 'path' = 'Page'
      and detail ->> 'offset' = '3'
    order by created_at
    limit 1),
  '{"category": "files", "path": "Page", "limit": 3, "offset": 3, "rows": 3}'::jsonb,
  'a paged read is recorded with its path, window, and page size');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-000000000002'),
  0, 'nothing is written into the caller''s own household chain');

select extensions.is(
  (public.verify_audit_chain('f9100000-0000-0000-0000-000000000001') ->> 'broken')::int,
  0, 'the appended entries keep the chain verifiable');

-- ---------------------------------------------------------------------------
-- §6 the file_system capability is a closed list with one new member
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000004","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"telepathy","state":"granted"}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'a near-miss capability name is still refused, taking the whole report with it');

select extensions.is(
  (select state from public.device_capabilities
    where device_id = 'f9200000-0000-0000-0000-000000000002'
      and capability = 'file_system'),
  'granted', 'the reported state is stored under its own name');

select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('file_system', false, 1, 'settings')$$,
  'PT409', 'CONSENT_REVOCATION_NOT_ALLOWED',
  'consent stays enable-only; a stop is local, never a server row');

reset role;

select * from extensions.finish();
rollback;
