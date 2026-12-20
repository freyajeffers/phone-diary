-- S0-1B1 / Packet 26 Part B1 — close the single sneakernet import door.
--
-- The earlier R12 migration added the proof binding and the separate import timestamp, but
-- the caller gate still treated family membership as the only authority and accepted a proof
-- record without a signature. Keep one entry point and replace its live definition here:
-- device owner or active owner/parent membership, a transaction advisory lock plus the required
-- FOR SHARE device lock, and a non-empty K_device proof signature bound to this exact batch.
-- PostgreSQL cannot verify Ed25519; the device/portal verifier owns that cryptographic check.
begin;

create or replace function public.rpc_import_sneakernet_events_v1(
  p_device uuid,
  p_batch jsonb,
  p_proof jsonb default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_caller uuid := (select auth.uid());
  v_family uuid;
  v_state text;
  v_device_key text;
  v_family_state text;
  v_device_owner uuid;
  v_previous_seen timestamptz;
  v_count int;
  v_batch_sha text;
  v_signature text;
  v_fingerprint text;
  v_proof_id uuid;
  v_result jsonb;
  v_imported_at timestamptz;
  v_is_member boolean;
  v_is_authorized boolean;
begin
  if v_caller is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  -- FOR SHARE protects the device state against revoke, unenrolment, and deletion. The
  -- transaction lock is additionally required because two FOR SHARE locks are compatible;
  -- it makes same-device sneakernet imports one-at-a-time without weakening the row lock
  -- contract shared with the normal sync path.
  perform pg_advisory_xact_lock(
    hashtextextended('phone-diary:sneakernet:' || p_device::text, 0));

  select d.family_id,
         d.enrollment_state,
         d.key_fingerprint,
         d.user_id,
         d.last_seen_at,
         f.deletion_state
    into v_family, v_state, v_device_key, v_device_owner,
         v_previous_seen, v_family_state
  from public.devices d
  join public.families f on f.id = d.family_id
  where d.id = p_device
  for share of d;

  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_is_member := public.is_family_member(v_family);
  v_is_authorized := v_device_owner = v_caller
                     or (v_is_member and public.has_family_role(v_family, array['owner', 'parent']));

  -- Keep foreign-family devices indistinguishable from missing devices. A family member with
  -- an insufficient role receives the distinct authorization failure below.
  if not v_is_member and v_device_owner is distinct from v_caller then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if not v_is_authorized then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if v_state <> 'active' then
    raise exception using errcode = 'PT403', message = 'DEVICE_NOT_ACTIVE',
      detail = format('the phone is %s, so its queue cannot be imported', v_state);
  end if;

  if v_family_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'FAMILY_NOT_ACTIVE',
      detail = 'this family is scheduled for deletion and accepts no new records';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  if p_proof is null or jsonb_typeof(p_proof) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'PROOF_REQUIRED',
      detail = 'a bundle import must carry the proof record the bundle was carried with';
  end if;

  v_count := jsonb_array_length(p_batch);
  v_fingerprint := nullif(btrim(coalesce(p_proof ->> 'device_key_fingerprint', '')), '');
  if v_fingerprint is null or v_fingerprint <> v_device_key then
    raise exception using errcode = 'PT403', message = 'DEVICE_PROOF_MISMATCH',
      detail = 'the proof names a key fingerprint that is not this phone''s';
  end if;

  -- The cryptographic signature is verified by the device/portal holder of K_device. SQL
  -- still requires its presence, shape, device-key binding, and exact event count; accepting a
  -- fingerprint-only object would turn a proof reference into an authorization credential.
  v_signature := nullif(
    btrim(coalesce(p_proof ->> 'signature', p_proof ->> 'proof_signature')), '');
  if v_signature is null or length(v_signature) not between 16 and 512 then
    raise exception using errcode = 'PT400', message = 'PROOF_INVALID',
      detail = 'a K_device proof signature of 16..512 characters is required';
  end if;

  if p_proof ->> 'event_count' is not null
     and p_proof ->> 'event_count' !~ '^[0-9]{1,9}$'
     or p_proof ->> 'envelope_version' is not null
     and p_proof ->> 'envelope_version' !~ '^[0-9]{1,4}$'
     or nullif(p_proof ->> 'local_seq_from', '') is not null
     and p_proof ->> 'local_seq_from' !~ '^[0-9]{1,18}$'
     or nullif(p_proof ->> 'local_seq_to', '') is not null
     and p_proof ->> 'local_seq_to' !~ '^[0-9]{1,18}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof numeric fields are out of range';
  end if;

  if coalesce((p_proof ->> 'event_count')::integer, -1) <> v_count then
    raise exception using errcode = 'PT400', message = 'PROOF_MISMATCH',
      detail = format('the proof claims %s events; the batch has %s',
                      coalesce(p_proof ->> 'event_count', 'nothing'), v_count);
  end if;

  v_batch_sha := encode(extensions.digest(p_batch::text, 'sha256'), 'hex');

  insert into public.device_sync_proofs (
    family_id, device_id, batch_sha256, envelope_version, local_seq_from, local_seq_to,
    event_count, key_fingerprint, proof_signature, proof_kind
  ) values (
    v_family, p_device, v_batch_sha,
    coalesce(
      case
        when p_proof ->> 'envelope_version' ~ '^[0-9]{1,4}$'
          then (p_proof ->> 'envelope_version')::smallint
        else null
      end,
      1
    ),
    case
      when p_proof ->> 'local_seq_from' ~ '^[0-9]{1,18}$'
        then (p_proof ->> 'local_seq_from')::bigint
      else null
    end,
    case
      when p_proof ->> 'local_seq_to' ~ '^[0-9]{1,18}$'
        then (p_proof ->> 'local_seq_to')::bigint
      else null
    end,
    v_count, v_fingerprint, v_signature, 'sneakernet'
  )
  on conflict (device_id, batch_sha256) do nothing
  returning id into v_proof_id;

  if v_proof_id is null then
    select p.id into v_proof_id
    from public.device_sync_proofs p
    where p.device_id = p_device and p.batch_sha256 = v_batch_sha;
  end if;

  v_result := public.ingest_events_for_device(p_device, p_batch);

  -- The core may stamp last_seen_at for a device upload. Restore that fact and stamp this
  -- import fact once; both changes roll back together if ingest or audit fails.
  v_imported_at := clock_timestamp();
  update public.devices
     set last_seen_at = v_previous_seen,
         last_sneakernet_import_at = v_imported_at
   where id = p_device;

  perform public.append_audit(
    v_family, 'user', v_caller, 'SNEAKERNET_IMPORT', 'device', p_device,
    jsonb_build_object(
      'batch_sha256', v_batch_sha,
      'proof', v_proof_id,
      'events', v_count,
      'accepted', coalesce((v_result ->> 'accepted')::int, 0),
      'rejected', coalesce((v_result ->> 'rejected')::int, 0),
      'blocked', coalesce((v_result ->> 'blocked')::int, 0)));

  return v_result || jsonb_build_object(
    'batch_sha256', v_batch_sha,
    'proof', v_proof_id,
    'last_sneakernet_import_at', v_imported_at);
end;
$$;

revoke all on function public.rpc_import_sneakernet_events_v1(uuid, jsonb, jsonb)
  from public, anon;
grant execute on function public.rpc_import_sneakernet_events_v1(uuid, jsonb, jsonb)
  to authenticated;

comment on function public.rpc_import_sneakernet_events_v1(uuid, jsonb, jsonb) is
  'Single transactional sneakernet import: device owner or active family owner/parent, FOR SHARE plus per-device transaction lock, K_device proof binding, audit, and separate import timestamp.';

commit;
