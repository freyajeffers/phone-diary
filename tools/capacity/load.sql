-- Synthetic load matching the retention policy in §19.4, per device:
--   2,000 buffered events, 40 packages x 90 days usage,
--   200 audit rows, 20 policy revisions (~1.5 KB body each).
--
-- `daily_summaries` is deliberately absent: §19.4 counted 400 rows per device in it,
-- but no migration has ever created that table. Loading it measured a schema that
-- does not ship, which is one reason the old ceiling was wrong.
-- Run: psql -v devices=100 -f load.sql

\set ON_ERROR_STOP on

create temp table dev_seed as
select i,
       gen_random_uuid() as id,
       ('00000000-0000-0000-0000-' || lpad(((i - 1) / 10 + 1)::text, 12, '0'))::uuid as family_id
from generate_series(1, :devices) i;

-- One parent per family. `families.created_by` became NOT NULL after this harness was
-- written, which is why a re-run of the published numbers failed outright: the ceiling
-- in §19.4 came from a schema that no longer exists.
create temp table fam_seed as
-- distinct on the family id alone: `distinct family_id, gen_random_uuid()` compares the
-- pair and yields one row per device, each with a fresh UUID.
select family_id, gen_random_uuid() as user_id from (select distinct family_id from dev_seed) d;

insert into users (id, display_name)
select user_id, 'Parent ' || left(family_id::text, 8) from fam_seed;

insert into families (id, name, created_by)
select family_id, 'Family ' || left(family_id::text, 8), user_id from fam_seed;

insert into family_memberships (family_id, user_id, role, status)
select family_id, user_id, 'owner', 'active' from fam_seed;

-- Each device authenticates as its own user and `devices.user_id` is unique, so a
-- device cannot borrow the parent's identity: one user row per device.
create temp table dev_users as
select id as device_id, gen_random_uuid() as user_id from dev_seed;

insert into users (id, display_name)
select user_id, 'Device user ' || left(device_id::text, 8) from dev_users;

insert into devices (id, family_id, user_id, nickname, app_version, os_version, model,
                     public_key_pem, key_fingerprint, last_seen_at, last_policy_revision, last_sync_seq)
select s.id, s.family_id, u.user_id, 'Device ' || s.i, '0.1.4', '17', 'SM-F741U',
       '-----BEGIN PUBLIC KEY-----' || repeat('A', 120) || '-----END PUBLIC KEY-----',
       md5(i::text) || md5((i + 1)::text),
       now() - (i || ' minutes')::interval, 42, 1000 + i
from dev_seed s join dev_users u on u.device_id = s.id;

-- 2,000 events per device
insert into device_events (id, family_id, device_id, event_id, event_type, schema_version,
                           observed_at, recorded_at, timezone, status, source, consent_category,
                           consent_version, policy_revision, payload, prev_hash, entry_hash,
                           retention_expires_at)
select gen_random_uuid(), s.family_id, s.id, gen_random_uuid(),
       -- Only types the schema's allow-list trigger accepts; POLICY_APPLIED and
       -- NETWORK_CHANGED are not in it, and an unknown type aborts the whole load.
       (array['APP_FOREGROUND_STARTED','APP_FOREGROUND_ENDED','SCREEN_ON','SCREEN_OFF',
              'HEARTBEAT_COMPLETED','APP_INSTALLED','NOTIFICATION_POSTED'])[1 + (g % 7)],
       3, now() - (g || ' minutes')::interval, now() - (g || ' minutes')::interval,
       'America/Los_Angeles', 'observed', 'usage_stats', 'usage', 1, 42,
       jsonb_build_object('package_name', 'com.example.app' || (g % 60),
                          'detail', left(md5(g::text), 40)),
       md5(g::text) || md5((g + 1)::text), md5((g + 2)::text) || md5((g + 3)::text),
       now() + interval '72 hours'
from dev_seed s, generate_series(1, 2000) g;

-- 40 packages x 90 days = 3,600 usage buckets per device
insert into usage_buckets (id, family_id, device_id, local_date, timezone, package_name,
                           category, foreground_seconds, source, completeness, last_sync_at)
select gen_random_uuid(), s.family_id, s.id, current_date - d, 'America/Los_Angeles',
       'com.example.app' || p, 'games', 300 + (p * 7), 'usage_stats', 'complete', now()
from dev_seed s, generate_series(0, 89) d, generate_series(1, 40) p;

-- 200 audit entries per device
insert into audit_log (id, family_id, actor_type, actor_id, action, target_type, target_id,
                       request_id, detail, prev_hash, entry_hash, created_at)
select gen_random_uuid(), s.family_id, 'user', gen_random_uuid(),
       (array['PUBLISH_POLICY','REVOKE_DEVICE','EXPORT_REQUEST','LOGIN','CONSENT_CHANGE'])[1 + (a % 5)],
       'device', s.id, 'req_' || md5(a::text),
       jsonb_build_object('revision', a, 'note', left(md5(a::text), 24)),
       md5(a::text) || md5((a + 1)::text), md5((a + 2)::text) || md5((a + 3)::text),
       now() - (a || ' hours')::interval
from dev_seed s, generate_series(1, 200) a;

-- 20 policy revisions per device, ~1.5 KB body each
insert into policy_revisions (id, policy_id, family_id, device_id, revision, body, envelope,
                              body_sha256, signature, signing_key_id, effective_from, published_by)
select gen_random_uuid(), s.id, s.family_id, s.id, r,
       jsonb_build_object('policy_id', s.id, 'revision', r, 'timezone', 'America/Los_Angeles',
         'rules', jsonb_build_object(
            'apps', (select jsonb_agg(jsonb_build_object('package', 'com.example.app' || k,
                                                         'daily_budget_seconds', 3600,
                                                         'mode', 'block',
                                                         'exceptions', jsonb_build_array('emergency_calling')))
                     from generate_series(1, 20) k),
            'schedules', jsonb_build_array(jsonb_build_object('start', '21:00', 'end', '07:00',
                                                              'days', jsonb_build_array(1,2,3,4,5)))),
         'fallback', jsonb_build_object('on_stale', 'last_known_good', 'max_age_hours', 72)),
       jsonb_build_object('revision', r, 'signature', md5(r::text), 'key_id', 'server-key-1'),
       md5(r::text) || md5((r + 1)::text),
       repeat('s', 88), 'server-key-1', now() - (r || ' days')::interval, gen_random_uuid()
from dev_seed s, generate_series(1, 20) r;

analyze;
