-- policy — policy documents, immutable revisions, acknowledgements, publish RPC
--
-- §13.7: a policy is published as an immutable revision with a monotonic
-- number. The parent never edits a revision; they publish the next one.
-- Device acknowledgements are append-only and record apply/reject separately
-- from publication — "published" is not "applied".

create table public.policies (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  current_revision integer not null default 0 check (current_revision >= 0),
  status text not null default 'draft'
    check (status in ('draft', 'validated', 'published', 'superseded', 'retired')),
  created_by uuid not null references public.users(id),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (device_id)
);

create table public.policy_revisions (
  id uuid primary key default gen_random_uuid(),
  policy_id uuid not null references public.policies(id) on delete cascade,
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  revision integer not null check (revision > 0),
  body jsonb not null,
  envelope jsonb not null,
  body_sha256 text not null,
  signature text not null,
  signing_key_id text not null,
  effective_from timestamptz not null default now(),
  expires_at timestamptz,
  published_by uuid not null references public.users(id),
  published_at timestamptz not null default now(),
  superseded_at timestamptz,
  unique (policy_id, revision)
);

create index policy_revisions_device_idx
  on public.policy_revisions (device_id, revision desc);

create table public.policy_acknowledgements (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  revision integer not null check (revision > 0),
  result text not null check (result in ('applied', 'rejected', 'superseded')),
  reason_code text,
  acknowledged_at timestamptz not null default now()
);

create index policy_acks_device_idx
  on public.policy_acknowledgements (device_id, acknowledged_at desc);

comment on table public.policy_revisions is
  'Immutable. A change is a new revision; existing rows are never updated.';
comment on table public.policy_acknowledgements is
  'Append-only. Records what the device did with a revision, separately from publication.';

-- ---------------------------------------------------------------------------
-- Guards (§17.4, §17.5)
-- ---------------------------------------------------------------------------
create trigger policies_guard
  before update on public.policies
  for each row execute function public.guard_update('current_revision,status,updated_at');

create trigger policy_revisions_no_update
  before update on public.policy_revisions
  for each row execute function public.deny_update();

create trigger policy_acks_no_update
  before update on public.policy_acknowledgements
  for each row execute function public.deny_update();

-- ---------------------------------------------------------------------------
-- Validation (§13.7 / §14.8)
-- ---------------------------------------------------------------------------
create or replace function public.rpc_validate_policy_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_issues jsonb := '[]'::jsonb;
  v_bad_budget int;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if jsonb_typeof(p_body -> 'rules') is distinct from 'object' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules', 'code', 'MISSING', 'severity', 'error');
  end if;

  if jsonb_typeof(p_body #> '{rules,apps}') is distinct from 'array' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.apps', 'code', 'MISSING', 'severity', 'error');
  end if;

  select count(*) into v_bad_budget
  from jsonb_array_elements(coalesce(p_body #> '{rules,apps}', '[]'::jsonb)) a
  where coalesce((a ->> 'daily_budget_seconds')::int, -1) not between 0 and 86400;

  if v_bad_budget > 0 then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.apps[].daily_budget_seconds', 'code', 'BUDGET_RANGE',
      'severity', 'error', 'count', v_bad_budget);
  end if;

  -- Emergency calling must always be reachable (§13.7)
  if not exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,exceptions}', '[]'::jsonb)) e
    where e ->> 'kind' = 'emergency_calling'
  ) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.exceptions', 'code', 'EMERGENCY_REQUIRED', 'severity', 'error');
  end if;

  return jsonb_build_object(
    'valid', not exists (
      select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;

revoke all on function public.rpc_validate_policy_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_validate_policy_v1(uuid, jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Canonical form + hash (§14.8): jsonb::text is deterministic
-- ---------------------------------------------------------------------------
create or replace function public.rpc_policy_canonical_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_canonical text := p_body::text;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  return jsonb_build_object(
    'canonical', v_canonical,
    'sha256', encode(extensions.digest(v_canonical, 'sha256'), 'hex')
  );
end;
$$;

revoke all on function public.rpc_policy_canonical_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_policy_canonical_v1(uuid, jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- Publish: validate, hash, insert revision, advance pointer, audit — atomically
-- ---------------------------------------------------------------------------
create or replace function public.rpc_publish_policy_v1(
  p_device uuid,
  p_expected_revision integer,
  p_body jsonb,
  p_signature text,
  p_signing_key_id text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_policy uuid;
  v_current integer;
  v_revision integer;
  v_hash text;
  v_check jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_signature is null or length(p_signature) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signature required';
  end if;

  v_check := public.rpc_validate_policy_v1(p_device, p_body);
  if not (v_check ->> 'valid')::boolean then
    raise exception using errcode = 'PT422', message = 'POLICY_INVALID',
      detail = v_check::text;
  end if;

  -- Serialize concurrent publishes for this device.
  select id, current_revision into v_policy, v_current
  from public.policies
  where device_id = p_device
  for update;

  if not found then
    insert into public.policies (family_id, device_id, created_by)
    values (v_family, p_device, v_user)
    returning id, current_revision into v_policy, v_current;
  end if;

  if v_current <> p_expected_revision then
    raise exception using errcode = 'PT412', message = 'STALE_REVISION',
      detail = v_current::text;
  end if;

  v_revision := v_current + 1;
  v_hash := encode(extensions.digest(p_body::text, 'sha256'), 'hex');

  insert into public.policy_revisions (
    policy_id, family_id, device_id, revision, body, envelope,
    body_sha256, signature, signing_key_id, published_by
  ) values (
    v_policy, v_family, p_device, v_revision, p_body,
    jsonb_build_object(
      'policy_id', v_policy,
      'device_id', p_device,
      'revision', v_revision,
      'body_sha256', v_hash,
      'signature', p_signature,
      'key_id', p_signing_key_id,
      'issued_at', now()
    ),
    v_hash, p_signature, p_signing_key_id, v_user
  );

  update public.policies
     set current_revision = v_revision,
         status = 'published',
         updated_at = now()
   where id = v_policy;

  perform public.append_audit(
    v_family, 'user', v_user, 'PUBLISH_POLICY', 'device', p_device,
    jsonb_build_object('revision', v_revision, 'sha256', v_hash));

  return jsonb_build_object('revision', v_revision, 'sha256', v_hash);
end;
$$;

revoke all on function public.rpc_publish_policy_v1(uuid, integer, jsonb, text, text)
  from public, anon;
grant execute on function public.rpc_publish_policy_v1(uuid, integer, jsonb, text, text)
  to authenticated;

-- ---------------------------------------------------------------------------
-- Device side: fetch the current revision, acknowledge what happened
-- ---------------------------------------------------------------------------
create or replace function public.rpc_fetch_policy_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  r record;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select revision, envelope, body_sha256
    into r
  from public.policy_revisions
  where device_id = v_device
  order by revision desc
  limit 1;

  if not found then
    return jsonb_build_object('revision', 0, 'envelope', null);
  end if;

  return jsonb_build_object(
    'revision', r.revision,
    'envelope', r.envelope,
    'sha256', r.body_sha256
  );
end;
$$;

revoke all on function public.rpc_fetch_policy_v1() from public, anon;
grant execute on function public.rpc_fetch_policy_v1() to authenticated;

create or replace function public.rpc_ack_policy_v1(
  p_revision integer,
  p_result text,
  p_reason_code text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_exists boolean;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_result not in ('applied', 'rejected', 'superseded') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown result';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  select exists (
    select 1 from public.policy_revisions
    where device_id = v_device and revision = p_revision
  ) into v_exists;

  if not v_exists then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'unknown revision';
  end if;

  insert into public.policy_acknowledgements
    (family_id, device_id, revision, result, reason_code)
  values
    (v_family, v_device, p_revision, p_result, p_reason_code);

  update public.devices
     set policy_state = case p_result
                          when 'applied'  then 'active'
                          when 'rejected' then 'rejected'
                          else policy_state
                        end,
         last_policy_revision = p_revision
   where id = v_device;

  return jsonb_build_object('ok', true, 'revision', p_revision, 'result', p_result);
end;
$$;

revoke all on function public.rpc_ack_policy_v1(integer, text, text) from public, anon;
grant execute on function public.rpc_ack_policy_v1(integer, text, text) to authenticated;

-- ---------------------------------------------------------------------------
-- Row-level security: family members read; devices read their own
-- ---------------------------------------------------------------------------
alter table public.policies enable row level security;
alter table public.policy_revisions enable row level security;
alter table public.policy_acknowledgements enable row level security;

create policy policies_read on public.policies
  for select to authenticated
  using (public.is_family_member(family_id) or device_id = public.current_device_id());

create policy policy_revisions_read on public.policy_revisions
  for select to authenticated
  using (public.is_family_member(family_id) or device_id = public.current_device_id());

create policy policy_acks_read on public.policy_acknowledgements
  for select to authenticated
  using (public.is_family_member(family_id) or device_id = public.current_device_id());

revoke all on public.policies, public.policy_revisions, public.policy_acknowledgements
  from anon, authenticated;

grant select on public.policies, public.policy_revisions, public.policy_acknowledgements
  to authenticated;
