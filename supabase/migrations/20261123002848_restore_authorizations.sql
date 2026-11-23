-- restore_authorizations — a restore is a parent's decision, made once
--
-- Importing a backup carries a device's private key and its whole history. If the
-- phone alone could do it, anyone holding the phone could overwrite a child's state —
-- and a child could import an old backup to undo a limit that had just been set.
--
-- So a restore is gated by a code the *parent* issues from the portal. The code is
-- single-use, short-lived, and consumed server-side; the device keeps no session from
-- it. There is deliberately no "remember this device" and no local PIN: a credential
-- that persists on the phone is one the phone's user can reuse.

create table if not exists public.restore_authorizations (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families (id) on delete cascade,
  device_id uuid not null references public.devices (id) on delete cascade,
  -- The code itself is never stored: a table dump must not be a set of keys.
  code_hash text not null,
  created_by uuid not null references public.users (id),
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  consumed_at timestamptz,
  consumed_by uuid
);

create unique index if not exists restore_authorizations_code_idx
  on public.restore_authorizations (code_hash);

create index if not exists restore_authorizations_open_idx
  on public.restore_authorizations (device_id) where consumed_at is null;

alter table public.restore_authorizations enable row level security;

-- A parent can see that a code exists for their device — not the code, which is not
-- stored. Clients never write: both directions are RPCs.
drop policy if exists restore_authorizations_parent_read on public.restore_authorizations;
create policy restore_authorizations_parent_read on public.restore_authorizations
  for select to authenticated
  using (public.is_family_member(family_id));

grant select on public.restore_authorizations to authenticated;
revoke insert, update, delete on public.restore_authorizations from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The parent asks for a code
-- ---------------------------------------------------------------------------
create or replace function public.rpc_create_restore_code_v1(
  p_family uuid, p_device uuid, p_minutes int default 15)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  -- No 0/O/1/I: this gets read aloud and typed on a phone keyboard.
  alphabet constant text := 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
  v_code text := '';
  v_device_family uuid;
  v_expiry timestamptz;
  i int;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select family_id into v_device_family from public.devices where id = p_device;
  if v_device_family is null or v_device_family <> p_family then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- 10 characters from a 32-symbol alphabet: ~50 bits, single-use, fifteen minutes.
  for i in 1..10 loop
    v_code := v_code || substr(alphabet, 1 + floor(random() * length(alphabet))::int, 1);
  end loop;

  v_expiry := now() + make_interval(mins => greatest(1, least(p_minutes, 60)));

  insert into public.restore_authorizations
    (family_id, device_id, code_hash, created_by, expires_at)
  values
    (p_family, p_device, encode(sha256(upper(v_code)::bytea), 'hex'), auth.uid(), v_expiry);

  return jsonb_build_object('code', v_code, 'expires_at', v_expiry, 'device_id', p_device);
end;
$$;

revoke all on function public.rpc_create_restore_code_v1(uuid, uuid, int) from public, anon;
grant execute on function public.rpc_create_restore_code_v1(uuid, uuid, int) to authenticated;

-- ---------------------------------------------------------------------------
-- The device spends it
--
-- Callable by any authenticated session, including the anonymous one a freshly
-- installed app creates to pair: at restore time the device has no identity yet,
-- which is the whole point. Authorization is the code, not the session — and the
-- update is atomic, so two devices racing the same code cannot both win.
-- ---------------------------------------------------------------------------
drop function if exists public.rpc_consume_restore_code_v1(text);

create or replace function public.rpc_consume_restore_code_v1(
  p_code text, p_sha256 text default null)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_row public.restore_authorizations;
  v_key text;
  v_hash text := lower(btrim(coalesce(p_sha256, '')));
  v_verified boolean := null;
begin
  if auth.uid() is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  -- The file is named before the code is spent: a refusal must not burn a code a
  -- parent just issued, and guessing a registered 256-bit hash is not a workable
  -- attack (the rollback would have undone the consumption anyway — explicit order
  -- is clearer than relying on that).
  if v_hash <> '' and not exists (
    select 1 from public.backups b
    join public.restore_authorizations r on r.device_id = b.device_id
    where r.code_hash = encode(sha256(upper(btrim(coalesce(p_code, '')))::bytea), 'hex')
      and r.consumed_at is null
      and r.expires_at > now()
      and b.sha256 = v_hash
  ) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'this device never produced that backup';
  end if;

  update public.restore_authorizations
     set consumed_at = now(),
         consumed_by = auth.uid()
   where code_hash = encode(sha256(upper(btrim(coalesce(p_code, '')))::bytea), 'hex')
     and consumed_at is null
     and expires_at > now()
  returning * into v_row;

  if v_row.id is null then
    -- Expired, already used, or never existed: indistinguishable on purpose.
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'that restore code is not valid';
  end if;

  -- The code is spent, so from here the file is trusted only as far as the registry
  -- already established above.
  v_verified := case when v_hash = '' then null else true end;

  select key_material into v_key from public.backup_keys where device_id = v_row.device_id;

  return jsonb_build_object(
    'family_id', v_row.family_id,
    'device_id', v_row.device_id,
    'consumed_at', v_row.consumed_at,
    -- Handed out only because a parent's code was just spent.
    'backup_key', v_key,
    'backup_verified', v_verified
  );
end;
$$;

revoke all on function public.rpc_consume_restore_code_v1(text, text) from public, anon;
grant execute on function public.rpc_consume_restore_code_v1(text, text) to authenticated;

-- ---------------------------------------------------------------------------
-- The backup key lives here, not in the user's head
--
-- A passphrase the parent must remember is a backup that cannot be restored in two
-- years, on a new phone, at the moment it matters. So the key material lives beside
-- the family's data, handed out only to the device it belongs to — or to a device
-- that has spent a parent's restore code.
--
-- What this trades: the server can read a backup. That is stated plainly rather than
-- implied, and it is consistent with the server already holding the diary itself.
-- ---------------------------------------------------------------------------
create table if not exists public.backup_keys (
  device_id uuid primary key references public.devices (id) on delete cascade,
  key_material text not null,
  created_at timestamptz not null default now(),
  rotated_at timestamptz
);

alter table public.backup_keys enable row level security;
revoke all on public.backup_keys from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- A record of the backups this device actually produced
--
-- Without it, "restore a backup" means "restore a file that looks like a backup",
-- and anyone holding the phone could point it at a doctored or foreign file. With it,
-- import asks the server whether this exact hash came from this device.
-- ---------------------------------------------------------------------------
create table if not exists public.backups (
  id uuid primary key default gen_random_uuid(),
  device_id uuid not null references public.devices (id) on delete cascade,
  sha256 text not null,
  size_bytes int not null default 0,
  created_at timestamptz not null default now(),
  unique (device_id, sha256)
);

alter table public.backups enable row level security;
grant select on public.backups to authenticated;
revoke insert, update, delete on public.backups from public, anon, authenticated;

drop policy if exists backups_family_read on public.backups;
create policy backups_family_read on public.backups
  for select to authenticated
  using (exists (
    select 1 from public.devices d
    where d.id = device_id and public.is_family_member(d.family_id)));

-- The device's own key. Creates one on first call so the caller never has to think
-- about lifecycle.
create or replace function public.rpc_backup_key_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_key text;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select key_material into v_key from public.backup_keys where device_id = v_device;
  if v_key is null then
    -- 32 random bytes without pgcrypto: two UUIDs (each 16 bytes) as hex, decoded
    -- back to bytes so the value is base64 like every other key in this project.
    v_key := encode(
      decode(
        replace(gen_random_uuid()::text, '-', '') || replace(gen_random_uuid()::text, '-', ''),
        'hex'),
      'base64');
    insert into public.backup_keys (device_id, key_material) values (v_device, v_key);
  end if;

  return jsonb_build_object('key', v_key, 'device_id', v_device);
end;
$$;

revoke all on function public.rpc_backup_key_v1() from public, anon;
grant execute on function public.rpc_backup_key_v1() to authenticated;

-- Called once per export: the device tells the server what it wrote.
create or replace function public.rpc_register_backup_v1(p_sha256 text, p_size int default 0)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_hash text := lower(btrim(coalesce(p_sha256, '')));
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if v_hash !~ '^[0-9a-f]{64}$' then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'sha256 must be 64 hex characters';
  end if;

  insert into public.backups (device_id, sha256, size_bytes)
  values (v_device, v_hash, greatest(coalesce(p_size, 0), 0))
  on conflict (device_id, sha256) do nothing;

  return jsonb_build_object('registered', true, 'sha256', v_hash);
end;
$$;

revoke all on function public.rpc_register_backup_v1(text, int) from public, anon;
grant execute on function public.rpc_register_backup_v1(text, int) to authenticated;
