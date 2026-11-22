-- 0001 — extensions, roles, and the local compatibility shim
--
-- Runs on Supabase as-is. The guarded blocks make the same file runnable
-- against a plain PostgreSQL instance for local verification, because the
-- `auth` schema and the `anon`/`authenticated` roles are provided by the
-- platform and do not exist in a bare database.

create schema if not exists extensions;

-- Cryptographic hashing for policy/audit chains. Not used for signatures.
create extension if not exists pgcrypto with schema extensions;

-- pg_cron and pg_net are Supabase-managed. Enable them where available and
-- do not fail a local run that lacks them.
do $$
begin
  create extension if not exists pg_cron;
exception when others then
  raise notice 'pg_cron unavailable (expected outside Supabase): %', sqlerrm;
end $$;

do $$
begin
  create extension if not exists pg_net with schema extensions;
exception when others then
  raise notice 'pg_net unavailable (expected outside Supabase): %', sqlerrm;
end $$;

-- API roles. Present on Supabase; created locally so grants and policies can
-- be exercised against a real database.
do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'anon') then
    create role anon nologin noinherit;
  end if;
  if not exists (select 1 from pg_roles where rolname = 'authenticated') then
    create role authenticated nologin noinherit;
  end if;
  if not exists (select 1 from pg_roles where rolname = 'service_role') then
    create role service_role nologin noinherit bypassrls;
  end if;
end $$;

-- Owner of application objects. API roles never own anything, which is what
-- makes RLS apply to them while security-definer functions still work.
do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'app_owner') then
    create role app_owner nologin noinherit;
  end if;
end $$;

grant usage on schema public to anon, authenticated;

-- Future objects created by app_owner start closed for API roles (§17.2).
--
-- Guarded: on a hosted project the migration role is not a member of
-- app_owner, so ALTER DEFAULT PRIVILEGES is denied. The per-table and
-- per-function REVOKEs in each migration are the actual control; this block
-- is defence in depth for objects created later.
do $$
begin
  execute 'alter default privileges for role app_owner in schema public revoke all on tables from anon, authenticated';
  execute 'alter default privileges for role app_owner in schema public revoke all on sequences from anon, authenticated';
  execute 'alter default privileges for role app_owner in schema public revoke all on functions from anon, authenticated';
exception
  when insufficient_privilege then
    raise notice 'skipping default-privilege changes (not owner of app_owner); per-object revokes apply';
  when undefined_object then
    raise notice 'skipping default-privilege changes (role not visible)';
end $$;

-- ---------------------------------------------------------------------------
-- Local shim: `auth` schema, auth.users, auth.uid(), auth.jwt()
-- No-op on Supabase, where these already exist and are platform-managed.
-- ---------------------------------------------------------------------------
do $$
begin
  if not exists (select 1 from pg_namespace where nspname = 'auth') then
    create schema auth;

    create table auth.users (
      id uuid primary key,
      email text,
      is_anonymous boolean not null default false,
      created_at timestamptz not null default now()
    );

    create or replace function auth.uid()
    returns uuid
    language sql
    stable
    as $fn$
      select nullif(current_setting('request.jwt.claims', true)::jsonb ->> 'sub', '')::uuid;
    $fn$;

    create or replace function auth.jwt()
    returns jsonb
    language sql
    stable
    as $fn$
      select coalesce(current_setting('request.jwt.claims', true)::jsonb, '{}'::jsonb);
    $fn$;

    grant usage on schema auth to anon, authenticated;
    grant select on auth.users to authenticated;

    comment on schema auth is 'LOCAL SHIM ONLY — do not run this block on Supabase';
  end if;
end $$;
