-- 20261208091000 — COPPA/CCPA verifiable family deletion
--
-- A parent who asks for a family to be deleted is asking for the records to be gone. This
-- migration makes that a queued, resumable job rather than a cascade that half-runs, and
-- it leaves the family one thing behind: a receipt that says what was removed, when, and
-- over what audit chain — signed with a key that exists only on the host, so a receipt
-- cannot be re-cut later to say something else.
--
-- What is deleted, and in what order
-- ----------------------------------
-- `families` cascades to almost everything, but three references are NO ACTION and would
-- block the cascade halfway: `provisioning_tokens` and `enrollment_sessions` point at
-- `devices`, and `audit_log` / `family_chain` are deliberately RESTRICT. So the job
-- removes those four first, in that order, then deletes the family and lets the rest
-- cascade. It runs in one transaction: a crash leaves the family pending, not partly
-- erased.
--
-- The audit chain is erased too
-- -----------------------------
-- An audit log that outlives the family is still that family's data: it names the
-- parents, the phone, and the times. COPPA deletion has to cover it, so the receipt
-- carries the chain head and the entry count *before* the rows go — evidence that the
-- chain was intact at the moment it was closed, in a form that no longer contains
-- anything personal.
--
-- The append-only trigger therefore gains exactly one lawful exception: a delete while a
-- deletion job for that same family is `running`, in the same transaction. Both are
-- required — a session flag alone cannot wipe a chain, and neither can a job row alone.
--
-- Two host-only settings
-- ----------------------
--   app.deletion_receipt_key   at least 32 characters, set per environment
--                              (`alter database postgres set app.deletion_receipt_key = '…'`).
--                              Unset means a deletion request is refused *before* anything
--                              is marked, rather than completing with an unsigned receipt.
--
-- The receipt is not a promise that the bytes are gone from every replica and backup; no
-- database can make that promise. It is a signed statement of what this database held and
-- removed, verifiable later without the family.
begin;

-- ---------------------------------------------------------------------------
-- The host-only signing key
-- ---------------------------------------------------------------------------
create or replace function public.pd_deletion_receipt_key()
returns text
language plpgsql
stable
set search_path = public, pg_temp
as $$
declare
  v_key text := nullif(btrim(current_setting('app.deletion_receipt_key', true)), '');
begin
  if v_key is null or length(v_key) < 32 then
    raise exception using errcode = 'PT500', message = 'DELETION_KEY_MISSING',
      detail = 'app.deletion_receipt_key is not configured on this database';
  end if;
  return v_key;
end;
$$;

revoke all on function public.pd_deletion_receipt_key() from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The family name, folded the way the form folds it
-- ---------------------------------------------------------------------------
-- Typing the family's name is the confirmation, so the comparison is forgiving about
-- what a keyboard does and exact about the letters: case, surrounding space, runs of
-- space, and the curly apostrophe an iOS keyboard inserts. The portal's
-- `typedConfirmationMatches` implements the same fold; this is the authoritative copy,
-- because the portal is a client.
create or replace function public.pd_deletion_name_matches(p_typed text, p_name text)
returns boolean
language sql
immutable
set search_path = public, pg_temp
as $$
  with folded as (
    select
      btrim(regexp_replace(
        translate(lower(normalize(coalesce(p_typed, ''), NFKC)), '‘’‛`´', ''''),
        '\s+', ' ', 'g')) as typed,
      btrim(regexp_replace(
        translate(lower(normalize(coalesce(p_name, ''), NFKC)), '‘’‛`´', ''''),
        '\s+', ' ', 'g')) as name
  )
  select folded.name <> '' and folded.typed = folded.name from folded;
$$;

revoke all on function public.pd_deletion_name_matches(text, text) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Jobs
-- ---------------------------------------------------------------------------
-- `family_id` is nullable and nulled when the family goes, so the row survives its own
-- success as operations evidence while holding no pointer to anything personal. The
-- fingerprint is the one-way stand-in the receipt also carries.
create table if not exists public.deletion_jobs (
  id uuid primary key default gen_random_uuid(),
  family_id uuid references public.families(id) on delete set null,
  family_fingerprint text not null,
  -- Generated at request time so the owner can be given the receipt address before the
  -- rows are gone; the receipt row copies it when the job completes.
  receipt_code text not null unique check (receipt_code ~ '^[0-9a-f]{64}$'),
  requested_by uuid references public.users(id) on delete set null,
  requested_at timestamptz not null default now(),
  state text not null default 'queued' check (state in ('queued', 'running', 'done', 'failed')),
  attempts integer not null default 0 check (attempts >= 0),
  last_error text,
  started_at timestamptz,
  completed_at timestamptz,
  receipt_id uuid
);

create index if not exists deletion_jobs_pending
  on public.deletion_jobs (state, requested_at) where state in ('queued', 'running');

comment on table public.deletion_jobs is
  'Queued family deletions. Holds no family name and no content; family_id is nulled when the family is erased.';

-- ---------------------------------------------------------------------------
-- Receipts
-- ---------------------------------------------------------------------------
-- No foreign key to families on purpose: this row has to outlive the family, and a
-- fingerprint is the only link it keeps. `payload` is the exact text that was signed;
-- verification re-reads those bytes rather than re-serialising a jsonb document, so a
-- PostgreSQL upgrade that changes jsonb formatting cannot invalidate an old receipt.
create table if not exists public.deletion_receipts (
  id uuid primary key default gen_random_uuid(),
  job_id uuid not null,
  code text not null unique check (code ~ '^[0-9a-f]{64}$'),
  family_fingerprint text not null check (family_fingerprint ~ '^[0-9a-f]{64}$'),
  completed_at timestamptz not null default now(),
  payload text not null,
  payload_sha256 text not null check (payload_sha256 ~ '^[0-9a-f]{64}$'),
  signature text not null check (signature ~ '^[0-9a-f]{64}$'),
  key_id text not null default 'host-hmac-sha256-v1',
  schema_version integer not null default 1
);

comment on table public.deletion_receipts is
  'Zero-PII proof of a completed family deletion: counts, audit chain head, signed with the host-only key.';

alter table public.deletion_jobs enable row level security;
alter table public.deletion_receipts enable row level security;

-- No policies and no grants: both are reachable only through the security-definer
-- functions below. A select grant on deletion_jobs would hand out the family uuid of a
-- family that is about to be deleted.
revoke all on public.deletion_jobs, public.deletion_receipts from anon, authenticated;

-- ---------------------------------------------------------------------------
-- The one lawful delete of an audit row
-- ---------------------------------------------------------------------------
-- Two conditions, both checked per row: this transaction declared the family being
-- erased, and a job for that family is actually running right now. The second is what
-- makes the marker insufficient on its own — setting a GUC must not be enough to erase a
-- chain, or an operator with SQL access could clear one without ever queueing a deletion.
create or replace function public.pd_audit_delete_guard()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family text := nullif(current_setting('app.family_deletion', true), '');
begin
  if v_family is not null
     and v_family = old.family_id::text
     and exists (
       select 1 from public.deletion_jobs j
       where j.family_id = old.family_id
         and j.state = 'running'
     ) then
    return old;
  end if;

  raise exception using
    errcode = 'PT403',
    message = 'APPEND_ONLY',
    detail = tg_table_name;
end;
$$;

revoke all on function public.pd_audit_delete_guard() from public, anon, authenticated;

drop trigger if exists audit_log_append_only on public.audit_log;
create trigger audit_log_append_only
  before update on public.audit_log
  for each row execute function public.deny_update();

drop trigger if exists audit_log_delete_guard on public.audit_log;
create trigger audit_log_delete_guard
  before delete on public.audit_log
  for each row execute function public.pd_audit_delete_guard();

-- The chain head is the other half of the evidence: emptying it would make every
-- remaining entry look orphaned rather than obviously tampered with.
drop trigger if exists family_chain_delete_guard on public.family_chain;
create trigger family_chain_delete_guard
  before delete on public.family_chain
  for each row execute function public.pd_audit_delete_guard();

-- ---------------------------------------------------------------------------
-- Asking
-- ---------------------------------------------------------------------------
create or replace function public.rpc_request_family_deletion_v1(
  p_family uuid,
  p_confirm_name text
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
  v_devices integer := 0;
  v_cancelled integer := 0;
  v_code text;
begin
  v_user := public.ensure_user();

  -- Owner only: the same rule §13.7 states for ownership change, because this is the one
  -- action that cannot be undone by another parent.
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

  -- Asking twice is the same ask, not two jobs. A second request returns the first, so a
  -- parent who reloaded the form is not shown a new receipt address for a deletion that
  -- is already in flight.
  if v_family.deletion_state = 'pending_deletion' then
    select * into v_job
    from public.deletion_jobs
    where family_id = p_family and state in ('queued', 'running')
    order by requested_at desc
    limit 1;
    if found then
      return jsonb_build_object(
        'job', v_job.id, 'state', v_job.state, 'receipt_code', v_job.receipt_code,
        'already_requested', true);
    end if;
  end if;

  v_code := encode(extensions.gen_random_bytes(32), 'hex');

  -- Every phone stops now. The purge is minutes away at most, but "minutes" is long
  -- enough for a phone to sync a fresh screenshot into a family that is being erased.
  with revoked as (
    update public.devices
       set enrollment_state = 'revoked',
           revoked_at = now(),
           revoked_by = v_user
     where family_id = p_family
       and enrollment_state <> 'revoked'
    returning 1
  )
  select count(*) into v_devices from revoked;

  with stranded as (
    update public.commands
       set state = 'cancelled'
     where family_id = p_family
       and state in ('queued', 'delivered')
    returning 1
  )
  select count(*) into v_cancelled from stranded;

  update public.families
     set deletion_state = 'pending_deletion'
   where id = p_family;

  perform public.append_audit(
    p_family, 'user', v_user, 'FAMILY_DELETION_REQUESTED', 'family', p_family,
    jsonb_build_object('devices_revoked', v_devices, 'commands_cancelled', v_cancelled));

  insert into public.deletion_jobs (family_id, family_fingerprint, receipt_code, requested_by)
  values (
    p_family,
    encode(extensions.digest(p_family::text, 'sha256'), 'hex'),
    v_code,
    v_user)
  returning * into v_job;

  return jsonb_build_object(
    'job', v_job.id, 'state', v_job.state, 'receipt_code', v_job.receipt_code,
    'already_requested', false);
end;
$$;

revoke all on function public.rpc_request_family_deletion_v1(uuid, text) from public, anon;
grant execute on function public.rpc_request_family_deletion_v1(uuid, text) to authenticated;

-- ---------------------------------------------------------------------------
-- What the page needs to say
-- ---------------------------------------------------------------------------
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
begin
  perform public.require_family_role(p_family, array['owner']);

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
      'requested_at', null);
  end if;

  return jsonb_build_object(
    'state', v_family.deletion_state,
    'job', v_job.id,
    'job_state', v_job.state,
    'requested_at', v_job.requested_at,
    'receipt_code', v_job.receipt_code);
end;
$$;

revoke all on function public.rpc_family_deletion_status_v1(uuid) from public, anon;
grant execute on function public.rpc_family_deletion_status_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- The purge
-- ---------------------------------------------------------------------------
-- Idempotent: a job already `done` returns without touching anything, so a retried cron
-- tick or a replayed call cannot delete a second family or write a second receipt.
create or replace function public.process_family_deletion_v1(p_job uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_job public.deletion_jobs;
  v_family public.families;
  v_key text;
  v_counts jsonb := '{}'::jsonb;
  v_table text;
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
begin
  select * into v_job from public.deletion_jobs where id = p_job for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND', detail = 'no such deletion job';
  end if;

  if v_job.state = 'done' then
    return jsonb_build_object('job', p_job, 'state', 'done', 'skipped', true);
  end if;

  if v_job.family_id is null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the family for this job is already gone';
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

  -- What is about to be removed, counted while it still exists. Every table in this list
  -- carries family_id; the two derived counts below need a join and are done separately.
  foreach v_table in array array[
    'devices', 'device_events', 'archived_device_events', 'family_memberships',
    'permission_consents', 'policies', 'policy_revisions', 'policy_acknowledgements',
    'commands', 'time_requests', 'usage_buckets', 'family_invites',
    'provisioning_tokens', 'push_endpoints', 'restore_authorizations',
    'enrollment_sessions', 'device_attestations', 'device_breakglass_keys',
    'family_home', 'alerts', 'audit_log'
  ] loop
    -- A table this build never created must not be able to fail a deletion. `provisioning_tokens`
    -- is the case that exists: enrollment code issuance references it, but no migration in
    -- this checkout creates it, so a fresh database has no such table while older builds
    -- (and the hosted project, if it predates this) do. Counting a table that is not there
    -- would otherwise turn a purge into a permanent failure.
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

  -- The chain, still intact at this instant. The head is the last entry by the same
  -- ordering `verify_audit_chain` walks, so the receipt's claim can be checked against
  -- its own verification rule rather than a different one.
  select count(*) into v_audit_entries from public.audit_log where family_id = v_family.id;
  select entry_hash into v_audit_head
  from public.audit_log
  where family_id = v_family.id
  order by created_at desc, id desc
  limit 1;
  v_audit_broken := coalesce((public.verify_audit_chain(v_family.id) ->> 'broken')::integer, 0);

  v_fingerprint := encode(extensions.digest(v_family.id::text, 'sha256'), 'hex');
  v_counts := v_counts || jsonb_build_object('event_embeddings', v_embeddings);

  v_payload := jsonb_build_object(
    'v', 1,
    'kind', 'family_deletion_receipt',
    'family_fingerprint', v_fingerprint,
    'requested_at', v_job.requested_at,
    'completed_at', now(),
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

  -- The phones this family owned, remembered before the devices go: their identity rows
  -- are the only place a child's nickname was stored as a person rather than a label.
  select coalesce(array_agg(distinct d.user_id), '{}'::uuid[])
    into v_device_users
  from public.devices d
  where d.family_id = v_family.id and d.user_id is not null;

  -- The one transaction-local marker the audit guard honours.
  perform set_config('app.family_deletion', v_family.id::text, true);

  delete from public.audit_log where family_id = v_family.id;
  delete from public.family_chain where family_id = v_family.id;

  -- FK-safe order: these reference `devices` with NO ACTION, so they go before the
  -- cascade that would otherwise fail halfway through.
  --
  -- `archived_device_events` is first among them for a different reason: it was created
  -- `like device_events including all`, and `LIKE` does not copy foreign keys — so no
  -- cascade reaches it. Without this line the oldest rows of the diary would survive the
  -- deletion, which is the one failure that would matter most.
  delete from public.archived_device_events where family_id = v_family.id;
  delete from public.device_events where family_id = v_family.id;

  -- Same guard, same reason: these two reference `devices` with NO ACTION and must go
  -- before the cascade, but a missing one must not fail the purge either.
  if to_regclass('public.provisioning_tokens') is not null then
    delete from public.provisioning_tokens
     where family_id = v_family.id
        or redeemed_device_id in (select id from public.devices where family_id = v_family.id)
        or replaces_device_id in (select id from public.devices where family_id = v_family.id);
  end if;

  if to_regclass('public.enrollment_sessions') is not null then
    delete from public.enrollment_sessions
     where family_id = v_family.id
        or device_id in (select id from public.devices where family_id = v_family.id);
  end if;

  delete from public.families where id = v_family.id;

  -- A device identity that existed only for this family goes with it. An identity that
  -- is also a parent somewhere, or was the creator of another family, is an account and
  -- is not ours to remove here.
  with removed as (
    delete from public.users u
     where u.id = any (v_device_users)
       and not exists (select 1 from public.family_memberships m where m.user_id = u.id)
       and not exists (select 1 from public.devices d where d.user_id = u.id)
       and not exists (select 1 from public.families f where f.created_by = u.id)
    returning 1
  )
  select count(*) into v_identities from removed;

  -- The receipt said how many device identities existed before the purge; the count of
  -- ones actually removed belongs beside it rather than in it, because the payload is
  -- already signed and a receipt is a statement about the past, not a live counter.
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
    'counts', v_counts);
end;
$$;

revoke all on function public.process_family_deletion_v1(uuid) from public, anon, authenticated;
grant execute on function public.process_family_deletion_v1(uuid) to service_role;

-- ---------------------------------------------------------------------------
-- The cron entry point
-- ---------------------------------------------------------------------------
-- One job per tick, each in its own subtransaction: a family whose purge fails must not
-- stop the family behind it. A failure is retried, and after three it is marked `failed`
-- and raised as an operator alert — a deletion that never completes is a legal problem,
-- not a queue delay.
create or replace function public.job_process_deletions_v1(p_limit integer default 10)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  r record;
  v_attempts integer;
  v_done integer := 0;
  v_failed integer := 0;
  v_errors jsonb := '[]'::jsonb;
  v_result jsonb;
begin
  if p_limit is null or p_limit < 1 or p_limit > 100 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 100';
  end if;

  for r in
    select id from public.deletion_jobs
    where state = 'queued'
    order by requested_at
    limit p_limit
  loop
    update public.deletion_jobs
       set attempts = attempts + 1
     where id = r.id
    returning attempts into v_attempts;

    begin
      perform public.process_family_deletion_v1(r.id);
      v_done := v_done + 1;
    exception
      when others then
        v_failed := v_failed + 1;
        v_errors := v_errors || to_jsonb(left(sqlerrm, 200));
        update public.deletion_jobs
           set state = case when v_attempts >= 3 then 'failed' else 'queued' end,
               last_error = left(sqlerrm, 500)
         where id = r.id;
        if v_attempts >= 3 then
          perform public.raise_ops_alert(
            'DELETION_STALLED', 'critical', 'DELETION_STALLED:' || r.id::text,
            jsonb_build_object('job', r.id, 'attempts', v_attempts,
                               'error', left(sqlerrm, 200)));
        end if;
    end;
  end loop;

  v_result := jsonb_build_object('completed', v_done, 'failed', v_failed, 'errors', v_errors);
  perform public.job_run_record('deletions', true, v_result, null);
  return v_result;
exception
  when others then
    -- The record has to commit for the failure to be visible; re-raising would roll it
    -- back with the work, and the liveness check is what turns silence into an alert.
    perform public.job_run_record('deletions', false, '{}'::jsonb, sqlerrm);
    raise warning 'phone-diary deletion job failed: %', sqlerrm;
    return jsonb_build_object('failed', true, 'error', sqlerrm);
end;
$$;

revoke all on function public.job_process_deletions_v1(integer) from public, anon, authenticated;
grant execute on function public.job_process_deletions_v1(integer) to service_role;

-- ---------------------------------------------------------------------------
-- Reading a receipt
-- ---------------------------------------------------------------------------
-- The code is the bearer secret: 32 random bytes, handed to the owner at request time.
-- It comes back only for that exact code — there is no lookup by family, by job, or by
-- date, so a receipt cannot be enumerated from anything a stranger holds.
create or replace function public.rpc_deletion_receipt_v1(p_code text)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  r public.deletion_receipts;
  v_key text;
  v_valid boolean := false;
  v_reason text := null;
begin
  if p_code is null or p_code !~ '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into r from public.deletion_receipts where code = p_code;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_key := public.pd_deletion_receipt_key();

  if encode(extensions.digest(r.payload, 'sha256'), 'hex') <> r.payload_sha256 then
    v_reason := 'payload-changed';
  elsif encode(extensions.hmac(r.payload, v_key, 'sha256'), 'hex') <> r.signature then
    v_reason := 'signature-mismatch';
  elsif (r.payload::jsonb ->> 'family_fingerprint') <> r.family_fingerprint then
    v_reason := 'fingerprint-mismatch';
  else
    v_valid := true;
  end if;

  return jsonb_build_object(
    'receipt', r.payload::jsonb,
    'signature', r.signature,
    'payload_sha256', r.payload_sha256,
    'key_id', r.key_id,
    'schema_version', r.schema_version,
    'valid', v_valid,
    'reason', v_reason);
end;
$$;

revoke all on function public.rpc_deletion_receipt_v1(text) from public;
grant execute on function public.rpc_deletion_receipt_v1(text) to anon, authenticated;

-- ---------------------------------------------------------------------------
-- Schedule
-- ---------------------------------------------------------------------------
insert into public.job_runs (job, cadence) values ('deletions', interval '5 minutes')
on conflict (job) do update set cadence = excluded.cadence;

do $$
begin
  if to_regclass('cron.job') is null then
    raise notice 'pg_cron not available; deletion schedule not created';
    return;
  end if;

  perform cron.unschedule(jobid) from cron.job where jobname = 'pd_deletions';

  perform cron.schedule(
    'pd_deletions',
    '*/5 * * * *',
    'select public.job_process_deletions_v1()');

  raise notice 'scheduled pd_deletions every 5 minutes';
end;
$$;

commit;
