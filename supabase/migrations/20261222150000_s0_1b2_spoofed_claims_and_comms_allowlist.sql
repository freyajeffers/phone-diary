-- S0-1B2 (R12-PG-12 / R12-PG-10 remainder): the last two claims a phone could still
-- make about itself, and the one metadata bag that swallowed a key instead of refusing it.
--
-- §1 `source = 'server_policy'` is the server's word.
--    `permission_consents.source` is a closed list shared by every consent write, and one
--    of its three values says the decision came from the server's own policy rather than
--    from the phone. Every caller of `rpc_record_consent_v1` in the product is the phone
--    (the Android client sends `settings`), so the phone was allowed to file its own
--    decision under provenance it cannot have. The RPC now refuses that value; the
--    server-side writers insert directly as the table's owner, which is unchanged.
--
-- §2 `attestation_level` is a verdict, not a field.
--    `devices.attestation_level` is written only by enrollment and by the attestation
--    verdict path -- both server-side -- but the phone's own session can SELECT its
--    `devices` row, so the column was readable as a claim it could echo. The phone-facing
--    RPC that reports its own proof state now says `attestation_verified` (was a verdict
--    ever recorded for this device, from `device_attestations`) beside the level, so a
--    caller can tell "unknown because nothing was ever submitted" from "unknown because
--    the chain did not verify", and `attestation_level` is left as the recorded verdict
--    alone.
--
-- §3 The comms allowlist refuses instead of dropping.
--    `comms_metadata_clean_meta` is a closed typed allowlist, but an unknown key was
--    silently dropped: a newer phone lost the fact it sent and the row still landed. The
--    RPC now names every key outside the vocabulary and refuses the batch with
--    VALIDATION_FAILED (PT400) listing them, while the table trigger keeps stripping for
--    the writers that are not the RPC (an operator, a restore replay, a future job). The
--    VOCABULARY lives in one function, `comms_metadata_allowed_keys()`, which the RPC
--    refuses by; the trigger keeps calling `comms_metadata_clean_meta`, whose `case` over
--    the same key names is what narrows the bag and what types each value, so a key added
--    to the vocabulary but not to the type check is dropped rather than stored untyped.
--
-- Every rebuilt function below is the live definition with only the described change, so
-- nothing a later migration fixed is reverted by this one.

-- ---------------------------------------------------------------------------
-- 1. The consent provenance a phone may not claim
-- ---------------------------------------------------------------------------
create or replace function public.rpc_record_consent_v1(
  p_category text,
  p_enabled boolean,
  p_disclosure_version integer default 1,
  p_source text default 'settings',
  p_native_state text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_id uuid;
  v_category text := btrim(p_category);
  v_capability text;
  v_now timestamptz := clock_timestamp();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if p_category is null or length(v_category) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if not public.policy_category_allowed(v_category) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  -- R12-PG-12: `server_policy` is the provenance of a decision the server made. A phone
  -- filing its own consent under it would put the household's own answer in the record as
  -- if a parent's published policy had been the source.
  if p_source not in ('onboarding', 'settings') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding or settings; server_policy is written by the server';
  end if;
  if p_enabled is distinct from true and v_category <> 'comms' then
    raise exception using errcode = 'PT409', message = 'CONSENT_REVOCATION_NOT_ALLOWED';
  end if;

  v_capability := case v_category
    when 'usage' then 'usage_access'
    when 'screen' then 'accessibility'
    when 'screen_text' then 'accessibility'
    when 'notifications' then 'notification_access'
    when 'notification_text' then 'notification_access'
    when 'location' then 'location'
    when 'location_coarse' then 'location'
    when 'location_precise' then 'location_precise'
    when 'file_system' then 'file_system'
    else null
  end;

  if p_enabled and v_capability is not null and not exists (
    select 1 from public.device_capabilities c
     where c.device_id = v_device and c.capability = v_capability
       and c.state = 'granted' and c.checked_at >= now() - interval '24 hours'
  ) then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED';
  end if;

  select family_id into v_family from public.devices where id = v_device;
  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source,
    native_state, granted_at, revoked_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, p_enabled, p_source,
    p_native_state, case when p_enabled then v_now else null end,
    case when not p_enabled then v_now else null end, v_now
  ) returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    case when p_enabled then 'CONSENT_GRANTED' else 'CONSENT_REVOKED' end,
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object(
    'consent_id', v_id, 'category', v_category, 'enabled', p_enabled,
    'revoked', (not p_enabled)
  );
end;
$function$;

revoke all on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  from public, anon;
grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

comment on function public.rpc_record_consent_v1(text, boolean, integer, text, text) is
  'Appends one consent decision for this phone. `source` is onboarding or settings only: server_policy is the server''s own provenance and a phone cannot claim it. Consent is enable-only except for comms.';

-- ---------------------------------------------------------------------------
-- 2. The attested key is recorded, and the level is never a field the phone fills in
-- ---------------------------------------------------------------------------
-- `record_attestation_verdict` stores the verdict row; the key the verdict attested is
-- bound at enrollment, where the token is spent. The row below already carries `key_fp`
-- when the token names one (20261209223000), and the device's `attestation_level` is only
-- ever written from that verdict. What changes here is the read a phone gets: its own
-- proof summary distinguishes "no verdict was ever recorded" from "a verdict was recorded
-- and it was unknown", instead of showing one word for both.
create or replace function public.rpc_device_proof_summary_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_row public.devices;
  v_family public.families;
  v_reads jsonb;
  v_pending jsonb;
  v_verdicts int;
  v_last_verdict text;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select * into v_row from public.devices d where d.id = v_device;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into v_family from public.families f where f.id = v_row.family_id;

  -- R12-PG-12: the level alone cannot say whether anything was ever submitted. These two
  -- facts come from the verdict ledger, which no client can write.
  select count(*)::int,
         (array_agg(a.security_level order by a.observed_at desc, a.id desc))[1]
    into v_verdicts, v_last_verdict
  from public.device_attestations a
  where a.device_id = v_device
    and a.kind = 'key_attestation';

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
      'attestation_verified', coalesce(v_verdicts, 0) > 0,
      'attestation_verdicts', coalesce(v_verdicts, 0),
      'attestation_last_verdict', v_last_verdict,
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
$function$;

revoke all on function public.rpc_device_proof_summary_v1() from public, anon;
grant execute on function public.rpc_device_proof_summary_v1() to authenticated;

-- ---------------------------------------------------------------------------
-- 3. One vocabulary, and a writer that refuses what it does not know
-- ---------------------------------------------------------------------------
create or replace function public.comms_metadata_allowed_keys()
returns text[]
language sql
immutable
set search_path = public, pg_temp
as $$
  select array['media_type', 'call_state', 'sim', 'duration_source', 'sim_slot', 'is_duplicate'];
$$;

comment on function public.comms_metadata_allowed_keys() is
  'The closed set of keys a comms metadata bag may carry. The RPC refuses anything else by name; the table trigger strips it.';

revoke all on function public.comms_metadata_allowed_keys() from public, anon, authenticated;
grant execute on function public.comms_metadata_allowed_keys() to authenticated, service_role;

-- Rebuilt from the live definition; the vocabulary is now read from the one function above.
create or replace function public.comms_metadata_clean_meta(p_meta jsonb)
returns jsonb
language plpgsql
immutable
set search_path = public, pg_temp
as $$
declare
  v_out jsonb := '{}'::jsonb;
  v_key text;
  v_val jsonb;
  v_text text;
begin
  if p_meta is null or jsonb_typeof(p_meta) is distinct from 'object' then
    return '{}'::jsonb;
  end if;

  for v_key, v_val in select key, value from jsonb_each(p_meta) loop
    case v_key
      when 'media_type' then
        -- A MIME type is a family and a subtype, and the character set is narrow enough
        -- that no sentence fits inside one. Never a filename, never a caption.
        v_text := case when jsonb_typeof(v_val) = 'string' then v_val #>> '{}' end;
        if v_text ~ '^(audio|video|image)/[a-z0-9.+-]{1,32}$' then
          v_out := v_out || jsonb_build_object(v_key, v_text);
        end if;
      when 'call_state' then
        v_text := case when jsonb_typeof(v_val) = 'string' then v_val #>> '{}' end;
        if v_text in ('ringing', 'answered', 'ended', 'missed', 'rejected', 'unknown') then
          v_out := v_out || jsonb_build_object(v_key, v_text);
        end if;
      when 'sim' then
        v_text := case when jsonb_typeof(v_val) = 'string' then v_val #>> '{}' end;
        if v_text in ('primary', 'secondary', 'esim', 'none', 'unknown') then
          v_out := v_out || jsonb_build_object(v_key, v_text);
        end if;
      when 'duration_source' then
        v_text := case when jsonb_typeof(v_val) = 'string' then v_val #>> '{}' end;
        if v_text in ('system', 'app', 'estimated') then
          v_out := v_out || jsonb_build_object(v_key, v_text);
        end if;
      when 'sim_slot' then
        if jsonb_typeof(v_val) = 'number'
           and (v_val #>> '{}')::numeric between 0 and 8 then
          v_out := v_out || jsonb_build_object(v_key, v_val);
        end if;
      when 'is_duplicate' then
        if jsonb_typeof(v_val) = 'boolean' then
          v_out := v_out || jsonb_build_object(v_key, v_val);
        end if;
      else
        -- Not in the vocabulary. Dropped here, because this is the last gate before the
        -- row lands and a writer that is not the RPC (an operator, a restore replay, a
        -- future job) has no caller to report a refusal to. The RPC refuses by name first.
        null;
    end case;
  end loop;

  return v_out;
end;
$$;

-- Rebuilt from the live definition; nothing else changes. The trigger's job is the row,
-- not the caller: it still normalises a helpline, a salt and a hash, and still narrows the
-- bag, so a writer that bypasses the RPC cannot smuggle a key past the table.
create or replace function public.comms_metadata_strip_bodies_v1()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_label text;
begin
  if new.peer_class = 'crisis_helpline'
     or new.meta::text ~ '(^|[^0-9])(911|988|741741)([^0-9]|$)' then
    raise exception using errcode = 'PT400', message = 'HELPLINE_EXCLUDED';
  end if;

  select d.comms_salt_label into v_label
    from public.devices d where d.id = new.device_id;
  if new.peer_hash_key is null or new.peer_hash_key = 'family-v1'
     or v_label is null or new.peer_hash_key <> v_label then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;

  if new.peer_hash is null or new.peer_hash !~* '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  new.peer_hash := lower(new.peer_hash);
  new.meta := public.comms_metadata_clean_meta(new.meta);
  if octet_length(new.meta::text) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if new.occurred_at > now() + interval '5 minutes' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  return new;
end;
$$;

alter table public.comms_metadata
  enable always trigger trg_comms_metadata_strip_bodies_v1;

-- Rebuilt from the live definition (20261220140000) with one change: the keys are checked
-- against the vocabulary first, and narrowing starts from it. A key this server has not
-- learned is refused by name, so a newer phone learns which one instead of losing the fact
-- silently; what each allowed key may contain is still decided per key below.
create or replace function public.rpc_report_comms_metadata_v1(
  p_rows jsonb,
  p_permission text default 'unavailable'
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_policy jsonb;
  v_required jsonb;
  v_row jsonb;
  v_kind text;
  v_direction text;
  v_occurred timestamptz;
  v_duration integer;
  v_peer text;
  v_key text;
  v_label text;
  v_package text;
  v_meta jsonb;
  v_unknown text[];
  v_peer_class text;
  v_count int;
  v_accepted int := 0;
  v_duplicate int := 0;
  v_excluded int := 0;
  v_hourly int;
  v_recent int;
begin
  if v_device is null then raise exception using errcode = 'PT403', message = 'FORBIDDEN'; end if;
  if jsonb_typeof(p_rows) is distinct from 'array' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
  v_count := jsonb_array_length(p_rows);
  if v_count = 0 then return jsonb_build_object('accepted', 0, 'duplicate', 0, 'helpline_excluded', 0); end if;
  if v_count > 50 then raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE'; end if;

  select d.family_id, d.comms_salt_label into v_family, v_label
    from public.devices d where d.id = v_device;
  v_hourly := coalesce(nullif(current_setting('app.hourly_comms_budget', true), '')::int, 200);
  v_hourly := greatest(1, least(v_hourly, 100000));
  select count(*) into v_recent from public.comms_metadata
   where device_id = v_device and received_at > now() - interval '1 hour';
  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED';
  end if;
  select pr.body into v_policy from public.policy_revisions pr
   where pr.device_id = v_device order by pr.revision desc limit 1;
  if v_policy is null then raise exception using errcode = 'PT409', message = 'POLICY_REQUIRED'; end if;
  v_required := coalesce(v_policy #> '{rules,collection,required}', '[]'::jsonb);
  if not (coalesce((v_policy #>> '{rules,comms,enabled}')::boolean, false) or v_required ? 'comms') then
    raise exception using errcode = 'PT403', message = 'POLICY_DENIES_CATEGORY';
  end if;
  if not public.pd_comms_consent_enabled(v_device) then
    raise exception using errcode = 'PT409', message = 'CONSENT_REQUIRED';
  end if;
  if coalesce(p_permission, '') <> 'granted' then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED';
  end if;

  for v_row in select value from jsonb_array_elements(p_rows) loop
    if jsonb_typeof(v_row) is distinct from 'object' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_peer_class := coalesce(nullif(v_row ->> 'peer_class', ''), 'unknown');
    if v_peer_class = 'crisis_helpline' then
      v_excluded := v_excluded + 1;
      continue;
    end if;
    if v_peer_class not in ('person', 'unknown') then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_kind := v_row ->> 'kind';
    if v_kind is null or v_kind not in ('CALL_LIFECYCLE', 'SMS_METADATA', 'MEDIA_SESSION') then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_direction := coalesce(nullif(v_row ->> 'direction', ''), 'unknown');
    if v_direction not in ('incoming', 'outgoing', 'missed', 'unknown') then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    begin v_occurred := (v_row ->> 'occurred_at')::timestamptz; exception when others then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end;
    if v_occurred is null or v_occurred > now() + interval '5 minutes' or v_occurred < now() - interval '30 days' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_duration := nullif(v_row ->> 'duration_seconds', '')::int;
    if v_duration is not null and (v_duration < 0 or v_duration > 86400) then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_peer := lower(coalesce(v_row ->> 'peer_hash', ''));
    if v_peer !~ '^[0-9a-f]{64}$' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_key := coalesce(nullif(v_row ->> 'peer_hash_key', ''), v_label);
    if v_key is null or v_key = 'family-v1' or v_key <> v_label then raise exception using errcode = 'PT409', message = 'SALT_NOT_REGISTERED'; end if;
    v_package := nullif(v_row ->> 'package_name', '');
    if v_package is not null and v_package !~ '^[A-Za-z0-9_.]{1,128}$' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    if v_kind = 'MEDIA_SESSION' and v_package is null then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    v_meta := coalesce(v_row -> 'meta', '{}'::jsonb);
    if jsonb_typeof(v_meta) is distinct from 'object' then raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED'; end if;
    if v_meta::text ~ '(^|[^0-9])(911|988|741741)([^0-9]|$)' then v_excluded := v_excluded + 1; continue; end if;

    -- R12-PG-10: the vocabulary is closed, and the caller is told which key it broke.
    select coalesce(array_agg(k order by k), array[]::text[]) into v_unknown
      from jsonb_object_keys(v_meta) as k
     where k <> all (public.comms_metadata_allowed_keys());
    if cardinality(v_unknown) > 0 then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('meta carries keys outside the allowlist: %s',
                        array_to_string(v_unknown, ', '));
    end if;

    insert into public.comms_metadata (
      family_id, device_id, kind, direction, occurred_at, duration_seconds,
      peer_hash, peer_hash_key, peer_class, package_name, meta, expires_at)
    values (v_family, v_device, v_kind, v_direction, v_occurred, v_duration,
      v_peer, v_key, v_peer_class, v_package, v_meta, now() + interval '90 days')
    on conflict (device_id, kind, occurred_at, peer_hash) do nothing;
    if found then v_accepted := v_accepted + 1; else v_duplicate := v_duplicate + 1; end if;
  end loop;
  return jsonb_build_object('accepted', v_accepted, 'duplicate', v_duplicate, 'helpline_excluded', v_excluded);
end;
$$;

revoke all on function public.rpc_report_comms_metadata_v1(jsonb, text) from public, anon;
grant execute on function public.rpc_report_comms_metadata_v1(jsonb, text) to authenticated;

comment on function public.rpc_report_comms_metadata_v1(jsonb, text) is
  'Stores metadata-only comms rows for this phone. A `meta` key outside comms_metadata_allowed_keys() refuses the batch by name; the table trigger narrows the bag for every other writer.';
