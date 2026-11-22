-- 0003 — devices: identity binding, enrollment, capabilities, consent
--
-- A device is bound to an anonymous Supabase user (`devices.user_id`) rather
-- than to a Google identity (§19). Consent rows are append-only: the current
-- state is the latest row per (device_id, category).

create table public.devices (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  user_id uuid references public.users(id) on delete set null,
  nickname text not null check (length(nickname) between 1 and 60),
  platform text not null default 'android',
  app_version text,
  os_version text,
  model text,
  timezone text,
  public_key_pem text not null,
  key_fingerprint text not null,
  attestation_level text check (attestation_level in ('strongbox', 'tee', 'software', 'unknown')),
  enrollment_state text not null default 'pending'
    check (enrollment_state in ('pending', 'active', 'revoked', 'wiped')),
  last_seen_at timestamptz,
  last_policy_revision integer,
  last_sync_seq bigint not null default 0 check (last_sync_seq >= 0),
  policy_state text not null default 'none'
    check (policy_state in ('none', 'active', 'stale', 'rejected')),
  revoked_at timestamptz,
  revoked_by uuid references public.users(id),
  created_at timestamptz not null default now(),
  unique (family_id, key_fingerprint)
);

create unique index devices_user_id_key on public.devices (user_id) where user_id is not null;
create index devices_family_idx on public.devices (family_id, enrollment_state);

create table public.enrollment_sessions (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  code_hash bytea not null unique,
  created_by uuid not null references public.users(id),
  expires_at timestamptz not null,
  consumed_at timestamptz,
  device_id uuid references public.devices(id) on delete set null,
  attempts integer not null default 0 check (attempts >= 0),
  created_at timestamptz not null default now()
);

create index enrollment_sessions_family_idx on public.enrollment_sessions (family_id, expires_at);

create table public.device_capabilities (
  device_id uuid not null references public.devices(id) on delete cascade,
  capability text not null,
  state text not null check (state in ('granted', 'denied', 'limited', 'unavailable',
                                       'not_requested', 'policy_restricted')),
  checked_at timestamptz not null default now(),
  primary key (device_id, capability)
);

create table public.permission_consents (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  category text not null,
  disclosure_version integer not null,
  enabled boolean not null,
  source text not null check (source in ('onboarding', 'settings', 'server_policy')),
  native_state text,
  granted_at timestamptz,
  revoked_at timestamptz,
  created_at timestamptz not null default now()
);

create index permission_consents_current_idx
  on public.permission_consents (device_id, category, created_at desc);

-- ---------------------------------------------------------------------------
-- Caller resolution (§14.5): a device is the row bound to auth.uid()
-- ---------------------------------------------------------------------------
create or replace function public.current_device_id()
returns uuid
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select d.id
  from public.devices d
  where d.user_id = (select auth.uid())
    and d.enrollment_state = 'active'
  limit 1;
$$;

revoke all on function public.current_device_id() from public, anon;
grant execute on function public.current_device_id() to authenticated;

-- ---------------------------------------------------------------------------
-- Row-level security
-- ---------------------------------------------------------------------------
alter table public.devices enable row level security;
alter table public.enrollment_sessions enable row level security;
alter table public.device_capabilities enable row level security;
alter table public.permission_consents enable row level security;

create policy devices_read on public.devices
  for select to authenticated
  using (public.is_family_member(family_id) or user_id = (select auth.uid()));

create policy enrollment_sessions_read on public.enrollment_sessions
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

create policy device_capabilities_read on public.device_capabilities
  for select to authenticated
  using (exists (
    select 1 from public.devices d
    where d.id = public.device_capabilities.device_id
      and (public.is_family_member(d.family_id) or d.user_id = (select auth.uid()))
  ));

create policy permission_consents_read on public.permission_consents
  for select to authenticated
  using (public.is_family_member(family_id) or exists (
    select 1 from public.devices d
    where d.id = public.permission_consents.device_id
      and d.user_id = (select auth.uid())
  ));

revoke all on public.devices, public.enrollment_sessions, public.device_capabilities,
              public.permission_consents
  from anon, authenticated;

grant select on public.devices, public.enrollment_sessions, public.device_capabilities,
                 public.permission_consents
  to authenticated;
