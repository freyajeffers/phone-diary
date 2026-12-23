-- Discontinuous device merge: the preflight and the stream after review.
--
-- 20261223120000 defined the merge. Reviewing it found six things it got wrong or left
-- unproven; this migration corrects them in the same objects rather than editing an applied
-- file.
--
-- 1. The preflight scanned the whole installation, not the two phones
-- -------------------------------------------------------------------
-- Its src/dst subqueries filtered events by `pd_resolve_device(e.device_id) = <id>`. That
-- predicate cannot use a device-id index: the planner has to run the resolver for every row
-- of every family's events before it can compare. The clusters are now resolved first, from
-- `devices` alone, and the events are joined against the resulting device-id sets, so the
-- scan is bounded by the two phones being merged.
--
-- 2. The offset was recorded for ranges that do not overlap
-- --------------------------------------------------------
-- It was `survivor_max - absorbed_min + 1` whenever `absorbed_min <= survivor_max`, so an
-- absorbed range entirely *below* the survivor's (1..4 against 10..20) got a positive offset
-- while `overlapping` was correctly false. The offset now uses the same two-sided predicate
-- as `overlapping`.
--
-- 3. A merge could exceed the resolution depth and silently drop history
-- ---------------------------------------------------------------------
-- `pd_resolve_device()` is bounded (16 hops), and every merge into a fresh survivor adds a
-- hop. A valid chain deeper than that stopped resolving at an intermediate tombstone, so
-- `pd_device_stream()` excluded the oldest device's events. The merge now refuses to make a
-- chain deeper than the resolver follows (PT409 MERGE_CHAIN_TOO_DEEP), so an accepted merge
-- always resolves completely. (`rpc_enroll_device_v1` can also attach an old row to a new
-- one; the refusal is checked against the source's own chain, which is the one this merge
-- extends.)
--
-- 4. `pd_device_stream()` was a member read, not a diary read
-- ----------------------------------------------------------
-- It checked only `is_family_member()` (which accepts viewers) and then returned, as its
-- definer, every event of the requested phone. It now applies the same boundary as the
-- `device_events_read` / `archived_device_events_read` policies: an owner or parent of the
-- family sees the stream, and anyone else only the stream of the device they are.
--
-- 5. The merge record named a checkpoint that might not cover its audit entry
-- --------------------------------------------------------------------------
-- It recorded `max(checkpoint_seq) + 1`, assuming the next checkpoint would cover the audit
-- entry the merge was about to write. The witness daemon can fetch its inputs before the
-- merge runs, so the next checkpoint can contain the pre-merge audit head. The record now
-- names the latest checkpoint that *does* cover the audit sequence it is bound to, and null
-- when none does yet (nothing is claimed about an unwitnessed entry; the merge queues an
-- anchor request). The digest is computed over the final values.
--
-- 6. A survivor could move to another family, orphaning the merge history
-- ---------------------------------------------------------------------
-- `rpc_enroll_device_v1` adopts an existing row into the pairing code's family by updating
-- its `family_id`, and nothing reconciled the merge cluster with that. The alias and record
-- rows are family-scoped, so a moved survivor left them behind: the absorbed id resolved to
-- a device that no longer belonged to the original family, whose verifier export then named
-- a merge record whose survivor was absent from its device list. A guard now refuses moving
-- a row that is a merge survivor (it still holds another row's history) or a merged
-- tombstone (the existing tombstone guard already covers it). Moving the *absorbed* row to a
-- fresh row in the new family is the supported path: that is a re-enrolment, and the history
-- stays with the family it was recorded in.
--
-- begin/commit: the CLI runs each file in its own transaction; the DO blocks read the live
-- definitions they edit.

-- ---------------------------------------------------------------------------
-- 1. The resolution depth, named once
-- ---------------------------------------------------------------------------
-- pd_resolve_device() follows at most this many hops (it is bounded so a corrupt cycle
-- answers instead of looping). A chain longer than it is truncated, so callers that must not
-- truncate check against the same number.
create or replace function public.pd_resolution_max_depth()
returns int
language sql
immutable
as $$ select 16 $$;

revoke all on function public.pd_resolution_max_depth() from public, anon, authenticated;
grant execute on function public.pd_resolution_max_depth() to service_role;

comment on function public.pd_resolution_max_depth() is
  'The most merged_into hops pd_resolve_device() follows. A chain longer than this resolves to an intermediate tombstone, so a merge refuses to create one.';

-- ---------------------------------------------------------------------------
-- 2. pd_resolve_device(): the same bound, read from the one place
-- ---------------------------------------------------------------------------
do $migration$
declare
  v_source text;
  v_old text := 'v_depth >= 16';
  v_new text := 'v_depth >= public.pd_resolution_max_depth()';
begin
  select pg_get_functiondef(p.oid) into v_source
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and p.proname = 'pd_resolve_device'
  order by p.oid desc
  limit 1;

  if v_source is null then
    raise exception 'pd_resolve_device is missing';
  end if;
  if strpos(v_source, v_old) = 0 then
    raise exception 'pd_resolve_device no longer carries the literal depth bound this migration replaces';
  end if;
  execute replace(v_source, v_old, v_new);
end
$migration$;

-- ---------------------------------------------------------------------------
-- 3. pd_device_stream(): the diary's own read boundary
-- ---------------------------------------------------------------------------
-- The event policies are `has_family_role(family_id, {owner,parent}) or device_id =
-- current_device_id()`. The function returned every event of the requested phone to any
-- family member, viewers included. It now applies the same two clauses, resolved through
-- the chain so that asking for an absorbed id is the same as asking for its survivor.
create or replace function public.pd_device_stream(p_device uuid)
returns table (
  event_id uuid,
  origin_device_id uuid,
  local_seq bigint,
  observed_at timestamptz,
  event_type text,
  archived boolean,
  seq_offset bigint,
  banded_seq bigint,
  stream_rank bigint
)
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_survivor uuid;
  v_family uuid;
begin
  select public.pd_resolve_device(p_device) into v_survivor;
  select d.family_id into v_family from public.devices d where d.id = v_survivor;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  -- The same boundary as device_events_read: owners and parents read the diary,
  -- and a phone reads only its own stream (current_device_id() is null for a
  -- tombstoned row, so a merged-away row reads nothing -- as in the policies).
  if not public.has_family_role(v_family, array['owner', 'parent'])
     and public.current_device_id() is distinct from v_survivor then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  return query
  with cluster as (
    select v_survivor as device_id, 0::bigint as seq_offset, 0 as kind
    union all
    select r.absorbed_device_id, r.seq_offset, 1
    from public.device_merge_records r
    where r.family_id = v_family
      and public.pd_resolve_device(r.absorbed_device_id) = v_survivor
  ), rows as (
    select e.event_id, e.device_id as origin_device_id, e.local_seq, e.observed_at,
           e.event_type, e.archived, c.seq_offset, e.received_at, c.kind
    from public.all_device_events e
    join cluster c on c.device_id = e.device_id
    where e.family_id = v_family
  ), dedup as (
    -- One event id once. The survivor's own copy wins, then the older merge's.
    select distinct on (event_id) *
    from rows
    order by event_id, kind, received_at, origin_device_id
  )
  select d.event_id, d.origin_device_id, d.local_seq, d.observed_at, d.event_type,
         d.archived, d.seq_offset,
         case when d.local_seq is null then null else d.local_seq + d.seq_offset end,
         row_number() over (order by d.local_seq asc nulls last, d.observed_at, d.event_id)
  from dedup d
  order by d.local_seq asc nulls last, d.observed_at, d.event_id;
end;
$$;

revoke all on function public.pd_device_stream(uuid) from public, anon;
grant execute on function public.pd_device_stream(uuid) to authenticated;

comment on function public.pd_device_stream(uuid) is
  'The merged timeline of one phone: the survivor and every row merged into it, ordered by (local_seq, observed_at, event_id), de-duplicated by event id, with each event''s origin and sequence offset. Readable by the family''s owners and parents, and otherwise only for the caller''s own phone.';

-- ---------------------------------------------------------------------------
-- 4. pd_merge_preflight(): indexable clusters, and one overlap predicate
-- ---------------------------------------------------------------------------
-- The conflict and duplicate queries keep their shape; the absorbed-count and min/max
-- queries are rebuilt over device-id sets. `overlapping` and `seq_offset` are now decided
-- by the same two-sided predicate.
create or replace function public.pd_merge_preflight(
  p_source uuid,
  p_survivor uuid
)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_conflicts jsonb;
  v_src_min bigint;
  v_src_max bigint;
  v_dst_min bigint;
  v_dst_max bigint;
  v_dupes int := 0;
  v_dupe_ids jsonb;
  v_absorbed int := 0;
  v_offset bigint := 0;
  v_overlapping boolean := false;
  v_src_ids uuid[];
  v_dst_ids uuid[];
begin
  -- The clusters, from device rows only: every row that resolves to the source, and every
  -- row that resolves to the survivor. One pass over the device table per side, instead of
  -- a resolver call per event row of the whole installation.
  select coalesce(array_agg(d.id), array[]::uuid[]) into v_src_ids
  from public.devices d where public.pd_resolve_device(d.id) = p_source;
  select coalesce(array_agg(d.id), array[]::uuid[]) into v_dst_ids
  from public.devices d where public.pd_resolve_device(d.id) = p_survivor;

  with src as (
    select e.event_id, e.event_type, e.payload::text as payload_text
    from public.device_events e where e.device_id = any (v_src_ids)
    union all
    select a.event_id, a.event_type, a.payload::text
    from public.archived_device_events a where a.device_id = any (v_src_ids)
  ), dst as (
    select e.event_id, e.event_type, e.payload::text as payload_text
    from public.device_events e where e.device_id = any (v_dst_ids)
    union all
    select a.event_id, a.event_type, a.payload::text
    from public.archived_device_events a where a.device_id = any (v_dst_ids)
  )
  select jsonb_agg(jsonb_build_object(
           'event_id', s.event_id,
           'absorbed_type', s.event_type,
           'survivor_type', d.event_type,
           'absorbed_payload_sha256', encode(extensions.digest(s.payload_text, 'sha256'), 'hex'),
           'survivor_payload_sha256', encode(extensions.digest(d.payload_text, 'sha256'), 'hex'))
         order by s.event_id)
    into v_conflicts
  from src s
  join dst d on d.event_id = s.event_id
  where s.event_type <> d.event_type or s.payload_text <> d.payload_text;

  if v_conflicts is not null then
    raise exception using errcode = 'PT409', message = 'MERGE_EVENT_CONFLICT',
      detail = jsonb_build_object('conflicts', v_conflicts)::text;
  end if;

  with src as (
    select e.event_id from public.device_events e where e.device_id = any (v_src_ids)
    union all
    select a.event_id from public.archived_device_events a where a.device_id = any (v_src_ids)
  ), dst as (
    select e.event_id from public.device_events e where e.device_id = any (v_dst_ids)
    union all
    select a.event_id from public.archived_device_events a where a.device_id = any (v_dst_ids)
  ), shared as (
    select distinct s.event_id from src s join dst d on d.event_id = s.event_id
  )
  select count(*), coalesce(jsonb_agg(event_id::text order by event_id::text), '[]'::jsonb)
    into v_dupes, v_dupe_ids
  from shared;

  with src as (
    select e.event_id, e.local_seq from public.device_events e where e.device_id = any (v_src_ids)
    union all
    select a.event_id, a.local_seq from public.archived_device_events a where a.device_id = any (v_src_ids)
  ), dst as (
    select e.event_id from public.device_events e where e.device_id = any (v_dst_ids)
    union all
    select a.event_id from public.archived_device_events a where a.device_id = any (v_dst_ids)
  )
  select count(distinct z.event_id) filter (where not exists (
           select 1 from dst d2 where d2.event_id = z.event_id)),
         min(z.local_seq), max(z.local_seq)
    into v_absorbed, v_src_min, v_src_max
  from src z;

  with dst as (
    select e.local_seq from public.device_events e where e.device_id = any (v_dst_ids)
    union all
    select a.local_seq from public.archived_device_events a where a.device_id = any (v_dst_ids)
  )
  select min(x.local_seq), max(x.local_seq) into v_dst_min, v_dst_max from dst x;

  -- One predicate for both answers: the ranges overlap only when each reaches into the
  -- other. An absorbed range entirely below the survivor's is not an overlap, and gets no
  -- offset (the documented zero-offset behaviour for non-overlapping ranges).
  v_overlapping :=
    v_src_min is not null and v_dst_min is not null
    and v_src_min <= v_dst_max and v_dst_min <= v_src_max;
  if v_overlapping then
    v_offset := v_dst_max - v_src_min + 1;
  end if;

  return jsonb_build_object(
    'survivor_seq_min', v_dst_min,
    'survivor_seq_max', v_dst_max,
    'absorbed_seq_min', v_src_min,
    'absorbed_seq_max', v_src_max,
    'seq_offset', v_offset,
    'overlapping', v_overlapping,
    'absorbed_events', v_absorbed,
    'duplicate_events', v_dupes,
    'duplicate_event_ids', v_dupe_ids
  );
end;
$$;

revoke all on function public.pd_merge_preflight(uuid, uuid) from public, anon, authenticated;
grant execute on function public.pd_merge_preflight(uuid, uuid) to service_role;

-- ---------------------------------------------------------------------------
-- 5. rpc_merge_child_entities_v1(): depth refusal, covering checkpoint, final digest
-- ---------------------------------------------------------------------------
-- Rebuilt in full from the applied definition; the changes are marked.
create or replace function public.rpc_merge_child_entities_v1(
  p_source uuid,
  p_survivor uuid
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_source public.devices;
  v_survivor public.devices;
  v_family uuid;
  v_resolved uuid;
  v_existing public.device_merge_records;
  v_facts jsonb;
  v_checkpoint bigint;
  v_audit_seq bigint;
  v_audit_hash text;
  v_auth uuid;
  v_record uuid;
  v_sha text;
  v_aliases int := 0;
  v_depth int;
  v_max_depth int := public.pd_resolution_max_depth();
begin
  if p_source is null or p_survivor is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source and survivor are required';
  end if;
  if p_source = p_survivor then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a device cannot be merged into itself';
  end if;

  select d.family_id into v_family from public.devices d where d.id = p_source;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- Both rows locked in id order, so two merges in opposite directions cannot deadlock.
  perform 1 from public.devices d where d.id in (p_source, p_survivor)
   order by d.id for update;

  select * into v_source from public.devices d where d.id = p_source;
  select * into v_survivor from public.devices d where d.id = p_survivor;

  if v_survivor.id is null or v_survivor.family_id <> v_family then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- Idempotent: this exact merge is already recorded.
  select * into v_existing
  from public.device_merge_records r
  where r.absorbed_device_id = p_source
  for update;

  if v_existing.id is not null then
    if v_existing.survivor_device_id = p_survivor then
      return jsonb_build_object(
        'source', p_source, 'survivor', p_survivor, 'merged', true, 'already', true,
        'merge_id', v_existing.id, 'record_sha256', v_existing.record_sha256,
        'seq_offset', v_existing.seq_offset, 'merged_at', v_existing.merged_at);
    end if;
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this device is already merged into another one';
  end if;

  if v_source.tombstone_kind is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = format('the device to fold in is already a %s tombstone', v_source.tombstone_kind);
  end if;

  v_resolved := public.pd_resolve_device(p_survivor);
  if v_resolved <> p_survivor then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the device to keep was itself merged; keep the one it was merged into';
  end if;

  -- The chain this merge would extend must still resolve completely. p_source is the
  -- longest one that moves (the survivor has no merges above it, checked just above), and
  -- pd_resolve_device() is bounded: a chain at the bound would resolve to a tombstone.
  select count(*) into v_depth
  from public.devices d
  where d.merged_into_device_id is not null
    and public.pd_resolve_device(d.id) = p_source;
  if v_depth + 2 > v_max_depth then
    raise exception using errcode = 'PT409', message = 'MERGE_CHAIN_TOO_DEEP',
      detail = format('this merge would make a chain of %s, longer than the %s the resolver follows',
                      v_depth + 2, v_max_depth);
  end if;

  perform public.pd_require_two_of_two(v_family, 'merge_child_entities', null, p_source, p_survivor::text);

  select a.id into v_auth
  from public.family_authorizations a
  where a.family_id = v_family
    and a.action = 'merge_child_entities'
    and a.target_device = p_source
    and a.target_fingerprint = p_survivor::text
    and a.state = 'consumed'
    and a.consumed_at > now() - interval '1 minute'
  order by a.consumed_at desc
  limit 1;

  -- Sequence facts, duplicates, and the conflict refusal. Before any write.
  v_facts := public.pd_merge_preflight(p_source, p_survivor);

  -- Which checkpoint covers this merge's audit entry?
  --
  -- append_audit() takes family_chain's row lock and writes seq + 1, so holding that lock
  -- here makes the prediction exact: an entry with audit seq S is covered by a checkpoint
  -- whose audit_seq is at least S. The old code assumed max(checkpoint_seq) + 1, but the
  -- witness daemon fetches its inputs before anchoring, so the next checkpoint can already
  -- contain the pre-merge audit head. When none covers it, the answer is null: nothing is
  -- claimed about an unwitnessed entry, and the anchor request below gets it witnessed.
  select fc.seq + 1, fc.head_hash into v_audit_seq, v_audit_hash
  from public.family_chain fc where fc.family_id = v_family
  for update;

  v_checkpoint := (
    select max(w.checkpoint_seq) from public.witness_checkpoints w
    where w.family_id = v_family and w.audit_seq >= v_audit_seq);

  insert into public.device_merge_records (
    family_id, survivor_device_id, absorbed_device_id,
    survivor_seq_min, survivor_seq_max, absorbed_seq_min, absorbed_seq_max,
    seq_offset, overlapping, absorbed_events, duplicate_events, duplicate_event_ids,
    checkpoint_seq, authorization_id, merged_by, record_sha256)
  values (
    v_family, p_survivor, p_source,
    (v_facts ->> 'survivor_seq_min')::bigint, (v_facts ->> 'survivor_seq_max')::bigint,
    (v_facts ->> 'absorbed_seq_min')::bigint, (v_facts ->> 'absorbed_seq_max')::bigint,
    (v_facts ->> 'seq_offset')::bigint, (v_facts ->> 'overlapping')::boolean,
    (v_facts ->> 'absorbed_events')::int, (v_facts ->> 'duplicate_events')::int,
    v_facts -> 'duplicate_event_ids',
    v_checkpoint, v_auth, v_actor,
    public.pd_merge_record_sha256(
      p_survivor, p_source,
      (v_facts ->> 'seq_offset')::bigint,
      (v_facts ->> 'absorbed_events')::int,
      (v_facts ->> 'duplicate_events')::int,
      v_checkpoint,
      v_facts -> 'duplicate_event_ids'))
  returning id, record_sha256 into v_record, v_sha;

  -- One entry, naming the record id, so the chain and the record point at each other.
  perform public.append_audit(
    v_family, 'user', v_actor, 'MERGE_CHILD_ENTITIES', 'device', p_source,
    jsonb_build_object(
      'actor', v_actor,
      'source', p_source,
      'survivor', p_survivor,
      'source_nickname', v_source.nickname,
      'survivor_nickname', v_survivor.nickname,
      'install_id', v_source.install_id,
      'key_fingerprint', v_source.key_fingerprint,
      'merge_id', v_record,
      'record_sha256', v_sha,
      'seq_offset', (v_facts ->> 'seq_offset')::bigint,
      'overlapping', (v_facts ->> 'overlapping')::boolean,
      'absorbed_events', (v_facts ->> 'absorbed_events')::int,
      'duplicate_events', (v_facts ->> 'duplicate_events')::int,
      'checkpoint_seq', v_checkpoint,
      'previous_audit_head', v_audit_hash,
      'authorization', v_auth));

  with written as (
    insert into public.device_aliases (family_id, device_id, survivor_device_id,
                                       alias_kind, alias_value, created_by)
    select v_family, p_source, p_survivor, k.kind, k.value, v_actor
    from (values
      ('install_id', v_source.install_id),
      ('key_fingerprint', v_source.key_fingerprint),
      ('user_id', v_source.user_id::text),
      ('nickname', v_source.nickname),
      ('merged_into', p_source::text)
    ) as k(kind, value)
    where k.value is not null
    on conflict (device_id, alias_kind, alias_value) do nothing
    returning 1
  )
  select count(*) into v_aliases from written;

  -- The row stops being a phone: detached from its account, refused by every ingest
  -- path (`current_device_id()` resolves only active rows), and still readable so the
  -- audit entry has a target and a parent can see what happened.
  update public.devices
     set user_id = null,
         enrollment_state = 'revoked',
         revoked_at = now(),
         revoked_by = v_actor,
         tombstone_kind = 'merged',
         tombstoned_at = now(),
         tombstoned_by = v_actor,
         merged_into_device_id = p_survivor
   where id = p_source;

  -- Queued commands for the absorbed row are undeliverable now.
  update public.commands
     set state = 'cancelled'
   where device_id = p_source
     and state in ('queued', 'delivered');

  -- The witness takes a checkpoint right after a merge (the daemon consumes the queue),
  -- so the post-merge heads are witnessed promptly rather than at the next hour.
  insert into public.witness_anchor_requests (family_id, action)
  values (v_family, 'MERGE_CHILD_ENTITIES');

  return jsonb_build_object(
    'source', p_source,
    'survivor', p_survivor,
    'merged', true,
    'already', false,
    'merge_id', v_record,
    'record_sha256', v_sha,
    'seq_offset', (v_facts ->> 'seq_offset')::bigint,
    'overlapping', (v_facts ->> 'overlapping')::boolean,
    'absorbed_events', (v_facts ->> 'absorbed_events')::int,
    'duplicate_events', (v_facts ->> 'duplicate_events')::int,
    'aliases', v_aliases,
    'checkpoint_seq', v_checkpoint,
    'authorization', v_auth);
end;
$$;

revoke all on function public.rpc_merge_child_entities_v1(uuid, uuid) from public, anon;
grant execute on function public.rpc_merge_child_entities_v1(uuid, uuid) to authenticated;

comment on function public.rpc_merge_child_entities_v1(uuid, uuid) is
  'A parent merges one device row of this family into another: the absorbed row becomes a tombstone, its identifiers become aliases, its event stream joins the survivor''s under the documented (local_seq, observed_at, event_id) order, and the sequence offset is recorded. Refuses a shared event id with different content, and a merge that would outrun the resolver. Idempotent; the record names the checkpoint that covers its audit entry.';

-- ---------------------------------------------------------------------------
-- 6. A survivor cannot move to another family
-- ---------------------------------------------------------------------------
-- rpc_enroll_device_v1 adopts a row by install_id into the pairing code's family. That is
-- right for a phone, and wrong for a row that is holding another row's merged history: the
-- merge record and aliases are family-scoped, so the moved row would leave them pointing at
-- a device the original family's verifier cannot see. The refusal names the way forward.
create or replace function public.pd_guard_merge_survivor_family()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if new.family_id is distinct from old.family_id
     and exists (select 1 from public.device_merge_records r
                 where r.survivor_device_id = old.id) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this device holds the merged history of other devices; it cannot move to another household. Enroll the phone as a new device instead.';
  end if;
  return new;
end;
$$;

revoke all on function public.pd_guard_merge_survivor_family() from public, anon, authenticated;

drop trigger if exists devices_merge_survivor_family_guard on public.devices;
create trigger devices_merge_survivor_family_guard
  before update of family_id on public.devices
  for each row execute function public.pd_guard_merge_survivor_family();
