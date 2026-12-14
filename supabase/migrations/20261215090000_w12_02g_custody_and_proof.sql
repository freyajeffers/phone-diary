-- W12-02G — the closures that make the proof surfaces true end to end.
--
--   1. Server-held `unenroll` break-glass codes stop existing once a household is in split
--      custody (ADV-7): the recovery identity for removing management lives on the parent's
--      offline Recovery Sheet, never under the host KEK.
--   2. A deletion request writes an immediate `FAMILY_DELETION_SCHEDULED` witness receipt into
--      the audit chain (a digest over job, 72-hour deadline, required approvals and intent),
--      and every family member — the child included — can read the cooling-off notice from
--      `rpc_family_deletion_status_v1`. The receipt code stays with the adults.
--   3. The phone reports its running APK SHA-256 through `rpc_update_device_info_v1`, the
--      policy's release gate is read by `pd_pinned_apk_hashes`, and both travel in
--      `rpc_verification_bundle_v1` as the `release` block so the offline verifiers can check
--      link 6 (running-vs-pinned software parity).
--   4. `rpc_device_proof_summary_v1()` gives the child's own phone the facts its
--      Proof & Privacy card shows: key fingerprint, attestation level, running digest,
--      pinned hashes, the last five READ_SENSITIVE_DATA entries for this device, any pending
--      co-sign and any scheduled deletion.

-- ---------------------------------------------------------------------------
-- 1. Helpers: one formula for the schedule receipt; one reader for the pinned release gate
-- ---------------------------------------------------------------------------

create or replace function public.pd_deletion_schedule_digest(
  p_family uuid,
  p_job uuid,
  p_execute timestamptz,
  p_required smallint,
  p_intent text
)
returns text
language sql
immutable
set search_path = public, pg_temp
as $$
  select encode(extensions.digest(
    'family-deletion-scheduled-v1|' || p_family::text || '|' || p_job::text || '|' ||
    to_char(p_execute at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') || '|' ||
    coalesce(p_required::text, '0') || '|' || coalesce(p_intent, ''),
    'sha256'), 'hex');
$$;

revoke all on function public.pd_deletion_schedule_digest(uuid, uuid, timestamptz, smallint, text)
  from public, anon, authenticated;

-- The hashes one release gate approves: `apk_sha256` (singular) and/or `allowed_apk_sha256`
-- (a list). Shape-checked and lower-cased; anything else is dropped rather than trusted.
create or replace function public.pd_release_gate_hashes(p_gate jsonb)
returns text[]
language plpgsql
immutable
set search_path = public, pg_temp
as $$
declare
  v_out text[] := '{}';
  v_one text;
  v_many jsonb;
begin
  if p_gate is null or jsonb_typeof(p_gate) <> 'object' then
    return v_out;
  end if;
  v_one := lower(coalesce(p_gate ->> 'apk_sha256', ''));
  if v_one ~ '^[0-9a-f]{64}$' then
    v_out := array_append(v_out, v_one);
  end if;
  v_many := p_gate -> 'allowed_apk_sha256';
  if v_many is not null and jsonb_typeof(v_many) = 'array' then
    for v_one in select lower(value) from jsonb_array_elements_text(v_many) loop
      if v_one ~ '^[0-9a-f]{64}$' and not (v_one = any (v_out)) then
        v_out := array_append(v_out, v_one);
      end if;
    end loop;
  end if;
  return v_out;
end;
$$;

revoke all on function public.pd_release_gate_hashes(jsonb) from public, anon, authenticated;

-- The release gate a device's *latest signed policy* pins for the chosen package.
-- Both shapes the policy accepts are read: an array of gates carrying `package`, or an
-- object keyed by package name. No policy or no gate answers an empty array.
create or replace function public.pd_pinned_apk_hashes(
  p_device uuid,
  p_family uuid,
  p_package text
)
returns text[]
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_body jsonb;
  v_gates jsonb;
  v_gate jsonb;
  v_out text[] := '{}';
  v_hashes text[];
begin
  select r.body into v_body
  from public.policy_revisions r
  where r.family_id = p_family and r.device_id = p_device
  order by r.revision desc
  limit 1;
  if v_body is null then
    return v_out;
  end if;
  v_gates := coalesce(
    v_body -> 'device_owner' -> 'package_release_gates',
    v_body -> 'rules' -> 'device_owner' -> 'package_release_gates',
    v_body -> 'device_owner' -> 'auto_update' -> 'package_release_gates'
  );
  if v_gates is null then
    return v_out;
  end if;
  if jsonb_typeof(v_gates) = 'array' then
    for v_gate in select value from jsonb_array_elements(v_gates) loop
      if coalesce(v_gate ->> 'package', v_gate ->> 'package_name') = p_package then
        v_hashes := public.pd_release_gate_hashes(v_gate);
        v_out := array(select distinct unnest(v_out || v_hashes) order by 1);
      end if;
    end loop;
  elsif jsonb_typeof(v_gates) = 'object' and (v_gates ? p_package) then
    v_hashes := public.pd_release_gate_hashes(v_gates -> p_package);
    v_out := array(select distinct unnest(v_out || v_hashes) order by 1);
  end if;
  return v_out;
end;
$$;

revoke all on function public.pd_pinned_apk_hashes(uuid, uuid, text) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 2. Break-glass: no server-held unenroll code under split custody (rebuilt from 20261209220000)
-- ---------------------------------------------------------------------------

create or replace function public.rpc_derive_breakglass_code_v1(
  p_device uuid,
  p_scope text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_scope text := btrim(coalesce(p_scope, ''));
  v_device public.devices;
  v_row public.device_breakglass_keys;
  v_role text;
  v_seed bytea;
  v_key bytea;
  v_period int;
  v_digits int;
  v_step bigint;
  v_code text;
  v_recent int;
begin
  if not (v_scope = any (public.pd_breakglass_scopes())) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown break-glass scope';
  end if;

  select * into v_device from public.devices d where d.id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_role := public.require_family_role(
    v_device.family_id,
    case when v_scope = 'unenroll' then array['owner'] else array['owner', 'parent'] end
  );

  if v_scope = 'unenroll' then
    if v_device.enrollment_state <> 'active' then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'this phone is not enrolled; there is nothing for an unenroll code to open';
    end if;
    -- W12-02G / ADV-7: once a household is in split custody, the server must not be able to
    -- mint the code that removes management. The recovery identity for that step lives on
    -- the parent's offline Recovery Sheet; a host-only KEK plus a TOTP for `unenroll` would
    -- let VPS root bypass the 2-of-2 signature the rest of the offboarding requires.
    if public.pd_custody_enforced(v_device.family_id) then
      raise exception using errcode = 'PT403', message = 'SCOPE_RETIRED',
        detail = 'server-held unenroll codes are disabled under split custody; use the parent''s offline recovery key';
    end if;
    -- A single-parent household that is not latched keeps the per-scope two-of-two check.
    perform public.pd_require_two_of_two(v_device.family_id, 'unenroll', null, p_device);
  end if;

  select * into v_row from public.device_breakglass_keys k where k.device_id = p_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'BREAKGLASS_NOT_SET_UP',
      detail = 'this phone has not registered a break-glass seed yet';
  end if;

  select count(*) into v_recent
  from public.audit_log a
  where a.family_id = v_device.family_id
    and a.action = 'BREAKGLASS_CODE'
    and a.actor_id = (select auth.uid())
    and a.created_at > now() - interval '5 minutes';
  if v_recent >= 20 then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = 'too many break-glass codes requested in five minutes';
  end if;

  v_seed := extensions.pgp_sym_decrypt_bytea(v_row.seed_ciphertext, public.pd_breakglass_kek());
  v_key := public.pd_breakglass_key(v_seed, p_device, v_scope);
  v_period := v_row.period_seconds;
  v_digits := v_row.digits;
  v_step := floor(extract(epoch from now()) / v_period)::bigint;
  v_code := public.pd_totp_sha256(v_key, v_step, v_digits);

  perform public.append_audit(
    v_device.family_id, 'user', (select auth.uid()), 'BREAKGLASS_CODE', 'device', p_device,
    jsonb_build_object('scope', v_scope, 'step', v_step, 'role', v_role,
                       'seed_fingerprint', v_row.key_fingerprint)
  );

  return jsonb_build_object(
    'device_id', p_device,
    'scope', v_scope,
    'code', v_code,
    'digits', v_digits,
    'period_seconds', v_period,
    'step', v_step,
    'expires_at', to_timestamp((v_step + 1) * v_period)
  );
end;
$$;

revoke all on function public.rpc_derive_breakglass_code_v1(uuid, text) from public, anon;
grant execute on function public.rpc_derive_breakglass_code_v1(uuid, text) to authenticated;

-- ---------------------------------------------------------------------------
-- 3. Deletion cooling-off: immediate FAMILY_DELETION_SCHEDULED witness receipt, visible to all
-- ---------------------------------------------------------------------------

create or replace function public.rpc_request_family_deletion_v1(
  p_family uuid,
  p_confirm_name text,
  p_rekor jsonb default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_family public.families;
  v_job public.deletion_jobs;
  v_code text;
  v_execute timestamptz;
  v_required smallint := 1;
  v_intent text;
  v_approvals integer := 0;
  v_witness text;
begin
  v_user := public.ensure_user();

  -- Owner only: the same rule §13.7 states for ownership change, because this is the one
  -- action that cannot be undone by another parent. It is now also undoable by the owner
  -- for 72 hours, which is the difference between a mistake and an erasure.
  perform public.require_family_role(p_family, array['owner']);

  select * into v_family from public.families where id = p_family for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_family.deletion_state = 'deleted' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'family already deleted';
  end if;

  if not public.pd_deletion_name_matches(p_confirm_name, v_family.name) then
    raise exception using errcode = 'PT400', message = 'CONFIRMATION_MISMATCH',
      detail = 'the typed name does not match the family name';
  end if;

  -- Checked before anything is marked: a host without the receipt key must refuse the
  -- request, not queue a deletion it will later be unable to sign.
  perform public.pd_deletion_receipt_key();

  -- Asking twice is the same ask, not two jobs.
  select * into v_job
  from public.deletion_jobs
  where family_id = p_family and state in ('queued', 'running')
  order by requested_at desc
  limit 1;

  if found then
    select count(*) into v_approvals from public.deletion_approvals a where a.job_id = v_job.id;
    return jsonb_build_object(
      'job', v_job.id,
      'state', v_job.state,
      'receipt_code', v_job.receipt_code,
      'execute_after', v_job.execute_after,
      'required_approvals', v_job.required_approvals,
      'approvals', v_approvals,
      'witness_digest', public.pd_deletion_schedule_digest(
        p_family, v_job.id, v_job.execute_after, v_job.required_approvals, v_job.intent_sha256),
      'already_requested', true);
  end if;

  -- How many parents the household has decides whether this needs a second signature. The
  -- rule is about the household, not the request: a family that will still have two parents
  -- living in it tomorrow must not be erased by one of them today.
  v_required := public.pd_deletion_required_approvals(p_family);

  v_code := encode(extensions.gen_random_bytes(32), 'hex');
  v_execute := public.pd_deletion_execute_after(now(), p_rekor);
  v_intent := encode(extensions.digest(
    'family-deletion-v1|' || p_family::text || '|' || v_execute::text || '|' || v_code,
    'sha256'), 'hex');

  insert into public.deletion_jobs (
    family_id, family_fingerprint, receipt_code, requested_by,
    execute_after, required_approvals, intent_sha256, rekor)
  values (
    p_family,
    encode(extensions.digest(p_family::text, 'sha256'), 'hex'),
    v_code,
    v_user,
    v_execute,
    v_required,
    v_intent,
    coalesce(p_rekor, '{}'::jsonb))
  returning * into v_job;

  -- The immediate witness receipt (W12-02G): a digest over the job, the 72-hour deadline and
  -- the intent, written into the chain in the same transaction as the request. Every member —
  -- parent and child — can recompute it from the status RPC, so "the deletion was scheduled"
  -- is a fact the family can check before the purge rather than a claim made afterwards.
  v_witness := public.pd_deletion_schedule_digest(p_family, v_job.id, v_execute, v_required, v_intent);

  -- The requester's own approval, recorded like any other so the count is one number rather
  -- than "the owner plus however many rows exist".
  insert into public.deletion_approvals (job_id, approved_by, role, intent_sha256)
  values (v_job.id, v_user, 'owner', v_intent);

  update public.families
     set deletion_state = 'pending_deletion'
   where id = p_family;

  -- Nothing is revoked here. The phones keep working — and keep recording — until the purge
  -- actually runs; a parent who cancels inside the notice finds the household exactly as it
  -- was, instead of one whose phones have already stopped and cannot be told to start again.
  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_DELETION_REQUESTED', 'family', p_family,
    jsonb_build_object(
      'job', v_job.id,
      'execute_after', v_execute,
      'required_approvals', v_required,
      'anchor', case when p_rekor is null or jsonb_typeof(p_rekor) is distinct from 'object'
                     then 'request-time' else 'rekor' end));

  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_DELETION_SCHEDULED', 'family', p_family,
    jsonb_build_object(
      'job', v_job.id,
      'execute_after', v_execute,
      'required_approvals', v_required,
      'witness_digest', v_witness,
      'anchor', case when p_rekor is null or jsonb_typeof(p_rekor) is distinct from 'object'
                     then 'request-time' else 'rekor' end));

  return jsonb_build_object(
    'job', v_job.id,
    'state', v_job.state,
    'receipt_code', v_job.receipt_code,
    'execute_after', v_execute,
    'required_approvals', v_required,
    'approvals', 1,
    'witness_digest', v_witness,
    'already_requested', false);
end;
$$;

revoke all on function public.rpc_request_family_deletion_v1(uuid, text, jsonb) from public, anon;
grant execute on function public.rpc_request_family_deletion_v1(uuid, text, jsonb) to authenticated;

create or replace function public.rpc_family_deletion_status_v1(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family public.families;
  v_job public.deletion_jobs;
  v_approvals integer := 0;
  v_role text;
begin
  -- Every member may read the notice (W12-02G): a cooling-off window the child cannot see is
  -- a deletion that happens without them knowing it was scheduled. The receipt code stays
  -- with the adults who can cancel it.
  v_role := public.require_family_role(p_family, array['owner', 'parent', 'viewer']);

  select * into v_family from public.families where id = p_family;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into v_job
  from public.deletion_jobs
  where family_fingerprint = encode(extensions.digest(p_family::text, 'sha256'), 'hex')
  order by requested_at desc
  limit 1;

  if not found then
    return jsonb_build_object(
      'state', v_family.deletion_state, 'job', null, 'receipt_code', null,
      'requested_at', null, 'execute_after', null, 'approvals', 0,
      'required_approvals', 0, 'witness_digest', null, 'role', v_role);
  end if;

  select count(*) into v_approvals from public.deletion_approvals a where a.job_id = v_job.id;

  return jsonb_build_object(
    'state', v_family.deletion_state,
    'job', v_job.id,
    'job_state', v_job.state,
    'requested_at', v_job.requested_at,
    'execute_after', v_job.execute_after,
    'receipt_code', case when v_role = 'viewer' then null else v_job.receipt_code end,
    'approvals', v_approvals,
    'required_approvals', v_job.required_approvals,
    'witness_digest', public.pd_deletion_schedule_digest(
      p_family, v_job.id, v_job.execute_after, v_job.required_approvals, v_job.intent_sha256),
    'rekor', v_job.rekor,
    'role', v_role);
end;
$$;

revoke all on function public.rpc_family_deletion_status_v1(uuid) from public, anon;
grant execute on function public.rpc_family_deletion_status_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 4. Device info accepts the running APK digest (rebuilt from 20261209220000)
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
    'sdk_int', 'release', 'security_patch', 'locale', 'timezone',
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
    'apk_sha256'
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
      '["folded", "unfolded_flat", "tabletop", "book", "not_foldable", "unknown"]'::jsonb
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
      -- R12-PG-06: a zone the tzdata does not know is dropped here as well as at the
      -- column, so the phone learns from its own write that the value was not kept.
      if v_key = 'timezone' and not public.pd_timezone_exists(v_value) then
        continue;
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
         timezone = coalesce(nullif(v_clean ->> 'timezone', ''), timezone),
         last_seen_at = now()
   where id = v_device;

  return jsonb_build_object('ok', true, 'fields', v_sent);
end;
$$;

comment on function public.rpc_update_device_info_v1(jsonb) is
  'Updates bounded device metadata, including Device Owner evidence and the W10-02 form-factor snapshot. `attestation_posture` is written from the recorded verdict, never from the request; `fields` counts what the caller sent.';

revoke all on function public.rpc_update_device_info_v1(jsonb) from public, anon;
grant execute on function public.rpc_update_device_info_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- 5. Verification bundle carries link 6: device digests and pinned release hashes
--    (rebuilt from 20261214190000)
-- ---------------------------------------------------------------------------

create or replace function public.rpc_verification_bundle_v1(
  p_family uuid,
  p_max_events integer default 5000,
  p_max_audit integer default 20000
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_role text;
  v_max_events int := greatest(1, least(coalesce(p_max_events, 5000), 20000));
  v_max_audit int := greatest(1, least(coalesce(p_max_audit, 20000), 50000));
  v_chain public.family_chain;
  v_audit jsonb;
  v_audit_total bigint;
  v_devices jsonb;
  v_chains jsonb;
  v_proofs jsonb;
  v_policies jsonb;
  v_parent_keys jsonb;
  v_witness jsonb;
  v_release jsonb;
  v_witness_total bigint;
  v_reads jsonb;
  v_family record;
begin
  -- Any member: the child's right to verify is the same right the parent has.
  perform public.require_family_role(p_family, array['owner', 'parent', 'viewer']);
  v_role := public.family_role_of(p_family);

  -- Timestamps are rendered in UTC. The chain hashes were written by PostgREST
  -- sessions whose database default is UTC; pinning it here makes the export text
  -- independent of the caller's TimeZone.
  perform set_config('TimeZone', 'UTC', true);

  select f.id, f.name, f.deletion_state into v_family
  from public.families f
  where f.id = p_family;

  select * into v_chain from public.family_chain where family_id = p_family;

  -- -------------------------------------------------------------------------
  -- Link 1 — the audit chain
  -- -------------------------------------------------------------------------
  select count(*) into v_audit_total
  from public.audit_log a
  where a.family_id = p_family;

  with kept_rows as (
    select a.*
    from (
      select a.*,
             row_number() over (order by a.created_at desc, a.id desc) as rn
      from public.audit_log a
      where a.family_id = p_family
    ) a
    where a.rn <= v_max_audit
  )
  select coalesce(jsonb_agg(jsonb_build_object(
           'id', k.id,
           'action', k.action,
           'actor_type', k.actor_type,
           'actor_id', k.actor_id,
           'target_type', k.target_type,
           'target_id', k.target_id,
           'detail_text', k.detail::text,
           'created_text', k.created_at::text,
           'created_at', to_char(k.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
           'request_id_present', k.request_id is not null,
           'prev_hash', k.prev_hash,
           'entry_hash', k.entry_hash
         ) order by k.created_at, k.id), '[]'::jsonb)
    into v_audit
  from kept_rows k;

  -- The symmetric sensitive-read ledger: the last twenty Class D reads, which the
  -- child's own page renders so "nobody is secretly reading my diary" is checkable
  -- rather than promised. Detail is already scalars only (pd_audit_sensitive_read).
  select coalesce(jsonb_agg(jsonb_build_object(
           'id', r.id,
           'action', r.action,
           'actor_id', r.actor_id,
           'target_id', r.target_id,
           'detail', r.detail,
           'created_at', to_char(r.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
         ) order by r.created_at desc, r.id desc), '[]'::jsonb)
    into v_reads
  from (
    select a.*
    from public.audit_log a
    where a.family_id = p_family
      and a.action = 'READ_SENSITIVE_DATA'
    order by a.created_at desc, a.id desc
    limit 20
  ) r;

  -- -------------------------------------------------------------------------
  -- Devices — public keys and attestation levels (never a private half)
  -- -------------------------------------------------------------------------
  select coalesce(jsonb_agg(jsonb_build_object(
           'id', d.id,
           'nickname', d.nickname,
           'key_fingerprint', d.key_fingerprint,
           'public_key_pem', d.public_key_pem,
           'attestation_level', d.attestation_level,
           'enrollment_state', d.enrollment_state,
           'app_version', d.app_version,
           'apk_sha256', d.info ->> 'apk_sha256',
           'created_at', to_char(d.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
         ) order by d.created_at, d.id), '[]'::jsonb)
    into v_devices
  from public.devices d
  where d.family_id = p_family;

  -- -------------------------------------------------------------------------
  -- Link 2 — per-device event chains (live + archived), newest window per device
  -- -------------------------------------------------------------------------
  with rows as (
    select e.id, e.device_id, e.event_id, e.event_type,
           e.payload::text as payload_text,
           e.prev_hash, e.entry_hash, e.local_seq, e.sync_proof_id,
           e.hash_version, e.received_at, e.received_at::text as received_text,
           -- Ties are broken by event_id, exactly as `chain_device_events()` picks the
           -- predecessor (`order by received_at desc, event_id desc`): a batch inserted in
           -- one statement shares one received_at, so the id tie-break IS the chain order.
           row_number() over (partition by e.device_id order by e.received_at desc, e.event_id desc) as rn
    from public.all_device_events e
    where e.family_id = p_family
  ), totals as (
    select device_id, count(*) as total
    from rows
    group by device_id
  )
  select coalesce(jsonb_agg(g.built order by g.device_id), '[]'::jsonb)
    into v_chains
  from (
    select k.device_id,
           jsonb_build_object(
             'device_id', k.device_id,
             'total_rows', t.total,
             'window', jsonb_build_object(
               'entries', count(*),
               'truncated', t.total > count(*),
               'anchor_prev_hash', (array_agg(k.prev_hash order by k.rn desc))[1],
               'head_hash', (array_agg(k.entry_hash order by k.rn))[1]
             ),
             'rows', jsonb_agg(jsonb_build_object(
               'id', k.id,
               'event_id', k.event_id,
               'event_type', k.event_type,
               'payload_text', k.payload_text,
               'prev_hash', k.prev_hash,
               'entry_hash', k.entry_hash,
               'local_seq', k.local_seq,
               'sync_proof_id', k.sync_proof_id,
               'hash_version', k.hash_version,
               'received_text', k.received_text
             ) order by k.received_at, k.event_id)
           ) as built
    from rows k
    join totals t on t.device_id = k.device_id
    where k.rn <= v_max_events
    group by k.device_id, t.total
  ) g;

  -- -------------------------------------------------------------------------
  -- Link 3 — device-signed batch proofs
  -- -------------------------------------------------------------------------
  select coalesce(jsonb_agg(jsonb_build_object(
           'id', p.id,
           'device_id', p.device_id,
           'batch_sha256', p.batch_sha256,
           'envelope_version', p.envelope_version,
           'local_seq_from', p.local_seq_from,
           'local_seq_to', p.local_seq_to,
           'event_count', p.event_count,
           'key_fingerprint', p.key_fingerprint,
           'proof_signature', p.proof_signature,
           'proof_kind', p.proof_kind,
           'received_text', p.received_at::text
         ) order by p.device_id, p.received_at, p.id), '[]'::jsonb)
    into v_proofs
  from public.device_sync_proofs p
  where p.family_id = p_family;

  -- -------------------------------------------------------------------------
  -- Link 4 — policy revisions with both signatures and the keys that must match them
  -- -------------------------------------------------------------------------
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', r.device_id,
           'revision', r.revision,
           'body_text', r.body::text,
           'body_sha256', r.body_sha256,
           'envelope_version', r.envelope_version,
           'signed_payload', r.signed_payload,
           'signature', r.signature,
           'signing_key_id', r.signing_key_id,
           'signing_key_pem', k.public_key_pem,
           'signing_key_status', k.status,
           'parent_cosignature', r.parent_cosignature,
           'published_at', to_char(r.published_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
         ) order by r.device_id, r.revision), '[]'::jsonb)
    into v_policies
  from public.policy_revisions r
  left join public.signing_keys k on k.key_id = r.signing_key_id
  where r.family_id = p_family;

  select coalesce(jsonb_agg(jsonb_build_object(
           'key_fingerprint', fk.key_fingerprint,
           'public_key_pem', fk.public_key_pem,
           'scheme', fk.scheme,
           'status', fk.status,
           'rp_id', fk.rp_id,
           'credential_id_b64url', fk.credential_id_b64url,
           'user_id', fk.user_id,
           'label', fk.label
         ) order by fk.created_at, fk.key_fingerprint), '[]'::jsonb)
    into v_parent_keys
  from public.family_parent_keys fk
  where fk.family_id = p_family;

  -- -------------------------------------------------------------------------
  -- Link 5 — the witness checkpoint chain
  -- -------------------------------------------------------------------------
  -- `catalog_canonical` is exported because that is the string the checkpoint hash was
  -- computed over: `string_agg(key || '=' || value, '|' order by key)` over
  -- `jsonb_each_text(catalog_digest)`. Rebuilding that in JS from the JSON alone is
  -- possible (Postgres's jsonb text output is deterministic) and the verifier does
  -- rebuild it — requiring the rebuilt text to equal this one catches a divergence
  -- between the two renderings instead of hiding it.
  select count(*) into v_witness_total from public.witness_checkpoints;

  with kept_checkpoints as (
    select w.*
    from (
      select w.*, row_number() over (order by w.seq desc) as rn
      from public.witness_checkpoints w
    ) w
    where w.rn <= 10000
  )
  select coalesce(jsonb_agg(jsonb_build_object(
           'seq', c.seq,
           'checkpoint_sha256', c.checkpoint_sha256,
           'previous_sha256', c.previous_sha256,
           'catalog_digest', c.catalog_digest,
           'catalog_canonical', (
             select coalesce(string_agg(e.key || '=' || e.value, '|' order by e.key), '')
             from jsonb_each_text(c.catalog_digest) e(key, value)
           ),
           'stamp', to_char(c.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
           'created_text', c.created_at::text,
           'usage_merkle_root', c.usage_merkle_root,
           'usage_merkle_date', case when c.usage_merkle_date is null then null
                                     else to_char(c.usage_merkle_date, 'YYYY-MM-DD') end
         ) order by c.seq), '[]'::jsonb)
    into v_witness
  from kept_checkpoints c;

  -- -------------------------------------------------------------------------
  -- Link 6 — software parity: the running APK digest against the parent-pinned release gate
  -- -------------------------------------------------------------------------
  -- Both halves are exported, not the verdict: `tools/verify-family-chain.mjs` and
  -- `tools/verify-standalone/verify.html` compare them offline. A phone that never reported a
  -- digest, or a policy with no gate for the app, is a missing fact and the verifiers say so.
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', d.id,
           'app_version', d.app_version,
           'apk_sha256', d.info ->> 'apk_sha256',
           'policy_revision', (
             select max(r.revision) from public.policy_revisions r
              where r.family_id = p_family and r.device_id = d.id
           ),
           'pinned_apk_sha256', to_jsonb(public.pd_pinned_apk_hashes(
             d.id, p_family, 'com.jeffers.phonediary'))
         ) order by d.created_at, d.id), '[]'::jsonb)
    into v_release
  from public.devices d
  where d.family_id = p_family;

  return jsonb_build_object(
    'v', 1,
    'kind', 'phone-diary-verification-bundle',
    'generated_at', to_char(now() at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'timezone', 'UTC',
    'family', jsonb_build_object(
      'id', v_family.id,
      'name', v_family.name,
      'deletion_state', v_family.deletion_state
    ),
    'role', v_role,
    'limits', jsonb_build_object(
      'max_audit_entries', v_max_audit,
      'max_events_per_device', v_max_events,
      'max_checkpoints', 10000
    ),
    'audit', jsonb_build_object(
      'chain', jsonb_build_object(
        'seq', coalesce(v_chain.seq, 0),
        'head_hash', coalesce(v_chain.head_hash, repeat('0', 64))
      ),
      'total_entries', v_audit_total,
      'truncated', v_audit_total > v_max_audit,
      'entries', v_audit,
      'sensitive_reads', v_reads
    ),
    'devices', v_devices,
    'device_chains', v_chains,
    'sync_proofs', v_proofs,
    'policies', v_policies,
    'parent_keys', v_parent_keys,
    'custody', jsonb_build_object('enforced', public.pd_custody_enforced(p_family)),
    'release', jsonb_build_object(
      'app_package', 'com.jeffers.phonediary',
      'devices', v_release),
    'witness', jsonb_build_object(
      'total_checkpoints', v_witness_total,
      'truncated', v_witness_total > 10000,
      'checkpoints', v_witness
    )
  );
end;
$$;

revoke all on function public.rpc_verification_bundle_v1(uuid, integer, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_verification_bundle_v1(uuid, integer, integer)
  to authenticated;

comment on function public.rpc_verification_bundle_v1(uuid, integer, integer) is
  'Exports everything an offline verifier needs to check the six links (audit chain, '
  'device chains, batch proofs, dual-signed policies, witness checkpoints, running-vs-pinned '
  'APK hashes) for one family. '
  'Any member may call it — owner, parent, or viewer — and nobody else. Text renderings '
  'are exported beside the structured values because Postgres hashed its own renderings.';


-- ---------------------------------------------------------------------------
-- 6. The child's own Proof & Privacy summary (device-authenticated)
-- ---------------------------------------------------------------------------
create or replace function public.rpc_device_proof_summary_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_row public.devices;
  v_family public.families;
  v_reads jsonb;
  v_pending jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select * into v_row from public.devices d where d.id = v_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into v_family from public.families f where f.id = v_row.family_id;

  -- The last five reads of this phone's sensitive records (Class D), with the scalars the
  -- audit row already carries: category and row count, never content.
  select coalesce(jsonb_agg(jsonb_build_object(
           'category', r.detail ->> 'category',
           'rows', r.detail -> 'rows',
           'actor_type', r.actor_type,
           'created_at', to_char(r.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
         ) order by r.created_at desc, r.id desc), '[]'::jsonb)
    into v_reads
  from (
    select a.*
    from public.audit_log a
    where a.family_id = v_row.family_id
      and a.action = 'READ_SENSITIVE_DATA'
      and a.target_id = v_device
    order by a.created_at desc, a.id desc
    limit 5
  ) r;

  -- A prepared co-sign the household is waiting on, so the child's phone can say so too.
  select jsonb_build_object(
           'action', c.action,
           'sha256', c.sha256,
           'expires_at', to_char(c.expires_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
           'requested_at', to_char(c.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
         )
    into v_pending
  from public.family_action_challenges c
  where c.family_id = v_row.family_id
    and c.consumed_at is null
    and c.cosigned_at is null
    and c.expires_at > clock_timestamp()
  order by c.created_at desc
  limit 1;

  return jsonb_build_object(
    'device', jsonb_build_object(
      'id', v_row.id,
      'key_fingerprint', v_row.key_fingerprint,
      'attestation_level', coalesce(v_row.attestation_level, 'unknown'),
      'app_version', v_row.app_version,
      'apk_sha256', v_row.info ->> 'apk_sha256',
      'policy_revision', v_row.last_policy_revision
    ),
    'pinned_apk_sha256', to_jsonb(public.pd_pinned_apk_hashes(
      v_row.id, v_row.family_id, 'com.jeffers.phonediary')),
    'sensitive_reads', v_reads,
    'pending_cosign', v_pending,
    'deletion', jsonb_build_object(
      'state', coalesce(v_family.deletion_state, 'active'),
      'execute_after', (
        select to_char(j.execute_after at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
        from public.deletion_jobs j
        where j.family_id = v_row.family_id and j.state in ('queued', 'running')
        order by j.requested_at desc
        limit 1
      )
    )
  );
end;
$$;

revoke all on function public.rpc_device_proof_summary_v1() from public, anon;
grant execute on function public.rpc_device_proof_summary_v1() to authenticated;

comment on function public.rpc_device_proof_summary_v1() is
  'What the child''s own phone shows on its Proof & Privacy card: key fingerprint, attestation '
  'level, running APK digest, parent-pinned hashes, the last five READ_SENSITIVE_DATA rows for '
  'this device, any pending co-sign, and any scheduled family deletion.';
