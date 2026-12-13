-- s0_4a2b_restricted_commands — the server half of the safety commands.
--
-- The phone now understands four commands it must refuse without a signature
-- (R9-SM-01, R9-CR-03, R10-ADV8-04): `emergency_stop_collection`, `resume_collection`,
-- `remote_lock` and `remote_wipe`. Nothing could issue them until this migration, which is the
-- difference between a control and a comment: the closed kind list, the RPC allowlist and the
-- event vocabulary all have to learn the new words.
--
-- Two rules stay server-side because they are cheap here and expensive on a phone:
--
-- * a `remote_wipe` must arrive with the Rekor proof bundle it will be judged by. A wipe the
--   phone cannot check is a wipe it will refuse, so refusing it at issue time tells the parent
--   immediately rather than at the next sync;
-- * a wipe's TTL has to outlive the 24-hour countdown the phone runs, otherwise the command
--   expires while the child is still able to cancel it.

alter table public.commands drop constraint if exists commands_kind_check;
alter table public.commands add constraint commands_kind_check check (
  kind in ('pause', 'resume', 'bonus_time', 'data_request', 'deletion', 'policy_refresh',
           'reset_device', 'check_update', 'unenroll_device_owner', 'CHECK_UPDATE',
           'UNENROLL_DEVICE_OWNER', 'day_override',
           'emergency_stop_collection', 'resume_collection', 'remote_lock', 'remote_wipe')
);

-- Rebuilt from the newest generic 4-argument definition (`20261209140000_day_override_command`),
-- keeping its role check, active-device guard, day_override validation and TTL bound; the bound
-- lookup overload from `202609230000_s0_2a1_envelope_v2` is a different signature and is left
-- untouched.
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
                    'reset_device', 'check_update', 'CHECK_UPDATE', 'day_override',
                    'emergency_stop_collection', 'resume_collection', 'remote_lock', 'remote_wipe') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown command kind';
  end if;
  -- The phone applies the override to its own today, so the payload carries only which
  -- kind of day it is. A free-text field here would be a second, unaudited copy of the
  -- policy, and an unknown word would arrive on the phone as a silent no-op.
  if p_kind = 'day_override'
     and coalesce(p_payload ->> 'day', '') not in ('snow_day', 'sick_day') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'day_override requires day snow_day or sick_day';
  end if;
  -- A wipe is the one kind whose TTL has to outlive a 24-hour on-device countdown, so its range
  -- is checked by the restricted-kind validator below rather than by this general bound.
  if p_ttl_seconds not between 60 and 86400 and p_kind <> 'remote_wipe' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  perform public.pd_validate_restricted_command(p_kind, p_payload, p_ttl_seconds);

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

-- The four safety kinds carry rules the other kinds do not, so they are validated in one place
-- that both the issue RPC and the tests can call.
create or replace function public.pd_validate_restricted_command(
  p_kind text,
  p_payload jsonb,
  p_ttl_seconds integer
)
returns void
language plpgsql
immutable
as $function$
declare
  v_rekor jsonb;
begin
  if p_kind not in ('emergency_stop_collection', 'resume_collection', 'remote_lock', 'remote_wipe') then
    return;
  end if;

  -- Every restricted kind travels with a signed envelope. The phone enforces the signature; the
  -- server refuses to queue a command that could not possibly pass that check.
  if jsonb_typeof(coalesce(p_payload, '{}'::jsonb) -> 'authorization') is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'restricted commands require a signed authorization';
  end if;

  if p_kind <> 'remote_wipe' then
    return;
  end if;

  v_rekor := p_payload -> 'rekor';
  if jsonb_typeof(v_rekor) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'remote_wipe requires a rekor proof';
  end if;
  if coalesce(v_rekor ->> 'log_id', '') !~ '^[0-9a-f]{64}$'
     or coalesce(v_rekor ->> 'root', '') !~ '^[0-9a-f]{64}$'
     or coalesce(v_rekor ->> 'body', '') = ''
     or coalesce(v_rekor ->> 'set', '') = ''
     or coalesce(v_rekor ->> 'signature', '') = ''
     or jsonb_typeof(v_rekor -> 'hashes') <> 'array'
     or jsonb_array_length(v_rekor -> 'hashes') = 0
     or (v_rekor ->> 'log_index') !~ '^[0-9]+$'
     or (v_rekor ->> 'tree_size') !~ '^[0-9]+$'
     or (v_rekor ->> 'integrated_time') !~ '^[0-9]+$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'rekor proof is incomplete';
  end if;
  -- The countdown is 24 hours, so a shorter TTL would expire the command mid-countdown and a
  -- longer one would leave a live wipe order queued for a week.
  if p_ttl_seconds not between 90000 and 604800 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'remote_wipe ttl must be between 25 and 168 hours';
  end if;
end;
$function$;

-- The receipts the phone now writes. `device_events_known_type` refuses anything absent from
-- `event_type_allowed`, so a phone that emitted one of these before this migration would have its
-- whole batch rejected — which is why the vocabulary is extended in the same change as the
-- commands that produce it.
create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED',
    'LIMIT_REACHED',
    'GUARD_ENABLED', 'GUARD_DISABLED',
    'SMS_METADATA', 'SMS_TEXT', 'CALL_LOG',
    'VOICE_CHECK_IN', 'CAMERA_CHECK_IN',
    'QUEUE_OVERFLOW', 'QUEUE_QUARANTINED',
    'EMERGENCY_STOP_COLLECTION',
    'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED',
    -- The receipts for the restricted commands (S0-4A2b).
    'COLLECTION_RESUMED',
    'REMOTE_LOCK_EXECUTED',
    'REMOTE_WIPE_SCHEDULED',
    'REMOTE_WIPE_EXECUTED',
    'REMOTE_WIPE_CANCELLED'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary. device_events_known_type refuses anything absent here, so this is also the list of events the server will store.';

-- Supabase's local and hosted stacks give every new function an explicit EXECUTE grant to
-- `anon` through default privileges, so revoking from PUBLIC alone leaves an anonymous caller
-- able to run the validator. The repository's other RPCs revoke from both roles; this one does
-- the same, and pgTAP 68 asserts it.
revoke all on function public.pd_validate_restricted_command(text, jsonb, integer) from public, anon;
grant execute on function public.pd_validate_restricted_command(text, jsonb, integer) to authenticated, service_role;
