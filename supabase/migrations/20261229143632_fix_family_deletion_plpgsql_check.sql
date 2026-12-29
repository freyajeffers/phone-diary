-- Keep the family-deletion purge statically checkable without changing its runtime table set.
-- plpgsql_check constant-folds an inline FOREACH array into one identifier such as
-- public."{devices,...}", then reports a false relation-not-found error. Build the same
-- ordered array through a VALUES query so the dynamic identifier remains the per-table text
-- that the runtime loop expects. The table-existence guard still supports databases that
-- predate one of the optional family tables.

CREATE OR REPLACE FUNCTION public.process_family_deletion_v1(p_job uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'pg_catalog', 'public'
AS $function$
declare
  v_job public.deletion_jobs;
  v_family public.families;
  v_key text;
  v_counts jsonb := '{}'::jsonb;
  v_table text;
  v_tables text[];
  v_n integer;
  v_events integer;
  v_embeddings integer;
  v_identities integer;
  v_audit_entries integer;
  v_audit_head text;
  v_audit_broken integer;
  v_fingerprint text;
  v_payload jsonb;
  v_payload_text text;
  v_sha text;
  v_signature text;
  v_receipt uuid;
  v_device_users uuid[];
  v_approvals integer := 0;
  v_devices integer := 0;
  v_cancelled integer := 0;
begin
  select * into v_job from public.deletion_jobs where id = p_job for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND', detail = 'no such deletion job';
  end if;

  if v_job.state = 'done' then
    return jsonb_build_object('job', p_job, 'state', 'done', 'skipped', true);
  end if;

  if v_job.state = 'cancelled' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this deletion was cancelled';
  end if;

  if v_job.family_id is null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the family for this job is already gone';
  end if;

  -- The notice. A job invoked early is refused by name rather than by a silent no-op, so an
  -- operator who ran it by hand learns what the state actually is.
  if v_job.execute_after is not null and now() < v_job.execute_after then
    raise exception using errcode = 'PT409', message = 'COOLING_OFF',
      detail = format('this deletion may not run before %s', v_job.execute_after);
  end if;

  select count(*) into v_approvals
  from public.deletion_approvals a
  where a.job_id = p_job and a.approved_at <= v_job.execute_after;
  if v_approvals < v_job.required_approvals then
    raise exception using errcode = 'PT409', message = 'APPROVAL_REQUIRED',
      detail = format('%s of %s approvals recorded',
                      v_approvals, v_job.required_approvals);
  end if;

  v_key := public.pd_deletion_receipt_key();

  select * into v_family from public.families where id = v_job.family_id for update;
  if not found then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the family for this job no longer exists';
  end if;
  if v_family.deletion_state <> 'pending_deletion' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the family is not marked for deletion';
  end if;

  update public.deletion_jobs
     set state = 'running', started_at = coalesce(started_at, now())
   where id = p_job;

  -- Every phone stops now, and not before: this is the moment the household begins to
  -- disappear, so it is the moment a sync would land in a family that no longer exists.
  with revoked as (
    update public.devices
       set enrollment_state = 'revoked',
           revoked_at = now(),
           revoked_by = v_job.requested_by
     where family_id = v_family.id
       and enrollment_state <> 'revoked'
    returning 1
  )
  select count(*) into v_devices from revoked;

  with stranded as (
    update public.commands
       set state = 'cancelled'
     where family_id = v_family.id
       and state in ('queued', 'delivered')
    returning 1
  )
  select count(*) into v_cancelled from stranded;

  -- What is about to be removed, counted while it still exists.
  select array_agg(table_name order by ordinal) into v_tables
  from (values
    (1, 'devices'::text), (2, 'device_events'), (3, 'archived_device_events'),
    (4, 'family_memberships'), (5, 'permission_consents'), (6, 'policies'),
    (7, 'policy_revisions'), (8, 'policy_acknowledgements'), (9, 'commands'),
    (10, 'archived_commands'), (11, 'time_requests'), (12, 'usage_buckets'),
    (13, 'family_invites'), (14, 'push_endpoints'), (15, 'restore_authorizations'),
    (16, 'enrollment_sessions'), (17, 'device_attestations'),
    (18, 'device_breakglass_keys'), (19, 'family_home'), (20, 'alerts'),
    (21, 'audit_log'), (22, 'comms_metadata'), (23, 'context_snapshots'),
    (24, 'enforcement_decisions'), (25, 'daily_summaries'),
    (26, 'device_sync_proofs'), (27, 'family_parent_keys')
  ) as tables(ordinal, table_name);

  foreach v_table in array v_tables loop
    if to_regclass('public.' || v_table) is null then
      continue;
    end if;
    execute format('select count(*) from public.%I where family_id = $1', v_table)
      into v_n using v_family.id;
    v_counts := v_counts || jsonb_build_object(v_table, v_n);
  end loop;

  select count(*) into v_events from public.device_events where family_id = v_family.id;
  select count(*) into v_embeddings
  from public.event_embeddings m
  join public.device_events e on e.id = m.event_row_id
  where e.family_id = v_family.id;

  -- The chain, still intact at this instant.
  select count(*) into v_audit_entries from public.audit_log where family_id = v_family.id;
  select entry_hash into v_audit_head
  from public.audit_log
  where family_id = v_family.id
  order by created_at desc, id desc
  limit 1;
  v_audit_broken := coalesce((public.verify_audit_chain(v_family.id) ->> 'broken')::integer, 0);

  v_fingerprint := encode(extensions.digest(v_family.id::text, 'sha256'), 'hex');
  v_counts := v_counts || jsonb_build_object('event_embeddings', v_embeddings);

  -- v2: the receipt now states the notice it was given and who agreed, because "when" and
  -- "on whose word" are the questions a deletion receipt has to answer years later.
  v_payload := jsonb_build_object(
    'v', 2,
    'kind', 'family_deletion_receipt',
    'family_fingerprint', v_fingerprint,
    'intent_sha256', v_job.intent_sha256,
    'requested_at', v_job.requested_at,
    'execute_after', v_job.execute_after,
    'completed_at', now(),
    'approvals', v_approvals,
    'required_approvals', v_job.required_approvals,
    'rekor', v_job.rekor,
    'counts', v_counts,
    'audit', jsonb_build_object(
      'entries', v_audit_entries,
      'head', coalesce(v_audit_head, repeat('0', 64)),
      'broken', v_audit_broken),
    'key_id', 'host-hmac-sha256-v1');

  v_payload_text := v_payload::text;
  v_sha := encode(extensions.digest(v_payload_text, 'sha256'), 'hex');
  v_signature := encode(extensions.hmac(v_payload_text, v_key, 'sha256'), 'hex');

  insert into public.deletion_receipts (
    job_id, code, family_fingerprint, completed_at, payload, payload_sha256, signature)
  values (
    p_job, v_job.receipt_code, v_fingerprint, now(), v_payload_text, v_sha, v_signature)
  returning id into v_receipt;

  select coalesce(array_agg(distinct d.user_id), '{}'::uuid[])
    into v_device_users
  from public.devices d
  where d.family_id = v_family.id and d.user_id is not null;

  -- The one transaction-local marker the tenant guards honour.
  -- authorization is supplied by the locked running deletion job; no session GUC

  delete from public.audit_log where family_id = v_family.id;
  delete from public.family_chain where family_id = v_family.id;

  delete from public.comms_metadata
   where family_id = v_family.id and coalesce(peer_class, 'unknown') <> 'emergency';
  update public.comms_metadata
     set family_id = null, device_id = null
   where family_id = v_family.id and peer_class = 'emergency';

  -- FK-safe order. `archived_device_events` and `archived_commands` were created
  -- `like device_events including all`, and `LIKE` does not copy foreign keys, so no cascade
  -- reaches them; without these lines the oldest rows of the diary would survive.
  delete from public.archived_device_events where family_id = v_family.id;
  delete from public.archived_commands where family_id = v_family.id;
  delete from public.device_events where family_id = v_family.id;

  if to_regclass('public.enrollment_sessions') is not null then
    delete from public.enrollment_sessions
     where family_id = v_family.id
        or device_id in (select id from public.devices where family_id = v_family.id);
  end if;

  -- Delete the anchor queue explicitly before the family FK action. PostgreSQL may apply
  -- ON DELETE SET NULL to deletion_jobs before cascading this row; the tenant guard then
  -- cannot prove which running purge authorised the cascade.
  if to_regclass('public.witness_anchor_requests') is not null then
    delete from public.witness_anchor_requests where family_id = v_family.id;
  end if;

  delete from public.families where id = v_family.id;

  with removed as (
    delete from public.users u
     where u.id = any (v_device_users)
       and not exists (select 1 from public.family_memberships m where m.user_id = u.id)
       and not exists (select 1 from public.devices d where d.user_id = u.id)
       and not exists (select 1 from public.families f where f.created_by = u.id)
    returning 1
  )
  select count(*) into v_identities from removed;

  -- no session marker to clear

  update public.deletion_jobs
     set state = 'done',
         completed_at = now(),
         receipt_id = v_receipt,
         last_error = null
   where id = p_job;

  return jsonb_build_object(
    'job', p_job,
    'state', 'done',
    'receipt', v_receipt,
    'receipt_code', v_job.receipt_code,
    'device_identities_removed', v_identities,
    'devices_revoked', v_devices,
    'commands_cancelled', v_cancelled,
    'counts', v_counts);
end;
$function$;

revoke all on function public.process_family_deletion_v1(uuid) from public, anon, authenticated;
grant execute on function public.process_family_deletion_v1(uuid) to service_role;
