-- 72 — device sync proofs and external witness anchoring (KB-W12-02E, W12-02 split custody).
--
-- Three gaps this migration closes:
--
--   1. `rpc_sync_v1` accepted a signed batch but wrote no `device_sync_proofs` row, and the
--      table had no ordering: a dropped batch #42 was invisible until #43 happened to fail
--      a fingerprint check. Each accepted sync batch now records its `cycle_id`, the key
--      fingerprint and optional device signature, and a per-device `sync_seq` whose
--      `prev_batch_sha256` must be the previous accepted batch. A missing predecessor is
--      refused loudly (`PT409 SYNC_PROOF_CHAIN_BROKEN`).
--
--   2. `witness_checkpoints` only held the per-host catalogue digest chain. It now also
--      holds per-family external checkpoints (`checkpoint_seq`, canonical `checkpoint_object`,
--      `witness_kind`, `witness_receipt`, `anchored_at`) so the anchoring daemon can resume a
--      series after a restart and `W12-02F` can export a verification bundle from the database.
--      The catalogue rows keep `family_id NULL` and behave exactly as before.
--
--   3. High-stakes audit actions need an immediate anchor rather than waiting for the hour.
--      `witness_anchor_requests` is a zero-PII queue written by an `AFTER INSERT` trigger on
--      `audit_log`; the anchoring daemon consumes the queue when it records the checkpoint.
--
-- Zero-PII: the public checkpoint body carries only salted SHA-256 digests, chain hashes and
-- event counts. The salt lives in `witness_config` (REVOKE ALL, definer readers only).
--
-- Who may anchor: the daemon presents a `pd_witness_worker` token. The role has no table
-- access and execute on exactly the two job functions below, mirroring `pd_embed_worker`.
begin;

-- ---------------------------------------------------------------------------
-- 1. device_sync_proofs: chain the batches a phone sent
-- ---------------------------------------------------------------------------
alter table public.device_sync_proofs
  add column if not exists sync_seq bigint,
  add column if not exists prev_batch_sha256 text,
  add column if not exists cycle_id text;

comment on column public.device_sync_proofs.sync_seq is
  'Per-device order in which batches were accepted. Monotonic; a gap is evidence, not an inference.';
comment on column public.device_sync_proofs.prev_batch_sha256 is
  'batch_sha256 of the previous accepted batch for this device, or 64 zeroes for the first.';
comment on column public.device_sync_proofs.cycle_id is
  'The phone''s envelope cycle_id when the batch arrived through rpc_sync_v1.';

-- Historical rows predate the chain columns. Give them a deterministic order within each
-- device (received_at, id) and a matching predecessor. The immutability guard is disabled
-- for this one backfill and restored immediately after, in the same transaction.
-- pd-backfill: existing rows ordered by (received_at, id) per device with the previous batch_sha256 or 64 zeroes.
alter table public.device_sync_proofs disable trigger device_sync_proofs_no_update;
with ordered as (
  select id,
         row_number() over (partition by device_id order by received_at, id) as seq,
         lag(batch_sha256) over (partition by device_id order by received_at, id) as prev
  from public.device_sync_proofs
)
update public.device_sync_proofs p
   set sync_seq = o.seq,
       prev_batch_sha256 = coalesce(o.prev, repeat('0', 64))
  from ordered o
 where p.id = o.id;
alter table public.device_sync_proofs enable always trigger device_sync_proofs_no_update;

alter table public.device_sync_proofs
  alter column sync_seq set not null,
  alter column prev_batch_sha256 set not null;

alter table public.device_sync_proofs
  drop constraint if exists device_sync_proofs_chain_shape;
alter table public.device_sync_proofs
  add constraint device_sync_proofs_chain_shape
  check (
    sync_seq >= 1
    and prev_batch_sha256 ~ '^[0-9a-f]{64}$'
    and (cycle_id is null or length(cycle_id) between 1 and 200)
  );

create unique index if not exists device_sync_proofs_device_seq
  on public.device_sync_proofs (device_id, sync_seq);

-- The trigger assigns seq/prev when the caller did not, and refuses any caller who supplies
-- a pair that does not continue the device's accepted stream. Serialised per device.
create or replace function public.pd_device_sync_proof_chain()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_last_seq bigint;
  v_last_batch text;
begin
  perform pg_advisory_xact_lock(hashtext('public.device_sync_proofs:' || new.device_id::text));

  -- A retry of the same batch is the same event; ON CONFLICT (device_id, batch_sha256) will
  -- turn this row into a no-op. Returning before the continuity check keeps a network retry
  -- idempotent without weakening the refusal for a genuinely different batch. The columns
  -- are still filled because NOT NULL is checked before the conflict arbiter resolves.
  if exists (
    select 1 from public.device_sync_proofs p
    where p.device_id = new.device_id and p.batch_sha256 = new.batch_sha256
  ) then
    select p.sync_seq, p.prev_batch_sha256 into new.sync_seq, new.prev_batch_sha256
    from public.device_sync_proofs p
    where p.device_id = new.device_id and p.batch_sha256 = new.batch_sha256
    limit 1;
    return new;
  end if;

  select p.sync_seq, p.batch_sha256 into v_last_seq, v_last_batch
  from public.device_sync_proofs p
  where p.device_id = new.device_id
  order by p.sync_seq desc
  limit 1;

  if new.sync_seq is null then
    new.sync_seq := coalesce(v_last_seq, 0) + 1;
  elsif new.sync_seq <> coalesce(v_last_seq, 0) + 1 then
    raise exception using errcode = 'PT409', message = 'SYNC_PROOF_CHAIN_BROKEN',
      detail = format('expected sync_seq %s for this device, got %s',
                      coalesce(v_last_seq, 0) + 1, new.sync_seq);
  end if;

  if v_last_batch is null then
    new.prev_batch_sha256 := repeat('0', 64);
  end if;
  if new.prev_batch_sha256 is null then
    new.prev_batch_sha256 := v_last_batch;
  elsif new.prev_batch_sha256 <> v_last_batch then
    raise exception using errcode = 'PT409', message = 'SYNC_PROOF_CHAIN_BROKEN',
      detail = 'prev_batch_sha256 does not name the previous accepted batch';
  end if;

  return new;
end;
$$;

revoke all on function public.pd_device_sync_proof_chain() from public, anon, authenticated;

drop trigger if exists device_sync_proofs_chain on public.device_sync_proofs;
create trigger device_sync_proofs_chain
  before insert on public.device_sync_proofs
  for each row execute function public.pd_device_sync_proof_chain();

-- rpc_sync_v1 rebuilt from its newest definition (20261209200000_s0_1a2_state_machines.sql)
-- with one addition: after the accepted envelope it records the batch proof. The response
-- keys are unchanged because the Android client pins them.
create or replace function public.rpc_sync_v1(p_envelope jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_family uuid;
  v_device_key text;
  v_events jsonb;
  v_usage jsonb;
  v_result_events jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_result_usage jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_policy jsonb;
  v_commands jsonb;
  v_cycle text;
  v_proof jsonb;
  v_fingerprint text;
  v_signature text;
  v_envelope_version smallint;
  v_batch_sha text;
  v_seq_from bigint;
  v_seq_to bigint;
begin
  v_device := public.current_device_id();
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  -- R8-03: take the device row for the whole envelope. Every writer this function calls
  -- re-enters the same lock, so a revoke that arrives mid-envelope either waits for this
  -- transaction or wins the race and makes the next call refuse: there is no interleaving
  -- where usage is stored for a phone the family has just removed.
  v_family := public.pd_require_active_device(v_device, true);

  if jsonb_typeof(p_envelope) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'envelope must be an object';
  end if;

  if octet_length(p_envelope::text) > 1048576 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'envelope exceeds 1 MB';
  end if;

  v_usage := p_envelope -> 'usage';
  if jsonb_typeof(v_usage) = 'array' and jsonb_array_length(v_usage) > 0 then
    v_result_usage := public.rpc_ingest_usage_v1(v_usage);
  end if;

  v_events := p_envelope -> 'events';
  if jsonb_typeof(v_events) = 'array' and jsonb_array_length(v_events) > 0 then
    v_result_events := public.rpc_ingest_events_v1(v_events);
  end if;

  if jsonb_typeof(p_envelope -> 'heartbeat') = 'object' then
    perform public.rpc_heartbeat_v1(p_envelope -> 'heartbeat');
  end if;

  -- The batch proof. A v1 client sends no `proof` object: the row still records the batch
  -- digest, the device's registered key fingerprint and zeroes for the signature, because
  -- "the server received this batch" is true regardless of what the caller offered. A
  -- proof that names a fingerprint other than the device's registered one is refused, not
  -- silently replaced. Signature verification needs the device public key and belongs to
  -- the verifier, not to PostgreSQL (no Ed25519 primitive in the server).
  v_cycle := nullif(btrim(coalesce(p_envelope ->> 'cycle_id', '')), '');
  v_proof := case
               when jsonb_typeof(p_envelope -> 'proof') = 'object' then p_envelope -> 'proof'
               else '{}'::jsonb
             end;
  select d.key_fingerprint into v_device_key from public.devices d where d.id = v_device;

  v_fingerprint := nullif(btrim(coalesce(
    v_proof ->> 'device_key_fingerprint', v_proof ->> 'key_fingerprint', '')), '');
  if v_fingerprint is not null and v_device_key is not null and v_fingerprint <> v_device_key then
    raise exception using errcode = 'PT403', message = 'DEVICE_PROOF_MISMATCH',
      detail = 'the proof names a key fingerprint that is not this phone''s';
  end if;
  v_fingerprint := coalesce(v_fingerprint, v_device_key);

  v_signature := nullif(btrim(coalesce(
    v_proof ->> 'device_signature', v_proof ->> 'proof_signature', '')), '');
  if v_signature is not null and length(v_signature) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof signature is unexpectedly short';
  end if;
  if v_signature is not null and length(v_signature) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'proof signature is at most 512 characters';
  end if;
  v_envelope_version := case when v_signature is not null then 2 else 1 end;

  if jsonb_typeof(v_events) = 'array' and jsonb_array_length(v_events) > 0 then
    v_batch_sha := coalesce(nullif(v_proof ->> 'batch_sha256', ''), encode(extensions.digest(coalesce(v_events, '[]'::jsonb)::text, 'sha256'), 'hex'));
    if v_batch_sha !~ '^[0-9a-f]{64}$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'proof batch_sha256 must be a lowercase SHA-256 hex digest';
    end if;

    select min(case when (e ->> 'local_seq') ~ '^[0-9]{1,18}$' then (e ->> 'local_seq')::bigint end),
           max(case when (e ->> 'local_seq') ~ '^[0-9]{1,18}$' then (e ->> 'local_seq')::bigint end)
      into v_seq_from, v_seq_to
    from jsonb_array_elements(v_events) e;

    insert into public.device_sync_proofs (
      family_id, device_id, batch_sha256, envelope_version, local_seq_from, local_seq_to,
      event_count, key_fingerprint, proof_signature, proof_kind, cycle_id
    ) values (
      v_family, v_device, v_batch_sha, v_envelope_version, v_seq_from, v_seq_to,
      jsonb_array_length(v_events), v_fingerprint, v_signature, 'sync', v_cycle
    )
    on conflict (device_id, batch_sha256) do nothing;
  end if;

  v_policy := public.rpc_fetch_policy_v1();
  v_commands := public.rpc_fetch_commands_v1();

  return jsonb_build_object(
    'events', v_result_events,
    'usage', v_result_usage,
    'policy', v_policy,
    'commands', v_commands,
    'server_time', now()
  );
end;
$$;

-- ---------------------------------------------------------------------------
-- 2. Witness checkpoint rows for external anchors
-- ---------------------------------------------------------------------------
alter table public.witness_checkpoints
  add column if not exists family_id uuid references public.families(id) on delete cascade,
  add column if not exists checkpoint_seq bigint,
  add column if not exists checkpoint_object jsonb,
  add column if not exists witness_kind text not null default 'catalog',
  add column if not exists witness_receipt jsonb,
  add column if not exists anchored_at timestamptz,
  add column if not exists audit_seq bigint,
  add column if not exists audit_head_hash text,
  add column if not exists device_chains_merkle_root text,
  add column if not exists latest_policy_sha256 text;

comment on column public.witness_checkpoints.checkpoint_object is
  'The zero-PII checkpoint body the public log and the parent WORM bucket received (NULL on per-host catalogue rows).';
comment on column public.witness_checkpoints.witness_receipt is
  'Receipts for the sinks that accepted this checkpoint: worm key/sha, Rekor response, RFC 3161 token.';
comment on column public.witness_checkpoints.witness_kind is
  'catalog for the per-host schema digest rows; otherwise the external sinks joined with + (rekor, rfc3161, worm).';

alter table public.witness_checkpoints
  drop constraint if exists witness_checkpoints_scope;
alter table public.witness_checkpoints
  add constraint witness_checkpoints_scope check (
    (family_id is null and checkpoint_seq is null and checkpoint_object is null
      and witness_kind = 'catalog' and witness_receipt is null and anchored_at is null)
    or (family_id is not null and checkpoint_seq is not null and checkpoint_seq >= 1
      and checkpoint_object is not null and witness_kind in
        ('worm', 'rekor+worm', 'rfc3161+worm', 'rekor+rfc3161+worm')
      and witness_receipt is not null and anchored_at is not null)
  );

create unique index if not exists witness_checkpoints_family_seq
  on public.witness_checkpoints (family_id, checkpoint_seq)
  where family_id is not null;

-- The delete guard becomes the shared tenant guard so a family purge can cascade, while an
-- ordinary delete (including any catalogue row) is still APPEND_ONLY.
drop trigger if exists witness_checkpoints_delete_guard on public.witness_checkpoints;
create trigger witness_checkpoints_delete_guard
  before delete on public.witness_checkpoints
  for each row execute function public.guard_tenant_delete();
alter table public.witness_checkpoints enable always trigger witness_checkpoints_delete_guard;

-- ---------------------------------------------------------------------------
-- 3. The salt and the zero-PII helpers
-- ---------------------------------------------------------------------------
create table if not exists public.witness_config (
  singleton boolean primary key default true check (singleton),
  witness_salt text not null check (length(witness_salt) >= 32),
  created_at timestamptz not null default now()
);

comment on table public.witness_config is
  'The host-only salt used to turn family and device UUIDs into the digests a public checkpoint may carry. No API role reads it.';

alter table public.witness_config enable row level security;
revoke all on public.witness_config from public, anon, authenticated;

insert into public.witness_config (singleton, witness_salt)
values (true, encode(extensions.gen_random_bytes(32), 'hex'))
on conflict (singleton) do nothing;

create or replace function public.pd_witness_salt()
returns text
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select witness_salt from public.witness_config where singleton;
$$;

revoke all on function public.pd_witness_salt() from public, anon, authenticated;

create or replace function public.pd_witness_family_sha256(p_family uuid)
returns text
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select left(encode(extensions.digest(
    coalesce((select witness_salt from public.witness_config where singleton), 'unset') || '|family|' || p_family::text,
    'sha256'), 'hex'), 32);
$$;

create or replace function public.pd_witness_device_sha256(p_device uuid)
returns text
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select left(encode(extensions.digest(
    coalesce((select witness_salt from public.witness_config where singleton), 'unset') || '|device|' || p_device::text,
    'sha256'), 'hex'), 32);
$$;

revoke all on function public.pd_witness_family_sha256(uuid) from public, anon, authenticated;
revoke all on function public.pd_witness_device_sha256(uuid) from public, anon, authenticated;

create or replace function public.pd_witness_device_heads(p_family uuid)
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id_sha256', s.device_hash,
           'last_sync_seq', s.last_sync_seq,
           'last_batch_sha256', s.batch_sha256
         ) order by s.device_hash), '[]'::jsonb)
  from (
    select public.pd_witness_device_sha256(d.id) as device_hash,
           coalesce(lp.local_seq_to, lp.sync_seq, 0) as last_sync_seq,
           lp.batch_sha256
    from public.devices d
    join lateral (
      select p.local_seq_to, p.sync_seq, p.batch_sha256
      from public.device_sync_proofs p
      where p.device_id = d.id
      order by p.sync_seq desc, p.received_at desc, p.id desc
      limit 1
    ) lp on true
    where d.family_id = p_family
  ) s;
$$;

revoke all on function public.pd_witness_device_heads(uuid) from public, anon, authenticated;

create or replace function public.pd_witness_merkle_root(p_family uuid)
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_leaves text[];
  v_next text[];
  v_index int;
  v_left text;
  v_right text;
begin
  select array_agg(encode(extensions.digest(
           (e ->> 'device_id_sha256') || '|' || (e ->> 'last_sync_seq') || '|' || (e ->> 'last_batch_sha256'),
           'sha256'), 'hex') order by e ->> 'device_id_sha256')
    into v_leaves
  from jsonb_array_elements(public.pd_witness_device_heads(p_family)) e;

  if v_leaves is null or coalesce(array_length(v_leaves, 1), 0) = 0 then
    return repeat('0', 64);
  end if;

  while array_length(v_leaves, 1) > 1 loop
    v_next := array[]::text[];
    for v_index in 1..array_length(v_leaves, 1) by 2 loop
      v_left := v_leaves[v_index];
      v_right := coalesce(v_leaves[v_index + 1], v_left);
      v_next := array_append(v_next, encode(extensions.digest(v_left || v_right, 'sha256'), 'hex'));
    end loop;
    v_leaves := v_next;
  end loop;
  return v_leaves[1];
end;
$$;

revoke all on function public.pd_witness_merkle_root(uuid) from public, anon, authenticated;

create or replace function public.pd_witness_daily_counts(p_family uuid)
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(jsonb_agg(jsonb_build_object('day', d.day, 'events', d.events) order by d.day), '[]'::jsonb)
  from (
    select to_char((r.observed_at at time zone 'UTC')::date, 'YYYY-MM-DD') as day,
           count(*)::int as events
    from (
      select de.observed_at
      from public.device_events de
      join public.devices dv on dv.id = de.device_id
      where dv.family_id = p_family
      union all
      select ae.observed_at
      from public.archived_device_events ae
      where ae.family_id = p_family
    ) r
    where r.observed_at > now() - interval '32 days'
    group by 1
  ) d;
$$;

revoke all on function public.pd_witness_daily_counts(uuid) from public, anon, authenticated;

create or replace function public.pd_witness_membership_sha256(p_family uuid)
returns text
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select encode(extensions.digest(
    coalesce((select witness_salt from public.witness_config where singleton), 'unset')
    || '|members|'
    || coalesce((
      select string_agg(m.user_id::text || ':' || m.role, '|' order by m.user_id::text)
      from public.family_memberships m
      where m.family_id = p_family and m.status = 'active'
    ), ''), 'sha256'), 'hex');
$$;

revoke all on function public.pd_witness_membership_sha256(uuid) from public, anon, authenticated;

create or replace function public.pd_witness_emergency_stop_devices(p_family uuid)
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(jsonb_agg(public.pd_witness_device_sha256(d.id) order by public.pd_witness_device_sha256(d.id)), '[]'::jsonb)
  from public.devices d
  where d.family_id = p_family
    and exists (
      select 1
      from public.commands c
      where c.device_id = d.id
        and c.kind = 'emergency_stop_collection'
        and c.state in ('queued', 'delivered', 'applied')
        and c.issued_at > coalesce((
          select max(r.issued_at)
          from public.commands r
          where r.device_id = d.id
            and r.kind = 'resume_collection'
            and r.state in ('queued', 'delivered', 'applied')
        ), '-infinity'::timestamptz)
    );
$$;

revoke all on function public.pd_witness_emergency_stop_devices(uuid) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 4. Event-triggered anchor queue
-- ---------------------------------------------------------------------------
create table if not exists public.witness_anchor_requests (
  id bigint generated always as identity primary key,
  family_id uuid not null references public.families(id) on delete cascade,
  action text not null check (length(action) between 1 and 64),
  requested_at timestamptz not null default now(),
  consumed_at timestamptz
);

create index if not exists witness_anchor_requests_pending_idx
  on public.witness_anchor_requests (family_id, requested_at)
  where consumed_at is null;

alter table public.witness_anchor_requests enable row level security;
revoke all on public.witness_anchor_requests from public, anon, authenticated;

create or replace function public.pd_guard_witness_request_update()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if new.id is distinct from old.id
     or new.family_id is distinct from old.family_id
     or new.action is distinct from old.action
     or new.requested_at is distinct from old.requested_at
     or (old.consumed_at is not null and new.consumed_at is distinct from old.consumed_at) then
    raise exception using errcode = 'PT403', message = 'APPEND_ONLY',
      detail = 'witness_anchor_requests may only be consumed once';
  end if;
  return new;
end;
$$;

revoke all on function public.pd_guard_witness_request_update() from public, anon, authenticated;

drop trigger if exists witness_anchor_requests_update_guard on public.witness_anchor_requests;
create trigger witness_anchor_requests_update_guard
  before update on public.witness_anchor_requests
  for each row execute function public.pd_guard_witness_request_update();
drop trigger if exists witness_anchor_requests_delete_guard on public.witness_anchor_requests;
create trigger witness_anchor_requests_delete_guard
  before delete on public.witness_anchor_requests
  for each row execute function public.guard_tenant_delete();
drop trigger if exists witness_anchor_requests_truncate_guard on public.witness_anchor_requests;
create trigger witness_anchor_requests_truncate_guard
  before truncate on public.witness_anchor_requests
  for each statement execute function public.deny_truncate();

create or replace function public.pd_enqueue_witness_anchor()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if new.action in (
    'PUBLISH_POLICY', 'UNENROLL_DEVICE_OWNER', 'CONSENT_GRANTED',
    'DELETE_FAMILY', 'FAMILY_DELETION_REQUESTED'
  ) then
    insert into public.witness_anchor_requests (family_id, action)
    values (new.family_id, new.action);
  end if;
  return new;
exception
  when others then
    -- The audit row is the evidence; a queue write must never be able to refuse it.
    raise warning 'witness anchor enqueue failed for %: %', new.action, sqlerrm;
    return new;
end;
$$;

revoke all on function public.pd_enqueue_witness_anchor() from public, anon, authenticated;

drop trigger if exists audit_log_witness_anchor on public.audit_log;
create trigger audit_log_witness_anchor
  after insert on public.audit_log
  for each row execute function public.pd_enqueue_witness_anchor();

-- ---------------------------------------------------------------------------
-- 5. The two job functions the witness daemon may call
-- ---------------------------------------------------------------------------
create or replace function public.job_witness_checkpoint_inputs_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_families jsonb;
begin
  select coalesce(jsonb_agg(item order by item ->> 'family_id_sha256'), '[]'::jsonb)
    into v_families
  from (
    select jsonb_build_object(
      'family_id', f.id,
      'family_id_sha256', public.pd_witness_family_sha256(f.id),
      'checkpoint_seq', coalesce(latest.checkpoint_seq, 0) + 1,
      'prev_checkpoint_sha256', coalesce(latest.checkpoint_sha256, repeat('0', 64)),
      'last_anchored_at', latest.anchored_at,
      'audit_seq', coalesce(fc.seq, 0),
      'audit_head_hash', coalesce(fc.head_hash, repeat('0', 64)),
      'device_chains_merkle_root', public.pd_witness_merkle_root(f.id),
      'device_batch_heads', public.pd_witness_device_heads(f.id),
      'latest_policy_sha256', coalesce((
        select pr.body_sha256
        from public.policy_revisions pr
        where pr.family_id = f.id
        order by pr.published_at desc, pr.id desc
        limit 1
      ), repeat('0', 64)),
      'daily_counts', public.pd_witness_daily_counts(f.id),
      'membership_set_sha256', public.pd_witness_membership_sha256(f.id),
      'emergency_stop_devices', public.pd_witness_emergency_stop_devices(f.id),
      'pending_actions', coalesce((
        select jsonb_agg(a order by a)
        from (
          select distinct r.action as a
          from public.witness_anchor_requests r
          where r.family_id = f.id and r.consumed_at is null
        ) pending
      ), '[]'::jsonb)
    ) as item
    from public.families f
    left join public.family_chain fc on fc.family_id = f.id
    left join lateral (
      select w.checkpoint_seq, w.checkpoint_sha256, w.anchored_at
      from public.witness_checkpoints w
      where w.family_id = f.id
      order by w.checkpoint_seq desc
      limit 1
    ) latest on true
    where f.deletion_state <> 'deleted'
  ) x;

  return jsonb_build_object('generated_at', now(), 'families', v_families);
end;
$$;

revoke all on function public.job_witness_checkpoint_inputs_v1() from public, anon, authenticated;

create or replace function public.pd_witness_kind(p_witnesses jsonb)
returns text
language plpgsql
immutable
as $$
declare
  v_parts text[] := array[]::text[];
begin
  if jsonb_typeof(p_witnesses) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'witness receipts must be an object';
  end if;
  if jsonb_typeof(p_witnesses -> 'rekor') = 'object' then v_parts := array_append(v_parts, 'rekor'); end if;
  if jsonb_typeof(p_witnesses -> 'tsa') = 'object' then v_parts := array_append(v_parts, 'rfc3161'); end if;
  if jsonb_typeof(p_witnesses -> 'worm') = 'object' then v_parts := array_append(v_parts, 'worm'); end if;
  if not ('worm' = any (v_parts)) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a family witness checkpoint needs a WORM bucket receipt';
  end if;
  return array_to_string(v_parts, '+');
end;
$$;

revoke all on function public.pd_witness_kind(jsonb) from public, anon, authenticated;

create or replace function public.job_record_witness_anchor_v1(
  p_family uuid,
  p_checkpoint_seq bigint,
  p_prev_sha256 text,
  p_object jsonb,
  p_checkpoint_sha256 text,
  p_witnesses jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_expected_seq bigint;
  v_prev text;
  v_kind text;
  v_anchored_at timestamptz;
begin
  if p_family is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'family required';
  end if;
  if p_object is null or jsonb_typeof(p_object) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'checkpoint object required';
  end if;
  if p_checkpoint_sha256 !~ '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint digest must be a sha256 hex string';
  end if;
  if coalesce(p_object ->> 'v', '') <> '2' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED', detail = 'checkpoint v must be 2';
  end if;
  if p_object ->> 'family_id_sha256' is distinct from public.pd_witness_family_sha256(p_family) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint family_id_sha256 does not belong to this family';
  end if;
  if p_object ->> 'checkpoint_seq' !~ '^[0-9]{1,18}$'
     or p_object ->> 'audit_seq' !~ '^[0-9]{1,18}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint sequence fields must be bounded decimal integers';
  end if;
  if (p_object ->> 'checkpoint_seq')::bigint is distinct from p_checkpoint_seq then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint_seq disagrees with the object';
  end if;
  if p_object ->> 'audit_head_hash' is null
     or p_object ->> 'audit_head_hash' !~ '^[0-9a-f]{64}$'
     or p_object ->> 'device_chains_merkle_root' !~ '^[0-9a-f]{64}$'
     or p_object ->> 'latest_policy_sha256' !~ '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'checkpoint hashes must be sha256 hex strings';
  end if;

  v_kind := public.pd_witness_kind(p_witnesses);
  begin
    v_anchored_at := nullif(p_object ->> 'anchored_at', '')::timestamptz;
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'anchored_at must be a valid timestamp';
  end;
  if v_anchored_at is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'anchored_at required';
  end if;

  perform pg_advisory_xact_lock(hashtext('public.witness_checkpoints:' || p_family::text));

  select coalesce(max(w.checkpoint_seq), 0) + 1,
         coalesce((select w.checkpoint_sha256
                   from public.witness_checkpoints w
                   where w.family_id = p_family
                   order by w.checkpoint_seq desc
                   limit 1), repeat('0', 64))
    into v_expected_seq, v_prev
  from public.witness_checkpoints w
  where w.family_id = p_family;

  if p_checkpoint_seq <> v_expected_seq then
    raise exception using errcode = 'PT409', message = 'CHECKPOINT_SEQUENCE_BROKEN',
      detail = format('expected checkpoint_seq %s, got %s', v_expected_seq, p_checkpoint_seq);
  end if;
  if p_prev_sha256 is distinct from v_prev then
    raise exception using errcode = 'PT409', message = 'CHECKPOINT_CHAIN_BROKEN',
      detail = 'prev_checkpoint_sha256 does not name the previous recorded checkpoint';
  end if;

  insert into public.witness_checkpoints (
    checkpoint_sha256, previous_sha256, catalog_digest, created_at,
    family_id, checkpoint_seq, checkpoint_object, witness_kind, witness_receipt,
    anchored_at, audit_seq, audit_head_hash, device_chains_merkle_root,
    latest_policy_sha256
  ) values (
    p_checkpoint_sha256, p_prev_sha256, '{}'::jsonb, now(),
    p_family, p_checkpoint_seq, p_object, v_kind, p_witnesses,
    v_anchored_at, (p_object ->> 'audit_seq')::bigint, p_object ->> 'audit_head_hash',
    p_object ->> 'device_chains_merkle_root', p_object ->> 'latest_policy_sha256'
  );

  update public.witness_anchor_requests
     set consumed_at = now()
   where family_id = p_family
     and consumed_at is null;

  return jsonb_build_object(
    'checkpoint_seq', p_checkpoint_seq,
    'checkpoint_sha256', p_checkpoint_sha256,
    'witness_kind', v_kind);
end;
$$;

revoke all on function public.job_record_witness_anchor_v1(uuid, bigint, text, jsonb, text, jsonb)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 6. A narrow role for the anchoring daemon
-- ---------------------------------------------------------------------------
do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'pd_witness_worker') then
    create role pd_witness_worker nologin noinherit nobypassrls;
  end if;
exception
  when insufficient_privilege then
    raise notice 'cannot create pd_witness_worker from this session: %', sqlerrm;
end $$;

do $$
begin
  execute 'alter role pd_witness_worker nobypassrls';
exception
  when insufficient_privilege or undefined_object then
    raise notice 'cannot restate NOBYPASSRLS on pd_witness_worker: %', sqlerrm;
end $$;

do $$
begin
  execute 'grant usage on schema public to pd_witness_worker';
  execute 'grant execute on function public.job_witness_checkpoint_inputs_v1() to pd_witness_worker';
  execute 'grant execute on function public.job_record_witness_anchor_v1(uuid, bigint, text, jsonb, text, jsonb) to pd_witness_worker';
exception
  when insufficient_privilege or undefined_object then
    raise notice 'cannot grant witness worker privileges: %', sqlerrm;
end $$;

-- PostgREST can only `set role` to a role `authenticator` is a member of; a clean-room
-- PostgreSQL has no authenticator, so the grant is conditional exactly as the embed worker.
do $$
begin
  if exists (select 1 from pg_roles where rolname = 'authenticator') then
    execute 'grant pd_witness_worker to authenticator';
  else
    raise notice 'no authenticator role: grant pd_witness_worker to authenticator by hand';
  end if;
end $$;

do $$
begin
  perform pg_notify('pgrst', 'reload schema');
exception
  when others then
    null;
end $$;

commit;
