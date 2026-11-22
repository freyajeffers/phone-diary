-- audit_chain — tamper-evident audit log and the shared update guard
--
-- §17.5–17.6: audit rows are append-only and hash-chained per family, so a
-- rewrite that bypasses the application is detectable. The chain head lives in
-- family_chain and is updated in the same transaction as the append.

create table public.audit_log (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete restrict,
  actor_type text not null check (actor_type in ('user', 'device', 'system', 'operator')),
  actor_id uuid,
  action text not null,
  target_type text,
  target_id uuid,
  request_id text,
  ip_hash bytea,
  detail jsonb not null default '{}'::jsonb,
  prev_hash text not null,
  entry_hash text not null,
  created_at timestamptz not null default now()
);

create index audit_log_family_time on public.audit_log (family_id, created_at desc);

comment on table public.audit_log is
  'Append-only. entry_hash = sha256(prev_hash|action|actor|target|detail|created_at). Never updated or deleted.';

create table public.family_chain (
  family_id uuid primary key references public.families(id) on delete restrict,
  seq bigint not null default 0 check (seq >= 0),
  head_hash text not null,
  updated_at timestamptz not null default now()
);

comment on table public.family_chain is
  'Per-family hash chain head, serialized by "for update" during append_audit.';

-- ---------------------------------------------------------------------------
-- Shared guard: reject updates that touch columns outside a whitelist (§17.4)
-- ---------------------------------------------------------------------------
create or replace function public.guard_update()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_allowed text[] := string_to_array(coalesce(tg_argv[0], ''), ',');
  v_before jsonb := to_jsonb(old) - v_allowed;
  v_after  jsonb := to_jsonb(new) - v_allowed;
begin
  if v_before <> v_after then
    raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS';
  end if;
  return new;
end;
$$;

-- Append-only tables refuse any update (§17.5).
create or replace function public.deny_update()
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

-- ---------------------------------------------------------------------------
-- append_audit: the only sanctioned writer of audit_log
-- ---------------------------------------------------------------------------
create or replace function public.require_family_role(target_family uuid, allowed text[])
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_role text;
begin
  select m.role into v_role
  from public.family_memberships m
  where m.family_id = target_family
    and m.user_id = (select auth.uid())
    and m.status = 'active';

  if v_role is null then
    -- not a member: do not confirm that the family exists
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if not (v_role = any (allowed)) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'requires one of: ' || array_to_string(allowed, ',');
  end if;

  return v_role;
end;
$$;

revoke all on function public.require_family_role(uuid, text[]) from public, anon;
grant execute on function public.require_family_role(uuid, text[]) to authenticated;

create or replace function public.append_audit(
  p_family uuid,
  p_actor_type text,
  p_actor uuid,
  p_action text,
  p_target_type text default null,
  p_target uuid default null,
  p_detail jsonb default '{}'::jsonb
)
returns text
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_prev text;
  v_seq bigint;
  v_hash text;
  v_payload text;
  v_created timestamptz := clock_timestamp();
begin
  select head_hash, seq into v_prev, v_seq
  from public.family_chain
  where family_id = p_family
  for update;

  if not found then
    v_prev := repeat('0', 64);
    v_seq := 0;
    insert into public.family_chain (family_id, seq, head_hash)
    values (p_family, 0, v_prev)
    on conflict (family_id) do nothing;
  end if;

  v_payload := v_prev || '|' || p_action || '|' || coalesce(p_actor::text, '')
            || '|' || coalesce(p_target::text, '') || '|' || p_detail::text
            || '|' || v_created::text;
  v_hash := encode(extensions.digest(v_payload, 'sha256'), 'hex');

  insert into public.audit_log (
    family_id, actor_type, actor_id, action, target_type, target_id,
    detail, prev_hash, entry_hash, created_at
  ) values (
    p_family, p_actor_type, p_actor, p_action, p_target_type, p_target,
    p_detail, v_prev, v_hash, v_created
  );

  update public.family_chain
     set seq = v_seq + 1, head_hash = v_hash, updated_at = clock_timestamp()
   where family_id = p_family;

  return v_hash;
end;
$$;

revoke all on function public.append_audit(uuid, text, uuid, text, text, uuid, jsonb)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- verify_audit_chain: recompute the chain and report breaks
-- ---------------------------------------------------------------------------
create or replace function public.verify_audit_chain(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  r record;
  v_prev text := repeat('0', 64);
  v_expect text;
  v_broken int := 0;
  v_entries int := 0;
begin
  for r in
    select * from public.audit_log
    where family_id = p_family
    order by created_at, id
  loop
    v_expect := encode(extensions.digest(
      v_prev || '|' || r.action || '|' || coalesce(r.actor_id::text, '')
      || '|' || coalesce(r.target_id::text, '') || '|' || r.detail::text
      || '|' || r.created_at::text, 'sha256'), 'hex');

    if r.prev_hash <> v_prev or r.entry_hash <> v_expect then
      v_broken := v_broken + 1;
    end if;

    v_prev := r.entry_hash;
    v_entries := v_entries + 1;
  end loop;

  return jsonb_build_object('entries', v_entries, 'broken', v_broken);
end;
$$;

revoke all on function public.verify_audit_chain(uuid) from public, anon;
grant execute on function public.verify_audit_chain(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- Append-only enforcement and RLS
-- ---------------------------------------------------------------------------
create trigger audit_log_append_only
  before update on public.audit_log
  for each row execute function public.deny_update();

alter table public.audit_log enable row level security;
alter table public.family_chain enable row level security;

create policy audit_log_read on public.audit_log
  for select to authenticated
  using (public.is_family_member(family_id));

revoke all on public.audit_log, public.family_chain from anon, authenticated;
grant select on public.audit_log to authenticated;
