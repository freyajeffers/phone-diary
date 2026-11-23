-- Per-device rows for tables added after the §19.4 measurement.
--
-- Run after load.sql. The original load predates event_embeddings, device_apps,
-- permission_consents, policy_acknowledgements, commands, time_requests,
-- device_capabilities and push_endpoints, so a re-measurement that skipped them would
-- report the old ceiling and call it current.
--
-- Counts mirror what a real device accumulates under the retention policy:
--   2,000 embeddings (one per retained event, 768-dim — the dominant new cost)
--      40 apps, 2 consents, 20 acknowledgements, 10 commands, 5 time requests,
--       4 capability reports, 1 push endpoint, 1 spent enrollment session
--
-- Column names are taken from the live schema, not assumed: device_apps carries
-- package_name (no family_id), event_embeddings keys on device_events.id (not on a
-- device), device_capabilities is one row per capability rather than a jsonb blob.
--
-- Run: psql -v devices=100 -f load-additions.sql

\set ON_ERROR_STOP on

-- pgcrypto lives in `extensions` in the live stack, and `digest()` below is written
-- unqualified; without this the load dies on "function digest(text, unknown) does not
-- exist" only after the ten-minute main load has already run.
set search_path = public, extensions;

create temp table new_dev as
select id, family_id, user_id from public.devices where nickname like 'Device %';

insert into public.device_apps (device_id, package_name, label, version_name, is_system, first_seen_at, last_seen_at)
select d.id, 'com.example.app' || n, 'App ' || n, '1.' || n, n % 7 = 0, now(), now()
from new_dev d cross join generate_series(1, 40) n;

insert into public.permission_consents (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
select d.family_id, d.id, c.category, 1, true, 'settings', now()
from new_dev d cross join (values ('notification_text'), ('screen_text')) c(category);

-- One embedding per retained event: a 768-dim vector plus its HNSW index entry.
insert into public.event_embeddings (event_row_id, embedding, model)
select e.id,
       (select array_agg((random() * 2 - 1)::real)::vector from generate_series(1, 768))::vector(768),
       'nomic-embed-text'
from public.device_events e
where e.device_id in (select id from new_dev);

insert into public.policy_acknowledgements (family_id, device_id, revision, result, acknowledged_at)
select d.family_id, d.id, r, 'applied', now() - (r || ' hours')::interval
from new_dev d cross join generate_series(1, 20) r;

insert into public.commands (family_id, device_id, kind, payload, issued_by, issued_at, expires_at, state)
select d.family_id, d.id, 'policy_refresh', '{}'::jsonb, d.user_id,
       now() - (n || ' hours')::interval, now() + interval '1 day', 'applied'
from new_dev d cross join generate_series(1, 10) n;

insert into public.time_requests (family_id, device_id, package_name, minutes_requested, state, created_at)
select d.family_id, d.id, 'com.example.app1', 15, 'denied', now() - (n || ' days')::interval
from new_dev d cross join generate_series(1, 5) n;

insert into public.device_capabilities (device_id, capability, state, checked_at)
select d.id, c.capability, 'granted', now()
from new_dev d cross join (values ('usage'), ('notification_text'), ('location'), ('screens')) c(capability);

insert into public.push_endpoints (device_id, family_id, distributor, endpoint, p256dh, auth, status)
select d.id, d.family_id, 'unifiedpush', 'https://push.example/' || d.id, repeat('B', 88), repeat('C', 22), 'active'
from new_dev d;

insert into public.enrollment_sessions (family_id, created_by, code_hash, expires_at, consumed_at, device_id)
select d.family_id, d.user_id, digest('spent-' || d.id::text, 'sha256'),
       now() - interval '1 day', now() - interval '1 day', d.id
from new_dev d;
