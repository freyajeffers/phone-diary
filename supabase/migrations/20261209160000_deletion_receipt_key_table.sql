-- ---------------------------------------------------------------------------
-- The receipt key lives in the database, not in a database-level setting
-- ---------------------------------------------------------------------------
-- `app.deletion_receipt_key` had to be set with `alter database ... set`, which needs the
-- database owner or a superuser, and a `supabase db reset` or a restore drops it. The hosted
-- project has neither path from the CLI — it connects as supabase_read_only_user — so a
-- deletion there was refused with DELETION_KEY_MISSING until someone with dashboard access
-- ran the statement by hand.
--
-- One row, generated here, read only by the definer helper below. The application never
-- reads the table; it is revoked from anon/authenticated and the helper is revoked from
-- everyone but its owner, so the secret stays server-side exactly as before.
create table if not exists public.deletion_receipt_keys (
  key_id text primary key,
  secret text not null check (length(secret) >= 32),
  created_at timestamptz not null default now()
);

revoke all on public.deletion_receipt_keys from anon, authenticated;

-- RLS on with no policies: the table is read only through the definer helper, and this
-- keeps the "every public table has RLS" invariant true for a table that exists only to
-- hold a secret.
alter table public.deletion_receipt_keys enable row level security;

insert into public.deletion_receipt_keys (key_id, secret)
select 'host-hmac-sha256-v1', encode(extensions.gen_random_bytes(32), 'hex')
where not exists (
  select 1 from public.deletion_receipt_keys where key_id = 'host-hmac-sha256-v1'
);

create or replace function public.pd_deletion_receipt_key()
returns text
language plpgsql
stable
set search_path = public, pg_temp
as $$
declare
  v_key text;
begin
  select k.secret into v_key
    from public.deletion_receipt_keys k
   where k.key_id = 'host-hmac-sha256-v1';
  if v_key is null then
    -- Environments that already carry the older setting still work; it is a fallback now,
    -- not the primary source.
    v_key := nullif(btrim(current_setting('app.deletion_receipt_key', true)), '');
  end if;
  if v_key is null or length(v_key) < 32 then
    raise exception using errcode = 'PT500', message = 'DELETION_KEY_MISSING',
      detail = 'no deletion receipt key is configured on this database';
  end if;
  return v_key;
end;
$$;

revoke all on function public.pd_deletion_receipt_key() from public, anon, authenticated;
