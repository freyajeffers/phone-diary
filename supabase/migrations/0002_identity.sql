-- 0002 — identity: users mirror, families, memberships, invites, RLS helpers
--
-- Read model note: Phase 1 exposes SELECT on these tables to `authenticated`
-- so policies and helpers can be exercised. Migration 0018 introduces the
-- read views and 0019 revokes the table-level SELECT. No INSERT/UPDATE/DELETE
-- is ever granted to an API role (§17.2).

create table public.users (
  id uuid primary key references auth.users(id) on delete cascade,
  display_name text not null default '',
  locale text not null default 'en-US',
  timezone text not null default 'UTC',
  created_at timestamptz not null default now(),
  disabled_at timestamptz
);

comment on table public.users is 'Mirror of auth.users profile fields; never holds credentials';

create table public.families (
  id uuid primary key default gen_random_uuid(),
  name text not null check (length(name) between 1 and 80),
  created_by uuid not null references public.users(id),
  plan text not null default 'free',
  data_region text not null default 'us',
  timezone text not null default 'America/Los_Angeles',
  deletion_state text not null default 'active'
    check (deletion_state in ('active', 'pending_deletion', 'deleted')),
  created_at timestamptz not null default now()
);

create table public.family_memberships (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  user_id uuid not null references public.users(id) on delete cascade,
  role text not null check (role in ('owner', 'parent', 'viewer')),
  status text not null default 'active'
    check (status in ('invited', 'active', 'suspended', 'removed')),
  invited_by uuid references public.users(id),
  accepted_at timestamptz,
  created_at timestamptz not null default now(),
  unique (family_id, user_id)
);

create table public.family_invites (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  email text not null,
  role text not null check (role in ('parent', 'viewer')),
  token_hash bytea not null,
  expires_at timestamptz not null,
  accepted_at timestamptz,
  revoked_at timestamptz,
  created_by uuid not null references public.users(id),
  created_at timestamptz not null default now()
);

create index family_memberships_user_idx on public.family_memberships (user_id, family_id);
create index family_memberships_family_idx on public.family_memberships (family_id, status);
create index family_invites_family_idx on public.family_invites (family_id, expires_at);

-- ---------------------------------------------------------------------------
-- Profile mirror: populated by the caller's RPC, not by a trigger on auth.users
--
-- Deliberately no trigger on `auth.users`: that schema is owned by the
-- platform's auth service, and installing triggers there is fragile across
-- upgrades. Instead every RPC that needs a profile calls ensure_user() first.
-- ---------------------------------------------------------------------------
create or replace function public.ensure_user(p_display_name text default '')
returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := auth.uid();
begin
  if v_user is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  insert into public.users (id, display_name)
  values (v_user, coalesce(nullif(p_display_name, ''), 'Parent'))
  on conflict (id) do nothing;

  return v_user;
end;
$$;

revoke all on function public.ensure_user(text) from public, anon;
grant execute on function public.ensure_user(text) to authenticated;

-- ---------------------------------------------------------------------------
-- Membership helpers (§13.3) — used by every RLS policy
-- ---------------------------------------------------------------------------
create or replace function public.is_family_member(target_family uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_memberships m
    where m.family_id = target_family
      and m.user_id = (select auth.uid())
      and m.status = 'active'
  );
$$;

create or replace function public.has_family_role(target_family uuid, allowed text[])
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_memberships m
    where m.family_id = target_family
      and m.user_id = (select auth.uid())
      and m.status = 'active'
      and m.role = any (allowed)
  );
$$;

revoke all on function public.is_family_member(uuid) from public, anon;
revoke all on function public.has_family_role(uuid, text[]) from public, anon;
grant execute on function public.is_family_member(uuid) to authenticated;
grant execute on function public.has_family_role(uuid, text[]) to authenticated;

-- ---------------------------------------------------------------------------
-- Row-level security: read-only for API roles, no write policy exists
-- ---------------------------------------------------------------------------
alter table public.users enable row level security;
alter table public.families enable row level security;
alter table public.family_memberships enable row level security;
alter table public.family_invites enable row level security;

create policy users_self_read on public.users
  for select to authenticated
  using (id = (select auth.uid()) or exists (
    select 1 from public.family_memberships m
    where m.user_id = public.users.id and public.is_family_member(m.family_id)
  ));

create policy families_read on public.families
  for select to authenticated
  using (public.is_family_member(id));

create policy memberships_read on public.family_memberships
  for select to authenticated
  using (public.is_family_member(family_id));

create policy invites_read on public.family_invites
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']) and revoked_at is null);

revoke all on public.users, public.families, public.family_memberships, public.family_invites
  from anon, authenticated;
grant select on public.users, public.families, public.family_memberships, public.family_invites
  to authenticated;
