-- Decouple atomic Family Pause from the Release 0.3 consented-media sign-off gate.
--
-- Single-device pause/resume (`rpc_issue_command_v1`) already runs without operator
-- sign-offs. Coupling `rpc_issue_family_pause_v1` to `pd_require_release03()` kept
-- whole-household pause disabled until California legal review (`wp_d4_us_california_legal`)
-- and private media bucket proof (`wp_c18_private_storage_buckets`) were recorded, even
-- though pausing phones touches no media capture or storage buckets.
--
-- This migration:
--   1. Removes `pd_require_release03()` from `rpc_issue_family_pause_v1` so owners and
--      parents can pause and resume all active non-graduated household phones atomically
--      without media-capture sign-offs.
--   2. Keeps `rpc_end_family_pause_v1` un-gated with a pinned `pg_catalog, public`
--      search_path.
--   3. Enforces `pd_require_release03()` on `rpc_media_playback_v1` (matching
--      `rpc_request_media_v1`, `rpc_respond_media_request_v1`, and
--      `rpc_record_media_artifact_v1`) so both sign-offs stay strictly required for all
--      consented media capture and playback RPCs.

begin;

create or replace function public.rpc_media_playback_v1(p_artifact uuid)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_row public.media_artifacts;
begin
  perform public.pd_require_release03();

  select * into v_row from public.media_artifacts a where a.id = p_artifact;
  if v_row.id is null or v_row.deleted_at is not null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- Role first, then the clock: a viewer learns nothing about retention.
  perform public.require_family_role(v_row.family_id, array['owner', 'parent']);

  if v_row.expires_at <= clock_timestamp() then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'artifact retention has expired';
  end if;

  -- The one call that makes this a sensitive read. It raises PT404 for a non-member, so
  -- this cannot be used to probe which families hold media.
  perform public.pd_audit_sensitive_read(v_row.family_id, v_row.device_id, 'media', 1, null);

  return jsonb_build_object(
    'artifact_id', v_row.id,
    'bucket', v_row.storage_bucket,
    'path', v_row.storage_path,
    'kind', v_row.kind,
    'duration_seconds', v_row.duration_seconds,
    'created_at', v_row.created_at,
    'expires_at', v_row.expires_at,
    'signed_url_ttl_seconds', 60);
end;
$$;

revoke all on function public.rpc_media_playback_v1(uuid) from public, anon;
grant execute on function public.rpc_media_playback_v1(uuid) to authenticated;

create or replace function public.rpc_issue_family_pause_v1(
  p_family uuid,
  p_ttl_seconds integer,
  p_reason text default ''
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_user uuid;
  v_pause uuid;
  v_expires timestamptz;
  v_ids uuid[];
  v_command_ids uuid[];
  v_device uuid;
  v_reason text := btrim(coalesce(p_reason, ''));
  v_graduated int := 0;
begin
  -- Family pause is decoupled from `pd_require_release03()`: it queues standard pause
  -- commands across active non-graduated devices and does not touch consented media
  -- capture or private media storage buckets.
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_ttl_seconds is null or p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a pause lasts between one minute and twenty-four hours';
  end if;
  if length(v_reason) > 160 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'reason is longer than 160 characters';
  end if;

  if exists (
    select 1 from public.family_pauses p
    where p.family_id = p_family
      and p.ended_at is null
      and p.expires_at > clock_timestamp()
  ) then
    raise exception using errcode = 'PT409', message = 'FAMILY_ALREADY_PAUSED',
      detail = 'a pause is already live for this family';
  end if;

  select coalesce(array_agg(d.id order by d.created_at), '{}'::uuid[])
    into v_ids
  from public.devices d
  where d.family_id = p_family
    and d.enrollment_state = 'active'
    and coalesce(public.pd_trust_level_of(d.id), 'guided') <> 'graduated';

  select count(*) into v_graduated
  from public.devices d
  where d.family_id = p_family
    and d.enrollment_state = 'active'
    and public.pd_trust_level_of(d.id) = 'graduated';

  if coalesce(array_length(v_ids, 1), 0) = 0 then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'no phone in this family can be paused';
  end if;

  v_expires := clock_timestamp() + make_interval(secs => p_ttl_seconds);

  insert into public.family_pauses (family_id, issued_by, reason, expires_at, device_count)
  values (p_family, v_user, v_reason, v_expires, array_length(v_ids, 1))
  returning id into v_pause;

  with inserted as (
    insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
    select p_family, device_id, 'pause',
           jsonb_build_object('family_pause_id', v_pause), v_user, v_expires
    from unnest(v_ids) as device_id
    returning id, device_id
  )
  select coalesce(array_agg(id order by device_id), '{}'::uuid[])
    into v_command_ids
  from inserted;

  foreach v_device in array v_ids loop
    perform public.append_audit(
      p_family, 'user', v_user, 'ISSUE_COMMAND', 'device', v_device,
      jsonb_build_object('kind', 'pause', 'family_pause_id', v_pause,
                         'expires_at', v_expires, 'source', 'family_pause'));
  end loop;

  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_PAUSE', 'family', p_family,
    jsonb_build_object('pause_id', v_pause, 'expires_at', v_expires,
                       'device_count', array_length(v_ids, 1),
                       'skipped_graduated', v_graduated, 'reason', v_reason,
                       'command_ids', to_jsonb(v_command_ids)));

  return jsonb_build_object(
    'pause_id', v_pause,
    'paused_at', clock_timestamp(),
    'expires_at', v_expires,
    'device_count', array_length(v_ids, 1),
    'skipped_graduated', v_graduated,
    'command_ids', to_jsonb(v_command_ids));
end;
$$;

revoke all on function public.rpc_issue_family_pause_v1(uuid, integer, text)
  from public, anon;
grant execute on function public.rpc_issue_family_pause_v1(uuid, integer, text)
  to authenticated;

create or replace function public.rpc_end_family_pause_v1(p_family uuid)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_user uuid;
  v_pause public.family_pauses;
  v_resumed int;
begin
  -- Family pause start and end are both independent of `pd_require_release03()`.
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select * into v_pause
  from public.family_pauses p
  where p.family_id = p_family
    and p.ended_at is null
    and p.expires_at > clock_timestamp()
  order by p.paused_at desc
  limit 1
  for update;
  if v_pause.id is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'no pause is live for this family';
  end if;

  update public.family_pauses
     set ended_at = clock_timestamp()
   where id = v_pause.id;

  with inserted as (
    insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
    select p_family, d.id, 'resume',
           jsonb_build_object('family_pause_id', v_pause.id), v_user,
           clock_timestamp() + interval '5 minutes'
    from public.devices d
    where d.family_id = p_family
      and d.enrollment_state = 'active'
      and coalesce(public.pd_trust_level_of(d.id), 'guided') <> 'graduated'
    returning id
  )
  select count(*) into v_resumed from inserted;

  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_PAUSE_ENDED', 'family', p_family,
    jsonb_build_object('pause_id', v_pause.id, 'resumed', v_resumed));

  return jsonb_build_object('pause_id', v_pause.id, 'resumed', v_resumed);
end;
$$;

revoke all on function public.rpc_end_family_pause_v1(uuid) from public, anon;
grant execute on function public.rpc_end_family_pause_v1(uuid) to authenticated;

commit;
