-- Expand event_type_allowed with Android event types and pin C collation in canonical_device_app_batch_sha256
--
-- 1. Add Android DeviceEvent types to public.event_type_allowed(text) so
--    device_events_known_type accepts them instead of rejecting batches with
--    PT422 VALIDATION_FAILED:
--      * COLLECTION_ACCESS_REVOKED (LimitsWatchdog)
--      * CELLULAR_USAGE (SyncWorker)
--      * POLICY_AUTO_ROLLBACK (PolicyRollbackCoordinator)
--      * USER_CHECK_IN_PHOTO (QrPairingAndCheckInCamera)
--      * USER_VOICE_NOTE (VoiceCheckInService)
--      * ADMIN_ACTIVATED (AdminReceipts)
--
-- 2. public.canonical_device_app_batch_sha256 previously ordered canonical rows with
--    the database default collation (en-US ICU on hosted Postgres), which sorts '|'
--    before letters (e.g. 'com.google.android.gm|...' < 'com.google.android.gms|...'),
--    whereas Kotlin's List<String>.sorted() compares UTF-16/code-point order where
--    's' (0x73) < '|' (0x7c). Ordering by `row_text collate "C"` aligns Postgres
--    with AppInventory.canonicalBatchSha256 and eliminates PROOF_MISMATCH rejections
--    on rpc_report_apps_v1.

create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
set search_path = pg_catalog, public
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
    'EMERGENCY_STOP_COLLECTION', 'ADMIN_ACTIVATED',
    'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED',
    'COLLECTION_RESUMED', 'REMOTE_LOCK_EXECUTED', 'REMOTE_WIPE_SCHEDULED',
    'REMOTE_WIPE_EXECUTED', 'REMOTE_WIPE_CANCELLED',
    -- File metadata: the inventory a policy can require, and per-path activity.
    'FILE_INVENTORY', 'FILE_ACTIVITY',
    -- Android guard-access, cellular usage, policy rollback, and user check-in events.
    'COLLECTION_ACCESS_REVOKED', 'CELLULAR_USAGE', 'POLICY_AUTO_ROLLBACK',
    'USER_CHECK_IN_PHOTO', 'USER_VOICE_NOTE'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary accepted by device_events_known_type, including file-system metadata, ADMIN_ACTIVATED, COLLECTION_ACCESS_REVOKED, CELLULAR_USAGE, POLICY_AUTO_ROLLBACK, USER_CHECK_IN_PHOTO, and USER_VOICE_NOTE.';

create or replace function public.canonical_device_app_batch_sha256(
  p_device_id uuid,
  p_apps jsonb
) returns text
language sql immutable
set search_path = public, pg_temp
as $$
  select encode(extensions.digest(
    coalesce((
      select string_agg(row_text, E'\n' order by row_text collate "C")
      from (
        select distinct on (x.package)
          public.canonical_device_app_row(
            p_device_id,
            left(x.package, 200),
            left(coalesce(nullif(x.label, ''), x.package), 120),
            left(coalesce(x.version_name, ''), 60),
            coalesce(x.is_system, false),
            coalesce(x.quarantined, false)) as row_text
        from jsonb_to_recordset(coalesce(p_apps, '[]'::jsonb))
             as x(package text, label text, version_name text, is_system boolean,
                  quarantined boolean)
        where coalesce(x.package, '') <> ''
        order by x.package
      ) rows
    ), ''),
    'sha256'), 'hex');
$$;
