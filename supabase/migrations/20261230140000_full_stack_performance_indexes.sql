-- Full-stack query and ingest performance indexes.
--
-- Accelerates:
-- 1. Type-filtered diary, SMS/MMS thread, call log, and file inventory queries
--    across both live device_events and archived_device_events.
-- 2. The per-batch hourly flood-quota check in ingest_events_for_device
--    (device_id, received_at desc).
-- 3. Live screen_snapshots existence/expiry checks in rpc_activity_v1 and
--    pd_screen_snapshot_json_v1.

create index if not exists device_events_device_type_observed_idx
  on public.device_events (device_id, event_type, observed_at desc);

create index if not exists archived_device_events_device_type_observed_idx
  on public.archived_device_events (device_id, event_type, observed_at desc);

create index if not exists device_events_device_received_idx
  on public.device_events (device_id, received_at desc);

create index if not exists screen_snapshots_device_event_expiry_idx
  on public.screen_snapshots (device_id, event_id, expires_at);
