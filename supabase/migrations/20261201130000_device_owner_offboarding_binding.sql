-- device_owner_offboarding_binding — prepare and queue a device-bound authorization.
--
-- PostgreSQL cannot verify Ed25519 signatures, so the Edge Function signs only the
-- canonical object returned by rpc_prepare_unenroll_v1. The queue RPC still validates
-- every semantic binding before persistence; the device verifies the signature.

create or replace function public.rpc_prepare_unenroll_v1(
  p_device uuid,
  p_command_id uuid,
  p_kind text default 'unenroll_device_owner',
  p_ttl_seconds integer default 600
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_key_fingerprint text;
  v_revision integer;
  v_policy_key_id text;
  v_expires timestamptz;
  v_canonical text;
begin
  if p_kind not in ('unenroll_device_owner', 'UNENROLL_DEVICE_OWNER') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported offboarding kind';
  end if;
  if p_command_id is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'command id required';
  end if;
  if p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  select d.family_id, d.key_fingerprint
    into v_family, v_key_fingerprint
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select pr.revision, pr.signing_key_id
    into v_revision, v_policy_key_id
  from public.policy_revisions pr
  where pr.device_id = p_device
  order by pr.revision desc
  limit 1;
  if v_revision is null or v_policy_key_id is null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device has no pinned policy';
  end if;

  v_expires := clock_timestamp() + make_interval(secs => p_ttl_seconds);
  v_canonical := jsonb_build_object(
    'command_id', p_command_id,
    'device_id', p_device,
    'device_key_fingerprint', v_key_fingerprint,
    'expires_at', v_expires,
    'kind', p_kind,
    'policy_key_id', v_policy_key_id,
    'policy_revision', v_revision
  )::text;

  return jsonb_build_object(
    'canonical', v_canonical,
    'command_id', p_command_id,
    'device_id', p_device,
    'device_key_fingerprint', v_key_fingerprint,
    'expires_at', v_expires,
    'kind', p_kind,
    'policy_key_id', v_policy_key_id,
    'policy_revision', v_revision,
    'sha256', encode(extensions.digest(v_canonical, 'sha256'), 'hex')
  );
end;
$$;

revoke all on function public.rpc_prepare_unenroll_v1(uuid, uuid, text, integer) from public, anon;
grant execute on function public.rpc_prepare_unenroll_v1(uuid, uuid, text, integer) to authenticated;

-- Replace the earlier four-argument issuer. Ordinary commands retain their original
-- behavior; an offboarding command must use the five-argument, pre-bound form below.
drop function if exists public.rpc_issue_command_v1(uuid, text, jsonb, integer);

create function public.rpc_issue_command_v1(
  p_device uuid,
  p_kind text,
  p_payload jsonb default '{}'::jsonb,
  p_ttl_seconds integer default 3600
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_id uuid;
  v_expires timestamptz;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_kind in ('unenroll_device_owner', 'UNENROLL_DEVICE_OWNER') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unenrollment requires a prepared authorization';
  end if;
  if p_kind not in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion', 'policy_refresh',
                    'reset_device', 'check_update', 'CHECK_UPDATE') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown command kind';
  end if;
  if p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  v_expires := clock_timestamp() + make_interval(secs => p_ttl_seconds);
  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (v_family, p_device, p_kind, coalesce(p_payload, '{}'::jsonb), v_user, v_expires)
  returning id into v_id;

  perform public.append_audit(
    v_family, 'user', v_user, 'ISSUE_COMMAND', 'device', p_device,
    jsonb_build_object('command_id', v_id, 'kind', p_kind, 'expires_at', v_expires));
  return jsonb_build_object('command_id', v_id, 'expires_at', v_expires, 'state', 'queued');
end;
$$;

revoke all on function public.rpc_issue_command_v1(uuid, text, jsonb, integer) from public, anon;
grant execute on function public.rpc_issue_command_v1(uuid, text, jsonb, integer) to authenticated;

create function public.rpc_issue_command_v1(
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
  v_policy_revision integer;
  v_policy_key_id text;
  v_authorization jsonb;
  v_canonical jsonb;
  v_canonical_text text;
  v_canonical_revision integer;
  v_expires timestamptz;
  v_id uuid;
  v_sha256 text;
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

  select d.family_id, d.key_fingerprint
    into v_family, v_device_key_fingerprint
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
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

  v_canonical_text := v_authorization ->> 'canonical';
  if v_canonical_text is null or length(v_canonical_text) = 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'authorization canonical form is required';
  end if;
  begin
    v_canonical := v_canonical_text::jsonb;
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

  v_sha256 := encode(extensions.digest(v_canonical_text, 'sha256'), 'hex');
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
                       'policy_revision', v_policy_revision, 'policy_key_id', v_policy_key_id));
  return jsonb_build_object('command_id', v_id, 'expires_at', v_expires, 'state', 'queued');
end;
$$;

revoke all on function public.rpc_issue_command_v1(uuid, text, jsonb, integer, uuid) from public, anon;
grant execute on function public.rpc_issue_command_v1(uuid, text, jsonb, integer, uuid) to authenticated;

-- The target identity is part of the signed command envelope, not an implicit assumption
-- made by the client after fetching a row.
create or replace function public.rpc_fetch_commands_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_result jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  update public.commands
     set state = 'expired'
   where device_id = v_device
     and state in ('queued', 'delivered')
     and expires_at <= clock_timestamp();

  update public.commands
     set state = 'delivered'
   where device_id = v_device
     and state = 'queued'
     and expires_at > clock_timestamp();

  select coalesce(jsonb_agg(jsonb_build_object(
           'command_id', id,
           'device_id', device_id,
           'kind', kind,
           'payload', payload,
           'expires_at', expires_at
         ) order by issued_at), '[]'::jsonb)
    into v_result
  from public.commands
  where device_id = v_device
    and state = 'delivered'
    and expires_at > clock_timestamp();

  return v_result;
end;
$$;

revoke all on function public.rpc_fetch_commands_v1() from public, anon;
grant execute on function public.rpc_fetch_commands_v1() to authenticated;
