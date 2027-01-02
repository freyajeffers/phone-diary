-- 20261231183000 — Covering composite index on public.device_events for ingest hot path
--
-- Problem
-- -------
-- `public.device_events` previously indexed `(device_id, observed_at desc)`,
-- `(family_id, observed_at desc)`, and `(retention_expires_at)`, with no index
-- on `received_at`. On every event ingest batch:
--
--   1. `chain_device_events()` (BEFORE INSERT FOR EACH ROW) runs:
--        SELECT entry_hash FROM public.device_events
--        WHERE device_id = new.device_id
--        ORDER BY received_at DESC, event_id DESC
--        LIMIT 1;
--      Without an index on `(device_id, received_at DESC, event_id DESC)`, each
--      inserted row scanned all retained rows for the device (up to 2,000 rows
--      per event, or ~1,000,000 heap reads for a 500-event batch) while
--      `rpc_sync_v1()` held `FOR NO KEY UPDATE` on `public.devices`.
--
--   2. `ingest_events_for_device()` enforces the 1-hour budget with:
--        SELECT count(*) FROM public.device_events
--        WHERE device_id = p_device
--          AND received_at > now() - interval '1 hour';
--      Without a `(device_id, received_at)` index, this also scanned all
--      retained rows for the device.
--
-- Fix
-- ---
-- Add a covering composite B-tree index on `(device_id, received_at DESC, event_id DESC)`
-- with `INCLUDE (entry_hash)`. Both ingest queries become index-only lookups on
-- this single index, and `verify_device_chain()` can read per-device chain order
-- `(device_id, received_at, event_id)` via a backward index scan without sorting.

create index if not exists device_events_device_received_chain_idx
  on public.device_events (device_id, received_at desc, event_id desc)
  include (entry_hash);
