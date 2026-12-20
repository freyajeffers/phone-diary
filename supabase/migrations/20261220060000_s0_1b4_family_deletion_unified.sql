-- KB-S0-1B1 / Packet 26 Part B4 — unified family deletion contract.
--
-- This forward migration closes the remaining seams in the older deletion definitions:
-- one request has exactly two approvals (owner + distinct active parent), approvals must
-- arrive during the 72-hour cooling-off window, cancellation is owner-only and in-window,
-- the purge guard is backed by the locked running job rather than a session GUC, and
-- emergency-classified comms rows are retained as detached safety records.

begin;

-- The deletion guard is a row-scoped job predicate.  It deliberately does not consult a
-- session setting: a caller cannot manufacture purge authority with SET app.*.
create or replace function public.pd_purge_permitted(p_family uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select p_family is not null
     and exists (
       select 1
       from public.deletion_jobs j
       where j.family_id = p_family
         and j.state = 'running');
$$;

revoke all on function public.pd_purge_permitted(uuid) from public, anon, authenticated;
grant execute on function public.pd_purge_permitted(uuid) to service_role;

-- Every family deletion is a 2-of-2 decision: the initiating owner and one other
-- active owner/parent.  This is intentionally not inferred from the current membership
-- count after the request, which could otherwise turn 2-of-2 into 1-of-2 mid-window.
create or replace function public.pd_deletion_required_approvals(p_family uuid)
returns smallint
language sql
immutable
set search_path = public, pg_temp
as $$
  select 2::smallint;
$$;

revoke all on function public.pd_deletion_required_approvals(uuid) from public, anon, authenticated;

-- A second confirmation is valid only while the request is queued and inside its
-- cooling-off window.  The initiator is already recorded as the owner approval by the
-- request RPC; this RPC therefore requires the distinct parent side of the 2-of-2.
create or replace function public.rpc_approve_family_deletion_v1(
  p_family uuid,
  p_key_fingerprint text default null,
  p_signature text default null,
  p_intent_sha256 text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_role text;
  v_job public.deletion_jobs;
  v_approvals integer;
begin
  v_role := public.require_family_role(p_family, array['parent']);

  select * into v_job
    from public.deletion_jobs
   where family_id = p_family and state = 'queued'
   order by requested_at desc
   limit 1
   for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'no queued deletion is waiting for a parent confirmation';
  end if;
  if now() > v_job.execute_after then
    raise exception using errcode = 'PT409', message = 'COOLING_OFF_EXPIRED',
      detail = 'the 72-hour confirmation window has expired';
  end if;
  if v_user = v_job.requested_by then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'the initiating owner cannot supply both confirmations';
  end if;
  if p_intent_sha256 is not null and p_intent_sha256 <> v_job.intent_sha256 then
    raise exception using errcode = 'PT400', message = 'INTENT_MISMATCH';
  end if;
  if p_key_fingerprint is not null and not exists (
    select 1 from public.family_parent_keys k
     where k.family_id = p_family and k.user_id = v_user
       and k.key_fingerprint = p_key_fingerprint and k.status = 'active'
  ) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'that key fingerprint is not an active key of yours in this family';
  end if;

  begin
    insert into public.deletion_approvals
      (job_id, approved_by, role, key_fingerprint, signature, intent_sha256)
    values
      (v_job.id, v_user, v_role, p_key_fingerprint, p_signature, v_job.intent_sha256);
  exception when unique_violation then
    raise exception using errcode = 'PT409', message = 'ALREADY_APPROVED';
  end;

  select count(*) into v_approvals
    from public.deletion_approvals a
   where a.job_id = v_job.id and a.approved_at <= v_job.execute_after;

  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_DELETION_APPROVED', 'family', p_family,
    jsonb_build_object('job', v_job.id, 'approvals', v_approvals,
                       'required_approvals', 2, 'key_bound', p_key_fingerprint is not null));

  return jsonb_build_object('job', v_job.id, 'approvals', v_approvals,
                            'required_approvals', 2,
                            'ready', v_approvals >= 2,
                            'execute_after', v_job.execute_after);
end;
$$;

revoke all on function public.rpc_approve_family_deletion_v1(uuid, text, text, text) from public, anon;
grant execute on function public.rpc_approve_family_deletion_v1(uuid, text, text, text) to authenticated;

-- Cancellation is a one-way terminal transition and is legal only before the deadline.
-- It is intentionally owner-only, matching the plan's authorized canceller.
create or replace function public.rpc_cancel_family_deletion_v1(p_family uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_job public.deletion_jobs;
begin
  perform public.require_family_role(p_family, array['owner']);
  select * into v_job
    from public.deletion_jobs
   where family_id = p_family and state = 'queued'
   order by requested_at desc
   limit 1
   for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'no queued deletion is pending for this family';
  end if;
  if now() > v_job.execute_after then
    raise exception using errcode = 'PT409', message = 'COOLING_OFF_EXPIRED',
      detail = 'the cancellation window has expired';
  end if;

  update public.deletion_jobs
     set state = 'cancelled', cancelled_at = now(), cancelled_by = v_user
   where id = v_job.id;
  update public.families set deletion_state = 'active' where id = p_family;
  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_DELETION_CANCELLED', 'family', p_family,
    jsonb_build_object('job', v_job.id, 'execute_after', v_job.execute_after));
  return jsonb_build_object('job', v_job.id, 'state', 'cancelled', 'already_cancelled', false);
end;
$$;

revoke all on function public.rpc_cancel_family_deletion_v1(uuid) from public, anon;
grant execute on function public.rpc_cancel_family_deletion_v1(uuid) to authenticated;

-- Replace the live purge function's approval gate and remove its transaction GUC marker.
-- The replacement is performed against the effective definition so later migrations can
-- replay this file without silently restoring an older body.
do $$
declare
  v_oid oid := 'public.process_family_deletion_v1(uuid)'::regprocedure;
  v_def text;
  v_old text;
begin
  select pg_get_functiondef(v_oid) into v_def;

  v_old := $sql$select count(*) into v_approvals from public.deletion_approvals a where a.job_id = p_job;$sql$;
  if position(v_old in v_def) > 0 then
    v_def := replace(v_def, v_old,
      $sql$select count(*) into v_approvals
  from public.deletion_approvals a
  where a.job_id = p_job and a.approved_at <= v_job.execute_after;$sql$);
  end if;

  -- Do not leave an app.family_deletion marker in the unified path. The locked running
  -- deletion_jobs row is the sole authorization consulted by the ENABLE ALWAYS guards.
  v_def := replace(v_def,
    $sql$  perform set_config('app.family_deletion', v_family.id::text, true);$sql$,
    $sql$  -- authorization is supplied by the locked running deletion job; no session GUC$sql$);
  v_def := replace(v_def,
    $sql$  perform set_config('app.family_deletion', '', true);$sql$,
    $sql$  -- no session marker to clear$sql$);

  -- Preserve emergency-classified rows before device/family cascades. The rows are
  -- detached below and remain available as the safety floor; ordinary comms rows are
  -- removed with the family.
  v_def := replace(v_def,
    $sql$  -- FK-safe order. `archived_device_events`$sql$,
    $sql$  delete from public.comms_metadata
   where family_id = v_family.id and coalesce(peer_class, 'unknown') <> 'emergency';
  update public.comms_metadata
     set family_id = null, device_id = null
   where family_id = v_family.id and peer_class = 'emergency';

  -- FK-safe order. `archived_device_events`$sql$);

  if v_def = pg_get_functiondef(v_oid) then
    raise exception using errcode = 'P0001', message = 'R12_PG_04_PROCESS_BODY_DRIFT';
  end if;
  execute v_def;
end;
$$;

-- Emergency rows must outlive both parent rows.  They carry only a salted peer hash,
-- never the raw number, and are detached so no family/device identifier survives.
do $$
begin
  alter table public.comms_metadata alter column family_id drop not null;
  alter table public.comms_metadata alter column device_id drop not null;
  if exists (select 1 from pg_constraint where conrelid = 'public.comms_metadata'::regclass and conname = 'comms_metadata_family_id_fkey') then
    alter table public.comms_metadata drop constraint comms_metadata_family_id_fkey;
  end if;
  if exists (select 1 from pg_constraint where conrelid = 'public.comms_metadata'::regclass and conname = 'comms_metadata_device_id_fkey') then
    alter table public.comms_metadata drop constraint comms_metadata_device_id_fkey;
  end if;
  alter table public.comms_metadata
    add constraint comms_metadata_family_id_fkey foreign key (family_id) references public.families(id) on delete set null;
  alter table public.comms_metadata
    add constraint comms_metadata_device_id_fkey foreign key (device_id) references public.devices(id) on delete set null;

  if exists (select 1 from pg_constraint where conrelid = 'public.comms_metadata'::regclass and conname = 'comms_metadata_peer_class_check') then
    alter table public.comms_metadata drop constraint comms_metadata_peer_class_check;
  end if;
  alter table public.comms_metadata add constraint comms_metadata_peer_class_check
    check (peer_class in ('person', 'unknown', 'crisis_helpline', 'emergency'));
end;
$$;

-- Remove the last legacy deletion-marker reads from trigger helpers.  The trigger set uses
-- the same row-scoped running-job predicate as guard_tenant_delete().
create or replace function public.pd_audit_delete_guard()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if public.pd_purge_permitted(old.family_id)
     or public.pd_evidence_rewind_permitted(tg_relid) then
    return old;
  end if;
  raise exception using errcode = 'PT403', message = 'APPEND_ONLY', detail = tg_table_name;
end;
$$;
revoke all on function public.pd_audit_delete_guard() from public, anon, authenticated;

do $$
declare
  v_oid oid := 'public.pd_guard_last_owner()'::regprocedure;
  v_def text;
begin
  select pg_get_functiondef(v_oid) into v_def;
  v_def := replace(v_def,
    'or coalesce(current_setting(''app.family_deletion'', true), '''') = old.family_id::text',
    'or public.pd_purge_permitted(old.family_id)');
  execute v_def;
end;
$$;

-- Re-install the deletion triggers explicitly and force them into ALWAYS mode, including
-- the audit-chain triggers that older migrations created in ORIGIN mode.
do $$
declare r record;
begin
  for r in
    select c.relname as table_name, t.tgname
      from pg_trigger t join pg_class c on c.oid = t.tgrelid
      join pg_namespace n on n.oid = c.relnamespace
      join pg_proc p on p.oid = t.tgfoid
     where n.nspname = 'public' and not t.tgisinternal
       and p.proname = 'guard_tenant_delete'
  loop
    execute format('alter table public.%I enable always trigger %I', r.table_name, r.tgname);
  end loop;
end;
$$;

commit;
