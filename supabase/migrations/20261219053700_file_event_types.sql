-- FILE_INVENTORY / FILE_ACTIVITY event types — the phone can report file metadata
--
-- The file_system collection category landed in `20261219052100_file_system_policy_category.sql`:
-- a policy can now *require* file metadata, and the child can consent to the category, but the
-- phone had no event type to report with, so `device_collection_gaps` could never leave the
-- "awaiting" state. This migration closes that loop: the two event types a storage/filesystem
-- feature emits join the closed vocabulary.
--
-- This is a forward-only replacement of `event_type_allowed()` from its newest body
-- (`20261217050000_sms_audited_reads.sql`): all 34 existing types keep their place verbatim,
-- and the two new ones join at the end. The `device_events_known_type` trigger
-- (`20261122070417_app_inventory.sql`) calls this predicate on every insert into
-- `device_events`, so admitting the types here admits them on every ingest path at once —
-- `rpc_ingest_events_v1`, the sneakernet import, and the envelope cutover all funnel through
-- the same trigger.
--
-- What the two types mean:
--
--   * `FILE_INVENTORY` — a periodic (or on-demand) scan of the files the policy asks about.
--     The payload carries one entry per event: file_name, relative_path, size_bytes,
--     mime_type, sha256, modified_at, is_directory. Ingest performs no payload-shape
--     validation for these (`ingest_events_for_device` validates only the typed envelope
--     columns), so the metadata fields pass through to `device_events.payload` unchanged.
--     The events carry `consent_category = 'file_system'`, which is what the `awaiting`
--     arm of `device_collection_gaps` matches on for a category with no explicit event-type
--     case — one landed FILE_INVENTORY moves `file_system` out of "awaiting".
--   * `FILE_ACTIVITY` — a file was created, modified, renamed or deleted on the watched
--     paths. The payload carries the same entry shape plus an `action` discriminator.
--
-- Everything downstream is untouched on purpose:
--
--   * `pd_content_should_strip` only strips content for notification_text / screen_text /
--     sms_text, so file metadata is never consent-redacted at ingest; the file_system
--     consent gate is the policy requirement plus `device_collection_gaps`, not a strip rule.
--   * Unknown types are still refused with PT422 / VALIDATION_FAILED by the trigger, exactly
--     as before — the predicate stays a closed allowlist.

create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED', 'LIMIT_REACHED',
    'GUARD_ENABLED', 'GUARD_DISABLED',
    'SMS_METADATA', 'SMS_MESSAGE', 'SMS_TEXT', 'CALL_LOG',
    'VOICE_CHECK_IN', 'CAMERA_CHECK_IN', 'QUEUE_OVERFLOW', 'QUEUE_QUARANTINED',
    'EMERGENCY_STOP_COLLECTION', 'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED',
    'COLLECTION_RESUMED', 'REMOTE_LOCK_EXECUTED', 'REMOTE_WIPE_SCHEDULED',
    'REMOTE_WIPE_EXECUTED', 'REMOTE_WIPE_CANCELLED',
    -- File metadata: the inventory a policy can require, and per-path activity.
    'FILE_INVENTORY', 'FILE_ACTIVITY'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary, including file-system metadata: FILE_INVENTORY (a scan of the files a policy watches) and FILE_ACTIVITY (a create/modify/rename/delete on those paths). device_events_known_type refuses anything absent here.';
