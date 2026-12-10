-- Local compatibility shim: the one auth.users column the application reads
--
-- 0001 creates `auth.users` only when the platform has not already provided the
-- schema, with the columns that migration needed. The application reads one
-- more: `rpc_claim_same_email_v1` decides whether an address is proven by
-- `auth.users.email_confirmed_at`, so a bare PostgreSQL built from these
-- migrations could not run pgTAP 45 while a hosted project — where GoTrue owns
-- the table and has the column — could.
--
-- Additive on purpose, and guarded: on a hosted project the `auth` schema is
-- GoTrue's and nothing here runs. The guard reads the marker 0001 puts on the
-- schema it created, so this can never alter a real auth.users. `if not exists`
-- keeps the statement re-runnable, and no existing column changes meaning.
do $$
begin
  if exists (
    select 1
    from pg_namespace n
    join pg_description d
      on d.objoid = n.oid and d.classoid = 'pg_namespace'::regclass
    where n.nspname = 'auth'
      and d.description like 'LOCAL SHIM ONLY%'
  ) then
    -- Grows only when application SQL is shown to read another GoTrue column;
    -- speculative columns here would describe a platform that does not exist.
    alter table auth.users add column if not exists email_confirmed_at timestamptz;
  end if;
end $$;
