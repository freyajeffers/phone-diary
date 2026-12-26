-- Column-level SELECT hardening for tables that mix client-readable metadata
-- with internal secrets or hash/salt material:
--   1. public.push_endpoints: exclude `auth_secret`, `p256dh`, and `auth`.
--   2. public.restore_authorizations: exclude `code_hash`.
--   3. public.devices: exclude `comms_salt_label` (and pin explicit columns so
--      future internal columns cannot leak through `select=*`).
--
-- All portal queries (`portal/src/lib/queries.js`, `portal/src/routes/device.js`)
-- and pgTAP tests already use explicit projections or `count(*)` on these tables.

-- 1. push_endpoints
revoke select on public.push_endpoints from authenticated;
grant select (
  device_id,
  family_id,
  distributor,
  endpoint,
  status,
  failure_count,
  last_success_at,
  last_failure_at,
  created_at,
  updated_at,
  last_wake_at
) on public.push_endpoints to authenticated;

-- 2. restore_authorizations
revoke select on public.restore_authorizations from authenticated;
grant select (
  id,
  family_id,
  device_id,
  created_by,
  created_at,
  expires_at,
  consumed_at,
  consumed_by
) on public.restore_authorizations to authenticated;

-- 3. devices
revoke select on public.devices from authenticated;
grant select (
  id,
  family_id,
  user_id,
  nickname,
  platform,
  app_version,
  os_version,
  model,
  timezone,
  public_key_pem,
  key_fingerprint,
  attestation_level,
  enrollment_state,
  last_seen_at,
  last_policy_revision,
  last_sync_seq,
  policy_state,
  revoked_at,
  revoked_by,
  created_at,
  info,
  install_id,
  nickname_set_by,
  child_profile_id,
  last_sneakernet_import_at,
  device_key_algorithm,
  tombstone_kind,
  tombstoned_at,
  merged_into_device_id,
  tombstoned_by
) on public.devices to authenticated;
