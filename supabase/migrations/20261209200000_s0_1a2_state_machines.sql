-- Wave S0-1 Stage 2 — the six state machines behind enrolment, invitations, custody,
-- usage evidence and the app inventory (R8-03, R8-02, R9-SM-02, R9-SM-03, R7-01, R7-02).
--
-- Everything here is one of two shapes: a lock taken before a decision, or a rule that
-- makes an unproved write impossible. There is no third shape. Where a decision was
-- previously made from a read, it is now made under a row lock, because a read followed
-- by a write is not a state machine — it is a race with a comment.
--
--   R8-03  rpc_sync_v1 and ingest_events_for_device lock the device row and refuse a phone
--          that is not active, or whose household is being deleted.
--   R8-02  rpc_claim_same_email_v1 refuses an anonymous session, audits every invocation,
--          and under split custody needs the second parent's key.
--   R9-SM-02  an invite with an address can only be accepted by that address; anonymous
--          sessions cannot accept one; adding, removing or demoting a parent needs both
--          custody keys once a household has registered two.
--   R9-SM-03  an `install_id` cannot move another household's live device row, and a
--          K_device swap needs attested re-enrolment or both parents.
--   R7-01  every usage bucket names the device batch it arrived in, and each witness
--          checkpoint carries a Merkle root over that day's buckets.
--   R7-02  a capture block must appear in the household's newest signed policy, and an
--          app label may only change together with a new device batch proof.
--
-- Custody is expressed once, in `family_authorizations`: a household is "latched" when two
-- parents have registered custody keys, and from then on the listed actions need one
-- signature from each of two distinct key holders. The server cannot verify a signature
-- (there is no Ed25519 in Postgres), so it verifies what it can: that the fingerprint is a
-- registered active key of an active parent of this household, that the two approvals come
-- from two different people, and that the authorization is recent and single-use.

-- ---------------------------------------------------------------------------
-- 1. Two primitives: who the caller is, and what device they are touching
-- ---------------------------------------------------------------------------

-- `is_anonymous` travels in the JWT on hosted Supabase and sits in auth.users on the
-- shim; both are consulted, and neither is assumed to exist. An anonymous session has no
-- email and no name, so it can hold a device's token but never a person's authority.
create or replace function public.pd_is_anonymous()
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce((auth.jwt() ->> 'is_anonymous')::boolean, false);
$$;

-- Internal predicates: callable by the SECURITY DEFINER functions that ask them, not by a
-- client. A caller who could ask "is this family latched?" about any uuid would learn
-- something about a household they cannot see.
revoke all on function public.pd_is_anonymous() from public, anon, authenticated;
grant execute on function public.pd_is_anonymous() to service_role;

create or replace function public.pd_user_is_anonymous(p_user uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(
    (select (to_jsonb(u) ->> 'is_anonymous')::boolean
       from auth.users u where u.id = p_user), false);
$$;

revoke all on function public.pd_user_is_anonymous(uuid) from public, anon, authenticated;
grant execute on function public.pd_user_is_anonymous(uuid) to service_role;

-- The one way an ingest path is allowed to name a device. It locks the row (so a revoke
-- cannot commit between the check and the write), refuses a device that is not active, and
-- refuses a household that is on its way out — a pending deletion is not a reason to keep
-- accepting the very data that is about to be erased.
--
-- `for share` is the lock; the writers that follow with `devices.last_seen_at` ask for
-- `for no key update` instead, because two FOR SHARE holders that both upgrade deadlock,
-- and a deadlock in the sync path is a phone retrying for no reason. Both modes conflict
-- with the row lock a revoke takes, which is what the ordering needs.
create or replace function public.pd_require_active_device(
  p_device uuid,
  p_exclusive boolean default false
)
returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_state text;
  v_deletion text;
  v_sql text;
begin
  if p_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_exclusive then
    v_sql := 'select d.family_id, d.enrollment_state, f.deletion_state
                from public.devices d
                join public.families f on f.id = d.family_id
               where d.id = $1
               for no key update of d';
  else
    v_sql := 'select d.family_id, d.enrollment_state, f.deletion_state
                from public.devices d
                join public.families f on f.id = d.family_id
               where d.id = $1
               for share of d';
  end if;

  execute v_sql into v_family, v_state, v_deletion using p_device;

  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_state <> 'active' then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = format('device is %s, not active', v_state);
  end if;

  if v_deletion <> 'active' then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'the household is pending deletion';
  end if;

  return v_family;
end;
$$;

revoke all on function public.pd_require_active_device(uuid, boolean)
  from public, anon, authenticated;

-- A batch the device sent becomes one row of evidence before anything derived from it is
-- stored. `batch_sha256` is the SHA-256 of the payload as received, so re-sending the same
-- batch is idempotent and a later edit to a derived row is a mismatch against the proof.
create or replace function public.pd_record_device_batch_proof(
  p_family uuid,
  p_device uuid,
  p_batch jsonb
)
returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_sha text;
  v_id uuid;
  v_count int := 0;
begin
  if p_batch is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch required';
  end if;

  if jsonb_typeof(p_batch) = 'array' then
    v_count := jsonb_array_length(p_batch);
  end if;

  v_sha := encode(extensions.digest(p_batch::text, 'sha256'), 'hex');

  insert into public.device_sync_proofs (
    family_id, device_id, batch_sha256, envelope_version, event_count)
  values (p_family, p_device, v_sha, 1, v_count)
  on conflict (device_id, batch_sha256) do nothing
  returning id into v_id;

  if v_id is null then
    select p.id into v_id
    from public.device_sync_proofs p
    where p.device_id = p_device and p.batch_sha256 = v_sha;
  end if;

  return v_id;
end;
$$;

revoke all on function public.pd_record_device_batch_proof(uuid, uuid, jsonb)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 2. Custody: two keys, two people, one decision
-- ---------------------------------------------------------------------------

create table if not exists public.family_authorizations (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  action text not null check (action in (
    'add_parent', 'remove_parent', 'demote_parent',
    'claim_same_email', 'device_key_swap', 'device_transfer')),
  target_user uuid references public.users(id) on delete cascade,
  target_device uuid references public.devices(id) on delete cascade,
  target_fingerprint text,
  state text not null default 'pending' check (state in ('pending', 'approved', 'consumed', 'expired')),
  created_by uuid references public.users(id) on delete set null,
  created_at timestamptz not null default now(),
  approved_at timestamptz,
  expires_at timestamptz not null default now() + interval '15 minutes',
  consumed_at timestamptz
);

comment on table public.family_authorizations is
  'One custody decision per row: an action, its subject, and the K_parent approvals it gathered. Approved at two distinct key holders, single-use, 15 minutes old at most.';

create index if not exists family_authorizations_lookup
  on public.family_authorizations (family_id, action, state, expires_at);

create table if not exists public.family_authorization_approvals (
  authorization_id uuid not null
    references public.family_authorizations(id) on delete cascade,
  -- Denormalised on purpose: the delete guard has to know which household an approval
  -- belongs to while a cascade is removing the authorization it names, and at that point
  -- the parent row is already gone.
  family_id uuid not null references public.families(id) on delete cascade,
  user_id uuid not null references public.users(id) on delete cascade,
  key_fingerprint text not null check (length(key_fingerprint) >= 8),
  signature text not null check (length(signature) >= 32),
  approved_at timestamptz not null default now(),
  primary key (authorization_id, user_id)
);

comment on table public.family_authorization_approvals is
  'One signature per parent per authorization. The fingerprint must be an active K_parent of the household; the signature itself is opaque here (Postgres has no Ed25519).';

alter table public.family_authorizations enable row level security;
alter table public.family_authorization_approvals enable row level security;
revoke all on public.family_authorizations, public.family_authorization_approvals
  from public, anon, authenticated;

-- An approval is evidence: it may be created and, when a household is deleted, removed.
drop trigger if exists family_authorization_approvals_no_update
  on public.family_authorization_approvals;
create trigger family_authorization_approvals_no_update
  before update on public.family_authorization_approvals
  for each row execute function public.deny_update();

create or replace function public.pd_guard_authorization_delete()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if public.pd_purge_permitted(old.family_id) then
    return old;
  end if;

  raise exception using errcode = 'PT403', message = 'APPEND_ONLY',
    detail = tg_table_name;
end;
$$;

revoke all on function public.pd_guard_authorization_delete()
  from public, anon, authenticated;

drop trigger if exists family_authorizations_no_delete on public.family_authorizations;
create trigger family_authorizations_no_delete
  before delete on public.family_authorizations
  for each row execute function public.pd_guard_authorization_delete();

drop trigger if exists family_authorization_approvals_no_delete
  on public.family_authorization_approvals;
create trigger family_authorization_approvals_no_delete
  before delete on public.family_authorization_approvals
  for each row execute function public.pd_guard_authorization_delete();

-- A household is latched once two *different* parents have registered custody keys. It is
-- derived rather than flagged: a flag is one more thing a compromise could set, and the
-- keys are the fact that matters.
create or replace function public.pd_family_latched(p_family uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_parent_keys k
    where k.family_id = p_family
      and k.status = 'active'
    group by k.family_id
    having count(distinct k.user_id) >= 2
  );
$$;

revoke all on function public.pd_family_latched(uuid) from public, anon, authenticated;
grant execute on function public.pd_family_latched(uuid) to service_role;

-- Non-raising form: returns the authorization it consumed, or NULL. Callers that want to
-- refuse with a sentence of their own (the claim) use this; callers that want the standard
-- refusal use pd_require_two_of_two below.
create or replace function public.pd_take_two_of_two(
  p_family uuid,
  p_action text,
  p_target_user uuid default null,
  p_target_device uuid default null,
  p_target_fingerprint text default null
)
returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_id uuid;
begin
  select a.id into v_id
  from public.family_authorizations a
  where a.family_id = p_family
    and a.action = p_action
    and a.state = 'approved'
    and a.expires_at > now()
    and a.target_user is not distinct from p_target_user
    and a.target_device is not distinct from p_target_device
    and a.target_fingerprint is not distinct from p_target_fingerprint
  order by a.approved_at
  limit 1
  for update;

  if v_id is null then
    return null;
  end if;

  update public.family_authorizations
     set state = 'consumed', consumed_at = now()
   where id = v_id;

  return v_id;
end;
$$;

revoke all on function public.pd_take_two_of_two(uuid, text, uuid, uuid, text)
  from public, anon, authenticated;

create or replace function public.pd_require_two_of_two(
  p_family uuid,
  p_action text,
  p_target_user uuid default null,
  p_target_device uuid default null,
  p_target_fingerprint text default null
)
returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if not public.pd_family_latched(p_family) then
    return;
  end if;

  if public.pd_take_two_of_two(p_family, p_action, p_target_user, p_target_device,
                               p_target_fingerprint) is null then
    raise exception using errcode = 'PT403', message = 'SECOND_PARENT_REQUIRED',
      detail = format('%s under split custody needs both parents'' keys', p_action);
  end if;
end;
$$;

revoke all on function public.pd_require_two_of_two(uuid, text, uuid, uuid, text)
  from public, anon, authenticated;

-- Recording one parent's approval. The caller must be an active owner or parent *and* hold
-- an active custody key, so an approval always names a key the household registered.
create or replace function public.rpc_authorize_family_action_v1(
  p_family uuid,
  p_action text,
  p_key_fingerprint text,
  p_signature text,
  p_target_user uuid default null,
  p_target_device uuid default null,
  p_target_fingerprint text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_id uuid;
  v_approvals int;
  v_state text;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_action not in ('add_parent', 'remove_parent', 'demote_parent',
                      'claim_same_email', 'device_key_swap', 'device_transfer') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown family action';
  end if;

  if p_signature is null or length(p_signature) < 32 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a WebAuthn assertion is required';
  end if;

  if not exists (
    select 1 from public.family_parent_keys k
    where k.family_id = p_family
      and k.user_id = v_actor
      and k.status = 'active'
      and k.key_fingerprint = p_key_fingerprint
  ) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this key is not an active custody key of the household';
  end if;

  select a.id into v_id
  from public.family_authorizations a
  where a.family_id = p_family
    and a.action = p_action
    and a.state = 'pending'
    and a.expires_at > now()
    and a.target_user is not distinct from p_target_user
    and a.target_device is not distinct from p_target_device
    and a.target_fingerprint is not distinct from p_target_fingerprint
  order by a.created_at
  limit 1
  for update;

  if v_id is null then
    insert into public.family_authorizations (
      family_id, action, target_user, target_device, target_fingerprint, created_by)
    values (p_family, p_action, p_target_user, p_target_device, p_target_fingerprint, v_actor)
    returning id into v_id;
  end if;

  if exists (select 1 from public.family_authorization_approvals ap
              where ap.authorization_id = v_id and ap.user_id = v_actor) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this parent has already approved';
  end if;

  insert into public.family_authorization_approvals (
    authorization_id, family_id, user_id, key_fingerprint, signature)
  values (v_id, p_family, v_actor, p_key_fingerprint, p_signature);

  select count(*) into v_approvals
  from public.family_authorization_approvals ap
  where ap.authorization_id = v_id;

  select a.state into v_state
  from public.family_authorizations a where a.id = v_id;

  if v_approvals >= 2 then
    update public.family_authorizations
       set state = 'approved', approved_at = now()
     where id = v_id and state = 'pending';
    v_state := 'approved';
  end if;

  perform public.append_audit(
    p_family, 'user', v_actor, 'FAMILY_AUTHORIZATION_APPROVED', 'family', p_family,
    jsonb_build_object('action', p_action, 'authorization_id', v_id,
                       'fingerprint', p_key_fingerprint, 'approvals', v_approvals));

  return jsonb_build_object('authorization_id', v_id, 'state', v_state,
                            'approvals', v_approvals);
end;
$$;

revoke all on function public.rpc_authorize_family_action_v1(
  uuid, text, text, text, uuid, uuid, text) from public, anon;
grant execute on function public.rpc_authorize_family_action_v1(
  uuid, text, text, text, uuid, uuid, text) to authenticated;

-- ---------------------------------------------------------------------------
-- 3. Columns that make provenance a value rather than a convention
-- ---------------------------------------------------------------------------

-- `usage_buckets.sync_proof_id` and `device_apps.sync_proof_id` name the device batch the
-- row arrived in (R7-01, R7-02). `set null` on delete is deliberate: a household purge
-- removes the proof rows and the derived rows together, and a foreign key that refused the
-- order would turn a purge into an outage.
alter table public.usage_buckets
  add column if not exists sync_proof_id uuid
    references public.device_sync_proofs(id) on delete set null;

alter table public.device_apps
  add column if not exists sync_proof_id uuid
    references public.device_sync_proofs(id) on delete set null;

-- A capture block names the signed policy revision that carries it. The columns are set by
-- the trigger below, never by a caller: they are the answer to "which signed bytes said
-- this", and an answer the writer chooses is not an answer.
alter table public.app_capture_blocks
  add column if not exists policy_revision integer,
  add column if not exists policy_revision_id uuid
    references public.policy_revisions(id) on delete set null,
  add column if not exists policy_sha256 text;

-- The daily usage root a checkpoint witnesses (R7-01).
alter table public.witness_checkpoints
  add column if not exists usage_merkle_root text,
  add column if not exists usage_merkle_date date;

comment on column public.usage_buckets.sync_proof_id is
  'The device batch (device_sync_proofs) this bucket arrived in. NULL means the row predates provenance or was written outside rpc_ingest_usage_v1.';
comment on column public.device_apps.sync_proof_id is
  'The device batch this inventory row arrived in. A label may only change with a new one.';
comment on column public.app_capture_blocks.policy_revision is
  'The signed policy revision whose rules.capture.blocked_apps lists this package.';
comment on column public.witness_checkpoints.usage_merkle_root is
  'Deterministic Merkle root over usage_buckets for usage_merkle_date, recomputable from those rows.';

-- ---------------------------------------------------------------------------
-- 5. The capture block list belongs to the signed policy (R7-02)
-- ---------------------------------------------------------------------------
-- A block used to be a row a parent's request wrote directly. That let the server suppress
-- capture with nothing signed behind it — the one instruction a phone obeys to record less.
-- The list now lives in `rules.capture.blocked_apps` of a signed policy revision, and the
-- table is its projection: a row must name the revision that carries it, and a package the
-- newest signed revision does not list cannot be inserted or deleted here.
--
-- A device with no signed policy yet is the one exception, and it is a real state rather
-- than a hole: before the first publish the phone has no signed capture policy at all, so
-- the list is the only instruction it has. The rows written then carry no revision and can
-- never acquire one without a publish.

create or replace function public.pd_latest_signed_policy(p_device uuid)
returns public.policy_revisions
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  -- "Signed" is three facts this server can check: there is a signature, it is not a
  -- placeholder, and the body still hashes to what was signed. The signature itself is
  -- verified by the device (there is no Ed25519 in Postgres); a row whose body no longer
  -- matches its digest is not a signed policy in any useful sense.
  select r.*
  from public.policy_revisions r
  where r.device_id = p_device
    and r.superseded_at is null
    and coalesce(r.signature, '') <> ''
    and length(r.signature) >= 16
    and r.body_sha256 = encode(extensions.digest(r.body::text, 'sha256'), 'hex')
  order by r.revision desc
  limit 1;
$$;

revoke all on function public.pd_latest_signed_policy(uuid) from public, anon, authenticated;
grant execute on function public.pd_latest_signed_policy(uuid) to service_role;

create or replace function public.pd_policy_blocked_apps(p_body jsonb)
returns text[]
language sql
immutable
as $$
  select coalesce(array_agg(value order by value), '{}'::text[])
  from jsonb_array_elements_text(
         case when jsonb_typeof(p_body #> '{rules,capture,blocked_apps}') = 'array'
              then p_body #> '{rules,capture,blocked_apps}'
              else '[]'::jsonb
         end) value;
$$;

revoke all on function public.pd_policy_blocked_apps(jsonb) from public, anon, authenticated;
grant execute on function public.pd_policy_blocked_apps(jsonb) to service_role;

create or replace function public.pd_has_signed_policy(p_device uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select (public.pd_latest_signed_policy(p_device)).id is not null;
$$;

create or replace function public.pd_package_in_signed_policy(p_device uuid, p_package text)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select p_package = any (
    public.pd_policy_blocked_apps((public.pd_latest_signed_policy(p_device)).body));
$$;

revoke all on function public.pd_has_signed_policy(uuid) from public, anon, authenticated;
grant execute on function public.pd_has_signed_policy(uuid) to service_role;
revoke all on function public.pd_package_in_signed_policy(uuid, text)
  from public, anon, authenticated;
grant execute on function public.pd_package_in_signed_policy(uuid, text) to service_role;

create or replace function public.pd_guard_capture_block_provenance()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_package text;
  v_family uuid;
  v_revision public.policy_revisions;
  v_blocks text[];
begin
  v_device := coalesce(new.device_id, old.device_id);
  v_package := coalesce(new.package_name, old.package_name);
  v_family := (select d.family_id from public.devices d where d.id = v_device);

  -- A household being deleted removes its own rows; every other delete is refused below.
  if public.pd_purge_permitted(v_family) then
    return case when tg_op = 'DELETE' then old else new end;
  end if;

  v_revision := public.pd_latest_signed_policy(v_device);

  if v_revision.id is null then
    if tg_op <> 'INSERT' then
      return case when tg_op = 'DELETE' then old else new end;
    end if;
    new.policy_revision := null;
    new.policy_revision_id := null;
    new.policy_sha256 := null;
    return new;
  end if;

  v_blocks := public.pd_policy_blocked_apps(v_revision.body);

  -- A row projected from the signed policy belongs to that policy: while the policy still
  -- blocks the package, the row cannot be removed by hand — publish a policy without the
  -- package first. Once the policy stops naming it, the delete is what retires the row.
  if tg_op = 'DELETE' then
    if v_package = any (v_blocks) then
      raise exception using errcode = 'PT403', message = 'POLICY_OWNS_CAPTURE_BLOCKS',
        detail = 'the signed policy still blocks this package; publish a policy without it first';
    end if;
    return old;
  end if;

  if not (v_package = any (v_blocks)) then
    raise exception using errcode = 'PT409', message = 'POLICY_NOT_SIGNED',
      detail = 'rules.capture.blocked_apps of the newest signed policy does not list this package';
  end if;

  if tg_op = 'UPDATE' then
    if new.device_id is distinct from old.device_id
       or new.package_name is distinct from old.package_name then
      raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS',
        detail = 'a block is the pair (device, package)';
    end if;
  end if;

  new.policy_revision := v_revision.revision;
  new.policy_revision_id := v_revision.id;
  new.policy_sha256 := v_revision.body_sha256;
  return new;
end;
$$;

revoke all on function public.pd_guard_capture_block_provenance()
  from public, anon, authenticated;

drop trigger if exists app_capture_blocks_provenance on public.app_capture_blocks;
create trigger app_capture_blocks_provenance
  before insert or update or delete on public.app_capture_blocks
  for each row execute function public.pd_guard_capture_block_provenance();

-- ---------------------------------------------------------------------------
-- 6. The daily usage Merkle root (R7-01)
-- ---------------------------------------------------------------------------
-- Leaves are the canonical text of a bucket, ordered by their own hash, so the root depends
-- on the set of rows and not on the order a scan returned them. An odd node is paired with
-- itself (Bitcoin's rule) — the tree shape is a function of the row count alone.
create or replace function public.pd_usage_daily_merkle(p_date date)
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_level text[];
  v_next text[];
  v_i int;
begin
  select coalesce(array_agg(l order by l), '{}'::text[])
    into v_level
  from (
    select encode(extensions.digest(
             concat_ws('|',
               u.device_id::text,
               u.local_date::text,
               u.package_name,
               u.source,
               u.foreground_seconds::text,
               coalesce(u.category, ''),
               u.completeness,
               coalesce(u.sync_proof_id::text, '')),
             'sha256'), 'hex') as l
    from public.usage_buckets u
    where u.local_date = p_date
  ) leaves;

  if coalesce(array_length(v_level, 1), 0) = 0 then
    return encode(extensions.digest(''::bytea, 'sha256'), 'hex');
  end if;

  while array_length(v_level, 1) > 1 loop
    v_next := '{}'::text[];
    v_i := 1;
    while v_i <= array_length(v_level, 1) loop
      if v_i + 1 <= array_length(v_level, 1) then
        v_next := v_next || encode(
          extensions.digest(v_level[v_i] || v_level[v_i + 1], 'sha256'), 'hex');
      else
        v_next := v_next || encode(
          extensions.digest(v_level[v_i] || v_level[v_i], 'sha256'), 'hex');
      end if;
      v_i := v_i + 2;
    end loop;
    v_level := v_next;
  end loop;

  return v_level[1];
end;
$$;

revoke all on function public.pd_usage_daily_merkle(date) from public, anon, authenticated;
grant execute on function public.pd_usage_daily_merkle(date) to service_role;

-- ---------------------------------------------------------------------------
-- 4. The device inventory is device-signed evidence (R7-02)
-- ---------------------------------------------------------------------------

create or replace function public.pd_guard_device_app_write()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
begin
  v_family := (select d.family_id from public.devices d
                where d.id = coalesce(new.device_id, old.device_id));

  if tg_op = 'DELETE' then
    if public.pd_purge_permitted(v_family) then
      return old;
    end if;
    -- An inventory row is a statement about what was installed; deleting it is how a
    -- removal would be made to look like it never happened.
    raise exception using errcode = 'PT403', message = 'APPEND_ONLY',
      detail = 'device_apps rows are retired with removed_at, not deleted';
  end if;

  if tg_op = 'INSERT' then
    if new.sync_proof_id is null then
      raise exception using errcode = 'PT403', message = 'DEVICE_SIGNED_ONLY',
        detail = 'an inventory row must name the device batch that reported it';
    end if;
    return new;
  end if;

  -- Bookkeeping moves (last_seen_at, proof id) are not claims about the phone's contents.
  if new.label is not distinct from old.label
     and new.version_name is not distinct from old.version_name
     and new.is_system is not distinct from old.is_system
     and new.removed_at is not distinct from old.removed_at then
    return new;
  end if;

  if new.sync_proof_id is not distinct from old.sync_proof_id then
    raise exception using errcode = 'PT403', message = 'DEVICE_SIGNED_ONLY',
      detail = 'a label may only change together with a new device batch';
  end if;

  if not exists (
    select 1 from public.device_sync_proofs p
    where p.id = new.sync_proof_id
      and p.device_id = new.device_id
  ) then
    raise exception using errcode = 'PT403', message = 'DEVICE_SIGNED_ONLY',
      detail = 'the named batch belongs to another device';
  end if;

  return new;
end;
$$;

revoke all on function public.pd_guard_device_app_write()
  from public, anon, authenticated;

drop trigger if exists device_apps_signed_only on public.device_apps;
create trigger device_apps_signed_only
  before insert or update or delete on public.device_apps
  for each row execute function public.pd_guard_device_app_write();

-- ---------------------------------------------------------------------------
-- 7. The two capture-block entry points, rewritten around the signed list
-- ---------------------------------------------------------------------------
-- They keep their signatures because the portal and the Android app call them, and they
-- keep working where no signed policy exists yet. Once a policy has been published they
-- stop being a way to suppress capture and become a way to apply what the policy says: a
-- block the newest signed revision does not list is refused with the reason, and the
-- projection below is the only writer.

create or replace function public.rpc_block_app_v1(p_device uuid, p_package text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_package text := left(btrim(coalesce(p_package, '')), 200);
  v_kept int;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if v_package = '' then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'package required';
  end if;

  -- Once a signed policy exists it, and not this call, is what says an app is blocked: a
  -- server-side row with nothing signed behind it is the silent suppression R7-02 names.
  if public.pd_has_signed_policy(p_device)
     and not public.pd_package_in_signed_policy(p_device, v_package) then
    raise exception using errcode = 'PT409', message = 'POLICY_NOT_SIGNED',
      detail = 'publish a policy whose rules.capture.blocked_apps lists this package';
  end if;

  insert into public.app_capture_blocks (device_id, package_name, blocked_by)
  values (p_device, v_package, auth.uid())
  on conflict (device_id, package_name) do nothing;

  -- Counted, not deleted: a parent should see what remains, and know that the block
  -- is about what happens next.
  select count(*) into v_kept
  from public.device_events
  where device_id = p_device
    and coalesce(payload ->> 'package_name', payload ->> 'package') = v_package;

  return jsonb_build_object(
    'blocked', v_package,
    'retained_events', v_kept,
    -- Kept so an older portal does not break, and always zero now.
    'deleted_events', 0
  );
end;
$$;

create or replace function public.rpc_unblock_app_v1(p_device uuid, p_package text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_package text := left(btrim(coalesce(p_package, '')), 200);
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if public.pd_has_signed_policy(p_device)
     and public.pd_package_in_signed_policy(p_device, v_package) then
    raise exception using errcode = 'PT409', message = 'POLICY_NOT_SIGNED',
      detail = 'the signed policy still blocks this package; publish a policy without it first';
  end if;

  delete from public.app_capture_blocks
   where device_id = p_device
     and package_name = v_package;

  return jsonb_build_object('unblocked', v_package);
end;
$$;

revoke all on function public.rpc_unblock_app_v1(uuid, text) from public, anon;
grant execute on function public.rpc_unblock_app_v1(uuid, text) to authenticated;

-- The projection, and the call the portal makes right after a publish.
create or replace function public.rpc_apply_capture_blocks_v1(p_device uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_revision public.policy_revisions;
  v_blocks text[];
  v_added int := 0;
  v_removed int := 0;
  v_block text;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  v_revision := public.pd_latest_signed_policy(p_device);
  if v_revision.id is null then
    return jsonb_build_object('applied', 0, 'added', 0, 'removed', 0,
                              'reason', 'no-signed-policy');
  end if;

  v_blocks := public.pd_policy_blocked_apps(v_revision.body);

  -- Out with what the signed policy no longer blocks. The trigger permits this precisely
  -- because the package is absent from the revision the row is being compared against.
  with gone as (
    delete from public.app_capture_blocks b
     where b.device_id = p_device
       and not (b.package_name = any (v_blocks))
    returning 1
  )
  select count(*) into v_removed from gone;

  foreach v_block in array v_blocks loop
    insert into public.app_capture_blocks (device_id, package_name, blocked_by)
    values (p_device, v_block, (select auth.uid()))
    on conflict (device_id, package_name) do update
      set policy_revision = v_revision.revision,
          policy_revision_id = v_revision.id,
          policy_sha256 = v_revision.body_sha256;
    v_added := v_added + 1;
  end loop;

  return jsonb_build_object('applied', v_added, 'added', v_added,
                            'removed', v_removed,
                            'policy_revision', v_revision.revision);
end;
$$;

revoke all on function public.rpc_apply_capture_blocks_v1(uuid) from public, anon;
grant execute on function public.rpc_apply_capture_blocks_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 8. The functions that now ask the lock and the custody question
-- ---------------------------------------------------------------------------

-- R8-03 + R7-01: usage arrives with a device batch proof, and the device row stays locked
-- for the whole call.
create or replace function public.rpc_ingest_usage_v1(p_batch jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_family uuid;
  v_count int;
  v_rows int;
  v_proof uuid;
begin
  v_device := public.current_device_id();
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0);
  end if;
  if v_count > 200 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 200 usage buckets per batch';
  end if;

  -- R8-03 + R7-01: the device is locked and proven active, and the batch is recorded as a
  -- sync proof *before* a bucket is written. Every row this call touches names the proof
  -- it arrived in, so a bucket that no device ever sent (an operator INSERT, a portal
  -- UPDATE) has no proof to name and is visible as such.
  v_family := public.pd_require_active_device(v_device, true);
  v_proof := public.pd_record_device_batch_proof(v_family, v_device, p_batch);

  begin
    with incoming as (
      select *
      from jsonb_to_recordset(p_batch) as x(
        local_date date,
        timezone text,
        package_name text,
        category text,
        foreground_seconds int,
        source text,
        completeness text
      )
    ), upserted as (
    insert into public.usage_buckets (
      family_id, device_id, local_date, timezone, package_name, category,
      foreground_seconds, source, completeness, last_sync_at, sync_proof_id
    )
    select v_family, v_device, i.local_date, coalesce(i.timezone, 'UTC'),
           i.package_name, i.category, greatest(coalesce(i.foreground_seconds, 0), 0),
           coalesce(i.source, 'usage_stats'), coalesce(i.completeness, 'partial'),
           now(), v_proof
    from incoming i
    where i.local_date is not null and i.package_name is not null
      and i.local_date <= current_date
    on conflict (device_id, local_date, package_name, source) do update
      set foreground_seconds = greatest(public.usage_buckets.foreground_seconds,
                                        excluded.foreground_seconds),
          category = coalesce(excluded.category, public.usage_buckets.category),
          completeness = excluded.completeness,
          last_sync_at = now(),
          sync_proof_id = excluded.sync_proof_id
    returning 1
  )
  select count(*) into v_rows from upserted;

  update public.devices set last_seen_at = now() where id = v_device;

  return jsonb_build_object(
    'accepted', v_rows,
    'rejected', greatest(v_count - v_rows, 0),
    'sync_proof_id', v_proof
  );
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'usage batch contains an invalid typed field';
  end;
end;
$$;


-- R7-02: the inventory is written as a device batch, and `device_apps_signed_only` refuses
-- any later label change that does not arrive with a new one.
create or replace function public.rpc_report_apps_v1(p_apps jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_family uuid;
  v_count int;
  v_present int;
  v_removed int;
  v_proof uuid;
begin
  v_device := public.current_device_id();
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_apps) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'apps must be an array';
  end if;

  v_count := jsonb_array_length(p_apps);
  -- 600 is generous for a phone with a large system image, and small enough that
  -- a wrong payload cannot fill the free tier.
  if v_count > 600 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 600 apps per report';
  end if;

  -- R7-02: an inventory is device-signed evidence, not a table anyone may edit. The batch
  -- becomes a `device_sync_proofs` row first, and every row written below carries that
  -- proof id; the trigger on `device_apps` refuses a label change that does not arrive
  -- with a new one.
  v_family := public.pd_require_active_device(v_device, true);
  v_proof := public.pd_record_device_batch_proof(v_family, v_device, p_apps);

  with incoming as (
    select distinct on (package)
      left(package, 200) as package_name,
      left(coalesce(nullif(label, ''), package), 120) as label,
      left(coalesce(version_name, ''), 60) as version_name,
      coalesce(is_system, false) as is_system
    from jsonb_to_recordset(p_apps) as x(
      package text, label text, version_name text, is_system boolean)
    where coalesce(package, '') <> ''
    order by package
  )
  insert into public.device_apps as a
    (device_id, package_name, label, version_name, is_system, first_seen_at, last_seen_at,
     removed_at, sync_proof_id)
  select v_device, package_name, label, version_name, is_system, now(), now(), null, v_proof
  from incoming
  on conflict (device_id, package_name) do update
    set label = excluded.label,
        version_name = excluded.version_name,
        is_system = excluded.is_system,
        last_seen_at = now(),
        sync_proof_id = excluded.sync_proof_id,
        -- An app that came back keeps its first_seen_at: reinstalling is not a
        -- new app, and losing the original date would let a reinstall erase the
        -- fact that it was removed.
        removed_at = null;

  select count(*) into v_present
  from public.device_apps
  where device_id = v_device and removed_at is null;

  with gone as (
    update public.device_apps a
       set removed_at = now(),
           sync_proof_id = v_proof
     where a.device_id = v_device
       and a.removed_at is null
       and not exists (
         select 1 from jsonb_to_recordset(p_apps) as x(package text)
         where left(x.package, 200) = a.package_name)
    returning 1
  )
  select count(*) into v_removed from gone;

  return jsonb_build_object('installed', v_present, 'removed', v_removed,
                            'sync_proof_id', v_proof);
end;
$$;


-- R8-03: the ingest core every path shares now locks the device and refuses an inactive
-- one. `rpc_import_sneakernet_events_v1` and `rpc_ingest_events_v1` both call this, so the
-- rule is one rule.
create or replace function public.ingest_events_for_device(
  p_device uuid,
  p_batch jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_count int;
  v_accepted int;
  v_blocked int;
  v_recent int;
  v_hourly int;
  v_text_allowed boolean;
  v_location_allowed boolean;
  v_retention_days int;
begin
  if p_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  -- R8-03: the device is locked for the duration of the batch and must be active. The
  -- lock (not the read) is what orders this insert against a concurrent revoke, and it is
  -- taken before the block list and consent rows are consulted so the answer cannot be a
  -- snapshot of a phone that was already gone. It is also taken before the empty-batch
  -- early return: a revoked phone must not be able to ask a question and get an answer.
  v_family := public.pd_require_active_device(p_device, true);

  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0, 'blocked', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

  -- §19.4 flood quota. Configured rather than hard-coded so a test can prove the refusal
  -- with three rows instead of two thousand, and clamped so a bad setting cannot open the
  -- door or lock the phone out entirely.
  v_hourly := coalesce(nullif(current_setting('app.hourly_event_budget', true), '')::int, 2000);
  v_hourly := greatest(1, least(v_hourly, 100000));

  select count(*) into v_recent
  from public.device_events
  where device_id = p_device
    and received_at > now() - interval '1 hour';

  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format(
        'hourly event budget of %s would be exceeded (%s already received this hour, %s in this batch)',
        v_hourly, v_recent, v_count);
  end if;

  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'notification_text'
  order by c.created_at desc limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'location_precise'
  order by c.created_at desc limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);

  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = p_device), 7);

  -- Counted separately: "rejected" means malformed, "blocked" means the parent
  -- asked for it, and conflating them would hide a working rule in a bug number.
  select count(*) into v_blocked
  from jsonb_to_recordset(p_batch) as x(payload jsonb)
  where exists (
    select 1 from public.app_capture_blocks b
    where b.device_id = p_device
      and b.package_name = coalesce(
            x.payload ->> 'package_name', x.payload ->> 'package'));

  with incoming as (
    select *
    from jsonb_to_recordset(p_batch) as x(
      event_id uuid,
      event_type text,
      schema_version int,
      observed_at timestamptz,
      recorded_at timestamptz,
      timezone text,
      status text,
      source text,
      consent_category text,
      consent_version int,
      policy_revision int,
      payload jsonb
    )
  ), sanitized as (
    select i.*,
           case
             when v_text_allowed or not (coalesce(i.payload, '{}'::jsonb) ? 'text')
               then coalesce(i.payload, '{}'::jsonb)
             else coalesce(i.payload, '{}'::jsonb) - 'text'
           end as p1
    from incoming i
  ), located as (
    select s.*,
           case
             when s.p1 ? 'latitude' and s.p1 ? 'longitude'
               then case
                      when v_location_allowed then
                        s.p1 || jsonb_build_object('precision', 'exact')
                      else
                        s.p1
                          || jsonb_build_object(
                               'latitude', round((s.p1 ->> 'latitude')::numeric, 2),
                               'longitude', round((s.p1 ->> 'longitude')::numeric, 2),
                               'precision', 'coarse')
                    end
             else s.p1
           end as final_payload
    from sanitized s
  ), valid as (
    select l.*,
           exists (
             select 1
             from public.app_capture_blocks b
             where b.device_id = p_device
               and b.package_name = coalesce(
                     l.final_payload ->> 'package_name',
                     l.final_payload ->> 'package')
           ) as is_blocked
    from located l
    where l.event_id is not null
      and l.event_type is not null
      and l.observed_at is not null
      and coalesce(l.schema_version, 1) between 1 and 3
      and l.observed_at > now() - interval '30 days'
      and l.observed_at < now() + interval '5 minutes'
  ), inserted as (
    insert into public.device_events (
      family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select v_family, p_device, l.event_id, l.event_type, coalesce(l.schema_version, 1),
           l.observed_at, coalesce(l.recorded_at, l.observed_at), l.timezone,
           coalesce(l.status, 'observed'), coalesce(l.source, 'device'),
           l.consent_category, l.consent_version, l.policy_revision,
           l.final_payload,
           -- The parent's choice. A blocked app is dropped here rather than
           -- stored and filtered on read: content never written cannot leak
           -- through an export, a backup, or a support request.
           l.observed_at + make_interval(days => v_retention_days)
    from valid l
    where not l.is_blocked
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  update public.devices set last_seen_at = now() where id = p_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days
  );
end;
$$;


-- R8-03: the envelope function locks the device before it does anything with it.
create or replace function public.rpc_sync_v1(p_envelope jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid;
  v_events jsonb;
  v_usage jsonb;
  v_result_events jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_result_usage jsonb := jsonb_build_object('accepted', 0, 'rejected', 0);
  v_policy jsonb;
  v_commands jsonb;
begin
  v_device := public.current_device_id();
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  -- R8-03: take the device row for the whole envelope. Every writer this function calls
  -- re-enters the same lock, so a revoke that arrives mid-envelope either waits for this
  -- transaction or wins the race and makes the next call refuse: there is no interleaving
  -- where usage is stored for a phone the family has just removed.
  perform public.pd_require_active_device(v_device, true);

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


-- R8-02: an anonymous session cannot claim, every invocation that touches a household is
-- audited, and a latched household needs its second key.
create or replace function public.rpc_claim_same_email_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := auth.uid();
  v_email text;
  v_confirmed timestamptz;
  v_old uuid;
  v_moved int := 0;
  v_family uuid;
  v_latched_family uuid;
begin
  if v_user is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  -- An anonymous session proves no address at all, so it may not move an account: the
  -- whole premise of the claim is "I control this mailbox twice".
  if public.pd_is_anonymous() or public.pd_user_is_anonymous(v_user) then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED',
      detail = 'an anonymous account cannot claim another account';
  end if;

  select lower(u.email), u.email_confirmed_at into v_email, v_confirmed
  from auth.users u where u.id = v_user;

  if v_email is null or v_confirmed is null then
    return jsonb_build_object('linked', false, 'reason', 'unconfirmed');
  end if;

  select u.id into v_old
  from auth.users u
  where lower(u.email) = v_email
    and u.id <> v_user
    and u.email_confirmed_at is not null
  order by u.created_at
  limit 1;

  if v_old is null then
    return jsonb_build_object('linked', false, 'reason', 'no-duplicate');
  end if;

  if not exists (select 1 from public.family_memberships where user_id = v_old)
     and not exists (select 1 from public.families where created_by = v_old)
     and not exists (select 1 from public.devices where user_id = v_old) then
    return jsonb_build_object('linked', false, 'reason', 'nothing-to-claim');
  end if;

  -- R8-02: a claim moves ownership of every household the old row belongs to. Under split
  -- custody that is a custody change, not a sign-in convenience, so it needs the second
  -- parent's key — one signed approval per family the transfer would touch. A refusal is
  -- returned rather than raised, so the audit row below survives: an attempted takeover
  -- is exactly what the log is for.
  for v_family in
    select m.family_id from public.family_memberships m where m.user_id = v_old
    union
    select f.id from public.families f where f.created_by = v_old
  loop
    if public.pd_family_latched(v_family)
       and public.pd_take_two_of_two(v_family, 'claim_same_email', v_user, null) is null then
      v_latched_family := v_family;
      exit;
    end if;
  end loop;

  if v_latched_family is not null then
    perform public.append_audit(
      v_latched_family, 'user', v_user, 'CLAIM_SAME_EMAIL', 'user', v_old,
      jsonb_build_object('outcome', 'refused', 'reason', 'second-parent-required'));
    return jsonb_build_object('linked', false, 'reason', 'second-parent-required');
  end if;

  -- Whichever family the claim touches is the family the audit entry belongs to; a caller
  -- with several is audited once per family, because one chain must not speak for another.
  for v_family in
    select m.family_id from public.family_memberships m where m.user_id = v_old
    union
    select f.id from public.families f where f.created_by = v_old
    union
    select d.family_id from public.devices d where d.user_id = v_old
  loop
    perform public.append_audit(
      v_family, 'user', v_user, 'CLAIM_SAME_EMAIL', 'user', v_old,
      jsonb_build_object('outcome', 'linked', 'email', v_email));
  end loop;

  with ins as (
    insert into public.family_memberships
      (family_id, user_id, role, status, invited_by, accepted_at)
    select m.family_id, v_user, m.role, m.status, m.invited_by, m.accepted_at
    from public.family_memberships m
    where m.user_id = v_old
      and not exists (
        select 1 from public.family_memberships c
        where c.family_id = m.family_id and c.user_id = v_user
      )
    returning 1
  )
  select count(*) into v_moved from ins;

  update public.families f set created_by = v_user where f.created_by = v_old;
  update public.devices d set user_id = v_user where d.user_id = v_old;

  delete from public.family_memberships where user_id = v_old;

  return jsonb_build_object('linked', true, 'moved', v_moved, 'from', v_old::text);
end;
$$;


-- R9-SM-02: an invite with an address is only for that address, and only for a signed-in
-- person.
create or replace function public.rpc_accept_invite_v1(p_token text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_invite public.family_invites;
  v_email text;
  v_confirmed timestamptz;
begin
  v_user := public.ensure_user();

  if p_token is null or length(p_token) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'token required';
  end if;

  select * into v_invite
  from public.family_invites
  where token_hash = extensions.digest(p_token, 'sha256')
  for update;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_invite.revoked_at is not null then
    raise exception using errcode = 'PT410', message = 'EXPIRED',
      detail = 'invite revoked';
  end if;

  if v_invite.accepted_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'invite already accepted';
  end if;

  if v_invite.expires_at <= now() then
    raise exception using errcode = 'PT410', message = 'EXPIRED';
  end if;

  -- R9-SM-02: an anonymous session has no address, so an invite that names one is not
  -- for it. The token is still a bearer credential, so this closes the case the token
  -- cannot: a link forwarded to the wrong person.
  if public.pd_is_anonymous() then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED',
      detail = 'sign in before accepting an invite';
  end if;

  select lower(coalesce(u.email, '')), u.email_confirmed_at
    into v_email, v_confirmed
  from auth.users u where u.id = v_user;

  if btrim(coalesce(v_invite.email, '')) <> '' then
    if v_confirmed is null
       or v_email <> lower(btrim(v_invite.email)) then
      raise exception using errcode = 'PT403', message = 'FORBIDDEN',
        detail = 'this invite is addressed to a different email address';
    end if;
  end if;

  if exists (select 1 from public.family_memberships
              where family_id = v_invite.family_id and user_id = v_user) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'already a member of this family';
  end if;

  insert into public.family_memberships (family_id, user_id, role, status)
  values (v_invite.family_id, v_user, v_invite.role, 'active');

  update public.family_invites set accepted_at = now() where id = v_invite.id;

  perform public.append_audit(
    v_invite.family_id, 'user', v_user, 'ACCEPT_INVITE', 'invite', v_invite.id,
    jsonb_build_object('role', v_invite.role));

  return jsonb_build_object('family_id', v_invite.family_id, 'role', v_invite.role);
end;
$$;


-- R9-SM-02: admitting, promoting or demoting a parent under split custody needs both keys.
create or replace function public.rpc_create_invite_v1(
  p_family uuid,
  p_role text default 'parent',
  p_email text default '',
  p_ttl_seconds integer default 604800
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_token text;
  v_id uuid;
  v_expires timestamptz;
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_role not in ('parent', 'viewer') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'role must be parent or viewer';
  end if;

  -- R9-SM-02: adding a second parent is a custody change. A household that has registered
  -- two custody keys requires both of them before another adult is admitted.
  if p_role = 'parent' then
    perform public.pd_require_two_of_two(p_family, 'add_parent', null, null);
  end if;

  if p_ttl_seconds not between 300 and 2592000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 300 and 2592000 seconds';
  end if;

  -- 32 random bytes, url-safe, ~43 characters
  v_token := translate(rtrim(encode(extensions.gen_random_bytes(32), 'base64'), '='),
                       '+/', '-_');
  v_expires := now() + make_interval(secs => p_ttl_seconds);

  insert into public.family_invites (family_id, email, role, token_hash, expires_at, created_by)
  values (p_family,
          nullif(btrim(coalesce(p_email, '')), ''),
          p_role,
          extensions.digest(v_token, 'sha256'),
          v_expires,
          v_user)
  returning id into v_id;

  perform public.append_audit(
    p_family, 'user', v_user, 'CREATE_INVITE', 'invite', v_id,
    jsonb_build_object('role', p_role, 'expires_at', v_expires));

  return jsonb_build_object('invite_id', v_id, 'token', v_token, 'expires_at', v_expires);
end;
$$;

create or replace function public.rpc_set_member_role_v1(
  p_family uuid,
  p_user uuid,
  p_role text,
  p_expires_at timestamptz default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_target public.family_memberships;
begin
  perform public.require_family_role(p_family, array['owner']);

  if p_role not in ('owner', 'parent', 'viewer') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'role must be owner, parent or viewer';
  end if;

  if p_role = 'owner' and p_expires_at is not null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'an owner cannot be given an expiry';
  end if;

  if p_expires_at is not null and p_expires_at <= now() then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'expiry must be in the future';
  end if;

  select * into v_target
  from public.family_memberships
  where family_id = p_family and user_id = p_user
  for update;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_target.status <> 'active' then
    raise exception using errcode = 'PT409', message = 'NOT_ACTIVE',
      detail = 'this person is not an active member';
  end if;

  if v_target.role = p_role and v_target.expires_at is not distinct from p_expires_at then
    return jsonb_build_object('user_id', p_user, 'role', p_role,
                              'expires_at', p_expires_at, 'changed', false);
  end if;

  -- R9-SM-02: promoting or demoting a parent changes who can read the diary, so under
  -- split custody both keys agree. A change that leaves parent standing still does not.
  if (v_target.role = 'parent' or p_role = 'parent') then
    if p_role = 'parent' and v_target.role <> 'parent' then
      perform public.pd_require_two_of_two(p_family, 'add_parent', p_user, null);
    elsif p_role <> 'parent' then
      perform public.pd_require_two_of_two(p_family, 'demote_parent', p_user, null);
    end if;
  end if;

  update public.family_memberships
     set role = p_role, expires_at = p_expires_at
   where id = v_target.id;

  perform public.append_audit(
    p_family, 'user', v_actor, 'MEMBER_ROLE_CHANGED', 'user', p_user,
    jsonb_build_object('from', v_target.role, 'to', p_role, 'expires_at', p_expires_at));

  return jsonb_build_object('user_id', p_user, 'role', p_role,
                            'expires_at', p_expires_at, 'changed', true);
end;
$$;

create or replace function public.rpc_remove_member_v1(p_family uuid, p_user uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_leaving boolean := p_user = v_actor;
begin
  if v_leaving then
    perform public.require_family_role(p_family, array['owner', 'parent', 'viewer']);
  else
    perform public.require_family_role(p_family, array['owner']);
  end if;

  -- R9-SM-02: removing a parent is a custody change when someone else does it. Leaving is
  -- always allowed — a person may end their own access — and the last-owner trigger still
  -- has the final word on whether the household keeps an owner.
  if not v_leaving and exists (
       select 1 from public.family_memberships m
       where m.family_id = p_family and m.user_id = p_user and m.role = 'parent'
     ) then
    perform public.pd_require_two_of_two(p_family, 'remove_parent', p_user, null);
  end if;

  update public.family_memberships
     set status = 'removed', expires_at = null
   where family_id = p_family
     and user_id = p_user
     and status <> 'removed';

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.append_audit(
    p_family, 'user', v_actor,
    case when v_leaving then 'MEMBER_LEFT' else 'MEMBER_REMOVED' end,
    'user', p_user, '{}'::jsonb);

  return jsonb_build_object('user_id', p_user, 'removed', true);
end;
$$;


-- R9-SM-03: an `install_id` cannot move another household's live row, and a K_device swap
-- under split custody needs attested re-enrolment or both parents.
create or replace function public.rpc_enroll_device_v1(
  p_code text,
  p_nickname text,
  p_public_key_pem text,
  p_key_fingerprint text,
  p_install_id text DEFAULT NULL::text,
  p_attestation_token text DEFAULT NULL::text
)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_session public.enrollment_sessions;
  v_device uuid;
  v_family_name text;
  v_install text := nullif(btrim(coalesce(p_install_id, '')), '');
  v_nickname text := btrim(coalesce(p_nickname, ''));
  v_level text := public.pd_attestation_level(p_attestation_token);
  v_existing public.devices;
  v_required text := coalesce(current_setting('app.attestation_required', true), 'off');
begin
  v_user := public.ensure_user('Device');

  if p_code is null or length(btrim(p_code)) = 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'pairing code required';
  end if;
  if length(v_nickname) < 1 or length(v_nickname) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'nickname must be 1..60 characters';
  end if;
  -- The public key is what later lets the family verify policy envelopes, so a
  -- placeholder must not be acceptable here.
  if p_public_key_pem is null or length(p_public_key_pem) < 32
     or p_public_key_pem not like '-----BEGIN PUBLIC KEY-----%' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'public key must be a PEM SubjectPublicKeyInfo';
  end if;
  if p_key_fingerprint is null or length(p_key_fingerprint) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'key fingerprint required';
  end if;
  if v_install is not null and length(v_install) < 8 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'install id must be at least 8 characters';
  end if;

  -- Fail closed only where an operator asked for it. A phone that cannot attest — an
  -- emulator, a vendor without keymaster attestation, a build with no portal URL — then
  -- cannot enroll at all, which is the point of turning it on.
  if v_level is null and v_required in ('on', 'true', '1') then
    raise exception using errcode = 'PT422', message = 'ATTESTATION_REQUIRED',
      detail = 'this deployment requires a hardware attestation verdict';
  end if;

  select * into v_session
  from public.enrollment_sessions
  where code_hash = extensions.digest(public.normalise_pairing_code(p_code), 'sha256')
  for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_session.consumed_at is not null or v_session.expires_at <= now() then
    raise exception using errcode = 'PT410', message = 'EXPIRED';
  end if;

  select f.name into v_family_name from public.families f where f.id = v_session.family_id;

  -- A phone belongs to one household at a time, and `devices.user_id` is unique, so the
  -- same installation enrolling again must *adopt* its row wherever that row currently is.
  if v_install is not null then
    select d.* into v_existing
    from public.devices d
    where d.install_id = v_install
    order by d.created_at
    limit 1
    for update;
    v_device := v_existing.id;
  end if;

  -- R9-SM-03. An `install_id` is a claim, not a credential: it travels in bug reports and
  -- backups, so learning one must not hand over the row it names. Only two adoptions are
  -- allowed — the row is already this account's, or it is in the household the pairing code
  -- came from (a reinstall that made a fresh anonymous account, the duplicate this function
  -- exists to prevent). Anything else is a live device in another household, and moving it
  -- is a custody change: the old household authorises it, or removes the phone first.
  if v_device is not null then
    if v_existing.user_id is distinct from v_user
       and v_existing.family_id <> v_session.family_id
       and v_existing.enrollment_state = 'active'
       and public.pd_take_two_of_two(
             v_existing.family_id, 'device_transfer', null, v_device) is null then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'this installation is enrolled in another household; remove it there first';
    end if;

    -- A different public key on a live row is a K_device swap. Presenting the row's
    -- install_id proves nothing about a key, so the swap needs a verdict from this very
    -- call (an attested re-enrolment) or both custody keys.
    -- A different public key on a live row is a K_device swap. A household that has not
    -- registered two custody keys cannot produce a second signature, and the phone must be
    -- able to re-pair after losing its Keystore entry — so the strict rule applies where it
    -- can be satisfied: under split custody, a swap needs a verdict from this call or both
    -- parents' keys.
    if v_existing.enrollment_state = 'active'
       and v_existing.key_fingerprint <> p_key_fingerprint
       and v_level is null
       and public.pd_family_latched(v_existing.family_id)
       and public.pd_take_two_of_two(
             v_existing.family_id, 'device_key_swap', null, v_device,
             p_key_fingerprint) is null then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'replacing the device key needs attested re-enrolment or a second parent';
    end if;
    update public.devices
       set user_id = v_user,
           family_id = v_session.family_id,
           nickname = v_nickname,
           public_key_pem = p_public_key_pem,
           key_fingerprint = p_key_fingerprint,
           enrollment_state = 'active',
           policy_state = 'none',
           -- A re-enrollment without a token keeps what was known before rather than
           -- erasing a StrongBox verdict because the portal was unreachable.
           attestation_level = coalesce(v_level, attestation_level),
           revoked_at = null,
           revoked_by = null
     where id = v_device;

    update public.enrollment_sessions
       set consumed_at = now(), device_id = v_device
     where id = v_session.id;

    perform public.append_audit(
      v_session.family_id, 'device', v_user, 'REENROLL_DEVICE', 'device', v_device,
      jsonb_build_object('nickname', v_nickname, 'install_id', v_install,
                         'attestation', coalesce(v_level, 'unverified'),
                         'key_swapped', v_existing.key_fingerprint <> p_key_fingerprint,
                         'previous_fingerprint',
                         case when v_existing.key_fingerprint <> p_key_fingerprint
                              then v_existing.key_fingerprint end));

    perform public.record_attestation_verdict(
      v_session.family_id, v_device, v_level, p_attestation_token);

    return jsonb_build_object(
      'device_id', v_device,
      'family_id', v_session.family_id,
      'family_name', v_family_name,
      'enrollment_state', 'active',
      'reused', true);
  end if;

  -- Only an *active* binding blocks a new one.
  if exists (
    select 1 from public.devices
    where user_id = v_user and enrollment_state = 'active'
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this account is already bound to a device';
  end if;

  insert into public.devices (
    family_id, user_id, nickname, public_key_pem, key_fingerprint,
    enrollment_state, policy_state, install_id, attestation_level
  ) values (
    v_session.family_id, v_user, v_nickname, p_public_key_pem, p_key_fingerprint,
    'active', 'none', v_install, v_level
  )
  returning id into v_device;

  update public.enrollment_sessions
     set consumed_at = now(), device_id = v_device
   where id = v_session.id;

  perform public.append_audit(
    v_session.family_id, 'device', v_user, 'ENROLL_DEVICE', 'device', v_device,
    jsonb_build_object('nickname', v_nickname, 'fingerprint', p_key_fingerprint,
                       'attestation', coalesce(v_level, 'unverified')));

  perform public.record_attestation_verdict(
    v_session.family_id, v_device, v_level, p_attestation_token);

  return jsonb_build_object(
    'device_id', v_device,
    'family_id', v_session.family_id,
    'family_name', v_family_name,
    'enrollment_state', 'active',
    'reused', false);
end;
$function$;


-- R7-01: every checkpoint now witnesses the day's usage root beside the catalogue digest.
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
  v_merkle text;
  v_merkle_date date := (now() at time zone 'UTC')::date;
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

  -- R7-01: the day's usage evidence gets a root of its own. `catalog_digest` proves the
  -- code that enforces the trail is unchanged; this proves what the trail was told about
  -- screen time, and it is recomputable from `usage_buckets` for as long as those rows
  -- exist — which the ALWAYS-on delete guard makes a property, not a hope.
  v_merkle := public.pd_usage_daily_merkle(v_merkle_date);

  insert into public.witness_checkpoints (
    checkpoint_sha256, previous_sha256, catalog_digest, created_at,
    usage_merkle_root, usage_merkle_date)
  values (v_sha, v_previous, v_digest, now(), v_merkle, v_merkle_date)
  returning seq into v_seq;

  return jsonb_build_object(
    'seq', v_seq,
    'checkpoint_sha256', v_sha,
    'previous_sha256', v_previous,
    'catalog_digest', v_digest,
    'usage_merkle_root', v_merkle,
    'usage_merkle_date', v_merkle_date);
end;
$$;

