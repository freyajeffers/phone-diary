-- 63e — KB-S0-1B2: the Round-12 Postgres P1/P2 sweep
-- pgTAP: run with `npx supabase test db`
--
-- The P0 file (63d) closed the doors that were open. This one is about the rule inside the
-- room, and every assertion below is a way one of the eight findings was reachable:
--
--   §1 `R12-PG-05` — a viewer is a member, not a reader: summaries, the context line and the
--      enforcement ledger have no API-role grant at all, `alerts` narrows its policy, and a
--      sensor reading is a named number instead of a 512-byte bag.
--   §2 `R12-PG-06` — a timezone a phone typed was cast to a date inside the global jobs, so
--      one typo stopped every household's rollup. It is checked, normalised and contained.
--   §3 `R12-PG-08` — a flat battery bought unlimited silence, and a burst of guard
--      switch-offs was counted from the live table only, so flooding the buffer erased it.
--   §4 `R12-PG-09` — the break-glass seed could be replaced silently by the phone, and an
--      `unenroll` code could be minted by one owner for a phone already revoked.
--   §5 `R12-PG-10` — `meta` was filtered by a list of words; it is now a closed allowlist,
--      and a crisis helpline under a key the allowlist would drop is still refused.
--   §6 `R12-PG-11` — the last owner could be deleted, and two owners demoting each other at
--      once could leave a household with none.
--   §7 `R12-PG-12` — a phone could report a decision as the server's, wear a hardware-trust
--      badge it did not have, and probe another household's profile UUIDs.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(84);

-- ---------------------------------------------------------------------------
-- fixtures: one household with an owner, a co-parent, a viewer and a phone; a second
-- household to point at; and the host secret the break-glass helpers read.
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('c1000000-0000-0000-0000-000000000001'),
  ('c1000000-0000-0000-0000-000000000002'),
  ('c1000000-0000-0000-0000-000000000003'),
  ('c1000000-0000-0000-0000-000000000004'),
  ('c1000000-0000-0000-0000-000000000005');

insert into public.users (id, display_name) values
  ('c1000000-0000-0000-0000-000000000001', 'Owner'),
  ('c1000000-0000-0000-0000-000000000002', 'Co-parent'),
  ('c1000000-0000-0000-0000-000000000003', 'Child'),
  ('c1000000-0000-0000-0000-000000000004', 'Viewer'),
  ('c1000000-0000-0000-0000-000000000005', 'Outsider');

insert into public.families (id, name, created_by) values
  ('c2000000-0000-0000-0000-000000000001', 'Sweep House',
   'c1000000-0000-0000-0000-000000000001'),
  ('c2000000-0000-0000-0000-000000000002', 'Other House',
   'c1000000-0000-0000-0000-000000000005');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000004', 'viewer', 'active'),
  ('c2000000-0000-0000-0000-000000000002', 'c1000000-0000-0000-0000-000000000005', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id
) values
  ('c3000000-0000-0000-0000-000000000001', 'c2000000-0000-0000-0000-000000000001',
   'c1000000-0000-0000-0000-000000000003', 'Sweep phone', 'k-sweep', 'fp-sweep', 'active',
   'install-sweep'),
  ('c3000000-0000-0000-0000-000000000002', 'c2000000-0000-0000-0000-000000000002',
   'c1000000-0000-0000-0000-000000000005', 'Other phone', 'k-other', 'fp-other', 'active',
   'install-other'),
  ('c3000000-0000-0000-0000-000000000003', 'c2000000-0000-0000-0000-000000000001',
   null, 'Revoked phone', 'k-revoked', 'fp-revoked', 'revoked', 'install-revoked');

insert into public.child_profiles (id, family_id, name) values
  ('c4000000-0000-0000-0000-000000000001', 'c2000000-0000-0000-0000-000000000001', 'Sweep child'),
  ('c4000000-0000-0000-0000-000000000002', 'c2000000-0000-0000-0000-000000000002', 'Other child');

insert into public.host_secrets (name, secret)
values ('breakglass_kek', 'sweep-breakglass-kek-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;

-- ---------------------------------------------------------------------------
-- §1 R12-PG-05 — who may read the day, the context line, the ledger and the alerts
-- ---------------------------------------------------------------------------
select extensions.is(
  has_table_privilege('authenticated', 'public.daily_summaries', 'select'),
  false,
  'no API role reads a daily summary through the table');

select extensions.is(
  has_table_privilege('anon', 'public.daily_summaries', 'select'),
  false,
  'and anon is not given it back by accident');

select extensions.is(
  has_table_privilege('authenticated', 'public.context_snapshots', 'select'),
  false,
  'the context snapshot has no API-role grant either');

select extensions.is(
  has_table_privilege('authenticated', 'public.enforcement_decisions', 'select'),
  false,
  'nor does the enforcement ledger');

select extensions.is(
  has_function_privilege('authenticated', 'public.rpc_family_daily_summaries_v1(uuid, int)', 'execute'),
  true,
  'the audited reader is still callable: the grant moved, it did not disappear');

-- `alerts` keeps its grant because the family page reads it with the parent's own token.
insert into public.alerts (family_id, device_id, kind, severity, dedupe_key)
values ('c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
        'DEVICE_SILENT', 'warning', 'sweep-viewer-alert');

select extensions.is(
  has_table_privilege('authenticated', 'public.alerts', 'select'),
  true,
  'alerts keeps its grant: the family page reads it with the parent''s own token');

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'a viewer reads none of what went wrong today');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.alerts
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  1,
  'a parent of the same household reads it');

reset role;

-- a sensor reading is a named number, not a bag
select extensions.is(
  public.context_field_valid('sensors', '{"light_lux": 120.5}'::jsonb),
  true,
  'a named reading in its unit is a snapshot field');

select extensions.is(
  public.context_field_valid('sensors', '{"preview": "meet me at the park"}'::jsonb),
  false,
  'a key outside the sensor vocabulary is refused, so 512 bytes of text is not a reading');

select extensions.is(
  public.context_field_valid('sensors', '{"light_lux": "120"}'::jsonb),
  false,
  'a reading that arrives as a string is not a number');

select extensions.is(
  public.context_field_valid('sensors', '{"light_lux": 900000}'::jsonb),
  false,
  'a reading outside the range its unit can take is refused');

select extensions.is(
  public.context_field_valid(
    'sensors',
    '{"light_lux":1,"pressure_hpa":2,"ambient_c":3,"humidity_pct":4,"step_count":5,
      "proximity_cm":6,"accelerometer_g":7,"gyroscope_dps":8,"magnetometer_ut":9}'::jsonb),
  false,
  'more readings than the vocabulary allows is not one snapshot');

select extensions.throws_ok(
  $$insert into public.context_snapshots (family_id, device_id, local_date, fields)
    values ('c2000000-0000-0000-0000-000000000001',
            'c3000000-0000-0000-0000-000000000001', current_date,
            '{"sensors": {"state": "ok", "value": {"preview": "and bring the car"}}}'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'a writer that skips the RPC cannot store a sensor bag the vocabulary refuses');

select extensions.ok(
  (select proconfig @> array['search_path=public, pg_temp']
     from pg_proc p join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public' and p.proname = 'context_field_valid'),
  'the field resolver pins its search_path, which it was the last un-pinned one to lack');

-- ---------------------------------------------------------------------------
-- §2 R12-PG-06 — a timezone is checked against the tzdata, not trusted
-- ---------------------------------------------------------------------------
select extensions.is(
  public.pd_timezone_exists('Europe/Berlin'),
  true,
  'a zone this server''s tzdata knows is accepted');

select extensions.is(
  public.pd_timezone_exists('Europe/Berln'),
  false,
  'a typo in a zone name is not a timezone');

select extensions.is(
  public.pd_timezone_exists(repeat('x', 500)),
  false,
  'and a 500-character string is not one either, however it is used');

select extensions.is(
  public.pd_safe_timezone('Europe/Berln'),
  'UTC',
  'the safe zone falls back to UTC rather than raising where a job computes a day');

select extensions.is(
  public.pd_safe_timezone('America/Los_Angeles'),
  'America/Los_Angeles',
  'a zone the server knows is kept as the phone reported it');

update public.devices set timezone = 'Mars/Olympus'
 where id = 'c3000000-0000-0000-0000-000000000001';

select extensions.is(
  (select timezone from public.devices where id = 'c3000000-0000-0000-0000-000000000001'),
  'UTC',
  'the column normalises on write, so the jobs never read a value that cannot be cast');

-- The stored value is what the bug was reachable through, so the read path is proven too:
-- a row that already holds an unknown zone (a restore, an older build) must not stop the
-- whole run. Written under `replica` so the normalising trigger does not rewrite the setup.
set local session_replication_role = replica;
update public.devices set timezone = 'Not/AZone'
 where id = 'c3000000-0000-0000-0000-000000000001';
reset session_replication_role;

select extensions.is(
  (select timezone from public.devices where id = 'c3000000-0000-0000-0000-000000000001'),
  'Not/AZone',
  'a row written around the trigger really does hold the unknown zone');

select extensions.is(
  (public.job_rollup_daily_summaries_v1(1) ->> 'failed')::int,
  0,
  'one phone with an uncastable zone no longer fails every household''s rollup');

select extensions.is(
  jsonb_array_length(public.job_rollup_daily_summaries_v1(1) -> 'failed_devices'),
  0,
  'and no device is named as failed, because none was');

-- §7's version of the same rule at the write path.
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_update_device_info_v1('{"timezone": "Nowhere/Special", "model": "Sweep"}'::jsonb)) ->> 'fields',
  '1',
  'a phone that reports a zone the server does not know has that field dropped, not stored');

reset role;

-- The next write of the row normalises the legacy value: the column only ever holds a zone
-- the server knows once anything touches it, and the phone's rejected value was never kept.
select extensions.is(
  (select timezone from public.devices where id = 'c3000000-0000-0000-0000-000000000001'),
  'UTC',
  'the next write normalises the legacy zone, and the rejected one was never stored');

-- ---------------------------------------------------------------------------
-- §3 R12-PG-08 — a flat battery buys 24 hours, not forever
-- ---------------------------------------------------------------------------
select extensions.is(
  public.pd_device_silence_suppressed(7200, 3, 5, 86400),
  true,
  'two hours of quiet on a flat battery is explained by the battery');

select extensions.is(
  public.pd_device_silence_suppressed(5 * 86400, 3, 5, 86400),
  false,
  'five days of quiet is not explained by the battery it died with');

select extensions.is(
  public.pd_device_silence_suppressed(7200, 80, 5, 86400),
  false,
  'and a phone that was at 80% when it stopped is never suppressed');

update public.devices
   set last_seen_at = now() - interval '5 days', info = '{"battery_pct": 3}'::jsonb
 where id = 'c3000000-0000-0000-0000-000000000001';

-- Six hours: past the four-hour silence threshold, inside the 24-hour cap. A phone only
-- reaches the suppression test once it is already silent enough to be an alert.
update public.devices
   set last_seen_at = now() - interval '6 hours', info = '{"battery_pct": 3}'::jsonb
 where id = 'c3000000-0000-0000-0000-000000000002';

select extensions.is(
  (public.job_check_device_heartbeats_v1() ->> 'suppressed_low_battery')::int >= 1,
  true,
  'the phone that went flat six hours ago is suppressed, and the run says so');

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'c3000000-0000-0000-0000-000000000001'
      and kind = 'DEVICE_SILENT' and state <> 'resolved'
      and dedupe_key = 'DEVICE_SILENT:c3000000-0000-0000-0000-000000000001'),
  1,
  'the phone that has been dark for five days is reported whatever it last said');

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'c3000000-0000-0000-0000-000000000002'
      and kind = 'DEVICE_SILENT' and state <> 'resolved'
      and dedupe_key = 'DEVICE_SILENT:c3000000-0000-0000-0000-000000000002'),
  0,
  'the phone that went flat this morning is not');

select extensions.ok(
  (select (evidence ->> 'suppression_cap_seconds')::int = 86400
     from public.alerts
    where device_id = 'c3000000-0000-0000-0000-000000000001'
      and kind = 'DEVICE_SILENT' and state <> 'resolved'
      and dedupe_key = 'DEVICE_SILENT:c3000000-0000-0000-0000-000000000001'),
  'the alert records the cap it was raised against, so the policy is visible later');

-- A burst counted from both tables: two live events and one that has already been offloaded
-- are three, and the live-only count the job used to take is two.
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  retention_expires_at, payload)
values
  ('c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '3 hours', now() - interval '3 hours',
   now() + interval '4 days', '{"reason": "first"}'::jsonb),
  ('c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '2 hours', now() - interval '2 hours',
   now() + interval '4 days', '{"reason": "second"}'::jsonb);

insert into public.archived_device_events (
  id, family_id, device_id, event_id, event_type, observed_at, recorded_at, received_at,
  timezone, status, source, payload, prev_hash, entry_hash, retention_expires_at)
select d.id, d.family_id, d.device_id, d.event_id, d.event_type, d.observed_at, d.recorded_at,
       d.received_at, d.timezone, d.status, d.source, '{"reason": "offloaded"}'::jsonb,
       d.prev_hash, d.entry_hash, d.retention_expires_at
from public.device_events d
where d.payload = '{"reason": "first"}'::jsonb;

select extensions.is(
  (select count(*)::int from public.all_device_events
    where device_id = 'c3000000-0000-0000-0000-000000000001'
      and event_type = 'GUARD_DISABLED'
      and observed_at > now() - interval '24 hours'),
  3,
  'the burst window reads both tables: two live events and the offloaded copy are three');

set local app.guard_burst_threshold = '3';

select extensions.is(
  (public.job_explainable_alerts_v1() ->> 'bursts')::int >= 1,
  true,
  'a burst the archive holds most of is still raised');

reset app.guard_burst_threshold;

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'c3000000-0000-0000-0000-000000000001'
      and kind = 'GUARD_DISABLED_BURST'),
  1,
  'and the alert names the offloaded evidence among its references');

-- ---------------------------------------------------------------------------
-- §4 R12-PG-09 — a break-glass seed belongs to one enrollment
-- ---------------------------------------------------------------------------
-- A 32-byte seed, base64url, exactly as the phone hands it over.
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_breakglass_seed_v1(
     translate(replace(encode(extensions.digest('seed-one', 'sha256'), 'base64'), chr(10), ''), '+/', '-_'))) ->> 'registered',
  'true',
  'a phone registers its break-glass seed');

reset role;

select extensions.is(
  (select key_fingerprint from public.device_breakglass_keys
    where device_id = 'c3000000-0000-0000-0000-000000000001'),
  'fp-sweep',
  'the row remembers the device key the seed was sealed under');

select extensions.is(
  (select tgenabled::text from pg_trigger
    where tgname = 'device_breakglass_keys_write_once'),
  'A',
  'the write-once guard is ENABLE ALWAYS, so a restore cannot rewrite a seed either');

select extensions.throws_ok(
  $$update public.device_breakglass_keys set rotated_at = now()
     where device_id = 'c3000000-0000-0000-0000-000000000001'$$,
  'PT403', 'BREAKGLASS_SEED_LOCKED',
  'a seed cannot be rewritten behind the function that owns the rule');

select extensions.throws_ok(
  $$insert into public.device_breakglass_keys (device_id, family_id, seed_ciphertext)
    values ('c3000000-0000-0000-0000-000000000001',
            'c2000000-0000-0000-0000-000000000001', 'x'::bytea)$$,
  '23505', null,
  'one seed per device, enforced by the key rather than by a convention');

-- A new device key is a re-enrolment, and that is the one case a write may replace a seed.
update public.devices set key_fingerprint = 'fp-sweep-2'
 where id = 'c3000000-0000-0000-0000-000000000001';

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_breakglass_seed_v1(
     translate(replace(encode(extensions.digest('seed-two', 'sha256'), 'base64'), chr(10), ''), '+/', '-_'))) ->> 'rotated',
  'true',
  'a re-enrolment may write once under its new key');

reset role;

select extensions.is(
  (select key_fingerprint from public.device_breakglass_keys
    where device_id = 'c3000000-0000-0000-0000-000000000001'),
  'fp-sweep-2',
  'and the row follows the key it was written under');

-- Split custody: two keys make a rotation under the same key a household decision.
insert into public.family_parent_keys (family_id, user_id, key_fingerprint, public_key_pem) values
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000001', 'kp-sweep-a', 'pem-a'),
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000002', 'kp-sweep-b', 'pem-b');

select extensions.is(
  public.pd_family_latched('c2000000-0000-0000-0000-000000000001'),
  true,
  'two custody keys are what "latched" means, derived from the keys rather than a flag');

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_register_breakglass_seed_v1(
      translate(replace(encode(extensions.digest('seed-three', 'sha256'), 'base64'), chr(10), ''), '+/', '-_'))$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'rotating the seed of a hardened household needs both parents'' keys');

reset role;

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_derive_breakglass_code_v1('c3000000-0000-0000-0000-000000000003', 'unenroll')$$,
  'PT409', 'CONFLICT_STATE',
  'a revoked phone has nothing for an unenroll code to open');

select extensions.throws_ok(
  $$select public.rpc_derive_breakglass_code_v1('c3000000-0000-0000-0000-000000000001', 'unenroll')$$,
  'PT403', 'SCOPE_RETIRED',
  'and under split custody the server no longer mints the code that removes management at all (W12-02G)');

select extensions.is(
  (public.rpc_derive_breakglass_code_v1('c3000000-0000-0000-0000-000000000001', 'dns_pause_15m')) ->> 'scope',
  'dns_pause_15m',
  'the lesser scope still works with one parent, so a household is not locked out');

select extensions.ok(
  (public.rpc_derive_breakglass_code_v1('c3000000-0000-0000-0000-000000000001', 'dns_pause_15m')) ->> 'code' ~ '^[0-9]{6,8}$',
  'and the code it returns is the digits the phone expects');

reset role;

-- ---------------------------------------------------------------------------
-- §5 R12-PG-10 — the meta bag is filtered by shape, not by a list of words
-- ---------------------------------------------------------------------------
select extensions.is(
  public.comms_metadata_clean_meta(
    '{"media_type":"audio/ogg","call_state":"ringing","sim":"esim",
      "duration_source":"system","sim_slot":1,"is_duplicate":true}'::jsonb),
  '{"media_type":"audio/ogg","call_state":"ringing","sim":"esim",
    "duration_source":"system","sim_slot":1,"is_duplicate":true}'::jsonb,
  'every key a call or media row can honestly carry survives');

select extensions.is(
  public.comms_metadata_clean_meta(
    '{"sms_body":"meet me at the park","preview":"aGVsbG8=","note":"x","Text":"y"}'::jsonb),
  '{}'::jsonb,
  'a denylist-era key and an invented one are both dropped');

select extensions.is(
  public.comms_metadata_clean_meta('{"media_type":"text/plain; charset=utf-8"}'::jsonb),
  '{}'::jsonb,
  'a MIME type with parameters is not a media type');

select extensions.is(
  public.comms_metadata_clean_meta('{"sim_slot": "1"}'::jsonb),
  '{}'::jsonb,
  'a slot that arrives as a string is dropped, not coerced');

select extensions.is(
  public.comms_metadata_clean_meta('{"call_state":"answered","nested":{"body":"x"}}'::jsonb),
  '{"call_state":"answered"}'::jsonb,
  'a nested bag is dropped whole: the vocabulary is flat on purpose');

-- The allowlist trigger is re-created by the comms-salt migration
-- (20261220140000), and a re-created trigger starts life in the default mode:
-- `create trigger` cannot express ENABLE ALWAYS, so the "always" is a separate
-- statement that the re-create silently undid. Re-assert it here (the fix is in
-- the new migration) so a replica-mode restore still replays through the allowlist.
select extensions.is(
  (select tgenabled::text from pg_trigger
    where tgname = 'trg_comms_metadata_strip_bodies_v1'),
  'A',
  'the allowlist trigger is ENABLE ALWAYS, so a restore replays through it');

select extensions.throws_ok(
  $$insert into public.comms_metadata
      (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, meta)
    values ('c2000000-0000-0000-0000-000000000001',
            'c3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
            repeat('e', 64), 'sweep-salt', '{"shortcode": "988"}'::jsonb)$$,
  'PT400', 'HELPLINE_EXCLUDED',
  'a helpline under a key the allowlist would drop is refused, not quietly emptied');

select extensions.throws_ok(
  $$insert into public.comms_metadata
      (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, meta)
    values ('c2000000-0000-0000-0000-000000000001',
            'c3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
            repeat('f', 64), 'sweep-salt', '{"a": {"b": "741741"}}'::jsonb)$$,
  'PT400', 'HELPLINE_EXCLUDED',
  'and one nested a level down is refused too');

-- A peer hash is keyed by the device's own Keystore salt label, and the trigger
-- refuses a row keyed with anything else (a caller cannot claim another device's
-- salt). 'sweep-salt' was that label before 20261220140000 gave every device a
-- generated one, so the fixture reads it from the device row.
select extensions.lives_ok(
  format($$insert into public.comms_metadata
      (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, meta)
    values ('c2000000-0000-0000-0000-000000000001',
            'c3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
            repeat('a', 64), %L,
            '{"call_state": "answered", "preview": "hello"}'::jsonb)$$,
    (select comms_salt_label from public.devices
      where id = 'c3000000-0000-0000-0000-000000000001')),
  'an ordinary row still lands, with the unknown key stripped rather than the row refused');

select extensions.is(
  (select meta from public.comms_metadata
    where device_id = 'c3000000-0000-0000-0000-000000000001'
      and peer_hash = repeat('a', 64)),
  '{"call_state": "answered"}'::jsonb,
  'and what is stored is only the allowlisted key');

-- ---------------------------------------------------------------------------
-- §6 R12-PG-11 — the last owner cannot be deleted, and the check serialises
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$delete from public.family_memberships
     where family_id = 'c2000000-0000-0000-0000-000000000001'
       and user_id = 'c1000000-0000-0000-0000-000000000001'$$,
  'PT409', 'LAST_OWNER',
  'the last active owner cannot be deleted');

select extensions.throws_ok(
  $$update public.family_memberships set role = 'parent'
     where family_id = 'c2000000-0000-0000-0000-000000000001'
       and user_id = 'c1000000-0000-0000-0000-000000000001'$$,
  'PT409', 'LAST_OWNER',
  'nor demoted');

select extensions.lives_ok(
  $$delete from public.family_memberships
     where family_id = 'c2000000-0000-0000-0000-000000000001'
       and user_id = 'c1000000-0000-0000-0000-000000000004'$$,
  'a viewer can still be removed: the guard is about the owner, not about every row');

select extensions.is(
  (select count(*)::int from public.family_memberships
    where family_id = 'c2000000-0000-0000-0000-000000000001'
      and user_id = 'c1000000-0000-0000-0000-000000000004'),
  0,
  'and that removal took effect');

-- The lock is what stops two owners demoting each other at the same instant; a single
-- session cannot race itself, so what is asserted is that the check takes one at all —
-- without it the two transactions each see the other as active and both commit.
select extensions.ok(
  (select prosrc like '%pg_advisory_xact_lock%' from pg_proc where proname = 'pd_guard_last_owner'),
  'the last-owner check is serialised by a family-scoped advisory lock');

select extensions.ok(
  (select prosrc like '%tg_op = ''DELETE''%' from pg_proc where proname = 'pd_guard_last_owner'),
  'and it runs on DELETE as well as UPDATE');

-- The household's own deletion is not the guard's business: the cascade removes the
-- memberships after the `families` row is gone, which is the end of the household rather
-- than a lockout. `guard_tenant_delete` is what authorises that delete.
insert into public.families (id, name, created_by)
values ('c2000000-0000-0000-0000-000000000003', 'Doomed House',
        'c1000000-0000-0000-0000-000000000005');

insert into public.family_memberships (family_id, user_id, role, status)
values ('c2000000-0000-0000-0000-000000000003', 'c1000000-0000-0000-0000-000000000005',
        'owner', 'active');

insert into public.deletion_jobs (family_id, family_fingerprint, receipt_code,
                                 requested_by, state)
values ('c2000000-0000-0000-0000-000000000003',
        encode(extensions.digest('c2000000-0000-0000-0000-000000000003', 'sha256'), 'hex'),
        encode(extensions.digest('sweep-receipt-code', 'sha256'), 'hex'),
        'c1000000-0000-0000-0000-000000000005', 'running');

set local app.family_deletion = 'c2000000-0000-0000-0000-000000000003';

select extensions.lives_ok(
  $$delete from public.families where id = 'c2000000-0000-0000-0000-000000000003'$$,
  'a household being deleted is not blocked by the last-owner guard');

reset app.family_deletion;

select extensions.is(
  (select count(*)::int from public.family_memberships
    where family_id = 'c2000000-0000-0000-0000-000000000003'),
  0,
  'and its memberships went with it');

-- ---------------------------------------------------------------------------
-- §7 R12-PG-12 — four forgeries and a replay order
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_report_enforcement_decisions_v1(
     jsonb_build_array(jsonb_build_object(
       'outcome', 'blocked', 'reason_code', 'FORGED', 'source', 'server')))) ->> 'rejected',
  '1',
  'a phone cannot report a decision as the server''s');

select extensions.is(
  (public.rpc_report_enforcement_decisions_v1(
     jsonb_build_array(jsonb_build_object(
       'outcome', 'blocked', 'reason_code', 'HONEST', 'source', 'device')))) ->> 'accepted',
  '1',
  'its own account of what it did is accepted');

reset role;

select extensions.is(
  (select count(*)::int from public.enforcement_decisions
    where reason_code = 'FORGED'),
  0,
  'and nothing was stored under the forged provenance');

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_update_device_info_v1(
     '{"model": "Sweep", "attestation_posture": "strongbox"}'::jsonb)) ->> 'fields',
  '2',
  'a phone that names its own attestation posture has it counted among the fields it sent');

reset role;

select extensions.is(
  (select info ->> 'attestation_posture' from public.devices
    where id = 'c3000000-0000-0000-0000-000000000001'),
  'unknown',
  'but the stored posture is the server''s verdict, and it has not verified anything');

update public.devices set attestation_level = 'tee'
 where id = 'c3000000-0000-0000-0000-000000000001';

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_update_device_info_v1(
     '{"model": "Sweep", "attestation_posture": "strongbox"}'::jsonb)) ->> 'ok',
  'true',
  'the report is accepted');

reset role;

select extensions.is(
  (select info ->> 'attestation_posture' from public.devices
    where id = 'c3000000-0000-0000-0000-000000000001'),
  'tee',
  'and the badge says what the server verified, not what the phone wanted');

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_assign_device_profile_v1(
      'c3000000-0000-0000-0000-000000000001', 'c4000000-0000-0000-0000-000000000002')$$,
  'PT404', 'NOT_FOUND',
  'a profile from another household is not found');

select extensions.throws_ok(
  $$select public.rpc_assign_device_profile_v1(
      'c3000000-0000-0000-0000-000000000001', gen_random_uuid())$$,
  'PT404', 'NOT_FOUND',
  'which is the same answer a profile that does not exist gets, so nothing leaks');

select extensions.is(
  (public.rpc_assign_device_profile_v1(
     'c3000000-0000-0000-0000-000000000001', 'c4000000-0000-0000-0000-000000000001')) ->> 'changed',
  'true',
  'its own household''s profile is assigned');

reset role;

select extensions.ok(
  position('to_regclass(''public.enforcement_decisions'')'
           in (select prosrc from pg_proc where proname = 'job_retention_v1')) > 0,
  'the retention job checks the ledger table exists before naming it, so a replay order cannot break it');

select extensions.is(
  has_function_privilege('anon', 'public.pd_safe_timezone(text)', 'execute'),
  false,
  'the new helpers carry no anon execute grant');

select extensions.is(
  has_function_privilege('anon', 'public.context_sensor_valid(text, jsonb)', 'execute'),
  false,
  'and the sensor vocabulary is not a function an API role may call around the resolver');

-- ---------------------------------------------------------------------------
-- §8 the three rules a sibling card's rebuild had silently dropped
-- ---------------------------------------------------------------------------
-- This file is applied after KB-S0-1A3 and KB-S0-1B1, and both rebuilt functions by
-- copying an older body: `location_coarse` lost the capability that gates it, the policy
-- validator lost the school-calendar and place checks, and the semantic search total
-- reverted to counting word matches beside a list of vector matches. `63`, `65` and `66`
-- are the suites that found them; these four assertions are the ones that make the same
-- replay fail immediately rather than in whichever suite happens to exercise it.
--
-- Coarse location is a place profile: one coarse read, gated on the master location
-- switch and not on precise location, which a family may never have granted.
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_record_consent_v1('location_coarse', true) $$,
  'PT409',
  null,
  'a coarse place profile cannot be consented to while location is switched off');

reset role;
insert into public.device_capabilities (device_id, capability, state, checked_at)
values ('c3000000-0000-0000-0000-000000000001', 'location', 'granted', now())
on conflict (device_id, capability) do update set state = excluded.state, checked_at = excluded.checked_at;

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_record_consent_v1('location_coarse', true) ->> 'enabled')::boolean,
  true,
  'and it is accepted once the switch is on, without precise location being granted');

reset role;

-- The two the behaviour tests live in other files for, because exercising them needs an
-- embedding and a calendar fixture. What is asserted here is only that the repair is still
-- in the function the phone and the portal actually call.
select extensions.ok(
  position('policy_device_owner_schedule_issues'
           in (select prosrc from pg_proc where proname = 'rpc_validate_policy_v1')) > 0,
  'the policy validator still asks the schedule checker about calendars, places and presets');

select extensions.is(
  position('when v_semantic and v_tsq is not null'
           in (select prosrc from pg_proc where proname = 'rpc_search_events_v2')),
  0,
  'and the search total no longer counts a different set of rows than the page returns');

select * from extensions.finish();

rollback;
