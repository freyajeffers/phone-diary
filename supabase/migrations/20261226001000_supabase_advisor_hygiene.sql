-- Supabase Advisor hygiene:
--   1. Pin `search_path` on the 29 public functions flagged by lint 0011
--      (`function_search_path_mutable`).
--   2. Drop the duplicate index `archived_device_events_device_id_observed_at_idx`
--      flagged by lint 0009 (`duplicate_index`); `archived_device_events_device_time_idx`
--      already covers `(device_id, observed_at)`.
--   3. Revoke `EXECUTE` from `public`, `anon`, and `authenticated` on the 7
--      `SECURITY DEFINER` trigger functions flagged by lint 0028
--      (`anon_security_definer_function_executable`). Trigger functions are invoked
--      by Postgres itself and never over `/rest/v1/rpc/`.
--
-- Note on Auth settings: `enable_anonymous_sign_ins = true` in
-- `supabase/config.toml.example` is intentionally preserved because child devices
-- enroll as anonymous Supabase users under our COPPA posture (no child email).

-- ---------------------------------------------------------------------------
-- 1. Pin search_path on all 29 mutable-search_path public functions
-- ---------------------------------------------------------------------------
alter function public.device_events_require_known_type()
  set search_path = pg_catalog, public, extensions;
alter function public.event_search_text(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.normalise_pairing_code(text)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_b64url(bytea)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_b64url_bytes(text)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_challenge_for(text)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_code_alphabet()
  set search_path = pg_catalog, public, extensions;
alter function public.pd_default_comms_salt_label(uuid)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_guard_custody_latch()
  set search_path = pg_catalog, public, extensions;
alter function public.pd_merge_record_sha256(uuid, uuid, bigint, integer, integer, bigint, jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_policy_blocked_apps(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_resolution_max_depth()
  set search_path = pg_catalog, public, extensions;
alter function public.pd_secure_code(integer)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_validate_restricted_command(text, jsonb, integer)
  set search_path = pg_catalog, public, extensions;
alter function public.pd_witness_kind(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_capture_interval(jsonb, text, integer, integer, integer)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_capture_issues(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_capture_v1(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_clock(text)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_device_owner_body(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_device_owner_issues(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_device_owner_schedule_issues(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_iso_date(text)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_location_providers_v1(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_number(text)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_pause_scope(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_pause_scope_allowed(text)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_schedule_span_issues(jsonb)
  set search_path = pg_catalog, public, extensions;
alter function public.policy_window_minutes(text, text)
  set search_path = pg_catalog, public, extensions;

-- ---------------------------------------------------------------------------
-- 2. Drop duplicate index on archived_device_events
-- ---------------------------------------------------------------------------
drop index if exists public.archived_device_events_device_id_observed_at_idx;

-- ---------------------------------------------------------------------------
-- 3. Revoke EXECUTE on SECURITY DEFINER trigger functions from API roles
-- ---------------------------------------------------------------------------
revoke all on function public.pd_command_requires_cosign() from public, anon, authenticated;
revoke all on function public.pd_deletion_approval_needs_cosign() from public, anon, authenticated;
revoke all on function public.pd_device_profile_default() from public, anon, authenticated;
revoke all on function public.pd_guard_action_challenge() from public, anon, authenticated;
revoke all on function public.pd_guard_archive_write() from public, anon, authenticated;
revoke all on function public.pd_guard_last_owner() from public, anon, authenticated;
revoke all on function public.pd_usage_bumps_shared_budget() from public, anon, authenticated;
