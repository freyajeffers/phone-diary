-- Discontinuous merging of phone entities.
--
-- A phone that was re-enrolled, re-paired onto a fresh row, or recovered after a wipe
-- leaves two device rows whose event streams interleave: the old row holds early events,
-- the new one later events, and after a recovery the old row can hold events newer than
-- the new row's first ones. "The newer row absorbs the older one", with one contiguous
-- seq range, has no defined order for that shape.
--
-- This migration defines the order, and makes a merge an identity decision rather than a
-- rewrite of the record.
--
-- 1. The merged stream order
-- -------------------------
-- For one phone (a survivor and every row merged into it), an event's place in the
-- stream is the tuple
--
--     (local_seq, observed_at, event_id)
--
-- compared left to right, with a NULL local_seq (a v1-era row) last. `local_seq` is the
-- phone's own counter and the only ordering field it assigned at capture, so it stays
-- first. Two rows that were separate devices each counted from their own start, so equal
-- `local_seq` across rows is normal after a merge, not an error; the tie-break has to be
-- something the *event* carries rather than the row it was stored under, because the
-- event keeps its meaning when its home changes. `observed_at` is when the phone saw it
-- happen and `event_id` breaks the final tie (one batch shares one timestamp)
-- deterministically.
--
-- `public.pd_device_stream(uuid)` is that order, written once for SQL readers; the JS and
-- Python verifiers carry the same comparison for the bundles they read.
--
-- 2. Nothing witnessed is rewritten
-- ---------------------------------
-- A merge does not move event rows or sync-proof rows. Every row carries a hash that a
-- witness checkpoint recorded and a parent may have pinned; re-chaining it under another
-- device would silently change the value the witness signed. So:
--
--   * the absorbed row keeps its `device_events`, its `archived_device_events`, and its
--     `device_sync_proofs` exactly as they are;
--   * the merge is recorded in `device_merge_records` (the sequence facts of both sides,
--     the offset that maps the absorbed stream, the shared event ids) and in
--     `device_aliases` (the identity the absorbed row carried, plus `merged_into`);
--   * `pd_resolve_device()` follows the aliases, so every reader answers "which phone is
--     this really?" with the survivor, and `pd_device_stream()` returns the one merged
--     timeline, de-duplicated by event id.
--
-- This is what "a proof that names an absorbed device is re-pointed or recorded as an
-- alias, never left dangling" means here: the proof keeps naming the device that sent
-- it (true), and the alias says which phone that device is (also true).
--
-- 3. The offset
-- -------------
-- `device_merge_records.seq_offset` is the offset that maps an absorbed event into a
-- single monotone timeline: `banded_seq = local_seq + seq_offset`, with the survivor's
-- own offset 0 so its sequence is preserved. It is `survivor_max - absorbed_min + 1`
-- when the absorbed range reaches into the survivor's and 0 when it does not -- i.e. it
-- places the absorbed stream directly above the survivor's. The original order stays
-- recoverable because nothing stored it: `local_seq - seq_offset` is the absorbed row's
-- own value.
-- The canonical order above does not depend on it -- the offset is recorded so a
-- consumer that wants one increasing axis can have one, and so the interleaving is
-- documented rather than guessed.
--
-- 4. What a merge refuses
-- -----------------------
--   * the same event id on both rows with different content (event type or payload):
--     PT409 MERGE_EVENT_CONFLICT, before anything is written -- one of the two would
--     have to be lost, and the merge cannot say which is right;
--   * a pair across families (PT404, like a missing row: "forbidden" would confirm the
--     id exists elsewhere);
--   * a row that is already a tombstone (PT409), or the same row twice (PT400).
--
-- The same event id with identical content is not a conflict: it is one event stored
-- twice, and the merged stream returns it once.
--
-- 5. Custody and audit
-- --------------------
-- Parent-only, and under split custody the same two-of-two gate rpc_revoke_device_v1
-- uses: deciding that two rows are one phone is a custody decision. Exactly one audit
-- entry names the actor, the absorbed row, the survivor and the merge record id;
-- `record_sha256` binds the record's numbers, and the audit entry quotes the id, so the
-- chain and the record point at each other. A repeat of the same merge writes nothing.

begin;

-- ---------------------------------------------------------------------------
-- 1. The tombstone: a merged row is not a phone
-- ---------------------------------------------------------------------------
alter table public.devices
  add column if not exists tombstone_kind text,
  add column if not exists tombstoned_at timestamptz,
  add column if not exists merged_into_device_id uuid references public.devices(id) on delete set null,
  add column if not exists tombstoned_by uuid references public.users(id) on delete set null;

alter table public.devices
  drop constraint if exists devices_tombstone_kind_check;
alter table public.devices
  add constraint devices_tombstone_kind_check
  check (tombstone_kind is null or tombstone_kind in ('merged', 'deleted'));

create index if not exists devices_merged_into_idx
  on public.devices (merged_into_device_id)
  where merged_into_device_id is not null;

comment on column public.devices.tombstone_kind is
  'How this row stopped being a phone: merged (into merged_into_device_id) or deleted. NULL means it is still a row, active or revoked.';
comment on column public.devices.merged_into_device_id is
  'The survivor this row was folded into. Set only for tombstone_kind = merged.';

-- A tombstone is a closed row: nothing may re-bind it to an account or family, clear its
-- tombstone, or make it look active again. A later re-enrolment is a new row.
create or replace function public.pd_guard_device_tombstone()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if old.tombstone_kind is null then
    return new;
  end if;

  if new.family_id is not distinct from old.family_id
     and new.user_id is not distinct from old.user_id
     and new.tombstone_kind is not distinct from old.tombstone_kind
     and new.tombstoned_at is not distinct from old.tombstoned_at
     and new.merged_into_device_id is not distinct from old.merged_into_device_id
     and new.install_id is not distinct from old.install_id
     and new.enrollment_state is not distinct from old.enrollment_state then
    return new;
  end if;

  raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS',
    detail = 'a tombstoned device row cannot be re-bound, un-tombstoned or moved';
end;
$$;

revoke all on function public.pd_guard_device_tombstone() from public, anon, authenticated;

drop trigger if exists devices_tombstone_guard on public.devices;
create trigger devices_tombstone_guard
  before update on public.devices
  for each row execute function public.pd_guard_device_tombstone();

-- ---------------------------------------------------------------------------
-- 2. The alias register
-- ---------------------------------------------------------------------------
create table if not exists public.device_aliases (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  survivor_device_id uuid not null references public.devices(id) on delete cascade,
  alias_kind text not null,
  alias_value text not null,
  created_at timestamptz not null default now(),
  created_by uuid references public.users(id) on delete set null,
  unique (device_id, alias_kind, alias_value)
);

create index if not exists device_aliases_survivor_idx
  on public.device_aliases (survivor_device_id, created_at desc);
create index if not exists device_aliases_value_idx
  on public.device_aliases (alias_kind, alias_value);

-- The alias vocabulary, rebuilt rather than assumed: a base migration may already have
-- created the table with a narrower list, and `merged_into` is what a merge always writes
-- (the absorbed device id itself, recorded against its survivor).
do $$
declare
  v_def text;
begin
  select pg_get_constraintdef(c.oid) into v_def
  from pg_constraint c
  where c.conrelid = 'public.device_aliases'::regclass
    and c.conname = 'device_aliases_alias_kind_check';

  if v_def is null then
    alter table public.device_aliases
      add constraint device_aliases_alias_kind_check
      check (alias_kind in ('install_id', 'key_fingerprint', 'user_id', 'nickname', 'merged_into'));
  elsif strpos(v_def, 'merged_into') = 0 then
    alter table public.device_aliases drop constraint device_aliases_alias_kind_check;
    alter table public.device_aliases
      add constraint device_aliases_alias_kind_check
      check (alias_kind in ('install_id', 'key_fingerprint', 'user_id', 'nickname', 'merged_into'));
  end if;
end
$$;

comment on table public.device_aliases is
  'Identifiers a device carried, recorded against the device that survived it. Written only by rpc_merge_child_entities_v1; merged_into records the absorbed device id itself.';

alter table public.device_aliases enable row level security;

drop policy if exists device_aliases_read on public.device_aliases;
create policy device_aliases_read on public.device_aliases
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

revoke all on public.device_aliases from public, anon, authenticated;
grant select on public.device_aliases to authenticated;

drop trigger if exists device_aliases_no_update on public.device_aliases;
create trigger device_aliases_no_update
  before update on public.device_aliases
  for each row execute function public.deny_update();

drop trigger if exists device_aliases_delete_guard on public.device_aliases;
create trigger device_aliases_delete_guard
  before delete on public.device_aliases
  for each row execute function public.guard_tenant_delete();

-- What an id really is: follow `devices.merged_into_device_id` to the live survivor.
-- (`device_aliases` records the same fact by name; this follows the row's own pointer,
-- which is what a tombstone carries.) Bounded, so a corrupt cycle answers the last row
-- instead of looping, and a row that is not merged answers itself.
create or replace function public.pd_resolve_device(p_device uuid)
returns uuid
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_current uuid := p_device;
  v_next uuid;
  v_depth int := 0;
begin
  if p_device is null then
    return null;
  end if;
  loop
    select d.merged_into_device_id into v_next
    from public.devices d where d.id = v_current;
    exit when v_next is null or v_next = v_current or v_depth >= 16;
    v_current := v_next;
    v_depth := v_depth + 1;
  end loop;
  return v_current;
end;
$$;

revoke all on function public.pd_resolve_device(uuid) from public, anon;
grant execute on function public.pd_resolve_device(uuid) to authenticated;

comment on function public.pd_resolve_device(uuid) is
  'The live device an id resolves to, following merged_into (bounded at 16 hops). A row that was never merged resolves to itself.';

-- ---------------------------------------------------------------------------
-- 3. The merge record
-- ---------------------------------------------------------------------------
create table if not exists public.device_merge_records (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  survivor_device_id uuid not null references public.devices(id) on delete cascade,
  absorbed_device_id uuid not null references public.devices(id) on delete cascade,
  survivor_seq_min bigint,
  survivor_seq_max bigint,
  absorbed_seq_min bigint,
  absorbed_seq_max bigint,
  seq_offset bigint not null default 0 check (seq_offset >= 0),
  overlapping boolean not null default false,
  absorbed_events integer not null default 0 check (absorbed_events >= 0),
  duplicate_events integer not null default 0 check (duplicate_events >= 0),
  duplicate_event_ids jsonb not null default '[]'::jsonb
    check (jsonb_typeof(duplicate_event_ids) = 'array'),
  checkpoint_seq bigint,
  authorization_id uuid references public.family_authorizations(id) on delete set null,
  merged_by uuid references public.users(id) on delete set null,
  merged_at timestamptz not null default now(),
  record_sha256 text not null,
  -- One merge per absorbed row. A row is merged once; undoing it is a later card, and
  -- would need its own record rather than a rewrite of this one.
  unique (absorbed_device_id)
);

create index if not exists device_merge_records_survivor_idx
  on public.device_merge_records (survivor_device_id, merged_at desc);

comment on table public.device_merge_records is
  'One row per merge of a phone into another: both sides'' sequence facts, the offset that maps the absorbed stream, the shared event ids, and the checkpoint the merge was witnessed at. record_sha256 binds the record''s numbers; the audit entry names this id.';
comment on column public.device_merge_records.seq_offset is
  'banded_seq = local_seq + seq_offset places the absorbed stream above the survivor''s. The survivor''s offset is 0, so its own sequence is preserved; local_seq - seq_offset recovers the absorbed row''s original value.';
comment on column public.device_merge_records.duplicate_event_ids is
  'Event ids held by both rows with identical content. The merged stream returns each once.';

alter table public.device_merge_records enable row level security;

drop policy if exists device_merge_records_read on public.device_merge_records;
create policy device_merge_records_read on public.device_merge_records
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

revoke all on public.device_merge_records from public, anon, authenticated;
grant select on public.device_merge_records to authenticated;

drop trigger if exists device_merge_records_no_update on public.device_merge_records;
create trigger device_merge_records_no_update
  before update on public.device_merge_records
  for each row execute function public.deny_update();

drop trigger if exists device_merge_records_delete_guard on public.device_merge_records;
create trigger device_merge_records_delete_guard
  before delete on public.device_merge_records
  for each row execute function public.guard_tenant_delete();

drop trigger if exists device_merge_records_truncate_guard on public.device_merge_records;
create trigger device_merge_records_truncate_guard
  before truncate on public.device_merge_records
  for each statement execute function public.deny_truncate();

-- `guard_tenant_delete` is ENABLE ALWAYS everywhere it guards a protected table
-- (20261220060000 forced the mode), so a restore or a replication apply cannot silence
-- it on the two new evidence tables either. `deny_truncate` has no such convention (the
-- protected set's truncate guards are enabled per table), so it stays as created.
alter table public.device_merge_records enable always trigger device_merge_records_delete_guard;
alter table public.device_aliases enable always trigger device_aliases_delete_guard;

-- The digest of a record's numbers, in a form both SQL and an offline verifier can
-- recompute: the shared event ids are joined sorted with commas (jsonb's own text output
-- is Postgres's rendering, not a portable one).
create or replace function public.pd_merge_record_sha256(
  p_survivor uuid,
  p_absorbed uuid,
  p_seq_offset bigint,
  p_absorbed_events int,
  p_duplicate_events int,
  p_checkpoint_seq bigint,
  p_duplicate_event_ids jsonb
)
returns text
language sql
immutable
as $$
  select encode(extensions.digest(
    'pd_merge_record_v1|'
    || p_survivor::text || '|' || p_absorbed::text || '|'
    || coalesce(p_seq_offset, 0)::text || '|'
    || coalesce(p_absorbed_events, 0)::text || '|'
    || coalesce(p_duplicate_events, 0)::text || '|'
    || coalesce(p_checkpoint_seq, 0)::text || '|'
    || coalesce((
         select string_agg(value, ',' order by value)
         from jsonb_array_elements_text(coalesce(p_duplicate_event_ids, '[]'::jsonb)) t(value)
       ), ''),
    'sha256'), 'hex');
$$;

revoke all on function public.pd_merge_record_sha256(uuid, uuid, bigint, int, int, bigint, jsonb)
  from public, anon, authenticated;
grant execute on function public.pd_merge_record_sha256(uuid, uuid, bigint, int, int, bigint, jsonb)
  to service_role;

-- ---------------------------------------------------------------------------
-- 4. The stream order
-- ---------------------------------------------------------------------------
-- The one merged timeline of a phone: every event of the survivor and of every row merged
-- into it, ordered by the rule above, each event id once, with the offset of the row it
-- came from so the banded position is available without hiding the original.
--
-- "Merged into it" is transitive: a row merged into X, and X later merged into S, is
-- still part of S's phone (pd_resolve_device follows the chain). Reading only records
-- whose survivor column is S would silently omit those events, so the cluster is every
-- absorbed row that *resolves* to S. `seq_offset` stays the offset recorded at the step
-- that absorbed the row; with nested merges the bands of different steps need not be
-- comparable, and `stream_rank` is the canonical order to read.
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
  if not public.is_family_member(v_family) then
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
  'The merged timeline of one phone: the survivor and every row merged into it, ordered by (local_seq, observed_at, event_id), de-duplicated by event id, with each event''s origin and sequence offset.';

-- ---------------------------------------------------------------------------
-- 5. Preflight: the sequence facts, and the one real conflict
-- ---------------------------------------------------------------------------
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
begin
  with src as (
    select e.event_id, e.event_type, e.payload::text as payload_text
    from public.device_events e where public.pd_resolve_device(e.device_id) = p_source
    union all
    select a.event_id, a.event_type, a.payload::text
    from public.archived_device_events a where public.pd_resolve_device(a.device_id) = p_source
  ), dst as (
    select e.event_id, e.event_type, e.payload::text as payload_text
    from public.device_events e where public.pd_resolve_device(e.device_id) = p_survivor
    union all
    select a.event_id, a.event_type, a.payload::text
    from public.archived_device_events a where public.pd_resolve_device(a.device_id) = p_survivor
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
    select e.event_id from public.device_events e where public.pd_resolve_device(e.device_id) = p_source
    union all
    select a.event_id from public.archived_device_events a where public.pd_resolve_device(a.device_id) = p_source
  ), dst as (
    select e.event_id from public.device_events e where public.pd_resolve_device(e.device_id) = p_survivor
    union all
    select a.event_id from public.archived_device_events a where public.pd_resolve_device(a.device_id) = p_survivor
  ), shared as (
    select distinct s.event_id from src s join dst d on d.event_id = s.event_id
  )
  select count(*), coalesce(jsonb_agg(event_id::text order by event_id::text), '[]'::jsonb)
    into v_dupes, v_dupe_ids
  from shared;

  select count(distinct z.event_id) filter (where not exists (
           select 1 from public.device_events e2
           where public.pd_resolve_device(e2.device_id) = p_survivor and e2.event_id = z.event_id
           union all
           select 1 from public.archived_device_events a2
           where public.pd_resolve_device(a2.device_id) = p_survivor and a2.event_id = z.event_id)),
         min(z.local_seq), max(z.local_seq)
    into v_absorbed, v_src_min, v_src_max
  from (select e.event_id, e.local_seq from public.device_events e where public.pd_resolve_device(e.device_id) = p_source
        union all
        select a.event_id, a.local_seq from public.archived_device_events a where public.pd_resolve_device(a.device_id) = p_source) z;

  select min(x.local_seq), max(x.local_seq) into v_dst_min, v_dst_max
  from (select e.local_seq from public.device_events e where public.pd_resolve_device(e.device_id) = p_survivor
        union all
        select a.local_seq from public.archived_device_events a where public.pd_resolve_device(a.device_id) = p_survivor) x;

  -- The absorbed stream is banded above the survivor's: offset = survivor's top -
  -- absorbed's bottom + 1, or 0 when nothing overlaps (the streams already interleave
  -- without a renumbering, and the canonical order does not need one).
  if v_src_min is not null and v_dst_max is not null and v_src_min <= v_dst_max then
    v_offset := v_dst_max - v_src_min + 1;
  end if;

  return jsonb_build_object(
    'survivor_seq_min', v_dst_min,
    'survivor_seq_max', v_dst_max,
    'absorbed_seq_min', v_src_min,
    'absorbed_seq_max', v_src_max,
    'seq_offset', v_offset,
    'overlapping',
      v_src_min is not null and v_dst_min is not null
      and v_src_min <= v_dst_max and v_dst_min <= v_src_max,
    'absorbed_events', v_absorbed,
    'duplicate_events', v_dupes,
    'duplicate_event_ids', v_dupe_ids
  );
end;
$$;

revoke all on function public.pd_merge_preflight(uuid, uuid) from public, anon, authenticated;
grant execute on function public.pd_merge_preflight(uuid, uuid) to service_role;

-- ---------------------------------------------------------------------------
-- 6. The merge
-- ---------------------------------------------------------------------------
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
  v_auth uuid;
  v_record uuid;
  v_sha text;
  v_aliases int := 0;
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

  v_checkpoint := coalesce(
    (select max(w.checkpoint_seq) from public.witness_checkpoints w where w.family_id = v_family),
    0) + 1;

  v_sha := public.pd_merge_record_sha256(
    p_survivor, p_source,
    (v_facts ->> 'seq_offset')::bigint,
    (v_facts ->> 'absorbed_events')::int,
    (v_facts ->> 'duplicate_events')::int,
    v_checkpoint,
    v_facts -> 'duplicate_event_ids');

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
    v_checkpoint, v_auth, v_actor, v_sha)
  returning id into v_record;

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
  'A parent merges one device row of this family into another: the absorbed row becomes a tombstone, its identifiers become aliases, its event stream joins the survivor''s under the documented (local_seq, observed_at, event_id) order, and the sequence offset is recorded. Refuses a shared event id with different content. Idempotent; one audit entry.';

-- ---------------------------------------------------------------------------
-- 7. Custody: the action the two-of-two gate names
-- ---------------------------------------------------------------------------
do $$
declare
  v_def text;
begin
  select pg_get_constraintdef(c.oid) into v_def
  from pg_constraint c
  where c.conrelid = 'public.family_authorizations'::regclass
    and c.conname = 'family_authorizations_action_check';

  if v_def is null then
    raise exception 'family_authorizations has no action check';
  end if;
  if strpos(v_def, 'merge_child_entities') = 0 then
    alter table public.family_authorizations drop constraint family_authorizations_action_check;
    alter table public.family_authorizations
      add constraint family_authorizations_action_check
      check (action in (
        'add_parent', 'remove_parent', 'demote_parent',
        'claim_same_email', 'device_key_swap', 'device_transfer',
        'unenroll', 'rotate_breakglass_seed',
        'revoke_device', 'set_home', 'clear_home', 'set_retention',
        'delete_child_entity', 'merge_child_entities'));
  end if;
end
$$;

-- rpc_authorize_family_action_v1 lists the actions it accepts in one `p_action not in
-- (...)` clause. Rebuilt from its live definition, and the list is taken from the check
-- constraint just updated above rather than typed here: the RPC must accept exactly what
-- the table accepts, so the two cannot drift. (An earlier draft appended the name after a
-- literal that the live function never carried, and the migration refused itself.)
do $$
declare
  v_source text;
  v_def text;
  v_list text;
begin
  select pg_get_functiondef(p.oid) into v_source
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and p.proname = 'rpc_authorize_family_action_v1'
  order by p.oid desc
  limit 1;

  if v_source is null then
    raise exception 'rpc_authorize_family_action_v1 is missing';
  end if;

  select pg_get_constraintdef(c.oid) into v_def
  from pg_constraint c
  where c.conrelid = 'public.family_authorizations'::regclass
    and c.conname = 'family_authorizations_action_check';

  select string_agg(quote_literal(m[1]), ', ' order by m[1])
    into v_list
  from regexp_matches(v_def, '''([a-z_]+)''', 'g') as m;

  if v_list is null then
    raise exception 'family_authorizations_action_check listed no actions';
  end if;

  if strpos(v_source, 'merge_child_entities') > 0 then
    return;
  end if;
  if v_source !~ 'p_action not in \([^)]*\)' then
    raise exception 'the action list of rpc_authorize_family_action_v1 no longer matches';
  end if;

  v_source := regexp_replace(
    v_source,
    'p_action not in \([^)]*\)',
    'p_action not in (' || v_list || ')');

  execute v_source;
end
$$;

-- ---------------------------------------------------------------------------
-- 8. What the verification bundle exports
-- ---------------------------------------------------------------------------
-- Two additions to rpc_verification_bundle_v1, made against its live definition so the
-- rest of a very long function is not retyped:
--   * devices carry tombstone_kind / merged_into_device_id, so a verifier can tell a
--     merged row from a live one and follow the alias;
--   * merge_records carries every merge of the family with the fields record_sha256
--     covers, so an offline verifier can recompute it and refuse a tampered record.
do $$
declare
  v_source text;
  v_old_devices text := $old$'enrollment_state', d.enrollment_state,$old$;
  v_new_devices text := $new$'enrollment_state', d.enrollment_state,
           'tombstone_kind', d.tombstone_kind,
           'merged_into_device_id', d.merged_into_device_id,$new$;
  v_old_return text := $old$'devices', v_devices,$old$;
  v_new_return text := $new$'devices', v_devices,
    'merge_records', (
      select coalesce(jsonb_agg(jsonb_build_object(
               'id', m.id,
               'survivor_device_id', m.survivor_device_id,
               'absorbed_device_id', m.absorbed_device_id,
               'survivor_seq_min', m.survivor_seq_min,
               'survivor_seq_max', m.survivor_seq_max,
               'absorbed_seq_min', m.absorbed_seq_min,
               'absorbed_seq_max', m.absorbed_seq_max,
               'seq_offset', m.seq_offset,
               'overlapping', m.overlapping,
               'absorbed_events', m.absorbed_events,
               'duplicate_events', m.duplicate_events,
               'duplicate_event_ids', m.duplicate_event_ids,
               'checkpoint_seq', m.checkpoint_seq,
               'merged_at', to_char(m.merged_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
               'record_sha256', m.record_sha256
             ) order by m.merged_at, m.id), '[]'::jsonb)
      from public.device_merge_records m
      where m.family_id = p_family
    ),$new$;
begin
  select pg_get_functiondef(p.oid) into v_source
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and p.proname = 'rpc_verification_bundle_v1'
  order by p.oid desc
  limit 1;

  if v_source is null then
    raise exception 'rpc_verification_bundle_v1 is missing';
  end if;

  if strpos(v_source, 'merge_records') = 0 then
    if strpos(v_source, v_old_devices) = 0 then
      raise exception 'the Link 1 device export block no longer matches the expected shape';
    end if;
    v_source := replace(v_source, v_old_devices, v_new_devices);
    if strpos(v_source, v_old_return) = 0 then
      raise exception 'the bundle return block no longer matches the expected shape';
    end if;
    v_source := replace(v_source, v_old_return, v_new_return);
    execute v_source;
  end if;
end
$$;

commit;
