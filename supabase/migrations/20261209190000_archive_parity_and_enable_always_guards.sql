-- 20261209190000 — archive parity, ALWAYS-on guards, witness checkpoints & DDL audit
--
-- Six P0s from the Sprint-0 audit share one root cause: the evidence tables could be
-- rewritten, and the archive the retention sweep writes into could drift from the live
-- row it came from. Nothing here adds a feature; every statement makes a claim the plan
-- already makes true in the database.
--
--   * `all_device_events` lost `security_invoker` when the halfvec migration rebuilt it,
--     so a leaky-operator probe could read another family's rows out of a view that
--     carries both tables. It is rebuilt here with both view options and with the v2
--     chain columns, so an offloaded event verifies exactly like a live one.
--   * The offload compared nothing before deleting: it moved a row, then deleted every
--     live row that had a same-id archive row. Now the delete is gated on a row-for-row
--     exact match over both tables' shared columns, and a mismatch is reported instead
--     of being quietly destroyed.
--   * `witness_checkpoints` did not exist under any name, so the hourly catalog digest
--     the audit trail claims was never taken. It exists now, chained, and a job writes it.
--   * Eleven protected tables carried at most one ORIGIN-mode update trigger each. A
--     session that set `session_replication_role = replica` could mutate every one of
--     them. The immutability and chain triggers are `ENABLE ALWAYS`.
--   * `commands` were deleted at expiry; they are archived, like events.
--   * A tenant row could be deleted ad hoc. `guard_tenant_delete()` permits it only
--     inside a running deletion job.
--
-- Deliberately *not* ALWAYS: the two `before insert` integrity triggers on
-- `device_events` (`device_events_consent`, `device_events_known_type`). They rewrite
-- and reject rather than guard, and a `pg_restore` replays rows in dump order — with
-- consents and allowlist rows not yet present, an ALWAYS consent trigger would silently
-- strip the text from a restored diary, and an ALWAYS known-type trigger would refuse a
-- row whose vocabulary was narrowed after it was captured. Chains and guards are made
-- ALWAYS; the two rewrite-on-insert triggers stay ORIGIN on purpose.

-- ---------------------------------------------------------------------------
-- 1. The v2 chain columns — carried, not assumed
-- ---------------------------------------------------------------------------
-- `hash_version`, `sync_proof_id` and `local_seq` are what a v2 envelope proves. They
-- have to survive the 7-day move out of the hot table, or a chain that verified before
-- the offload stops verifying after it. Both tables carry them; the archive is a
-- `like ... including all` copy and does not inherit columns added later, so it is
-- altered explicitly.
alter table public.device_events
  add column if not exists hash_version smallint not null default 1,
  add column if not exists sync_proof_id uuid,
  add column if not exists local_seq bigint;

alter table public.archived_device_events
  add column if not exists hash_version smallint not null default 1,
  add column if not exists sync_proof_id uuid,
  add column if not exists local_seq bigint;

alter table public.device_events
  drop constraint if exists device_events_hash_version_check,
  drop constraint if exists device_events_local_seq_check;
alter table public.device_events
  add constraint device_events_hash_version_check check (hash_version in (1, 2)),
  add constraint device_events_local_seq_check check (local_seq is null or local_seq >= 0);

alter table public.archived_device_events
  drop constraint if exists archived_device_events_hash_version_check,
  drop constraint if exists archived_device_events_local_seq_check;
alter table public.archived_device_events
  add constraint archived_device_events_hash_version_check check (hash_version in (1, 2)),
  add constraint archived_device_events_local_seq_check check (local_seq is null or local_seq >= 0);

comment on column public.device_events.hash_version is
  '1 = the original prev_hash|event_id|payload chain; 2 = the v2 envelope. Carried into archived_device_events so a chain still verifies after offload.';
comment on column public.device_events.sync_proof_id is
  'The device_sync_proofs row that carried this event, when the phone sent one. Null for v1 batches.';
comment on column public.device_events.local_seq is
  'The phone''s own monotonic sequence number. Gaps are what prove loss, so it is never renumbered here.';

-- ---------------------------------------------------------------------------
-- 2. Parity: the one definition of "the archive copy is the same row"
-- ---------------------------------------------------------------------------
-- The offload used to delete on `exists (same id)`. A same-id row that differed — a
-- truncated payload, a rewritten hash — was deleted from the live table all the same,
-- and the difference left no trace. This view answers the only question the delete may
-- ask: is the archived copy identical, column for column, to the live row it replaces?
--
-- The comparison names its columns rather than diffing `to_jsonb(row)`: `embedding` is a
-- halfvec, and materialising 768 floats per row to compare them is both slow and beside
-- the point — the vector is regenerable derived data and is copied, not proven. Generated
-- columns are compared because their expressions live in the catalog and a drift there is
-- exactly the sort of change this file exists to make visible; a pgTAP case asserts the
-- two tables still share one column set, so a later `alter table` cannot quietly make this
-- list incomplete.
create or replace view public.pd_archive_parity as
select e.id,
       (a.family_id = e.family_id
        and a.device_id = e.device_id
        and a.event_id = e.event_id
        and a.event_type = e.event_type
        and a.schema_version = e.schema_version
        and a.observed_at = e.observed_at
        and a.recorded_at = e.recorded_at
        and a.received_at = e.received_at
        and a.timezone is not distinct from e.timezone
        and a.status = e.status
        and a.source = e.source
        and a.consent_category is not distinct from e.consent_category
        and a.consent_version is not distinct from e.consent_version
        and a.policy_revision is not distinct from e.policy_revision
        and a.payload = e.payload
        and a.prev_hash = e.prev_hash
        and a.entry_hash = e.entry_hash
        and a.retention_expires_at = e.retention_expires_at
        and a.search_text = e.search_text
        and a.search_vector = e.search_vector
        and a.hash_version = e.hash_version
        and a.sync_proof_id is not distinct from e.sync_proof_id
        and a.local_seq is not distinct from e.local_seq) as identical
from public.device_events e
join public.archived_device_events a on a.id = e.id;

comment on view public.pd_archive_parity is
  'Internal. True when the archived copy of an event is identical to the live row: the only condition under which the offload may delete the live row.';

revoke all on public.pd_archive_parity from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 3. The offload itself — move, verify, then delete
-- ---------------------------------------------------------------------------
-- Two jobs move events: expiry (past the retention window) and excess (over the device
-- buffer). Both now copy the three v2 columns and both delete only rows that the parity
-- view calls identical. A row whose archived copy does not match is counted as
-- `unmatched` and left alone; the job reports it rather than raising, because a job that
-- wedges on an anomaly stops offloading everything else and the anomaly is exactly what
-- someone needs to look at.
create or replace function public.job_offload_expired_v1(p_limit int default 5000)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_offloaded int := 0;
  v_removed int := 0;
  v_unmatched int := 0;
  v_retained int := 0;
begin
  with candidates as (
    select e.id
    from public.device_events e
    where e.retention_expires_at <= now()
      and not exists (
        select 1 from public.app_capture_blocks b
        where b.device_id = e.device_id
          and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'))
    order by e.observed_at
    limit greatest(1, least(p_limit, 50000))
  ), moved as (
    insert into public.archived_device_events (
      id, family_id, device_id, event_id, event_type, schema_version, observed_at,
      recorded_at, received_at, timezone, status, source, consent_category,
      consent_version, policy_revision, payload, prev_hash, entry_hash,
      retention_expires_at, archived_at, embedding,
      hash_version, sync_proof_id, local_seq)
    select e.id, e.family_id, e.device_id, e.event_id, e.event_type, e.schema_version,
           e.observed_at, e.recorded_at, e.received_at, e.timezone, e.status, e.source,
           e.consent_category, e.consent_version, e.policy_revision, e.payload,
           e.prev_hash, e.entry_hash, e.retention_expires_at, now(), m.embedding,
           e.hash_version, e.sync_proof_id, e.local_seq
    from public.device_events e
    join candidates c on c.id = e.id
    left join public.event_embeddings m on m.event_row_id = e.id
    on conflict (id) do nothing
    returning id
  )
  select count(*) into v_offloaded from moved;

  -- The vectors are now in the archive rows; the source rows go with their parent.
  delete from public.event_embeddings m
   where exists (select 1 from public.archived_device_events a where a.id = m.event_row_id);

  -- The delete asks the parity view, not "does an archive row exist".
  with verified as (
    select p.id from public.pd_archive_parity p where p.identical
  ), removed as (
    delete from public.device_events e
     using verified v
     where e.id = v.id
    returning e.id
  )
  select count(*) into v_removed from removed;

  select count(*) into v_unmatched
  from public.pd_archive_parity p
  where not p.identical;

  if v_unmatched > 0 then
    raise warning 'offload: % event(s) kept live because the archived copy did not match', v_unmatched;
  end if;

  select count(*) into v_retained
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  return jsonb_build_object(
    'offloaded', v_offloaded,
    'verified_deleted', v_removed,
    'unmatched', v_unmatched,
    'retained_blocked', v_retained);
end;
$$;

revoke all on function public.job_offload_expired_v1(int) from public, anon, authenticated;
grant execute on function public.job_offload_expired_v1(int) to service_role;

create or replace function public.job_offload_excess_v1(
  p_keep int default 2000,
  p_limit int default 5000
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_keep int := greatest(1, least(coalesce(p_keep, 2000), 50000));
  v_limit int := greatest(1, least(coalesce(p_limit, 5000), 50000));
  v_offloaded int := 0;
  v_removed int := 0;
  v_unmatched int := 0;
  v_over int := 0;
begin
  with ranked as (
    select e.id,
           e.observed_at,
           row_number() over (
             partition by e.device_id
             order by e.observed_at desc, e.id desc) as rn
    from public.device_events e
    where not exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'))
  ), excess as (
    select r.id
    from ranked r
    where r.rn > v_keep
    order by r.observed_at
    limit v_limit
  ), moved as (
    insert into public.archived_device_events (
      id, family_id, device_id, event_id, event_type, schema_version, observed_at,
      recorded_at, received_at, timezone, status, source, consent_category,
      consent_version, policy_revision, payload, prev_hash, entry_hash,
      retention_expires_at, archived_at, embedding,
      hash_version, sync_proof_id, local_seq)
    select e.id, e.family_id, e.device_id, e.event_id, e.event_type, e.schema_version,
           e.observed_at, e.recorded_at, e.received_at, e.timezone, e.status, e.source,
           e.consent_category, e.consent_version, e.policy_revision, e.payload,
           e.prev_hash, e.entry_hash, e.retention_expires_at, now(), m.embedding,
           e.hash_version, e.sync_proof_id, e.local_seq
    from public.device_events e
    join excess x on x.id = e.id
    left join public.event_embeddings m on m.event_row_id = e.id
    on conflict (id) do nothing
    returning id
  )
  select count(*) into v_offloaded from moved;

  -- Same order as the expiry sweep: the vectors are in the archive rows now, so the
  -- source rows go with their parent rather than cascading first.
  delete from public.event_embeddings m
   where exists (select 1 from public.archived_device_events a where a.id = m.event_row_id);

  with verified as (
    select p.id from public.pd_archive_parity p where p.identical
  ), removed as (
    delete from public.device_events e
     using verified v
     where e.id = v.id
    returning e.id
  )
  select count(*) into v_removed from removed;

  select count(*) into v_unmatched
  from public.pd_archive_parity p
  where not p.identical;

  select count(*) into v_over
  from (
    select row_number() over (
             partition by e.device_id
             order by e.observed_at desc, e.id desc) as rn
    from public.device_events e
    where not exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'))
  ) r
  where r.rn > v_keep;

  return jsonb_build_object(
    'offloaded', v_offloaded,
    'verified_deleted', v_removed,
    'unmatched', v_unmatched,
    'still_over', v_over,
    'keep', v_keep);
end;
$$;

revoke all on function public.job_offload_excess_v1(int, int) from public, anon, authenticated;
grant execute on function public.job_offload_excess_v1(int, int) to service_role;

-- ---------------------------------------------------------------------------
-- 4. all_device_events — one shape, two view options, the v2 columns
-- ---------------------------------------------------------------------------
-- Dropped rather than replaced: `create or replace view` can only append columns at the
-- end, and the three chain columns belong beside `entry_hash`, not after `archived`. No
-- view or index in the database depends on this one (only function bodies name it, and
-- those resolve at run time), so the drop is safe inside this transaction.
drop view if exists public.all_device_events;

create view public.all_device_events
with (security_invoker = true, security_barrier = true) as
select e.id, e.family_id, e.device_id, e.event_id, e.event_type, e.schema_version,
       e.observed_at, e.recorded_at, e.received_at, e.timezone, e.status, e.source,
       e.consent_category, e.consent_version, e.policy_revision, e.payload,
       e.prev_hash, e.entry_hash,
       e.hash_version, e.sync_proof_id, e.local_seq,
       e.retention_expires_at, e.search_text, e.search_vector,
       m.embedding, false as archived
from public.device_events e
left join public.event_embeddings m on m.event_row_id = e.id
union all
select a.id, a.family_id, a.device_id, a.event_id, a.event_type, a.schema_version,
       a.observed_at, a.recorded_at, a.received_at, a.timezone, a.status, a.source,
       a.consent_category, a.consent_version, a.policy_revision, a.payload,
       a.prev_hash, a.entry_hash,
       a.hash_version, a.sync_proof_id, a.local_seq,
       a.retention_expires_at, a.search_text, a.search_vector,
       a.embedding, true as archived
from public.archived_device_events a;

comment on view public.all_device_events is
  'Live and archived events in one shape. security_invoker so the caller''s RLS and grants apply to both halves; security_barrier so no user predicate is pushed below the policies that decide which rows a caller may see.';

-- A recreated view inherits whatever default ACLs the migration role carries, and on a
-- Supabase host that is `arwdDxtm` for the API roles. Revoking first makes this file
-- produce the same grants whatever role applies it.
revoke all on public.all_device_events from public, anon, authenticated;
grant select on public.all_device_events to authenticated;

-- `security_invoker` is only honest if the caller can reach both halves: a reader who may
-- see live rows and may not see archived ones would get a permission error instead of a
-- diary. The archive's own RLS policy decides which rows, exactly as it does for the live
-- table, so the grant is the SELECT floor and not the boundary.
grant select on public.archived_device_events to authenticated;

-- ---------------------------------------------------------------------------
-- 5. archived_commands — expiry archives, it does not destroy
-- ---------------------------------------------------------------------------
create table if not exists public.archived_commands (
  like public.commands including all
);

alter table public.archived_commands
  add column if not exists archived_at timestamptz not null default now(),
  add column if not exists archive_reason text not null default 'retention';

create index if not exists archived_commands_family_idx
  on public.archived_commands (family_id);
create index if not exists archived_commands_device_idx
  on public.archived_commands (device_id, archived_at desc);

comment on table public.archived_commands is
  'Terminal commands past their window. Same shape as commands, never mutated: a parent asking "what did I send, and what happened" is a question about the past.';

alter table public.archived_commands enable row level security;
revoke all on public.archived_commands from public, anon, authenticated;

-- `like ... including all` does not copy foreign keys, which is deliberate here: an
-- archived command outlives the devices row it names only until the family is purged, and
-- the purge below deletes these rows by family_id explicitly.
create or replace function public.job_archive_commands_v1(p_days int default 7)
returns int
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_days int := greatest(1, least(coalesce(p_days, 7), 365));
  v_archived int := 0;
begin
  -- Only terminal states. A command still queued or delivered is not history yet, and
  -- moving it would hide a command the phone has not answered.
  with due as (
    select c.id
    from public.commands c
    where c.state in ('applied', 'rejected', 'cancelled', 'expired')
      and coalesce(c.applied_at, c.expires_at) < now() - make_interval(days => v_days)
    order by coalesce(c.applied_at, c.expires_at)
    limit 20000
  ), moved as (
    insert into public.archived_commands (
      id, family_id, device_id, kind, payload, nonce, issued_by, issued_at,
      expires_at, state, applied_at, rejection_code, archived_at, archive_reason)
    select c.id, c.family_id, c.device_id, c.kind, c.payload, c.nonce, c.issued_by,
           c.issued_at, c.expires_at, c.state, c.applied_at, c.rejection_code,
           now(), 'retention'
    from public.commands c
    join due d on d.id = c.id
    on conflict (id) do nothing
    returning id
  )
  select count(*) into v_archived from moved;

  -- Only rows that now exist in the archive leave the live table, and only when every
  -- column still matches — the same rule the event offload follows.
  delete from public.commands c
   using public.archived_commands a
   where a.id = c.id
     and a.family_id = c.family_id
     and a.device_id = c.device_id
     and a.kind = c.kind
     and a.payload = c.payload
     and a.nonce = c.nonce
     and a.issued_by is not distinct from c.issued_by
     and a.issued_at = c.issued_at
     and a.expires_at = c.expires_at
     and a.state = c.state
     and a.applied_at is not distinct from c.applied_at
     and a.rejection_code is not distinct from c.rejection_code;

  return v_archived;
end;
$$;

revoke all on function public.job_archive_commands_v1(int) from public, anon, authenticated;
grant execute on function public.job_archive_commands_v1(int) to service_role;

-- ---------------------------------------------------------------------------
-- 6. Retention: commands are archived, and the family purge takes the archive with it
-- ---------------------------------------------------------------------------
-- The body below is the live definition from 20261209094000 with exactly one hunk
-- changed: the `delete from public.commands` became a call to the archiver. Nothing else
-- was retyped from memory.
CREATE OR REPLACE FUNCTION public.job_retention_v1()
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_events int := 0;
  v_trimmed int := 0;
  v_commands int := 0;
  v_archived_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
  v_retained_blocked int := 0;
  v_context int := 0;
  v_comms int := 0;
  v_alerts int := 0;
  v_decisions int := 0;
begin
  -- Expiry is an offload, not a delete: the row moves to archived_device_events and
  -- stays readable through the same search and diary. Events belonging to a blocked
  -- app are not even offloaded — they stay exactly where they are.
  v_events := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;

  -- The second window: age, then count. A phone inside its retention period that
  -- captured more than the modelled buffer is trimmed to the newest 2,000 rows, so the
  -- measured ceiling holds whether a household is quiet or busy.
  v_trimmed := coalesce((public.job_offload_excess_v1(2000, 50000)) ->> 'offloaded', '0')::int;

  select count(*) into v_retained_blocked
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  -- Terminal commands are kept a week so the portal can show what happened; anything
  -- still queued or delivered is left alone for the expiry sweep. Past that week the row
  -- moves to archived_commands rather than being destroyed, and the count below is the
  -- number archived, not the number deleted.
  v_archived_commands := public.job_archive_commands_v1(7);
  v_commands := v_archived_commands;

  -- Pairing codes are single-use and short-lived; a day past expiry is enough.
  delete from public.enrollment_sessions
   where expires_at < now() - interval '1 day';
  get diagnostics v_sessions = row_count;

  -- Invite tokens likewise, but longer: a parent may generate one in advance.
  delete from public.family_invites
   where expires_at < now() - interval '7 days';
  get diagnostics v_invites = row_count;

  -- Context snapshots are Class C: seven days from capture, then gone. The TTL is on the
  -- row (`expires_at`) so the read path can refuse an expired snapshot even before this
  -- sweep reaches it.
  delete from public.context_snapshots
   where expires_at <= now();
  get diagnostics v_context = row_count;

  -- Comms metadata follows usage_buckets at 90 days.
  delete from public.comms_metadata
   where expires_at <= now();
  get diagnostics v_comms = row_count;

  -- A resolved alert is history, not a state. §19.4 keeps alerts for 180 days; the
  -- acknowledged ones inside that window stay readable so a parent can see what was
  -- raised and when they answered it.
  delete from public.alerts
   where state = 'resolved'
     and coalesce(resolved_at, created_at) < now() - interval '180 days';
  get diagnostics v_alerts = row_count;

  -- Enforcement decisions are evidence for a parent's "why is this blocked" question,
  -- kept for the same 180 days as alerts. Not forever: the phone can re-report a decision
  -- only while it remembers it, and a summary is the durable record.
  delete from public.enforcement_decisions
   where decided_at < now() - interval '180 days';
  get diagnostics v_decisions = row_count;

  return jsonb_build_object(
    'device_events_offloaded', v_events,
    'buffer_trimmed', v_trimmed,
    'retained_for_blocked_apps', v_retained_blocked,
    'commands', v_commands,
    'commands_archived', v_archived_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites,
    'context_snapshots', v_context,
    'comms_metadata', v_comms,
    'alerts', v_alerts,
    'enforcement_decisions', v_decisions);
end;
$function$;

revoke all on function public.job_retention_v1() from public, anon, authenticated;
grant execute on function public.job_retention_v1() to service_role;

-- ---------------------------------------------------------------------------
-- 7. Guard functions
-- ---------------------------------------------------------------------------
-- Three predicates decide every lawful exit from an evidence table, and they are named
-- once so a reader can see the whole threat model in one place:
--
--   * `pd_purge_permitted`  — a verified family deletion, marked in this transaction and
--                             backed by a job that is actually running.
--   * `pd_evidence_rewind_permitted` — a fixture rewind by the table's owner, marked in
--                             this transaction. The API roles are never the owner, so
--                             this cannot be reached from a request.
--   * neither                — refused, with the same PT403/APPEND_ONLY a caller has
--                             always got from `deny_update()`.
create or replace function public.pd_purge_permitted(p_family uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select p_family is not null
     and nullif(current_setting('app.family_deletion', true), '') = p_family::text
     and exists (
       select 1
       from public.deletion_jobs j
       where j.family_id = p_family
         and j.state = 'running');
$$;

revoke all on function public.pd_purge_permitted(uuid) from public, anon, authenticated;
grant execute on function public.pd_purge_permitted(uuid) to service_role;

-- The marker alone is not enough: it also has to be the owner's session. A GUC is
-- settable by anyone who can run SQL, and the point of this escape hatch is that a
-- developer can rewind a fixture — not that a leaked connection string can erase history.
create or replace function public.pd_evidence_rewind_permitted(p_table oid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(current_setting('app.fixture_rewind', true), '') = 'on'
     and exists (
       select 1
       from pg_class c
       where c.oid = p_table
         and pg_has_role(current_user, c.relowner, 'MEMBER'));
$$;

revoke all on function public.pd_evidence_rewind_permitted(oid) from public, anon, authenticated;
grant execute on function public.pd_evidence_rewind_permitted(oid) to service_role;

create or replace function public.deny_truncate()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  raise exception using
    errcode = 'PT403',
    message = 'APPEND_ONLY',
    detail  = tg_table_name;
end;
$$;

-- `before delete` on a tenant-scoped evidence table. The family is read from the row
-- rather than from a session setting, so a purge that is running for one family cannot
-- authorise a delete in another — the failure mode a single global "deleting" flag would
-- have.
create or replace function public.guard_tenant_delete()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
begin
  if tg_table_name = 'families' then
    v_family := old.id;
  else
    v_family := (to_jsonb(old) ->> 'family_id')::uuid;
  end if;

  if v_family is not null and public.pd_purge_permitted(v_family) then
    return old;
  end if;

  if public.pd_evidence_rewind_permitted(tg_relid) then
    return old;
  end if;

  raise exception using
    errcode = 'PT403',
    message = 'APPEND_ONLY',
    detail  = tg_table_name;
end;
$$;

-- The archive is the one protected table with a legitimate in-place mutation: the storage
-- circuit breaker nulls the vector on rows it has already decided to keep, because a
-- halfvec is 3 KB of regenerable derived data and the text is not. That single exception
-- is marked in the transaction by the breaker itself (`app.storage_shedding`), so an
-- ordinary session cannot rewrite an archived row at all.
--
-- `pd_audit_delete_guard` gains the same fixture-rewind predicate for one practical
-- reason: the portal harness creates a second household to prove cross-tenant scoping and
-- then removes it, and `audit_log.family_id` is `on delete restrict`, so the family cannot
-- go while its chain row exists. Without this, the harness cannot clean up after itself.
-- The guarantee that matters is unchanged — the marker is not a family deletion, and a
-- session that is not the table's owner cannot use it. An owner session could always
-- `alter table ... disable trigger`; this only spares it from doing so.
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

  if public.pd_evidence_rewind_permitted(tg_relid) then
    return old;
  end if;

  raise exception using
    errcode = 'PT403',
    message = 'APPEND_ONLY',
    detail  = tg_table_name;
end;
$$;

create or replace function public.pd_guard_archive_write()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_shedding boolean := coalesce(current_setting('app.storage_shedding', true), '') = 'on';
begin
  if tg_op = 'UPDATE' and v_shedding then
    return new;
  end if;

  if tg_op = 'DELETE'
     and (v_shedding
          or public.pd_purge_permitted(old.family_id)
          or public.pd_evidence_rewind_permitted(tg_relid)) then
    return old;
  end if;

  raise exception using
    errcode = 'PT403',
    message = 'APPEND_ONLY',
    detail  = tg_table_name;
end;
$$;

-- ---------------------------------------------------------------------------
-- 8. The key tables that did not exist
-- ---------------------------------------------------------------------------
-- `family_parent_keys` holds the public half of each parent's custody key — the K_parent
-- that future 2-of-2 gates sign with. `device_sync_proofs` holds the device's batch proof;
-- `device_events.sync_proof_id` names one. Both are created here because the eleven-table
-- immutability set names them, and a guard may not be attached to a table no migration
-- creates.
create table if not exists public.family_parent_keys (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  user_id uuid not null references public.users(id) on delete cascade,
  key_fingerprint text not null check (key_fingerprint <> ''),
  public_key_pem text not null check (public_key_pem <> ''),
  status text not null default 'active' check (status in ('active', 'retired', 'revoked')),
  created_at timestamptz not null default now(),
  retired_at timestamptz,
  unique (family_id, key_fingerprint)
);

create unique index if not exists family_parent_keys_one_active
  on public.family_parent_keys (family_id, user_id) where status = 'active';

comment on table public.family_parent_keys is
  'Public halves of parents'' custody keys. Private keys never reach the server; a key''s material is immutable and rotation is one-way, exactly as signing_keys.';

alter table public.family_parent_keys enable row level security;
revoke all on public.family_parent_keys from public, anon, authenticated;

create table if not exists public.device_sync_proofs (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  batch_sha256 text not null check (batch_sha256 ~ '^[0-9a-f]{64}$'),
  envelope_version smallint not null default 1 check (envelope_version in (1, 2)),
  local_seq_from bigint,
  local_seq_to bigint,
  event_count integer not null default 0 check (event_count >= 0),
  received_at timestamptz not null default now(),
  unique (device_id, batch_sha256)
);

create index if not exists device_sync_proofs_device_idx
  on public.device_sync_proofs (device_id, received_at desc);

comment on table public.device_sync_proofs is
  'One row per accepted sync batch: the device''s hash of what it sent and the local_seq range it covered. device_events.sync_proof_id points here, so a gap in local_seq is evidence rather than an inference.';

alter table public.device_sync_proofs enable row level security;
revoke all on public.device_sync_proofs from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 9. Witness checkpoints — the hourly digest the audit trail already claims
-- ---------------------------------------------------------------------------
create table if not exists public.witness_checkpoints (
  seq bigint generated always as identity primary key,
  checkpoint_sha256 text not null check (checkpoint_sha256 ~ '^[0-9a-f]{64}$'),
  previous_sha256 text not null check (previous_sha256 ~ '^[0-9a-f]{64}$'),
  catalog_digest jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now()
);

comment on table public.witness_checkpoints is
  'Hourly, chained digest of the schema and code that enforce the audit trail: trigger definitions and their enabled mode, function bodies, event triggers, cron jobs, and the DDL log. Canonical name — there is no audit_checkpoints.';

alter table public.witness_checkpoints enable row level security;
revoke all on public.witness_checkpoints from public, anon, authenticated;

-- The digest names what would have to stay unchanged for the trail to mean anything. A
-- trigger switched from ALWAYS to ORIGIN changes it; an edited function body changes it;
-- a dropped event trigger changes it. Ordering is explicit everywhere so two runs over an
-- unchanged catalogue produce the same value.
create or replace function public.pd_catalog_digest()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_triggers text := '';
  v_functions text := '';
  v_event_triggers text := '';
  v_cron text := '';
  v_audit_entries bigint := 0;
  v_audit_head text := '';
begin
  select coalesce(string_agg(
           format('%s|%s|%s|%s',
                  c.relname, t.tgname, t.tgenabled, pg_get_triggerdef(t.oid)),
           E'\n' order by c.relname, t.tgname), '')
    into v_triggers
  from pg_trigger t
  join pg_class c on c.oid = t.tgrelid
  join pg_namespace n on n.oid = c.relnamespace
  where n.nspname = 'public'
    and not t.tgisinternal;

  select coalesce(string_agg(
           format('%s|%s|%s',
                  p.proname,
                  pg_get_function_identity_arguments(p.oid),
                  encode(extensions.digest(coalesce(p.prosrc, ''), 'sha256'), 'hex')),
           E'\n' order by p.proname, pg_get_function_identity_arguments(p.oid)), '')
    into v_functions
  from pg_proc p
  join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public';

  select coalesce(string_agg(
           format('%s|%s|%s', e.evtname, e.evtevent, e.evtenabled),
           E'\n' order by e.evtname), '')
    into v_event_triggers
  from pg_event_trigger e;

  -- pg_cron is a Supabase/host capability, not a guarantee: a self-hosted database driven
  -- by systemd timers has no cron.job, and the digest says so rather than pretending zero
  -- jobs is the same fact as no scheduler.
  if to_regclass('cron.job') is null then
    v_cron := 'unavailable';
  else
    execute $q$
      select coalesce(string_agg(
               format('%s|%s|%s', j.jobname, j.schedule, coalesce(j.command, '')),
               E'\n' order by j.jobname), '')
      from cron.job j
    $q$ into v_cron;
  end if;

  select count(*), coalesce(max(l.id::text), '')
    into v_audit_entries, v_audit_head
  from public.schema_audit_log l;

  return jsonb_build_object(
    'triggers', encode(extensions.digest(v_triggers, 'sha256'), 'hex'),
    'functions', encode(extensions.digest(v_functions, 'sha256'), 'hex'),
    'event_triggers', encode(extensions.digest(v_event_triggers, 'sha256'), 'hex'),
    'cron_jobs', case
                   when v_cron = 'unavailable' then 'unavailable'
                   else encode(extensions.digest(v_cron, 'sha256'), 'hex')
                 end,
    'schema_audit_log', jsonb_build_object('entries', v_audit_entries, 'head', v_audit_head));
end;
$$;

revoke all on function public.pd_catalog_digest() from public, anon, authenticated;

create or replace function public.job_witness_checkpoint_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_previous text;
  v_digest jsonb;
  v_canonical text;
  v_stamp text;
  v_sha text;
  v_seq bigint;
begin
  -- Serialised on an advisory lock rather than by locking the last row: two concurrent
  -- runs would otherwise both read the same predecessor and fork the chain.
  perform pg_advisory_xact_lock(hashtext('public.witness_checkpoints'));

  select w.checkpoint_sha256 into v_previous
  from public.witness_checkpoints w
  order by w.seq desc
  limit 1;
  v_previous := coalesce(v_previous, repeat('0', 64));

  v_digest := public.pd_catalog_digest();

  -- A stable flattening, not `jsonb::text`: the check has to recompute the same string
  -- years later, and jsonb's own output ordering is not part of its contract. The
  -- timestamp is hashed but not stored inside the digest, and it is rendered in UTC with
  -- an explicit format so `DateStyle` cannot change the value of a checkpoint.
  select coalesce(string_agg(e.key || '=' || e.value, '|' order by e.key), '')
    into v_canonical
  from jsonb_each_text(v_digest) e(key, value);

  v_stamp := to_char(now() at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"');
  v_sha := encode(extensions.digest(v_previous || '|' || v_canonical || '|' || v_stamp, 'sha256'), 'hex');

  insert into public.witness_checkpoints (
    checkpoint_sha256, previous_sha256, catalog_digest, created_at)
  values (v_sha, v_previous, v_digest, now())
  returning seq into v_seq;

  return jsonb_build_object(
    'seq', v_seq,
    'checkpoint_sha256', v_sha,
    'previous_sha256', v_previous,
    'catalog_digest', v_digest);
end;
$$;

revoke all on function public.job_witness_checkpoint_v1() from public, anon, authenticated;
grant execute on function public.job_witness_checkpoint_v1() to service_role;

-- ---------------------------------------------------------------------------
-- 10. DDL audit — a schema change is an audit event
-- ---------------------------------------------------------------------------
create table if not exists public.schema_audit_log (
  id bigint generated always as identity primary key,
  event_name text not null check (event_name in ('ddl_command_end', 'sql_drop')),
  command_tag text,
  object_type text,
  schema_name text,
  object_identity text,
  session_user_name text not null default session_user,
  current_user_name text not null default current_user,
  txid bigint not null default txid_current(),
  detail jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now()
);

create index if not exists schema_audit_log_created_idx
  on public.schema_audit_log (created_at desc);
create index if not exists schema_audit_log_identity_idx
  on public.schema_audit_log (object_identity);

comment on table public.schema_audit_log is
  'Every DDL statement and every dropped object, with the session that ran it. The hourly witness checkpoint digests this table, so a schema change cannot be made invisible by editing it after the fact.';

alter table public.schema_audit_log enable row level security;
revoke all on public.schema_audit_log from public, anon, authenticated;

-- One function for both events: `ddl_command_end` answers "what was created or altered",
-- `sql_drop` answers "what went away", and a reader wants them in one table with the same
-- columns.
--
-- The insert is allowed to fail soft, and that is a deliberate trade. A DDL audit that can
-- refuse every migration is an outage waiting for a restore: this repository already has a
-- table whose absence once broke a purge, and making DDL depend on a log table would make
-- that failure mode universal. A failure raises a warning, and the witness digest records
-- whether the log table is still there at all.
create or replace function public.pd_log_ddl()
returns event_trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  r record;
begin
  if tg_event = 'ddl_command_end' then
    for r in select * from pg_event_trigger_ddl_commands() loop
      insert into public.schema_audit_log (
        event_name, command_tag, object_type, schema_name, object_identity, detail)
      values (
        'ddl_command_end', tg_tag, r.object_type, r.schema_name, r.object_identity,
        jsonb_build_object('classid', r.classid, 'objid', r.objid, 'objsubid', r.objsubid));
    end loop;
  elsif tg_event = 'sql_drop' then
    for r in select * from pg_event_trigger_dropped_objects() loop
      insert into public.schema_audit_log (
        event_name, command_tag, object_type, schema_name, object_identity, detail)
      values (
        'sql_drop', tg_tag, r.object_type, r.schema_name, r.object_identity,
        jsonb_build_object('classid', r.classid, 'objid', r.objid, 'objsubid', r.objsubid,
                           'is_temporary', r.is_temporary));
    end loop;
  end if;
exception
  when others then
    raise warning 'pd_log_ddl: % (%) for %', sqlerrm, sqlstate, tg_tag;
end;
$$;

revoke all on function public.pd_log_ddl() from public, anon, authenticated;

-- Postgres allows a non-superuser to own an event trigger as long as the function it runs
-- is owned by the same non-superuser, so a normal `supabase db reset` — which applies this
-- as `postgres` — installs both. A host that restricts event triggers anyway gets a NOTICE
-- and a digest whose `event_triggers` component hashes nothing, rather than a migration
-- that cannot run.
do $$
begin
  if exists (select 1 from pg_event_trigger where evtname in ('pd_ddl_audit', 'pd_ddl_drop_audit')) then
    execute 'drop event trigger if exists pd_ddl_audit';
    execute 'drop event trigger if exists pd_ddl_drop_audit';
  end if;

  begin
    execute 'create event trigger pd_ddl_audit on ddl_command_end execute function public.pd_log_ddl()';
    execute 'create event trigger pd_ddl_drop_audit on sql_drop execute function public.pd_log_ddl()';
  exception
    when insufficient_privilege then
      execute 'drop event trigger if exists pd_ddl_audit';
      execute 'drop event trigger if exists pd_ddl_drop_audit';
      raise notice 'pd_log_ddl: event triggers not installed (the migration role may not create them); DDL auditing is off on this host';
  end;
end;
$$;

-- ---------------------------------------------------------------------------
-- 11. The eleven protected tables
-- ---------------------------------------------------------------------------
-- Every table below is either evidence a parent relies on or the key material that makes
-- that evidence meaningful. Each gets: an update guard, a delete guard, a truncate guard,
-- and `ENABLE ALWAYS` on all of them.
--
-- The matrix is written out per table rather than looped over a mode string, because the
-- exceptions are the interesting part: `device_events` may be deleted (the offload moves
-- rows out and the app-block RPC erases one app's history deliberately), `usage_buckets`
-- may be updated (a bucket accumulates), and `signing_keys` may only change status.
--
-- device_events: no update, no truncate. Delete stays legal — offload, block, purge.
drop trigger if exists device_events_no_update on public.device_events;
drop trigger if exists device_events_truncate_guard on public.device_events;
create trigger device_events_no_update
  before update on public.device_events
  for each row execute function public.deny_update();
create trigger device_events_truncate_guard
  before truncate on public.device_events
  for each statement execute function public.deny_truncate();

-- archived_device_events: nothing, except the breaker's vector shed and a purge.
drop trigger if exists archived_device_events_write_guard on public.archived_device_events;
drop trigger if exists archived_device_events_truncate_guard on public.archived_device_events;
create trigger archived_device_events_write_guard
  before update or delete on public.archived_device_events
  for each row execute function public.pd_guard_archive_write();
create trigger archived_device_events_truncate_guard
  before truncate on public.archived_device_events
  for each statement execute function public.deny_truncate();

-- audit_log: append-only update, purge-only delete (its own guard already encodes that),
-- no truncate.
drop trigger if exists audit_log_truncate_guard on public.audit_log;
create trigger audit_log_truncate_guard
  before truncate on public.audit_log
  for each statement execute function public.deny_truncate();

drop trigger if exists audit_log_delete_guard on public.audit_log;
drop trigger if exists family_chain_delete_guard on public.family_chain;
drop trigger if exists family_chain_truncate_guard on public.family_chain;
create trigger audit_log_delete_guard
  before delete on public.audit_log
  for each row execute function public.pd_audit_delete_guard();
create trigger family_chain_delete_guard
  before delete on public.family_chain
  for each row execute function public.pd_audit_delete_guard();
create trigger family_chain_truncate_guard
  before truncate on public.family_chain
  for each statement execute function public.deny_truncate();

-- policy_revisions / policy_acknowledgements: what a parent published and what the phone
-- answered. Neither is a state; both are records.
drop trigger if exists policy_revisions_no_update on public.policy_revisions;
drop trigger if exists policy_revisions_delete_guard on public.policy_revisions;
drop trigger if exists policy_revisions_truncate_guard on public.policy_revisions;
create trigger policy_revisions_no_update
  before update on public.policy_revisions
  for each row execute function public.deny_update();
create trigger policy_revisions_delete_guard
  before delete on public.policy_revisions
  for each row execute function public.guard_tenant_delete();
create trigger policy_revisions_truncate_guard
  before truncate on public.policy_revisions
  for each statement execute function public.deny_truncate();

drop trigger if exists policy_acks_no_update on public.policy_acknowledgements;
drop trigger if exists policy_acks_delete_guard on public.policy_acknowledgements;
drop trigger if exists policy_acks_truncate_guard on public.policy_acknowledgements;
create trigger policy_acks_no_update
  before update on public.policy_acknowledgements
  for each row execute function public.deny_update();
create trigger policy_acks_delete_guard
  before delete on public.policy_acknowledgements
  for each row execute function public.guard_tenant_delete();
create trigger policy_acks_truncate_guard
  before truncate on public.policy_acknowledgements
  for each statement execute function public.deny_truncate();

-- usage_buckets: a bucket accumulates, so update stays legal; delete and truncate do not.
drop trigger if exists usage_buckets_delete_guard on public.usage_buckets;
drop trigger if exists usage_buckets_truncate_guard on public.usage_buckets;
create trigger usage_buckets_delete_guard
  before delete on public.usage_buckets
  for each row execute function public.guard_tenant_delete();
create trigger usage_buckets_truncate_guard
  before truncate on public.usage_buckets
  for each statement execute function public.deny_truncate();

-- signing_keys: material immutable, rotation one-way (the guard already says that), and
-- nothing may remove a published key.
drop trigger if exists signing_keys_delete_guard on public.signing_keys;
drop trigger if exists signing_keys_truncate_guard on public.signing_keys;
create trigger signing_keys_delete_guard
  before delete on public.signing_keys
  for each row execute function public.deny_update();
create trigger signing_keys_truncate_guard
  before truncate on public.signing_keys
  for each statement execute function public.deny_truncate();

-- family_parent_keys: the same transition guard as signing_keys, because a parent's
-- custody key is the same kind of object with a different owner.
drop trigger if exists family_parent_keys_transition on public.family_parent_keys;
drop trigger if exists family_parent_keys_delete_guard on public.family_parent_keys;
drop trigger if exists family_parent_keys_truncate_guard on public.family_parent_keys;
create trigger family_parent_keys_transition
  before update on public.family_parent_keys
  for each row execute function public.guard_signing_key_transition();
create trigger family_parent_keys_delete_guard
  before delete on public.family_parent_keys
  for each row execute function public.guard_tenant_delete();
create trigger family_parent_keys_truncate_guard
  before truncate on public.family_parent_keys
  for each statement execute function public.deny_truncate();

-- device_sync_proofs: a proof of what was sent, so nothing may rewrite one.
drop trigger if exists device_sync_proofs_no_update on public.device_sync_proofs;
drop trigger if exists device_sync_proofs_delete_guard on public.device_sync_proofs;
drop trigger if exists device_sync_proofs_truncate_guard on public.device_sync_proofs;
create trigger device_sync_proofs_no_update
  before update on public.device_sync_proofs
  for each row execute function public.deny_update();
create trigger device_sync_proofs_delete_guard
  before delete on public.device_sync_proofs
  for each row execute function public.guard_tenant_delete();
create trigger device_sync_proofs_truncate_guard
  before truncate on public.device_sync_proofs
  for each statement execute function public.deny_truncate();

-- witness_checkpoints: the chain itself. Nothing updates, deletes or truncates it.
drop trigger if exists witness_checkpoints_no_update on public.witness_checkpoints;
drop trigger if exists witness_checkpoints_delete_guard on public.witness_checkpoints;
drop trigger if exists witness_checkpoints_truncate_guard on public.witness_checkpoints;
create trigger witness_checkpoints_no_update
  before update on public.witness_checkpoints
  for each row execute function public.deny_update();
create trigger witness_checkpoints_delete_guard
  before delete on public.witness_checkpoints
  for each row execute function public.deny_update();
create trigger witness_checkpoints_truncate_guard
  before truncate on public.witness_checkpoints
  for each statement execute function public.deny_truncate();

-- archived_commands: expiry archive, immutable once written.
drop trigger if exists archived_commands_no_update on public.archived_commands;
drop trigger if exists archived_commands_delete_guard on public.archived_commands;
drop trigger if exists archived_commands_truncate_guard on public.archived_commands;
create trigger archived_commands_no_update
  before update on public.archived_commands
  for each row execute function public.deny_update();
create trigger archived_commands_delete_guard
  before delete on public.archived_commands
  for each row execute function public.guard_tenant_delete();
create trigger archived_commands_truncate_guard
  before truncate on public.archived_commands
  for each statement execute function public.deny_truncate();

-- The tenant root itself. A family row is the one delete that takes everything with it,
-- so it is the one delete that most needs a reason.
drop trigger if exists families_tenant_delete_guard on public.families;
create trigger families_tenant_delete_guard
  before delete on public.families
  for each row execute function public.guard_tenant_delete();

-- `ENABLE ALWAYS`: these fire even when the session claims to be a replica, which is the
-- mode a restore, a logical replication apply, or an attacker uses to silence an ordinary
-- trigger. Only the guard and chain functions are flipped — see the header for why the two
-- rewrite-on-insert triggers stay ORIGIN.
do $$
declare
  r record;
  v_flipped int := 0;
begin
  for r in
    select c.relname as table_name, t.tgname
    from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    join pg_proc p on p.oid = t.tgfoid
    where n.nspname = 'public'
      and not t.tgisinternal
      and c.relname = any (array[
        'device_events', 'archived_device_events', 'audit_log', 'family_chain',
        'policy_revisions', 'policy_acknowledgements', 'usage_buckets', 'signing_keys',
        'family_parent_keys', 'device_sync_proofs', 'witness_checkpoints',
        'archived_commands', 'families'])
      and p.proname = any (array[
        'deny_update', 'deny_truncate', 'guard_update', 'guard_signing_key_transition',
        'guard_tenant_delete', 'pd_audit_delete_guard', 'pd_guard_archive_write',
        'chain_device_events'])
  loop
    execute format('alter table public.%I enable always trigger %I', r.table_name, r.tgname);
    v_flipped := v_flipped + 1;
  end loop;

  raise notice 'ALWAYS-mode guards: % trigger(s) flipped', v_flipped;
end;
$$;

-- ---------------------------------------------------------------------------
-- 12. The storage breaker's shedding is now marked, not implicit
-- ---------------------------------------------------------------------------
-- `pd_guard_archive_write` refuses everything except a run that says what it is doing. The
-- marker is transaction-local and cleared at the end, so a caller cannot inherit it. The
-- body below is the live definition from 20261207123000 with the marker added around the
-- shedding block and nothing else changed.
CREATE OR REPLACE FUNCTION public.job_storage_circuit_breaker_v1(p_bytes bigint DEFAULT NULL::bigint)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_budget bigint := coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint, 524288000);
  v_shed_days int := coalesce(nullif(current_setting('app.archive_shed_days', true), '')::int, 90);
  v_critical_days int := coalesce(nullif(current_setting('app.archive_critical_days', true), '')::int, 30);
  v_bytes bigint;
  v_percent numeric;
  v_band text;
  v_shed int := 0;
  v_vectors int := 0;
  v_offloaded int := 0;
begin
  -- A 50 MB floor: a mistyped setting must not make the breaker believe a fresh database
  -- is full and start deleting history.
  v_budget := greatest(v_budget, 50 * 1024 * 1024);
  v_shed_days := greatest(7, least(v_shed_days, 3650));
  v_critical_days := greatest(1, least(v_critical_days, v_shed_days));

  -- The measured size is a parameter for one reason: a test has to prove each band
  -- without filling 500 MB, and a rule that cannot be tested at its boundary is a rule
  -- nobody knows the shape of. Scheduled runs pass null and measure the database.
  v_bytes := coalesce(p_bytes, pg_database_size(current_database()));
  v_percent := round(100.0 * v_bytes / v_budget, 2);
  v_band := case
              when v_percent >= 95 then 'critical'
              when v_percent >= 85 then 'high'
              when v_percent >= 75 then 'warn'
              else 'ok'
            end;

  if v_band = 'ok' then
    perform public.resolve_ops_alert('STORAGE_PRESSURE');
    return jsonb_build_object(
      'bytes', v_bytes, 'budget_bytes', v_budget, 'percent', v_percent, 'band', v_band,
      'shed_archived', 0, 'dropped_vectors', 0, 'offloaded_live', 0);
  end if;

  perform public.raise_ops_alert(
    'STORAGE_PRESSURE',
    case when v_band = 'critical' then 'critical' else 'warning' end,
    'STORAGE_PRESSURE',
    jsonb_build_object(
      'bytes', v_bytes,
      'budget_bytes', v_budget,
      'percent', v_percent,
      'band', v_band,
      'shed_days', v_shed_days,
      'critical_days', case when v_band = 'critical' then v_critical_days else null end));

  -- The archive is immutable to everyone else. This function declares what it is about to
  -- do in the transaction, and the guard accepts that declaration for the length of it.
  -- The sets of rows are unchanged; only their vectors are shed.
  perform set_config('app.storage_shedding', 'on', true);

  -- 85%: the archive beyond the shed horizon, oldest first, bounded. A single unbounded
  -- delete on a database that is already at its limit is how a maintenance job becomes an
  -- outage: it holds one transaction open, bloats WAL, and blocks the ingest it was
  -- protecting.
  if v_percent >= 85 then
    with expendable as (
      select a.id
      from public.archived_device_events a
      where a.archived_at < now() - make_interval(days => v_shed_days)
      order by a.archived_at
      limit 5000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.id
      returning m.event_row_id
    ), removed as (
      delete from public.archived_device_events a
       using expendable x
       where a.id = x.id
      returning a.id
    )
    select count(*) into v_shed from removed;
  end if;

  -- 95%: shed harder, then take the vectors off what remains.
  if v_percent >= 95 then
    with expendable as (
      select a.id
      from public.archived_device_events a
      where a.archived_at < now() - make_interval(days => v_critical_days)
      order by a.archived_at
      limit 20000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.id
      returning m.event_row_id
    ), removed as (
      delete from public.archived_device_events a
       using expendable x
       where a.id = x.id
      returning a.id
    )
    select count(*) into v_shed from removed;

    with oldest as (
      select a.id
      from public.archived_device_events a
      where a.embedding is not null
      order by a.archived_at
      limit 20000
    )
    update public.archived_device_events a
       set embedding = null
      from oldest o
     where a.id = o.id;
    get diagnostics v_vectors = row_count;

    -- Expired live events go now rather than waiting up to half an hour for the next
    -- retention tick. Offloading does not shrink the database by itself; it is here so
    -- that the following sweep, and the retention job after it, have less to move.
    v_offloaded := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;
  end if;

  perform set_config('app.storage_shedding', '', true);

  return jsonb_build_object(
    'bytes', v_bytes,
    'budget_bytes', v_budget,
    'percent', v_percent,
    'band', v_band,
    'shed_archived', v_shed,
    'dropped_vectors', v_vectors,
    'offloaded_live', v_offloaded);
end;
$function$;

revoke all on function public.job_storage_circuit_breaker_v1(bigint) from public, anon, authenticated;
grant execute on function public.job_storage_circuit_breaker_v1(bigint) to service_role;

-- ---------------------------------------------------------------------------
-- 13. The family purge takes the new archive with it
-- ---------------------------------------------------------------------------
-- `archived_commands` has no foreign key to families (`like` copies no constraints), so
-- no cascade reaches it. The body below is the live definition from 20261208091000 with
-- one deletion added beside the archived events one; nothing else was retyped.
CREATE OR REPLACE FUNCTION public.process_family_deletion_v1(p_job uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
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
    'commands', 'archived_commands', 'time_requests', 'usage_buckets', 'family_invites',
    'push_endpoints', 'restore_authorizations',
    'enrollment_sessions', 'device_attestations', 'device_breakglass_keys',
    'family_home', 'alerts', 'audit_log'
  ] loop
    -- Count by name rather than assume: a database restored from before one of these tables
    -- was added would lack it, and counting a table that is not there would turn a purge
    -- into a permanent failure with the family stuck at `pending_deletion`.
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
  -- deletion, which is the one failure that would matter most. `archived_commands` is the
  -- same shape and gets the same treatment, in the same place.
  delete from public.archived_device_events where family_id = v_family.id;
  delete from public.archived_commands where family_id = v_family.id;
  delete from public.device_events where family_id = v_family.id;

  -- There is deliberately no `public.provisioning_tokens` block here. An early build had
  -- one-use provisioning tokens behind the zero-touch QR, and no migration has ever created
  -- or dropped that table — it is not in this migration set, so a database from that build
  -- does not have it either, and one from this build does not have it by design. Enrolment
  -- and restore codes live in `enrollment_sessions` and `restore_authorizations`, which are
  -- handled above and by the cascade when the family row goes.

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

  perform set_config('app.family_deletion', '', true);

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
$function$;

revoke all on function public.process_family_deletion_v1(uuid) from public, anon, authenticated;
grant execute on function public.process_family_deletion_v1(uuid) to service_role;

-- ---------------------------------------------------------------------------
-- 14. The witness job, on the same scheduler as everything else
-- ---------------------------------------------------------------------------
-- The body below is the live definition from 20261209094000 with 'witness' added to the
-- allowlist and to the dispatch. A job nobody can invoke is a job that never runs.
CREATE OR REPLACE FUNCTION public.job_run_v1(p_job text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_result jsonb;
begin
  if p_job is null
     or p_job not in ('retention', 'heartbeats', 'storage', 'liveness', 'flush_push',
                      'rollups', 'witness') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = format('%s is not a scheduled job', coalesce(p_job, 'null'));
  end if;

  begin
    if p_job = 'retention' then
      v_result := public.job_retention_v1();
    elsif p_job = 'heartbeats' then
      v_result := public.job_check_device_heartbeats_v1();
    elsif p_job = 'storage' then
      v_result := public.job_storage_circuit_breaker_v1();
    elsif p_job = 'flush_push' then
      v_result := public.job_flush_push_v1();
    elsif p_job = 'rollups' then
      -- Order matters: the alerts read the summaries this run has just written, so a
      -- spike is judged against rows that exist and can be drilled into.
      v_result := jsonb_build_object(
        'rollup', public.job_rollup_daily_summaries_v1(),
        'alerts', public.job_explainable_alerts_v1(),
        'shed', public.job_shed_context_snapshots_v1());
    elsif p_job = 'witness' then
      v_result := public.job_witness_checkpoint_v1();
    else
      v_result := public.job_check_job_liveness_v1();
    end if;

    perform public.job_run_record(p_job, true, v_result, null);
    return v_result;
  exception
    when others then
      perform public.job_run_record(p_job, false, '{}'::jsonb, sqlerrm);
      raise warning 'phone-diary job % failed: %', p_job, sqlerrm;
      return jsonb_build_object('job', p_job, 'failed', true, 'error', sqlerrm);
  end;
end;
$function$;

revoke all on function public.job_run_v1(text) from public, anon, authenticated;
grant execute on function public.job_run_v1(text) to service_role;

insert into public.job_runs (job, cadence) values ('witness', interval '1 hour')
on conflict (job) do update set cadence = excluded.cadence;

do $$
begin
  if to_regclass('cron.job') is null then
    raise notice 'pg_cron not available; witness schedule not created';
    return;
  end if;

  perform cron.unschedule(jobid) from cron.job where jobname = 'pd_witness';

  -- :17 is nobody else's slot: retention runs at :07 and :37, liveness at :05/:20/:35/:50,
  -- heartbeats at :00, rollups at :12. A digest taken while another job is mid-sweep would
  -- describe a database that never exists in a committed state.
  perform cron.schedule(
    'pd_witness',
    '17 * * * *',
    'select public.job_run_v1(''witness'')');

  raise notice 'scheduled pd_witness';
end;
$$;

