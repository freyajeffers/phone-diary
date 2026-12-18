-- 20261215140000 — KB-W12-02J: Rounds 7–8 state-machine & non-event table closure.
--
-- The remaining P1/P2 findings from reference/R7-R8-AUDIT-CONSOLIDATION.md:
--
--   R7-04  revocation, the family home and retention are 2-of-2 decisions under split
--          custody; a revocation raises a critical DEVICE_REVOKED alert; `devices.timezone`
--          is sourced only from a device-proof-signed heartbeat, and a change of more
--          than two hours is audited.
--   R7-05  hybrid search is a union of the immutable lexical index and the derived vector
--          table, and the witness checkpoint input reports the unembedded backlog.
--   R8-05  rpc_revoke_device_v1 joins the co-signing gate (the Android pause clamp is in
--          CommandApplier.kt).
--   R8-06  reset-ack token snapshot lives on Android (CommandApplier.phone); SQL only
--          carries the pieces it owns.
--
-- Every function is rebuilt from the newest definition in this repository (not an older
-- copy), and its grants are restated beside it.

begin;

-- ---------------------------------------------------------------------------
-- 1. Co-signing action vocabulary gains the Round 7–8 state changes
-- ---------------------------------------------------------------------------
alter table public.family_authorizations
  drop constraint if exists family_authorizations_action_check;
alter table public.family_authorizations
  add constraint family_authorizations_action_check
  check (action in (
    'add_parent', 'remove_parent', 'demote_parent', 'claim_same_email',
    'device_key_swap', 'device_transfer', 'unenroll', 'rotate_breakglass_seed',
    'revoke_device', 'set_home', 'clear_home', 'set_retention'));

-- ---------------------------------------------------------------------------
-- 2. Alerts can say a phone was revoked (R7-04 / R8-05) — severity critical
-- ---------------------------------------------------------------------------
alter table public.alerts
  drop constraint if exists alerts_kind_check;
alter table public.alerts
  add constraint alerts_kind_check
  check (kind in ('DEVICE_SILENT', 'GUARD_DISABLED_BURST', 'USAGE_SPIKE', 'DEVICE_REVOKED'));

alter table public.alerts
  drop constraint if exists alerts_explainable_has_refs;
alter table public.alerts
  add constraint alerts_explainable_has_refs
  check (kind in ('DEVICE_SILENT', 'DEVICE_REVOKED') or jsonb_array_length(evidence_refs) >= 1);

-- ---------------------------------------------------------------------------
-- 3. Timezone: signed heartbeat only (R7-04)
-- ---------------------------------------------------------------------------
create or replace function public.pd_apply_signed_heartbeat_timezone(
  p_device uuid,
  p_timezone text
)
returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_old text;
  v_old_offset interval;
  v_new_offset interval;
  v_delta_seconds bigint;
begin
  if p_timezone is null or not public.pd_timezone_exists(p_timezone) then
    return;
  end if;

  select d.family_id, d.timezone into v_family, v_old
  from public.devices d
  where d.id = p_device
  for update;

  if v_family is null then
    return;
  end if;
  if v_old is not distinct from p_timezone then
    return;
  end if;

  select utc_offset into v_new_offset
  from pg_timezone_names where name = p_timezone limit 1;
  if v_old is not null then
    select utc_offset into v_old_offset
    from pg_timezone_names where name = v_old limit 1;
  end if;

  v_delta_seconds := coalesce(
    extract(epoch from (v_new_offset - v_old_offset))::bigint, 0);

  update public.devices set timezone = p_timezone where id = p_device;

  perform public.append_audit(
    v_family, 'device', p_device, 'DEVICE_TIMEZONE_CHANGED', 'device', p_device,
    jsonb_build_object(
      'from_timezone', v_old,
      'to_timezone', p_timezone,
      'offset_delta_seconds', v_delta_seconds,
      'jump_over_2h', abs(v_delta_seconds) > 7200));
end;
$$;

revoke all on function public.pd_apply_signed_heartbeat_timezone(uuid, text)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 4. rpc_update_device_info_v1 — the unsigned bag can no longer move timezone
-- ---------------------------------------------------------------------------
create or replace function public.rpc_update_device_info_v1(p_info jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_clean jsonb := '{}'::jsonb;
  v_key text;
  v_value text;
  v_posture text;
  v_sent int := 0;
  v_allowed text[] := array[
    'manufacturer', 'model', 'device', 'product', 'brand', 'hardware',
    -- R7-04: `timezone` is deliberately absent. A phone's local day boundary is a
    -- policy-relevant fact, so it is accepted only from a signed sync heartbeat
    -- (pd_apply_signed_heartbeat_timezone), never from this unsigned metadata bag.
    'sdk_int', 'release', 'security_patch', 'locale',
    'screen_width_px', 'screen_height_px', 'density_dpi', 'abi',
    'app_version', 'install_id', 'device_owner',
    'device_owner_hardening_profile', 'device_owner_affiliation_ids',
    'device_owner_expected_affiliation_id', 'device_owner_affiliation_verified',
    'device_owner_restrictions', 'device_owner_update_outcome',
    'device_owner_update_checked_at', 'device_owner_update_candidate_version',
    'battery_pct',
    -- W10-02: the form-factor snapshot. `attestation_posture` is named here because a
    -- phone does send it — the column has always been in the app's report — but its value
    -- is the server's verdict, never the phone's claim (§7 R12-PG-12).
    'form_factor', 'window_size_class', 'telephony_capabilities',
    'fold_capable', 'freeform_windows', 'multi_user_posture',
    'fold_posture', 'fold_posture_at', 'attestation_posture',
    -- W12-02G: the running APK's SHA-256, so the offline verifier can compare it with the
    -- release gate the policy pinned. Checked as 64 hex digits below; anything else is dropped.
    'apk_sha256',
    -- R4-02: battery-kill and standby evidence. A phone a vendor's battery manager has stopped
    -- waking looks exactly like a dead one to the silence watchdog; these two fields are how a
    -- parent — and the alert reader — can tell the difference.
    'battery_unrestricted', 'standby_bucket'
  ];
  -- The words each of those keys may carry. An empty object means "any bounded text".
  v_vocabulary jsonb := jsonb_build_object(
    'form_factor', '["phone", "tablet", "desktop", "unknown"]'::jsonb,
    'window_size_class', '["compact", "medium", "expanded", "large", "extra_large"]'::jsonb,
    'telephony_capabilities', '["none", "voice_sms", "voice_sms_data"]'::jsonb,
    'fold_capable', '["true", "false"]'::jsonb,
    'freeform_windows', '["true", "false"]'::jsonb,
    'multi_user_posture',
      '["single_user", "primary_of_many", "secondary_user", "managed_profile", "unknown"]'::jsonb,
    'fold_posture',
      '["folded", "unfolded_flat", "tabletop", "book", "not_foldable", "unknown"]'::jsonb,
    'battery_unrestricted', '["true", "false"]'::jsonb,
    'standby_bucket',
      '["active", "working_set", "frequent", "rare", "restricted", "never", "unknown"]'::jsonb
  );
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_info) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'info must be an object';
  end if;

  foreach v_key in array v_allowed loop
    v_value := nullif(btrim(p_info ->> v_key), '');
    if v_value is not null then
      -- R12-PG-12: the phone sends this one, and its value is never kept. It is counted
      -- because it is a field the caller reported — the reply's `fields` is about what was
      -- understood, not about what the server already knew — and then replaced below by the
      -- verdict this server recorded.
      if v_key = 'attestation_posture' then
        v_sent := v_sent + 1;
        continue;
      end if;
      -- A percentage is 0..100 and nothing else. A malformed value is dropped rather than
      -- stored, because the silence alert reads this column to decide whether to speak.
      if v_key = 'battery_pct' and v_value !~ '^(100|[0-9]{1,2})$' then
        continue;
      end if;
      -- An epoch that is not digits is not a time. Bounded length as well: this is a
      -- reading of the phone's own clock, not a place to paste a date string.
      if v_key = 'fold_posture_at' and v_value !~ '^[0-9]{1,14}$' then
        continue;
      end if;
      -- The running APK digest is 64 hex digits or it is not a digest. Normalised to lower
      -- case so two copies of the same build compare equal.
      if v_key = 'apk_sha256' then
        if v_value !~ '^[0-9a-fA-F]{64}$' then
          continue;
        end if;
        v_value := lower(v_value);
      end if;
      -- A closed vocabulary is closed: the phone's client and this function agree on the
      -- words, and a future client that invents one gets it dropped, not rendered.
      if v_vocabulary ? v_key then
        if not ((v_vocabulary -> v_key) ? v_value) then
          continue;
        end if;
      end if;
      -- Bound every value: this is metadata, not a place to hide a payload.
      v_clean := v_clean || jsonb_build_object(v_key, left(v_value, 128));
      v_sent := v_sent + 1;
    end if;
  end loop;

  -- R12-PG-12: the posture is the server's verdict, not the phone's claim. A device that
  -- says `strongbox` while the recorded verdict is `unknown` would otherwise put a hardware
  -- trust badge on itself in a parent's page.
  select coalesce(d.attestation_level, 'unknown') into v_posture
  from public.devices d where d.id = v_device;
  v_clean := v_clean || jsonb_build_object('attestation_posture', v_posture);

  if v_clean = '{}'::jsonb or v_clean - 'attestation_posture' = '{}'::jsonb then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'no recognised fields';
  end if;

  update public.devices
     set info = info || v_clean,
         -- Keep the columns the rest of the system reads in step with the bag.
         model = coalesce(nullif(v_clean ->> 'model', ''), model),
         app_version = coalesce(nullif(v_clean ->> 'app_version', ''), app_version),
         os_version = coalesce(nullif(v_clean ->> 'release', ''), os_version),
         -- R7-04/R12-PG-06: a legacy invalid zone is normalised to UTC on any write, but
         -- the client's timezone field was never accepted into v_clean above.
         timezone = case when public.pd_timezone_exists(coalesce(timezone, ''))
                         then timezone else 'UTC' end,
         last_seen_at = now()
   where id = v_device;

  return jsonb_build_object('ok', true, 'fields', v_sent);
end;
$$;

-- ---------------------------------------------------------------------------
-- 9. rpc_authorize_family_action_v1 — the new actions are authorizable
-- ---------------------------------------------------------------------------
create or replace function public.rpc_authorize_family_action_v1(
  p_family uuid,
  p_action text,
  p_key_fingerprint text,
  p_signature text,
  p_target_user uuid default null,
  p_target_device uuid default null,
  p_target_fingerprint text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_id uuid;
  v_approvals int;
  v_state text;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_action not in ('add_parent', 'remove_parent', 'demote_parent',
                      'claim_same_email', 'device_key_swap', 'device_transfer',
                      'unenroll', 'rotate_breakglass_seed',
                      'revoke_device', 'set_home', 'clear_home', 'set_retention') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown family action';
  end if;

  if p_signature is null or length(p_signature) < 32 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a WebAuthn assertion is required';
  end if;

  if not exists (
    select 1 from public.family_parent_keys k
    where k.family_id = p_family
      and k.user_id = v_actor
      and k.status = 'active'
      and k.key_fingerprint = p_key_fingerprint
  ) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this key is not an active custody key of the household';
  end if;

  select a.id into v_id
  from public.family_authorizations a
  where a.family_id = p_family
    and a.action = p_action
    and a.state = 'pending'
    and a.expires_at > now()
    and a.target_user is not distinct from p_target_user
    and a.target_device is not distinct from p_target_device
    and a.target_fingerprint is not distinct from p_target_fingerprint
  order by a.created_at
  limit 1
  for update;

  if v_id is null then
    insert into public.family_authorizations (
      family_id, action, target_user, target_device, target_fingerprint, created_by)
    values (p_family, p_action, p_target_user, p_target_device, p_target_fingerprint, v_actor)
    returning id into v_id;
  end if;

  if exists (select 1 from public.family_authorization_approvals ap
              where ap.authorization_id = v_id and ap.user_id = v_actor) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this parent has already approved';
  end if;

  insert into public.family_authorization_approvals (
    authorization_id, family_id, user_id, key_fingerprint, signature)
  values (v_id, p_family, v_actor, p_key_fingerprint, p_signature);

  select count(*) into v_approvals
  from public.family_authorization_approvals ap
  where ap.authorization_id = v_id;

  select a.state into v_state
  from public.family_authorizations a where a.id = v_id;

  if v_approvals >= 2 then
    update public.family_authorizations
       set state = 'approved', approved_at = now()
     where id = v_id and state = 'pending';
    v_state := 'approved';
  end if;

  perform public.append_audit(
    p_family, 'user', v_actor, 'FAMILY_AUTHORIZATION_APPROVED', 'family', p_family,
    jsonb_build_object('action', p_action, 'authorization_id', v_id,
                       'fingerprint', p_key_fingerprint, 'approvals', v_approvals));

  return jsonb_build_object('authorization_id', v_id, 'state', v_state,
                            'approvals', v_approvals);
end;
$$;

-- ---------------------------------------------------------------------------
-- 5. rpc_sync_v1 — a signed proof heartbeat is the only writer of timezone
-- ---------------------------------------------------------------------------
create or replace function public.rpc_sync_v1(p_envelope jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_family uuid;
  v_device_key text;
  v_events jsonb;
  v_usage jsonb;
  v_result_events jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_result_usage jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_policy jsonb;
  v_commands jsonb;
  v_cycle text;
  v_proof jsonb;
  v_fingerprint text;
  v_signature text;
  v_envelope_version smallint;
  v_batch_sha text;
  v_seq_from bigint;
  v_seq_to bigint;
begin
  v_device := public.current_device_id();
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  -- R8-03: take the device row for the whole envelope. Every writer this function calls
  -- re-enters the same lock, so a revoke that arrives mid-envelope either waits for this
  -- transaction or wins the race and makes the next call refuse: there is no interleaving
  -- where usage is stored for a phone the family has just removed.
  v_family := public.pd_require_active_device(v_device, true);

  if jsonb_typeof(p_envelope) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'envelope must be an object';
  end if;

  if octet_length(p_envelope::text) > 1048576 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'envelope exceeds 1 MB';
  end if;

  v_usage := p_envelope -> 'usage';
  if jsonb_typeof(v_usage) = 'array' and jsonb_array_length(v_usage) > 0 then
    v_result_usage := public.rpc_ingest_usage_v1(v_usage);
  end if;

  v_events := p_envelope -> 'events';
  if jsonb_typeof(v_events) = 'array' and jsonb_array_length(v_events) > 0 then
    v_result_events := public.rpc_ingest_events_v1(v_events);
  end if;

  if jsonb_typeof(p_envelope -> 'heartbeat') = 'object' then
    perform public.rpc_heartbeat_v1(p_envelope -> 'heartbeat');
  end if;

  -- The batch proof. A v1 client sends no `proof` object: the row still records the batch
  -- digest, the device's registered key fingerprint and zeroes for the signature, because
  -- "the server received this batch" is true regardless of what the caller offered. A
  -- proof that names a fingerprint other than the device's registered one is refused, not
  -- silently replaced. Signature verification needs the device public key and belongs to
  -- the verifier, not to PostgreSQL (no Ed25519 primitive in the server).
  v_cycle := nullif(btrim(coalesce(p_envelope ->> 'cycle_id', '')), '');
  v_proof := case
               when jsonb_typeof(p_envelope -> 'proof') = 'object' then p_envelope -> 'proof'
               else '{}'::jsonb
             end;
  select d.key_fingerprint into v_device_key from public.devices d where d.id = v_device;

  v_fingerprint := nullif(btrim(coalesce(
    v_proof ->> 'device_key_fingerprint', v_proof ->> 'key_fingerprint', '')), '');
  if v_fingerprint is not null and v_device_key is not null and v_fingerprint <> v_device_key then
    raise exception using errcode = 'PT403', message = 'DEVICE_PROOF_MISMATCH',
      detail = 'the proof names a key fingerprint that is not this phone''s';
  end if;
  v_fingerprint := coalesce(v_fingerprint, v_device_key);

  v_signature := nullif(btrim(coalesce(
    v_proof ->> 'device_signature', v_proof ->> 'proof_signature', '')), '');
  if v_signature is not null and length(v_signature) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof signature is unexpectedly short';
  end if;
  if v_signature is not null and length(v_signature) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof signature is at most 512 characters';
  end if;
  v_envelope_version := case when v_signature is not null then 2 else 1 end;

  -- R7-04: a timezone change is accepted only from a heartbeat that travels with a signed
  -- device proof (v_signature present). The standalone rpc_heartbeat_v1 and the unsigned
  -- device-info bag can never move a day boundary; a change larger than two hours is
  -- recorded in the audit chain by the helper.
  if v_signature is not null
     and jsonb_typeof(p_envelope -> 'heartbeat') = 'object' then
    perform public.pd_apply_signed_heartbeat_timezone(
      v_device, p_envelope -> 'heartbeat' ->> 'timezone');
  end if;

  if jsonb_typeof(v_events) = 'array' and jsonb_array_length(v_events) > 0 then
    v_batch_sha := encode(extensions.digest(coalesce(v_events, '[]'::jsonb)::text, 'sha256'), 'hex');

    select min(case when (e ->> 'local_seq') ~ '^[0-9]{1,18}$' then (e ->> 'local_seq')::bigint end),
           max(case when (e ->> 'local_seq') ~ '^[0-9]{1,18}$' then (e ->> 'local_seq')::bigint end)
      into v_seq_from, v_seq_to
    from jsonb_array_elements(v_events) e;

    insert into public.device_sync_proofs (
      family_id, device_id, batch_sha256, envelope_version, local_seq_from, local_seq_to,
      event_count, key_fingerprint, proof_signature, proof_kind, cycle_id
    ) values (
      v_family, v_device, v_batch_sha, v_envelope_version, v_seq_from, v_seq_to,
      jsonb_array_length(v_events), v_fingerprint, v_signature, 'sync', v_cycle
    )
    on conflict (device_id, batch_sha256) do nothing;
  end if;

  v_policy := public.rpc_fetch_policy_v1();
  v_commands := public.rpc_fetch_commands_v1();

  return jsonb_build_object(
    'events', v_result_events,
    'usage', v_result_usage,
    'policy', v_policy,
    'commands', v_commands,
    'server_time', now()
  );
end;
$$;

-- ---------------------------------------------------------------------------
-- 6. Revocation, home and retention are 2-of-2 decisions under split custody
-- ---------------------------------------------------------------------------
create or replace function public.rpc_revoke_device_v1(p_device uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_device public.devices;
  v_cancelled int := 0;
  v_alert uuid;
begin
  v_user := public.ensure_user();

  select * into v_device from public.devices where id = p_device for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_device.family_id, array['owner', 'parent']);

  -- R7-04 / R8-05: removing a phone is a custody decision, not a list edit. Under split
  -- custody it needs both parents' keys; a single-parent household is unchanged.
  perform public.pd_require_two_of_two(v_device.family_id, 'revoke_device', null, p_device);

  if v_device.enrollment_state = 'revoked' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device already removed';
  end if;

  update public.devices
     set enrollment_state = 'revoked',
         revoked_at = now(),
         revoked_by = v_user
   where id = p_device;

  -- Anything queued for this phone is now undeliverable. Leaving it queued would let a
  -- revoked handset pick up a policy or a pause on its next attempt, which is the whole
  -- thing removing it is supposed to prevent.
  with stranded as (
    update public.commands
       set state = 'cancelled'
     where device_id = p_device
       and state in ('queued', 'delivered')
    returning 1
  )
  select count(*) into v_cancelled from stranded;

  perform public.append_audit(
    v_device.family_id, 'user', v_user, 'REVOKE_DEVICE', 'device', p_device,
    jsonb_build_object('nickname', v_device.nickname, 'cancelled_commands', v_cancelled));

  -- R7-04 / R8-05: a revoked phone disappearing from the portal is exactly the kind of
  -- fact a parent should not have to notice by its absence. One open alert per device,
  -- severity critical (the Red alert W12-02E reads), refreshed rather than duplicated.
  select a.id into v_alert
  from public.alerts a
  where a.family_id = v_device.family_id
    and a.device_id = p_device
    and a.kind = 'DEVICE_REVOKED'
    and a.state <> 'resolved'
  for update;
  if v_alert is null then
    insert into public.alerts (family_id, device_id, kind, severity, dedupe_key, evidence)
    values (
      v_device.family_id, p_device, 'DEVICE_REVOKED', 'critical',
      'DEVICE_REVOKED:' || p_device,
      jsonb_build_object('device_id', p_device, 'nickname', v_device.nickname,
                         'revoked_at', now(), 'cancelled_commands', v_cancelled))
    returning id into v_alert;
  else
    update public.alerts
       set evidence = jsonb_build_object('device_id', p_device, 'nickname', v_device.nickname,
                                         'revoked_at', now(), 'cancelled_commands', v_cancelled)
     where id = v_alert;
  end if;

  return jsonb_build_object(
    'device_id', p_device,
    'revoked_at', now(),
    'cancelled_commands', v_cancelled,
    'alert_id', v_alert);
end;
$function$;
create or replace function public.rpc_set_home_v1(
  p_family uuid,
  p_latitude double precision,
  p_longitude double precision,
  p_radius_m integer default 150,
  p_from_location_at timestamptz default null
)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_radius integer := coalesce(p_radius_m, 150);
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  -- R7-04: a home point decides "is she home?", so under split custody it is a decision
  -- both parents make rather than a single-session edit.
  perform public.pd_require_two_of_two(p_family, 'set_home', null, null);

  if p_latitude is null or p_longitude is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'latitude and longitude are required';
  end if;
  if p_latitude not between -90 and 90 or p_longitude not between -180 and 180 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'coordinates out of range';
  end if;
  if v_radius not between 25 and 10000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'radius must be between 25 and 10000 metres';
  end if;

  insert into public.family_home as h (
    family_id, latitude, longitude, radius_m, from_location_at, set_by, set_at)
  values (p_family, p_latitude, p_longitude, v_radius, p_from_location_at, v_user, now())
  on conflict (family_id) do update
    set latitude = excluded.latitude,
        longitude = excluded.longitude,
        radius_m = excluded.radius_m,
        from_location_at = excluded.from_location_at,
        set_by = excluded.set_by,
        set_at = excluded.set_at;

  perform public.append_audit(
    p_family, 'user', v_user, 'SET_HOME', 'family', p_family,
    jsonb_build_object('radius_m', v_radius));

  return jsonb_build_object(
    'latitude', p_latitude,
    'longitude', p_longitude,
    'radius_m', v_radius,
    'from_location_at', p_from_location_at,
    'set_at', now());
end;
$function$;
create or replace function public.rpc_clear_home_v1(p_family uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_removed integer;
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  perform public.pd_require_two_of_two(p_family, 'clear_home', null, null);

  delete from public.family_home where family_id = p_family;
  get diagnostics v_removed = row_count;

  if v_removed > 0 then
    perform public.append_audit(
      p_family, 'user', v_user, 'CLEAR_HOME', 'family', p_family, '{}'::jsonb);
  end if;

  return jsonb_build_object('cleared', v_removed > 0);
end;
$function$;
create or replace function public.rpc_set_retention_v1(p_device uuid, p_days int)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- R7-04: retention decides how long the diary exists; under split custody both parents
  -- approve the change for this device.
  perform public.pd_require_two_of_two(v_family, 'set_retention', null, p_device);

  if p_days is null or p_days < 1 or p_days > 90 then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'retention must be between 1 and 90 days';
  end if;

  insert into public.retention_settings as r (device_id, default_days, updated_by, updated_at)
  values (p_device, p_days, auth.uid(), now())
  on conflict (device_id) do update
    set default_days = excluded.default_days,
        updated_by = excluded.updated_by,
        updated_at = now();

  return jsonb_build_object('days', p_days);
end;
$$;

-- ---------------------------------------------------------------------------
-- 7. Hybrid search is a union of lexical and semantic (R7-05)
-- ---------------------------------------------------------------------------
create or replace function public.rpc_search_events_v2(
  p_device uuid,
  p_query text default null,
  p_package text default null,
  p_type text default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_limit integer default 50,
  p_offset integer default 0,
  p_negate text[] default '{}',
  p_channel text default null,
  p_has_text boolean default null,
  p_mode text default 'all',
  p_embedding vector default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_tsq tsquery;
  v_neg_tsq tsquery;
  v_terms text[] := '{}';
  v_neg_terms text[] := '{}';
  v_term text;
  v_joiner text;
  v_mode text := coalesce(p_mode, 'all');
  v_fuzzy text;
  v_semantic boolean := false;
  v_hybrid boolean := false;
  v_result jsonb;
  v_total integer;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- Punctuation is stripped before it reaches to_tsquery: a search box is not a place to be
  -- careful, and a stray bracket must not be a 500.
  if p_query is not null and btrim(p_query) <> '' then
    foreach v_term in array regexp_split_to_array(btrim(p_query), '\s+') loop
      v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
      if v_term <> '' then
        v_terms := v_terms || (v_term || ':*');
      end if;
    end loop;
  end if;

  foreach v_term in array coalesce(p_negate, '{}') loop
    v_term := regexp_replace(v_term, '[^A-Za-z0-9]', '', 'g');
    if v_term <> '' then
      v_neg_terms := v_neg_terms || (v_term || ':*');
    end if;
  end loop;

  -- A semantic query without a query vector is a caller error, not an empty result:
  -- silently returning everything would look like a working search.
  if v_mode in ('semantic', 'hybrid') then
    if p_embedding is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'semantic search needs p_embedding';
    end if;
    v_semantic := true;
    v_hybrid := v_mode = 'hybrid';
  end if;

  if v_mode = 'fuzzy' then
    v_fuzzy := array_to_string(v_terms, ' ');
    v_fuzzy := replace(replace(v_fuzzy, ':*', ''), '&', ' ');
  elsif array_length(v_terms, 1) is not null then
    v_joiner := case when v_mode = 'any' then ' | ' else ' & ' end;
    v_tsq := to_tsquery('english', array_to_string(v_terms, v_joiner));
  end if;

  if array_length(v_neg_terms, 1) is not null then
    v_neg_tsq := to_tsquery('english', array_to_string(v_neg_terms, ' | '));
  end if;

  v_result := jsonb_build_object(
    'mode', v_mode,
    'results', coalesce((
      select jsonb_agg(row_to_json(t)::jsonb order by t.score desc, t.observed_at desc)
      from (
        select e.event_id,
               e.event_type,
               e.observed_at,
               coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
               e.payload ->> 'label' as label,
               e.payload ->> 'title' as title,
               e.payload ->> 'channel_id' as channel,
               case
                 when v_tsq is null then null
                 else ts_headline('english', e.search_text, v_tsq,
                                  'StartSel=<mark>, StopSel=</mark>, MaxWords=24, MinWords=8')
               end as snippet,
               case
                 when v_hybrid then
                   (case when e.embedding is not null
                         then 0.6 * (1 - (e.embedding <=> (p_embedding::halfvec)))
                         else 0 end)
                   + (case when v_tsq is not null and e.search_vector @@ v_tsq
                           then 0.4 * (ts_rank_cd(e.search_vector, v_tsq) /
                                       (1 + ts_rank_cd(e.search_vector, v_tsq)))
                           else 0 end)
                 when v_semantic then 1 - (e.embedding <=> (p_embedding::halfvec))
                 when v_tsq is not null then ts_rank_cd(e.search_vector, v_tsq)
                 when v_fuzzy is not null and v_fuzzy <> ''
                   then word_similarity(v_fuzzy, e.search_text)
                 else 0
               end as score
        from public.all_device_events e
        where e.device_id = p_device
          and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
          and (p_has_text is null or (e.payload ? 'text') = p_has_text)
          and (p_package is null
               or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
          and (p_type is null or e.event_type = p_type)
          and (p_from is null or e.observed_at >= p_from)
          and (p_to is null or e.observed_at < p_to)
          and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
          and (
            case
              when v_hybrid
                then v_tsq is null
                     or e.embedding is not null
                     or (e.search_vector @@ v_tsq)
              when v_semantic
                then e.embedding is not null
              when v_tsq is not null then e.search_vector @@ v_tsq
              when v_fuzzy is not null and v_fuzzy <> ''
                then word_similarity(v_fuzzy, e.search_text) > 0.35
              else true
            end)
        order by score desc, observed_at desc
        limit greatest(1, least(p_limit, 200))
        offset greatest(0, p_offset)
      ) t
    ), '[]'::jsonb)
  );

  select count(*) into v_total
  from public.all_device_events e
  where e.device_id = p_device
    and (p_channel is null or e.payload ->> 'channel_id' = p_channel)
    and (p_has_text is null or (e.payload ? 'text') = p_has_text)
    and (p_package is null
         or coalesce(e.payload ->> 'package_name', e.payload ->> 'package') = p_package)
    and (p_type is null or e.event_type = p_type)
    and (p_from is null or e.observed_at >= p_from)
    and (p_to is null or e.observed_at < p_to)
    and (v_neg_tsq is null or not (e.search_vector @@ v_neg_tsq))
    and (
      case
        -- R7-05: hybrid is a UNION of the two signals, never one masking the other. A
        -- row matching the words is returned even if its vector is missing or the derived
        -- embedding table is tampered with; a row with a vector is ranked semantically even
        -- if the words do not appear. Result list and total share this predicate.
        when v_hybrid
          then v_tsq is null
               or e.embedding is not null
               or (e.search_vector @@ v_tsq)
        when v_semantic
          then e.embedding is not null
        when v_tsq is not null then e.search_vector @@ v_tsq
        when v_fuzzy is not null and v_fuzzy <> ''
          then word_similarity(v_fuzzy, e.search_text) > 0.35
        else true
      end);

  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', v_total, null);

  return v_result || jsonb_build_object('total', v_total);
end;
$function$;

-- ---------------------------------------------------------------------------
-- 8. Witness checkpoints report the unembedded backlog (R7-05)
-- ---------------------------------------------------------------------------
alter table public.witness_checkpoints
  add column if not exists unembedded_event_count integer not null default 0;

create or replace function public.pd_witness_unembedded_count(p_family uuid)
returns integer
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select count(*)::int
  from public.device_events e
  join public.devices d on d.id = e.device_id
  left join public.event_embeddings m on m.event_row_id = e.id
  where d.family_id = p_family
    and m.event_row_id is null;
$$;

revoke all on function public.pd_witness_unembedded_count(uuid)
  from public, anon, authenticated;

create or replace function public.job_witness_checkpoint_inputs_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_families jsonb;
begin
  select coalesce(jsonb_agg(item order by item ->> 'family_id_sha256'), '[]'::jsonb)
    into v_families
  from (
    select jsonb_build_object(
      'family_id', f.id,
      'family_id_sha256', public.pd_witness_family_sha256(f.id),
      'checkpoint_seq', coalesce(latest.checkpoint_seq, 0) + 1,
      'prev_checkpoint_sha256', coalesce(latest.checkpoint_sha256, repeat('0', 64)),
      'last_anchored_at', latest.anchored_at,
      'audit_seq', coalesce(fc.seq, 0),
      'audit_head_hash', coalesce(fc.head_hash, repeat('0', 64)),
      'device_chains_merkle_root', public.pd_witness_merkle_root(f.id),
      'device_batch_heads', public.pd_witness_device_heads(f.id),
      'latest_policy_sha256', coalesce((
        select pr.body_sha256
        from public.policy_revisions pr
        where pr.family_id = f.id
        order by pr.published_at desc, pr.id desc
        limit 1
      ), repeat('0', 64)),
      -- R7-05: semantic search is a derived index, so a checkpoint that never said how far
      -- behind the embedder was could not tell a healthy quiet week from a blind one.
      'unembedded_event_count', public.pd_witness_unembedded_count(f.id),
      'daily_counts', public.pd_witness_daily_counts(f.id),
      'membership_set_sha256', public.pd_witness_membership_sha256(f.id),
      'emergency_stop_devices', public.pd_witness_emergency_stop_devices(f.id),
      'pending_actions', coalesce((
        select jsonb_agg(a order by a)
        from (
          select distinct r.action as a
          from public.witness_anchor_requests r
          where r.family_id = f.id and r.consumed_at is null
        ) pending
      ), '[]'::jsonb)
    ) as item
    from public.families f
    left join public.family_chain fc on fc.family_id = f.id
    left join lateral (
      select w.checkpoint_seq, w.checkpoint_sha256, w.anchored_at
      from public.witness_checkpoints w
      where w.family_id = f.id
      order by w.checkpoint_seq desc
      limit 1
    ) latest on true
    where f.deletion_state <> 'deleted'
  ) x;

  return jsonb_build_object('generated_at', now(), 'families', v_families);
end;
$$;
create or replace function public.job_record_witness_anchor_v1(
  p_family uuid,
  p_checkpoint_seq bigint,
  p_prev_sha256 text,
  p_object jsonb,
  p_checkpoint_sha256 text,
  p_witnesses jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_expected_seq bigint;
  v_prev text;
  v_kind text;
  v_anchored_at timestamptz;
begin
  if p_family is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'family required';
  end if;
  if p_object is null or jsonb_typeof(p_object) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'checkpoint object required';
  end if;
  if p_checkpoint_sha256 !~ '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint digest must be a sha256 hex string';
  end if;
  if coalesce(p_object ->> 'v', '') <> '2' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'checkpoint v must be 2';
  end if;
  if p_object ->> 'family_id_sha256' is distinct from public.pd_witness_family_sha256(p_family) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint family_id_sha256 does not belong to this family';
  end if;
  if p_object ->> 'checkpoint_seq' !~ '^[0-9]{1,18}$'
     or p_object ->> 'audit_seq' !~ '^[0-9]{1,18}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint sequence fields must be bounded decimal integers';
  end if;
  if (p_object ->> 'checkpoint_seq')::bigint is distinct from p_checkpoint_seq then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint_seq disagrees with the object';
  end if;
  if p_object ->> 'audit_head_hash' is null
     or p_object ->> 'audit_head_hash' !~ '^[0-9a-f]{64}$'
     or p_object ->> 'device_chains_merkle_root' !~ '^[0-9a-f]{64}$'
     or p_object ->> 'latest_policy_sha256' !~ '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint hashes must be sha256 hex strings';
  end if;
  if p_object ? 'unembedded_event_count'
     and (p_object ->> 'unembedded_event_count') !~ '^[0-9]+$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unembedded_event_count must be a non-negative integer';
  end if;

  v_kind := public.pd_witness_kind(p_witnesses);
  begin
    v_anchored_at := nullif(p_object ->> 'anchored_at', '')::timestamptz;
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'anchored_at must be a valid timestamp';
  end;
  if v_anchored_at is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'anchored_at required';
  end if;

  perform pg_advisory_xact_lock(hashtext('public.witness_checkpoints:' || p_family::text));

  select coalesce(max(w.checkpoint_seq), 0) + 1,
         coalesce((select w.checkpoint_sha256
                   from public.witness_checkpoints w
                   where w.family_id = p_family
                   order by w.checkpoint_seq desc
                   limit 1), repeat('0', 64))
    into v_expected_seq, v_prev
  from public.witness_checkpoints w
  where w.family_id = p_family;

  if p_checkpoint_seq <> v_expected_seq then
    raise exception using errcode = 'PT409', message = 'CHECKPOINT_SEQUENCE_BROKEN',
      detail = format('expected checkpoint_seq %s, got %s', v_expected_seq, p_checkpoint_seq);
  end if;
  if p_prev_sha256 is distinct from v_prev then
    raise exception using errcode = 'PT409', message = 'CHECKPOINT_CHAIN_BROKEN',
      detail = 'prev_checkpoint_sha256 does not name the previous recorded checkpoint';
  end if;

  insert into public.witness_checkpoints (
    checkpoint_sha256, previous_sha256, catalog_digest, created_at,
    family_id, checkpoint_seq, checkpoint_object, witness_kind, witness_receipt,
    anchored_at, audit_seq, audit_head_hash, device_chains_merkle_root,
    latest_policy_sha256, unembedded_event_count
  ) values (
    p_checkpoint_sha256, p_prev_sha256, '{}'::jsonb, now(),
    p_family, p_checkpoint_seq, p_object, v_kind, p_witnesses,
    v_anchored_at, (p_object ->> 'audit_seq')::bigint, p_object ->> 'audit_head_hash',
    p_object ->> 'device_chains_merkle_root', p_object ->> 'latest_policy_sha256',
    coalesce((p_object ->> 'unembedded_event_count')::int, 0)
  );

  update public.witness_anchor_requests
     set consumed_at = now()
   where family_id = p_family
     and consumed_at is null;

  return jsonb_build_object(
    'checkpoint_seq', p_checkpoint_seq,
    'checkpoint_sha256', p_checkpoint_sha256,
    'witness_kind', v_kind);
end;
$$;

commit;
