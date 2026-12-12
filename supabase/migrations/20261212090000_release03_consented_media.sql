-- Release 0.3 — consented media, a family-wide pause, and a trust-level ledger.
--
-- Three capabilities that only exist together, because each one can be used to hurt a child
-- if the other two are missing:
--
--   * `media_requests` / `media_artifacts` are the consented-capture path. A parent *asks*,
--     the phone answers, and silence is never consent: a request lapses after five minutes
--     and an expired one cannot be accepted. A capture is capped at thirty seconds of media
--     and the server keeps it for at most seventy-two hours; the phone uploads ciphertext
--     into a private bucket and deletes its own copy.
--   * `family_pauses` is the one-tap pause that reaches every phone in a single transaction,
--     so a family cannot end up half-paused while a parent believes it is quiet.
--   * `trust_level_transitions` is the append-only record of where a child sits on the
--     guided → balanced → autonomous → graduated ladder. It is a ledger rather than a field
--     on `devices` because "when did this change, and who changed it" is the question a
--     graduated child is entitled to ask years later.
--
-- Everything here is behind `release03_gate()`, which answers `enabled: false` until two
-- rows exist in `release_signoffs`: the California COPPA/CCPA review and the proof that the
-- storage buckets are private. A flag that defaults to on is a promise made by a migration;
-- a flag that defaults to off is a promise kept by a human. The gate is never cached on the
-- phone: the portal asks, and refuses to draw a control it cannot honour.
--
-- Additive: no existing table, policy or RPC is redefined except
-- `pd_sensitive_read_categories`, which gains the `media` category so that minting a
-- playback URL is audited by the same function that audits the diary and the archive.

begin;

-- ---------------------------------------------------------------------------
-- 1. The gate
-- ---------------------------------------------------------------------------
create table if not exists public.release_signoffs (
  name text primary key,
  signed_at timestamptz not null default now(),
  artifact_sha256 text not null check (artifact_sha256 ~ '^[0-9a-f]{64}$'),
  note text not null default '' check (length(note) <= 500)
);

comment on table public.release_signoffs is
  'External sign-offs that unlock Release 0.3 controls. Written by an operator with the service role, never by a client; the artifact hash is the reviewed document.';

alter table public.release_signoffs enable row level security;

-- No policy at all, and no table privilege: the gate function is the only reader.
revoke all on public.release_signoffs from public, anon, authenticated;

create or replace function public.release03_gate()
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  with signoffs as (
    select
      count(*) filter (where name = 'wp_d4_us_california_legal') > 0 as legal,
      count(*) filter (where name = 'wp_c18_private_storage_buckets') > 0 as storage
    from public.release_signoffs
  )
  select jsonb_build_object(
    'legal', signoffs.legal,
    'storage', signoffs.storage,
    -- Both, not either. Consent paperwork without private buckets would upload a child's
    -- photograph to a URL anyone with the link could read for ever.
    'enabled', signoffs.legal and signoffs.storage
  )
  from signoffs;
$$;

revoke all on function public.release03_gate() from public, anon;
grant execute on function public.release03_gate() to authenticated;

-- One sentence a phone, a test and a portal route can all raise by name.
create or replace function public.pd_require_release03()
returns void
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
begin
  if not (public.release03_gate() ->> 'enabled')::boolean then
    raise exception using errcode = 'PT503', message = 'FEATURE_DISABLED',
      detail = 'release 0.3 controls need the legal and private-storage sign-offs';
  end if;
end;
$$;

revoke all on function public.pd_require_release03() from public, anon;
grant execute on function public.pd_require_release03() to authenticated;

-- ---------------------------------------------------------------------------
-- 2. A capture request is a question, and it expires
-- ---------------------------------------------------------------------------
create table if not exists public.media_requests (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  requested_by uuid references public.users(id) on delete set null,
  kind text not null check (kind in ('photo', 'screenshot', 'audio', 'video')),
  state text not null default 'pending'
    check (state in ('pending', 'accepted', 'completed', 'declined', 'expired', 'permission_denied')),
  nonce uuid not null default gen_random_uuid(),
  requested_at timestamptz not null default clock_timestamp(),
  expires_at timestamptz not null,
  responded_at timestamptz,
  artifact_id uuid,
  -- Five minutes from the ask, measured against the row's own timestamp rather than a
  -- session clock, so the window is the same when the row is replayed through a dump.
  constraint media_requests_window check (
    expires_at > requested_at
    and expires_at <= requested_at + interval '5 minutes'
  ),
  -- The nonce is globally unique per device: a replayed request cannot be delivered twice.
  constraint media_requests_nonce_key unique (device_id, nonce)
);

comment on table public.media_requests is
  'A parent asking a phone for a consented capture. pending -> accepted|declined|expired|permission_denied; accepted -> completed|expired. A lapse is final.';

create index if not exists media_requests_device_state_idx
  on public.media_requests (device_id, state, expires_at desc);
create index if not exists media_requests_family_time_idx
  on public.media_requests (family_id, requested_at desc);

alter table public.media_requests enable row level security;

drop policy if exists media_requests_read on public.media_requests;
create policy media_requests_read on public.media_requests
  for select to authenticated
  using (
    public.has_family_role(family_id, array['owner', 'parent'])
    or device_id = public.current_device_id()
  );

revoke all on public.media_requests from public, anon, authenticated;
grant select on public.media_requests to authenticated;

create or replace function public.guard_media_request_transition()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_allowed text[] := array['state', 'responded_at', 'artifact_id'];
begin
  if (to_jsonb(old) - v_allowed) <> (to_jsonb(new) - v_allowed) then
    raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS';
  end if;

  if old.state = new.state then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'no-op transition on ' || old.state;
  end if;

  if not (
       (old.state = 'pending' and new.state in ('accepted', 'declined', 'expired', 'permission_denied'))
    or (old.state = 'accepted' and new.state in ('completed', 'expired'))
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = old.state || ' -> ' || new.state;
  end if;

  -- Silence is not consent. A phone that picked the request up at 4:59 and answered at
  -- 5:01 has answered too late, and the parent is told so rather than shown a photograph
  -- she thinks she was given permission for.
  if new.state = 'accepted' and clock_timestamp() > old.expires_at then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'request expired before it was answered';
  end if;

  if new.state = 'completed' and new.artifact_id is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'completion requires an artifact';
  end if;

  return new;
end;
$$;

drop trigger if exists media_requests_transition on public.media_requests;
create trigger media_requests_transition
  before update on public.media_requests
  for each row execute function public.guard_media_request_transition();

drop trigger if exists media_requests_no_delete on public.media_requests;
create trigger media_requests_no_delete
  before delete on public.media_requests
  for each row execute function public.guard_tenant_delete();

-- ---------------------------------------------------------------------------
-- 3. The artifact: thirty seconds, seventy-two hours, no client-chosen path
-- ---------------------------------------------------------------------------
create table if not exists public.media_artifacts (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  request_id uuid not null references public.media_requests(id) on delete cascade,
  kind text not null check (kind in ('photo', 'screenshot', 'audio', 'video')),
  duration_seconds numeric(5, 2) not null check (duration_seconds > 0 and duration_seconds <= 30),
  byte_size bigint not null check (byte_size between 1 and 52428800),
  storage_bucket text not null default 'media' check (storage_bucket = 'media'),
  -- The server builds this path. A phone that named it could aim at another family's
  -- object, and a path that is a formula is a path that needs no validation at the reader.
  storage_path text not null check (storage_path ~ '^[a-z0-9][a-z0-9/_.-]{7,199}$'),
  sha256 text not null check (sha256 ~ '^[0-9a-f]{64}$'),
  created_at timestamptz not null default clock_timestamp(),
  expires_at timestamptz not null,
  deleted_at timestamptz,
  constraint media_artifacts_ttl check (
    expires_at > created_at
    and expires_at <= created_at + interval '72 hours'
  ),
  constraint media_artifacts_path_key unique (storage_bucket, storage_path)
);

comment on table public.media_artifacts is
  'One consented capture: at most 30 seconds of media, a private-bucket path this server wrote, and a hard 72-hour retention.';

create index if not exists media_artifacts_device_time_idx
  on public.media_artifacts (device_id, created_at desc);
create index if not exists media_artifacts_expiry_idx
  on public.media_artifacts (expires_at) where deleted_at is null;

alter table public.media_artifacts enable row level security;

drop policy if exists media_artifacts_read on public.media_artifacts;
create policy media_artifacts_read on public.media_artifacts
  for select to authenticated
  using (
    public.has_family_role(family_id, array['owner', 'parent'])
    or device_id = public.current_device_id()
  );

revoke all on public.media_artifacts from public, anon, authenticated;
grant select on public.media_artifacts to authenticated;

-- The only legal update is the soft delete, which is how retention is honoured without
-- rewriting the evidence of what was collected.
drop trigger if exists media_artifacts_update_guard on public.media_artifacts;
create trigger media_artifacts_update_guard
  before update on public.media_artifacts
  for each row execute function public.guard_update('deleted_at');

create or replace function public.guard_media_artifact_delete()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  -- Three legitimate erasures: the row is already marked deleted, its retention has run
  -- out, or the whole family is being purged. Anything else is a client deleting a child's
  -- photograph before it was ever due to go.
  if old.deleted_at is not null
     or clock_timestamp() >= old.expires_at
     or public.pd_purge_permitted(old.family_id) then
    return old;
  end if;

  raise exception using errcode = 'PT403', message = 'RETENTION_ACTIVE',
    detail = 'artifact may not be erased before its retention expires';
end;
$$;

drop trigger if exists media_artifacts_no_delete on public.media_artifacts;
create trigger media_artifacts_no_delete
  before delete on public.media_artifacts
  for each row execute function public.guard_media_artifact_delete();

alter table public.media_requests
  drop constraint if exists media_requests_artifact_fk;
alter table public.media_requests
  add constraint media_requests_artifact_fk
  foreign key (artifact_id) references public.media_artifacts(id) on delete set null;

-- ---------------------------------------------------------------------------
-- 4. One pause, every phone, one transaction
-- ---------------------------------------------------------------------------
create table if not exists public.family_pauses (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  issued_by uuid references public.users(id) on delete set null,
  reason text not null default '' check (length(reason) <= 160),
  paused_at timestamptz not null default clock_timestamp(),
  expires_at timestamptz not null,
  ended_at timestamptz,
  device_count integer not null check (device_count between 0 and 500),
  constraint family_pauses_window check (
    expires_at > paused_at
    and expires_at <= paused_at + interval '24 hours'
  )
);

comment on table public.family_pauses is
  'A family-wide pause: one row per issue, with the number of phones it reached. The commands it queued are the per-device record.';

create index if not exists family_pauses_live_idx
  on public.family_pauses (family_id, expires_at desc) where ended_at is null;
create index if not exists family_pauses_family_time_idx
  on public.family_pauses (family_id, paused_at desc);

alter table public.family_pauses enable row level security;

drop policy if exists family_pauses_read on public.family_pauses;
create policy family_pauses_read on public.family_pauses
  for select to authenticated
  using (public.is_family_member(family_id));

revoke all on public.family_pauses from public, anon, authenticated;
grant select on public.family_pauses to authenticated;

drop trigger if exists family_pauses_update_guard on public.family_pauses;
create trigger family_pauses_update_guard
  before update on public.family_pauses
  for each row execute function public.guard_update('ended_at');

drop trigger if exists family_pauses_no_delete on public.family_pauses;
create trigger family_pauses_no_delete
  before delete on public.family_pauses
  for each row execute function public.guard_tenant_delete();

-- ---------------------------------------------------------------------------
-- 5. The trust ladder is a ledger, not a field
-- ---------------------------------------------------------------------------
create table if not exists public.trust_level_transitions (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  -- Null means "no level had been recorded", which is different from "guided": the first
  -- transition has a beginning, and a report that invented one would date a decision twice.
  from_level text check (from_level is null or from_level in ('guided', 'balanced', 'autonomous', 'graduated')),
  to_level text not null check (to_level in ('guided', 'balanced', 'autonomous', 'graduated')),
  recorded_by uuid references public.users(id) on delete set null,
  recorded_at timestamptz not null default clock_timestamp(),
  note text not null default '' check (length(note) <= 160)
);

comment on table public.trust_level_transitions is
  'Append-only history of a phone''s position on the guided/balanced/autonomous/graduated ladder. graduated is terminal.';

create index if not exists trust_level_transitions_device_idx
  on public.trust_level_transitions (device_id, recorded_at desc);

alter table public.trust_level_transitions enable row level security;

drop policy if exists trust_level_transitions_read on public.trust_level_transitions;
create policy trust_level_transitions_read on public.trust_level_transitions
  for select to authenticated
  using (public.is_family_member(family_id));

revoke all on public.trust_level_transitions from public, anon, authenticated;
grant select on public.trust_level_transitions to authenticated;

-- History is history: a row is never rewritten, and only a family purge may remove one.
drop trigger if exists trust_level_transitions_no_update on public.trust_level_transitions;
create trigger trust_level_transitions_no_update
  before update on public.trust_level_transitions
  for each row execute function public.deny_update();

drop trigger if exists trust_level_transitions_no_delete on public.trust_level_transitions;
create trigger trust_level_transitions_no_delete
  before delete on public.trust_level_transitions
  for each row execute function public.guard_tenant_delete();

create or replace function public.pd_trust_level_of(p_device uuid)
returns text
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select t.to_level
  from public.trust_level_transitions t
  where t.device_id = p_device
  order by t.recorded_at desc, t.id desc
  limit 1;
$$;

revoke all on function public.pd_trust_level_of(uuid) from public, anon;
grant execute on function public.pd_trust_level_of(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 6. Playback is a sensitive read, and says so in the same vocabulary as the diary
-- ---------------------------------------------------------------------------
create or replace function public.pd_sensitive_read_categories()
returns text[]
language sql
immutable
set search_path = public, pg_temp
as $$
  select array['diary', 'export', 'audit', 'location', 'media']::text[];
$$;

-- ---------------------------------------------------------------------------
-- 7. Reading the surface: gate, live pause, and where each phone stands
-- ---------------------------------------------------------------------------
create or replace function public.rpc_release03_overview_v1(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_role text;
  v_pause jsonb;
  v_devices jsonb;
begin
  v_role := public.require_family_role(p_family, array['owner', 'parent', 'viewer']);

  -- A viewer may see this page — pause history is not a diary — but every control on it
  -- asks for owner or parent, so the buttons are absent rather than broken.
  select jsonb_build_object(
           'id', p.id,
           'reason', p.reason,
           'paused_at', p.paused_at,
           'expires_at', p.expires_at,
           'device_count', p.device_count)
    into v_pause
  from public.family_pauses p
  where p.family_id = p_family
    and p.ended_at is null
    and p.expires_at > clock_timestamp()
  order by p.paused_at desc
  limit 1;

  select coalesce(
           jsonb_agg(
             jsonb_build_object(
               'id', d.id,
               'nickname', d.nickname,
               'trust_level', public.pd_trust_level_of(d.id),
               'graduated', public.pd_trust_level_of(d.id) = 'graduated',
               'pending_requests', (
                 select count(*) from public.media_requests r
                 where r.device_id = d.id
                   and r.state = 'pending'
                   and r.expires_at > clock_timestamp()
               ),
               'live_artifacts', (
                 select count(*) from public.media_artifacts a
                 where a.device_id = d.id
                   and a.deleted_at is null
                   and a.expires_at > clock_timestamp()
               )
             )
             order by d.created_at
           ),
           '[]'::jsonb
         )
    into v_devices
  from public.devices d
  where d.family_id = p_family
    and d.enrollment_state = 'active';

  return jsonb_build_object(
    'gate', public.release03_gate(),
    'role', v_role,
    'pause', v_pause,
    'devices', v_devices
  );
end;
$$;

revoke all on function public.rpc_release03_overview_v1(uuid) from public, anon;
grant execute on function public.rpc_release03_overview_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 8. A parent asks; the phone answers
-- ---------------------------------------------------------------------------
create or replace function public.rpc_request_media_v1(
  p_device uuid,
  p_kind text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_state text;
  v_user uuid;
  v_id uuid;
  v_nonce uuid;
  v_expires timestamptz;
begin
  perform public.pd_require_release03();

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

  if p_kind is null or p_kind not in ('photo', 'screenshot', 'audio', 'video') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown capture kind';
  end if;

  -- Graduation means the phone stops being asked. This is the promise the ladder makes, so
  -- it is enforced here rather than in the page that would not have drawn the button.
  if public.pd_trust_level_of(p_device) = 'graduated' then
    raise exception using errcode = 'PT409', message = 'DEVICE_GRADUATED',
      detail = 'a graduated phone is never asked to capture';
  end if;

  -- One ask at a time. A page that let a parent press four buttons would deliver four
  -- notifications to a child's phone and read, on the phone, as pressure.
  if exists (
    select 1 from public.media_requests r
    where r.device_id = p_device
      and r.state = 'pending'
      and r.expires_at > clock_timestamp()
  ) then
    raise exception using errcode = 'PT409', message = 'MEDIA_REQUEST_PENDING',
      detail = 'a capture request is already waiting';
  end if;

  v_expires := clock_timestamp() + interval '5 minutes';

  insert into public.media_requests (family_id, device_id, requested_by, kind, expires_at)
  values (v_family, p_device, v_user, p_kind, v_expires)
  returning id, nonce into v_id, v_nonce;

  perform public.append_audit(
    v_family, 'user', v_user, 'REQUEST_MEDIA', 'device', p_device,
    jsonb_build_object('request_id', v_id, 'kind', p_kind, 'expires_at', v_expires,
                       'nonce', v_nonce));

  return jsonb_build_object(
    'request_id', v_id, 'kind', p_kind, 'state', 'pending',
    'requested_at', clock_timestamp(), 'expires_at', v_expires, 'nonce', v_nonce);
end;
$$;

revoke all on function public.rpc_request_media_v1(uuid, text) from public, anon;
grant execute on function public.rpc_request_media_v1(uuid, text) to authenticated;

-- The phone's answer. `current_device_id()` is the identity: a parent cannot answer her own
-- request on the phone's behalf, and a phone cannot answer another phone's.
create or replace function public.rpc_respond_media_request_v1(
  p_request uuid,
  p_state text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_row public.media_requests;
begin
  perform public.pd_require_release03();

  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this answer must come from the phone';
  end if;
  if p_state is null or p_state not in ('accepted', 'declined', 'permission_denied') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'an answer is accepted, declined or permission_denied';
  end if;

  select * into v_row
  from public.media_requests r
  where r.id = p_request
    and r.device_id = v_device
  for update;
  if v_row.id is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  v_family := v_row.family_id;

  -- Recording the lapse is the honest answer to a late one: the parent sees "expired", not
  -- a request that is still pending because the phone was asleep. It is a returned verdict
  -- rather than an exception on purpose — an exception would roll the state change back and
  -- leave the row pending for ever, which is the one outcome the state machine exists to
  -- prevent.
  if v_row.state = 'pending' and v_row.expires_at <= clock_timestamp() then
    update public.media_requests
       set state = 'expired', responded_at = clock_timestamp()
     where id = v_row.id;

    perform public.append_audit(
      v_family, 'device', v_device, 'RESPOND_MEDIA_REQUEST', 'device', v_device,
      jsonb_build_object('request_id', v_row.id, 'kind', v_row.kind, 'state', 'expired'));

    return jsonb_build_object(
      'request_id', v_row.id, 'state', 'expired', 'accepted', false,
      'reason', 'EXPIRED', 'expires_at', v_row.expires_at);
  end if;

  update public.media_requests
     set state = p_state, responded_at = clock_timestamp()
   where id = v_row.id;

  perform public.append_audit(
    v_family, 'device', v_device, 'RESPOND_MEDIA_REQUEST', 'device', v_device,
    jsonb_build_object('request_id', v_row.id, 'kind', v_row.kind, 'state', p_state));

  return jsonb_build_object('request_id', v_row.id, 'state', p_state,
                            'expires_at', v_row.expires_at);
end;
$$;

revoke all on function public.rpc_respond_media_request_v1(uuid, text) from public, anon;
grant execute on function public.rpc_respond_media_request_v1(uuid, text) to authenticated;

-- A completed capture. The path is built here from immutable ids so a phone cannot name an
-- object outside its own family, and the 72-hour expiry is chosen by the server.
create or replace function public.rpc_record_media_artifact_v1(
  p_request uuid,
  p_duration_seconds numeric,
  p_byte_size bigint,
  p_sha256 text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_row public.media_requests;
  v_now timestamptz;
  v_artifact uuid;
  v_path text;
  v_expires timestamptz;
begin
  perform public.pd_require_release03();

  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this upload must come from the phone';
  end if;

  select * into v_row
  from public.media_requests r
  where r.id = p_request
    and r.device_id = v_device
  for update;
  if v_row.id is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_row.state <> 'accepted' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'only an accepted request can be completed';
  end if;

  if p_duration_seconds is null
     or p_duration_seconds <= 0
     or p_duration_seconds > 30 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a capture is at most 30 seconds';
  end if;
  if p_byte_size is null or p_byte_size < 1 or p_byte_size > 52428800 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'artifact size is outside the accepted range';
  end if;
  if p_sha256 is null or p_sha256 !~ '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'artifact digest must be a lowercase sha256';
  end if;

  v_now := clock_timestamp();
  v_expires := v_now + interval '72 hours';
  v_path := v_row.family_id::text || '/' || v_device::text || '/' ||
            v_row.id::text || '/' || replace(gen_random_uuid()::text, '-', '') || '.bin';

  insert into public.media_artifacts
    (family_id, device_id, request_id, kind, duration_seconds, byte_size,
     storage_path, sha256, created_at, expires_at)
  values
    (v_row.family_id, v_device, v_row.id, v_row.kind, p_duration_seconds, p_byte_size,
     v_path, p_sha256, v_now, v_expires)
  returning id into v_artifact;

  update public.media_requests
     set state = 'completed', artifact_id = v_artifact
   where id = v_row.id;

  perform public.append_audit(
    v_row.family_id, 'device', v_device, 'STORE_MEDIA_ARTIFACT', 'device', v_device,
    jsonb_build_object('artifact_id', v_artifact, 'request_id', v_row.id,
                       'kind', v_row.kind, 'duration_seconds', p_duration_seconds,
                       'byte_size', p_byte_size, 'sha256', p_sha256,
                       'expires_at', v_expires));

  return jsonb_build_object(
    'artifact_id', v_artifact, 'bucket', 'media', 'path', v_path,
    'expires_at', v_expires);
end;
$$;

revoke all on function public.rpc_record_media_artifact_v1(uuid, numeric, bigint, text)
  from public, anon;
grant execute on function public.rpc_record_media_artifact_v1(uuid, numeric, bigint, text)
  to authenticated;

-- Playback: the audit entry is written before the path is returned, so a URL that is about
-- to be minted has a row saying who read it. The caller mints a signed URL that lives at
-- most sixty seconds; this function never returns a URL of its own, because a URL stored in
-- a database is a URL that outlives the decision to hand it over.
create or replace function public.rpc_media_playback_v1(p_artifact uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_row public.media_artifacts;
begin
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

-- ---------------------------------------------------------------------------
-- 9. Family pause: every phone, or none
-- ---------------------------------------------------------------------------
create or replace function public.rpc_issue_family_pause_v1(
  p_family uuid,
  p_ttl_seconds integer,
  p_reason text default ''
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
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
  perform public.pd_require_release03();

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

  -- One audit entry per phone, because "did this pause reach the tablet?" is a per-phone
  -- question, plus one for the family-wide decision it came from.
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
set search_path = public, pg_temp
as $$
declare
  v_user uuid;
  v_pause public.family_pauses;
  v_resumed int;
begin
  -- Deliberately *not* behind `pd_require_release03()`. Starting a pause is a control that
  -- needs the legal sign-offs; ending one is how a family gets its phones back. A gate that
  -- closed while a pause was live — an approval withdrawn, a row deleted by mistake — would
  -- otherwise leave the family waiting out a twenty-four-hour ceiling it cannot shorten, and
  -- the one control a worried parent reaches for would be the one that refuses her.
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

-- ---------------------------------------------------------------------------
-- 10. Recording a rung, and graduating on purpose
-- ---------------------------------------------------------------------------
create or replace function public.rpc_record_trust_level_v1(
  p_device uuid,
  p_level text,
  p_note text default ''
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_state text;
  v_user uuid;
  v_from text;
  v_note text := btrim(coalesce(p_note, ''));
  v_expired int := 0;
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

  if p_level is null or p_level not in ('guided', 'balanced', 'autonomous', 'graduated') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown trust level';
  end if;
  if length(v_note) > 160 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'note is longer than 160 characters';
  end if;

  v_from := public.pd_trust_level_of(p_device);

  -- Graduation is a door that closes. A later rung would tell a sixteen-year-old that the
  -- hand-back never happened, and the phone has already been given away.
  if v_from = 'graduated' then
    raise exception using errcode = 'PT409', message = 'DEVICE_GRADUATED',
      detail = 'graduated is terminal';
  end if;
  if v_from is not distinct from p_level then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the phone is already at this level';
  end if;

  insert into public.trust_level_transitions
    (family_id, device_id, from_level, to_level, recorded_by, note)
  values
    (v_family, p_device, v_from, p_level, v_user, v_note);

  if p_level = 'graduated' then
    -- Any question still waiting becomes "expired" in the same transaction: a phone that
    -- has graduated must not have a capture request arrive afterwards.
    with lapsed as (
      update public.media_requests
         set state = 'expired', responded_at = clock_timestamp()
       where device_id = p_device
         and state = 'pending'
      returning id
    )
    select count(*) into v_expired from lapsed;
  end if;

  perform public.append_audit(
    v_family, 'user', v_user, 'TRUST_LEVEL_CHANGED', 'device', p_device,
    jsonb_build_object('from', v_from, 'to', p_level, 'note', v_note,
                       'expired_requests', v_expired));

  return jsonb_build_object(
    'device_id', p_device, 'from_level', v_from, 'to_level', p_level,
    'recorded_at', clock_timestamp(), 'expired_requests', v_expired);
end;
$$;

revoke all on function public.rpc_record_trust_level_v1(uuid, text, text) from public, anon;
grant execute on function public.rpc_record_trust_level_v1(uuid, text, text) to authenticated;

-- The four documents a graduation hands the child. Built here, from what the family already
-- holds, with the digest of each and a digest of the digests, so the SAF export on the phone
-- can prove after the fact that nothing was edited on the way out. This does not relinquish
-- anything: the phone does that, and only after it has verified what it wrote.
create or replace function public.rpc_graduation_manifest_v1(p_device uuid)
returns jsonb
language plpgsql
-- Volatile, not stable: it appends a `GRADUATION_MANIFEST` audit entry, and a function that
-- writes is not a function that may be folded into a read-only plan.
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_nickname text;
  v_user uuid;
  v_now timestamptz := clock_timestamp();
  v_policies jsonb;
  v_consents jsonb;
  v_report jsonb;
  v_documents jsonb;
  v_manifest jsonb;
begin
  select d.family_id, d.nickname into v_family, v_nickname
  from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(
           jsonb_agg(
             jsonb_build_object(
               'revision', r.revision,
               'body_sha256', r.body_sha256,
               'signing_key_id', r.signing_key_id,
               'published_at', r.published_at,
               'superseded_at', r.superseded_at
             )
             order by r.revision
           ),
           '[]'::jsonb
         )
    into v_policies
  from public.policy_revisions r
  where r.device_id = p_device;

  select coalesce(
           jsonb_agg(
             jsonb_build_object(
               'category', c.category,
               'enabled', c.enabled,
               'disclosure_version', c.disclosure_version,
               'source', c.source,
               'created_at', c.created_at
             )
             order by c.category
           ),
           '[]'::jsonb
         )
    into v_consents
  from (
    select distinct on (category) *
    from public.permission_consents
    where device_id = p_device
    order by category, created_at desc
  ) c;

  select jsonb_build_object(
           'device_id', p_device,
           'nickname', v_nickname,
           'trust_level', public.pd_trust_level_of(p_device),
           'graduated_at', (
             select t.recorded_at from public.trust_level_transitions t
             where t.device_id = p_device and t.to_level = 'graduated'
             order by t.recorded_at desc limit 1
           ),
           'pending_commands', (
             select count(*) from public.commands c
             where c.device_id = p_device and c.state in ('queued', 'delivered')
           ),
           'policy_revisions', jsonb_array_length(v_policies),
           'generated_at', v_now
         )
    into v_report;

  v_documents := jsonb_build_object(
    'policy_history', v_policies,
    'consent_receipts', v_consents,
    'unenroll_report', v_report
  );

  v_manifest := jsonb_build_object(
    'schema', 1,
    'device_id', p_device,
    'generated_at', v_now,
    'documents', jsonb_build_object(
      'policy_history', jsonb_build_object(
        'count', jsonb_array_length(v_policies),
        'sha256', encode(extensions.digest(convert_to(v_policies::text, 'UTF8'), 'sha256'), 'hex')),
      'consent_receipts', jsonb_build_object(
        'count', jsonb_array_length(v_consents),
        'sha256', encode(extensions.digest(convert_to(v_consents::text, 'UTF8'), 'sha256'), 'hex')),
      'unenroll_report', jsonb_build_object(
        'count', 1,
        'sha256', encode(extensions.digest(convert_to(v_report::text, 'UTF8'), 'sha256'), 'hex'))
    )
  );
  v_manifest := v_manifest || jsonb_build_object(
    'manifest_sha256',
    encode(extensions.digest(convert_to(v_manifest::text, 'UTF8'), 'sha256'), 'hex'));

  perform public.append_audit(
    v_family, 'user', v_user, 'GRADUATION_MANIFEST', 'device', p_device,
    jsonb_build_object('manifest_sha256', v_manifest ->> 'manifest_sha256',
                       'policy_revisions', jsonb_array_length(v_policies),
                       'consent_receipts', jsonb_array_length(v_consents)));

  return jsonb_build_object(
    'manifest', v_manifest,
    'documents', v_documents,
    'manifest_sha256', v_manifest ->> 'manifest_sha256');
end;
$$;

revoke all on function public.rpc_graduation_manifest_v1(uuid) from public, anon;
grant execute on function public.rpc_graduation_manifest_v1(uuid) to authenticated;

commit;
