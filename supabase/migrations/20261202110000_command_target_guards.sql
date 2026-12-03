-- command_target_guards — keep revoked devices out of every command path.
--
-- Device rows remain readable so their diary history is retained, but a revoked row is
-- no longer an eligible command target. The portal and the device both enforce this,
-- while the push job additionally joins the live-device state so stale queued rows cannot
-- wake a removed handset.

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
  v_state text;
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

  select d.family_id, d.key_fingerprint, d.enrollment_state
    into v_family, v_key_fingerprint, v_state
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device is not active';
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

create or replace function public.rpc_issue_command_v1(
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
  v_state text;
  v_id uuid;
  v_expires timestamptz;
begin
  select d.family_id, d.enrollment_state
    into v_family, v_state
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

create or replace function public.rpc_resolve_time_request_v1(
  p_request uuid,
  p_approve boolean,
  p_minutes integer default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_request public.time_requests;
  v_state text;
  v_minutes integer;
  v_command uuid;
  v_expires timestamptz;
begin
  select * into v_request from public.time_requests where id = p_request for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_request.family_id, array['owner', 'parent']);

  select d.enrollment_state into v_state
  from public.devices d
  where d.id = v_request.device_id;
  if v_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device is not active';
  end if;

  if v_request.state <> 'pending' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'already ' || v_request.state;
  end if;

  if not p_approve then
    update public.time_requests
       set state = 'denied', resolved_at = now(), resolved_by = v_user
     where id = p_request;

    perform public.append_audit(
      v_request.family_id, 'user', v_user, 'DENY_TIME_REQUEST', 'request', p_request, '{}'::jsonb);

    return jsonb_build_object('state', 'denied');
  end if;

  v_minutes := coalesce(p_minutes, v_request.minutes_requested);
  if v_minutes not between 5 and 120 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'granted minutes must be between 5 and 120';
  end if;

  v_expires := now() + interval '24 hours';

  insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
  values (
    v_request.family_id,
    v_request.device_id,
    'bonus_time',
    jsonb_build_object(
      'package', v_request.package_name,
      'minutes', v_minutes,
      'request_id', v_request.id),
    v_user,
    v_expires
  )
  returning id into v_command;

  update public.time_requests
     set state = 'approved', resolved_at = now(), resolved_by = v_user,
         granted_command_id = v_command
   where id = p_request;

  perform public.append_audit(
    v_request.family_id, 'user', v_user, 'APPROVE_TIME_REQUEST', 'request', p_request,
    jsonb_build_object('minutes', v_minutes, 'command_id', v_command));

  return jsonb_build_object('state', 'approved', 'command_id', v_command, 'minutes', v_minutes);
end;
$$;

create or replace function public.job_push_due_v1()
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', p.device_id,
           'distributor', p.distributor,
           'endpoint', p.endpoint,
           'auth_secret', p.auth_secret,
           'p256dh', p.p256dh,
           'auth', p.auth) order by p.device_id), '[]'::jsonb)
  from public.push_endpoints p
  join public.devices d on d.id = p.device_id
  where p.status = 'active'
    and d.enrollment_state = 'active'
    and exists (
      select 1 from public.commands c
      where c.device_id = p.device_id
        and c.state = 'queued'
        and c.expires_at > now()
    );
$$;
