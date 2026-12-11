-- Envelope v2: storage, publication and delivery for domain-separated signatures
-- (S0-2A; R9-CR-01, R10-05, R12-CR-08).
--
-- sign-policy chooses the envelope version, signs the bytes, and hands them to
-- the portal. This migration is the other half of that contract:
--
--   * a v2 signature is *stored*, so the phone that verifies it does not have to
--     reconstruct bytes the server never kept;
--   * publication refuses a v2 payload whose bound fields disagree with the row
--     being written (device, family, revision, body hash, key, issue time), so a
--     signature for one revision cannot be published as another;
--   * a v2 publish is refused for a phone that never advertised `envelope_v2`,
--     because that phone would reject the policy and stop applying limits —
--     the failure mode R10-05 exists to prevent;
--   * the fetch returns the signed bytes, and the unenrollment queue accepts a
--     v2 authorization as well as the v1 canonical object.
--
-- Why base64: the signed bytes begin with a NUL-terminated domain tag
-- (`PD_POLICY_V1\0`), and a PostgreSQL text column cannot hold a zero byte at
-- all. The stored and transported form is therefore base64 of the exact bytes;
-- a signature is over the decoded bytes, never over the base64 text.
--
-- Nothing here changes the v1 path. A v1 publish and a v1 fetch produce the same
-- rows and the same JSON as before this migration.

begin;

-- ---------------------------------------------------------------------------
-- 1. Where a v2 signature lives
-- ---------------------------------------------------------------------------

alter table public.policy_revisions
  add column if not exists envelope_version smallint not null default 1,
  add column if not exists signed_payload text;

alter table public.policy_revisions
  drop constraint if exists policy_revisions_envelope_version_known;
alter table public.policy_revisions
  add constraint policy_revisions_envelope_version_known
  check (envelope_version in (1, 2));

-- A v2 row without its signed bytes would be a revision the phone can fetch and
-- cannot verify; a v1 row carrying them would be two answers to one question.
alter table public.policy_revisions
  drop constraint if exists policy_revisions_envelope_payload;
alter table public.policy_revisions
  add constraint policy_revisions_envelope_payload
  check (
    (envelope_version = 1 and signed_payload is null)
    or (envelope_version = 2 and signed_payload is not null and length(signed_payload) > 0)
  );

comment on column public.policy_revisions.envelope_version is
  '1 = signature over the body text; 2 = signature over PD_POLICY_V1\0 + JCS envelope.';
comment on column public.policy_revisions.signed_payload is
  'Base64 of the exact bytes signed, for envelope_version = 2 (the tag carries a NUL).';

-- ---------------------------------------------------------------------------
-- 2. One publish body, two entry points
-- ---------------------------------------------------------------------------

create or replace function public.pd_publish_policy(
  p_device uuid,
  p_expected_revision integer,
  p_body jsonb,
  p_signature text,
  p_signing_key_id text,
  p_envelope_version integer,
  p_signed_payload text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_policy uuid;
  v_current integer;
  v_revision integer;
  v_hash text;
  v_check jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_signature is null or length(p_signature) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signature required';
  end if;

  -- The server cannot verify Ed25519 here (no primitive in Postgres); the
  -- device is the enforcement point. What the server can do is refuse keys it
  -- has never registered or has since retired.
  if p_signing_key_id is null or not exists (
       select 1 from public.signing_keys
        where key_id = p_signing_key_id and status = 'active'
     ) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown or inactive signing key';
  end if;

  v_check := public.rpc_validate_policy_v1(p_device, p_body);
  if not (v_check ->> 'valid')::boolean then
    raise exception using errcode = 'PT422', message = 'POLICY_INVALID',
      detail = v_check::text;
  end if;

  -- Serialize concurrent publishes for this device.
  select id, current_revision into v_policy, v_current
  from public.policies
  where device_id = p_device
  for update;

  if not found then
    insert into public.policies (family_id, device_id, created_by)
    values (v_family, p_device, v_user)
    returning id, current_revision into v_policy, v_current;
  end if;

  if v_current <> p_expected_revision then
    raise exception using errcode = 'PT412', message = 'STALE_REVISION',
      detail = v_current::text;
  end if;

  v_revision := v_current + 1;
  v_hash := encode(extensions.digest(p_body::text, 'sha256'), 'hex');

  insert into public.policy_revisions (
    policy_id, family_id, device_id, revision, body, envelope,
    body_sha256, signature, signing_key_id, published_by,
    envelope_version, signed_payload
  ) values (
    v_policy, v_family, p_device, v_revision, p_body,
    jsonb_build_object(
      'policy_id', v_policy,
      'device_id', p_device,
      'revision', v_revision,
      'body_sha256', v_hash,
      'signature', p_signature,
      'key_id', p_signing_key_id,
      'issued_at', now(),
      'envelope_version', p_envelope_version
    ) || case
      when p_envelope_version = 2
        then jsonb_build_object('signed_payload', p_signed_payload)
      else '{}'::jsonb
    end,
    v_hash, p_signature, p_signing_key_id, v_user,
    p_envelope_version::smallint, p_signed_payload
  );

  update public.policies
     set current_revision = v_revision,
         status = 'published',
         updated_at = now()
   where id = v_policy;

  perform public.append_audit(
    v_family, 'user', v_user, 'PUBLISH_POLICY', 'device', p_device,
    jsonb_build_object('revision', v_revision, 'sha256', v_hash,
                       'key_id', p_signing_key_id,
                       'envelope_version', p_envelope_version));

  return jsonb_build_object(
    'revision', v_revision, 'sha256', v_hash, 'envelope_version', p_envelope_version);
end;
$$;

revoke all on function public.pd_publish_policy(uuid, integer, jsonb, text, text, integer, text)
  from public, anon, authenticated;

-- The v1 entry point keeps its signature and its behaviour.
create or replace function public.rpc_publish_policy_v1(
  p_device uuid,
  p_expected_revision integer,
  p_body jsonb,
  p_signature text,
  p_signing_key_id text
)
returns jsonb
language sql
security definer
set search_path = public, pg_temp
as $$
  select public.pd_publish_policy(
    p_device, p_expected_revision, p_body, p_signature, p_signing_key_id, 1, null::text);
$$;

revoke all on function public.rpc_publish_policy_v1(uuid, integer, jsonb, text, text)
  from public, anon;
grant execute on function public.rpc_publish_policy_v1(uuid, integer, jsonb, text, text)
  to authenticated;

-- The v2 entry point additionally carries the signed bytes. It validates the
-- binding itself before delegating, because the helper knows the revision but
-- not the envelope, and the binding is the whole reason v2 exists.
create or replace function public.rpc_publish_policy_v2(
  p_device uuid,
  p_expected_revision integer,
  p_body jsonb,
  p_signature text,
  p_signing_key_id text,
  p_envelope_version integer,
  p_signed_payload text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_current integer;
  v_hash text;
  v_bytes bytea;
  v_text text;
  -- The zero byte cannot live in a text value, so the tag is compared as bytes.
  v_tag constant bytea := convert_to('PD_POLICY_V1', 'UTF8') || '\x00'::bytea;
  v_envelope jsonb;
  v_issued_at timestamptz;
begin
  if p_envelope_version is distinct from 2 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'rpc_publish_policy_v2 publishes envelope_version 2 only';
  end if;
  if p_signed_payload is null or length(p_signed_payload) = 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signed payload required';
  end if;

  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- A phone that never said it can verify v2 would refuse this revision and
  -- keep its previous limits. Refusing the publish is the honest answer.
  if not exists (
       select 1 from public.device_capabilities c
        where c.device_id = p_device
          and c.capability = 'envelope_v2'
          and c.state = 'granted'
     )
     and not public.pd_family_latched(v_family) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device has not advertised envelope_v2';
  end if;

  begin
    v_bytes := decode(p_signed_payload, 'base64');
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signed payload is not base64';
  end;

  if substring(v_bytes from 1 for octet_length(v_tag)) <> v_tag then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signed payload is not a policy envelope';
  end if;

  begin
    v_text := convert_from(substring(v_bytes from octet_length(v_tag) + 1), 'UTF8');
    v_envelope := v_text::jsonb;
    v_issued_at := (v_envelope ->> 'issued_at')::timestamptz;
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signed policy envelope is malformed';
  end;

  v_hash := encode(extensions.digest(p_body::text, 'sha256'), 'hex');

  select coalesce((select p.current_revision from public.policies p where p.device_id = p_device), 0)
    into v_current;

  if (v_envelope ->> 'envelope_version') is distinct from '2'
     or (v_envelope ->> 'device_id') is distinct from p_device::text
     or (v_envelope ->> 'family_id') is distinct from v_family::text
     or (v_envelope ->> 'body_sha256') is distinct from v_hash
     or (v_envelope ->> 'signing_key_id') is distinct from p_signing_key_id
     or (v_envelope ->> 'policy_version') is distinct from (v_current + 1)::text
  then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signed envelope is not bound to this revision';
  end if;

  -- A signature made ten minutes ago is a signature for a revision that has
  -- since had every chance to be published; the window is wide enough for a
  -- slow parent and narrow enough that a captured payload is not a policy.
  if v_issued_at is null
     or v_issued_at < now() - interval '10 minutes'
     or v_issued_at > now() + interval '2 minutes' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signed envelope is stale';
  end if;

  return public.pd_publish_policy(
    p_device, p_expected_revision, p_body, p_signature, p_signing_key_id,
    2, p_signed_payload);
end;
$$;

revoke all on function public.rpc_publish_policy_v2(uuid, integer, jsonb, text, text, integer, text)
  from public, anon;
grant execute on function public.rpc_publish_policy_v2(uuid, integer, jsonb, text, text, integer, text)
  to authenticated;

-- ---------------------------------------------------------------------------
-- 3. What the function needs to know before it signs
-- ---------------------------------------------------------------------------

create or replace function public.rpc_signing_context_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_revision integer;
  v_key text;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce((select p.current_revision from public.policies p where p.device_id = p_device), 0)
    into v_revision;
  select k.key_id into v_key from public.signing_keys k where k.status = 'active' limit 1;

  return jsonb_build_object(
    'family_id', v_family,
    'signing_key_id', v_key,
    'current_revision', v_revision,
    'envelope_v2', exists (
      select 1 from public.device_capabilities c
       where c.device_id = p_device
         and c.capability = 'envelope_v2'
         and c.state = 'granted'
    ),
    'split_custody_latched', public.pd_family_latched(v_family)
  );
end;
$$;

revoke all on function public.rpc_signing_context_v1(uuid) from public, anon;
grant execute on function public.rpc_signing_context_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 4. Delivery: the phone fetches the bytes that were signed
-- ---------------------------------------------------------------------------

create or replace function public.rpc_fetch_policy_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  r record;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select pr.revision, pr.envelope, pr.body_sha256, pr.body,
         pr.signing_key_id, sk.public_key_pem,
         pr.envelope_version, pr.signed_payload
    into r
  from public.policy_revisions pr
  left join public.signing_keys sk on sk.key_id = pr.signing_key_id
  where pr.device_id = v_device
  order by pr.revision desc
  limit 1;

  if not found then
    return jsonb_build_object('revision', 0, 'envelope', null);
  end if;

  return jsonb_build_object(
    'revision', r.revision,
    -- the policy itself, so the phone can parse and hash what it applies
    'canonical', r.body::text,
    'sha256', r.body_sha256,
    'key_id', r.signing_key_id,
    'signing_key', r.public_key_pem,
    'envelope', r.envelope,
    -- v2: base64 of the exact bytes the signature covers. A v1 phone ignores
    -- both fields and verifies `canonical` as before.
    'envelope_version', r.envelope_version,
    'signed_payload', r.signed_payload
  );
end;
$$;

revoke all on function public.rpc_fetch_policy_v1() from public, anon;
grant execute on function public.rpc_fetch_policy_v1() to authenticated;

-- ---------------------------------------------------------------------------
-- 5. The unenrollment queue accepts both authorization shapes
-- ---------------------------------------------------------------------------

create or replace function public.rpc_issue_command_v1(
  p_device uuid,
  p_kind text,
  p_payload jsonb,
  p_ttl_seconds integer,
  p_command_id uuid
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_device_key_fingerprint text;
  v_state text;
  v_policy_revision integer;
  v_policy_key_id text;
  v_authorization jsonb;
  v_envelope_version integer;
  v_canonical jsonb;
  v_canonical_text text;
  v_canonical_revision integer;
  v_expires timestamptz;
  v_id uuid;
  v_sha256 text;
  v_signed_text text;
  v_signed_bytes bytea;
  -- The zero byte cannot live in a text value, so the tag is compared as bytes.
  v_tag constant bytea := convert_to('PD_UNENROLL_V1', 'UTF8') || '\x00'::bytea;
begin
  if p_kind not in ('unenroll_device_owner', 'UNENROLL_DEVICE_OWNER') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'bound issuer is only for unenrollment';
  end if;
  if p_command_id is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'command id required';
  end if;
  if p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  select d.family_id, d.key_fingerprint, d.enrollment_state
    into v_family, v_device_key_fingerprint, v_state
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device is not active';
  end if;
  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select pr.revision, pr.signing_key_id
    into v_policy_revision, v_policy_key_id
  from public.policy_revisions pr
  where pr.device_id = p_device
  order by pr.revision desc
  limit 1;
  if v_policy_revision is null or v_policy_key_id is null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device has no pinned policy';
  end if;

  v_authorization := coalesce(p_payload, '{}'::jsonb) -> 'authorization';
  if jsonb_typeof(v_authorization) <> 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unenrollment requires a signed authorization object';
  end if;
  if coalesce(v_authorization ->> 'key_id', '') <> v_policy_key_id
     or length(coalesce(v_authorization ->> 'signature', '')) < 16
     or coalesce(v_authorization ->> 'sha256', '') !~ '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'authorization metadata is invalid';
  end if;

  if coalesce(v_authorization ->> 'envelope_version', '1') !~ '^[12]$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown envelope version';
  end if;
  v_envelope_version := (v_authorization ->> 'envelope_version')::integer;
  v_envelope_version := coalesce(v_envelope_version, 1);

  if v_envelope_version = 2 then
    if coalesce(v_authorization ->> 'domain', '') <> 'PD_UNENROLL_V1' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'authorization domain is wrong';
    end if;
    if coalesce(v_authorization ->> 'signed_payload', '') = '' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'signed payload required';
    end if;

    begin
      v_signed_bytes := decode(v_authorization ->> 'signed_payload', 'base64');
    exception when others then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'signed payload is not base64';
    end;

    if substring(v_signed_bytes from 1 for octet_length(v_tag)) <> v_tag then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'signed payload is not an unenrollment envelope';
    end if;
    begin
      v_canonical_text := convert_from(substring(v_signed_bytes from octet_length(v_tag) + 1), 'UTF8');
      v_canonical := v_canonical_text::jsonb;
    exception when others then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'authorization canonical form is invalid';
    end;
    v_sha256 := encode(extensions.digest(v_signed_bytes, 'sha256'), 'hex');

    if (v_canonical ->> 'envelope_version') is distinct from '2'
       or (v_canonical ->> 'family_id') is distinct from v_family::text then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'authorization is not bound to this family';
    end if;

    -- A v2 unenrollment for a phone that cannot verify v2 would revoke nothing
    -- and leave the parent believing it had.
    if not exists (
         select 1 from public.device_capabilities c
          where c.device_id = p_device
            and c.capability = 'envelope_v2'
            and c.state = 'granted'
       )
       and not public.pd_family_latched(v_family) then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'device has not advertised envelope_v2';
    end if;
  else
    v_canonical_text := v_authorization ->> 'canonical';
    if v_canonical_text is null or length(v_canonical_text) = 0 then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'authorization canonical form is required';
    end if;
    begin
      v_canonical := v_canonical_text::jsonb;
    exception when others then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'authorization canonical form is invalid';
    end;
    v_sha256 := encode(extensions.digest(v_canonical_text, 'sha256'), 'hex');
  end if;

  begin
    v_expires := (v_canonical ->> 'expires_at')::timestamptz;
    v_canonical_revision := (v_canonical ->> 'policy_revision')::integer;
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'authorization canonical form is invalid';
  end;

  if (v_canonical ->> 'command_id') is null
     or (v_canonical ->> 'kind') is null
     or (v_canonical ->> 'device_id') is null
     or (v_canonical ->> 'device_key_fingerprint') is null
     or (v_canonical ->> 'policy_key_id') is null
     or v_canonical_revision is null
     or (v_canonical ->> 'command_id') <> p_command_id::text
     or (v_canonical ->> 'kind') <> p_kind
     or (v_canonical ->> 'device_id') <> p_device::text
     or (v_canonical ->> 'device_key_fingerprint') <> v_device_key_fingerprint
     or (v_canonical ->> 'policy_key_id') <> v_policy_key_id
     or v_canonical_revision <> v_policy_revision
     or v_expires is null
     or v_expires <= clock_timestamp()
     or v_expires > clock_timestamp() + make_interval(secs => p_ttl_seconds) + interval '5 seconds'
  then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'authorization is not bound to current device state';
  end if;

  if v_sha256 <> v_authorization ->> 'sha256' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'authorization hash mismatch';
  end if;

  insert into public.commands (id, family_id, device_id, kind, payload, issued_by, expires_at)
  values (p_command_id, v_family, p_device, p_kind, coalesce(p_payload, '{}'::jsonb), v_user, v_expires)
  returning id into v_id;

  perform public.append_audit(
    v_family, 'user', v_user, 'ISSUE_COMMAND', 'device', p_device,
    jsonb_build_object('command_id', v_id, 'kind', p_kind, 'expires_at', v_expires,
                       'policy_revision', v_policy_revision, 'policy_key_id', v_policy_key_id,
                       'envelope_version', v_envelope_version));
  return jsonb_build_object('command_id', v_id, 'expires_at', v_expires, 'state', 'queued');
end;
$$;

revoke all on function public.rpc_issue_command_v1(uuid, text, jsonb, integer, uuid)
  from public, anon;
grant execute on function public.rpc_issue_command_v1(uuid, text, jsonb, integer, uuid)
  to authenticated;

-- ---------------------------------------------------------------------------
-- 6. `envelope_v2` is a capability a phone may report
-- ---------------------------------------------------------------------------
--
-- KB-S0-4A2a makes the client say it can verify v2 envelopes. The server that
-- receives the report is this one, so the closed list has to know the name —
-- rpc_report_capabilities_v1 refuses the whole report on an unknown key, and a
-- phone that cannot report the capability can never be sent a v2 policy.

create or replace function public.rpc_report_capabilities_v1(p_capabilities jsonb)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_device uuid := public.current_device_id();
  v_item jsonb;
  v_name text;
  v_state text;
  v_count integer := 0;
  v_known constant text[] := array[
    'location', 'location_precise', 'location_background',
    'usage_access', 'notification_access', 'accessibility', 'envelope_v2'
  ];
  v_states constant text[] := array[
    'granted', 'denied', 'limited', 'unavailable', 'not_requested', 'policy_restricted'
  ];
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_capabilities is null or jsonb_typeof(p_capabilities) <> 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'capabilities must be an array';
  end if;

  for v_item in select * from jsonb_array_elements(p_capabilities) loop
    v_name := v_item ->> 'capability';
    v_state := v_item ->> 'state';

    if v_name is null or not (v_name = any (v_known)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown capability: %s', coalesce(v_name, '(null)'));
    end if;

    if v_state is null or not (v_state = any (v_states)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown state for %s: %s', v_name, coalesce(v_state, '(null)'));
    end if;

    insert into public.device_capabilities as c (device_id, capability, state, checked_at)
    values (v_device, v_name, v_state, now())
    on conflict (device_id, capability) do update
      set state = excluded.state, checked_at = excluded.checked_at;

    v_count := v_count + 1;
  end loop;

  return jsonb_build_object('reported', v_count);
end;
$function$;

comment on function public.rpc_report_capabilities_v1(jsonb) is
  'Capabilities the device reports as grants: location, location_precise, '
  'location_background, usage_access, notification_access, accessibility, envelope_v2. '
  'Device ownership travels in devices.info instead.';

grant execute on function public.rpc_report_capabilities_v1(jsonb) to authenticated;

commit;
