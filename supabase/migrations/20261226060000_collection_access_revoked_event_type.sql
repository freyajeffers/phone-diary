-- COLLECTION_ACCESS_REVOKED event type — allow LimitsWatchdog revocation receipts
--
-- `LimitsWatchdog.recordRevocations()` (`android/feature-guard/.../LimitsWatchdog.kt`)
-- emits `COLLECTION_ACCESS_REVOKED` whenever a required non-Accessibility access
-- (`usage_access`, `notification_access`, etc.) is revoked. Until now that type was
-- absent from `public.event_type_allowed()`, causing `device_events_known_type` to
-- reject every revocation receipt with PT422 / VALIDATION_FAILED and forcing the
-- Android client to quarantine the row into `dead_letters`.
--
-- Forward-only replacement of `event_type_allowed()` from its newest body
-- (`20261219053700_file_event_types.sql`): all 36 existing types keep their place
-- verbatim, and `COLLECTION_ACCESS_REVOKED` joins the closed allowlist.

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
    'FILE_INVENTORY', 'FILE_ACTIVITY',
    -- Guard watchdog receipt when a required collection access is revoked on-device.
    'COLLECTION_ACCESS_REVOKED'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary, including file-system metadata (FILE_INVENTORY, FILE_ACTIVITY) and on-device guard revocation receipts (COLLECTION_ACCESS_REVOKED). device_events_known_type refuses anything absent here.';
