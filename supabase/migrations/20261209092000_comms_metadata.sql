-- comms metadata — the fact that a call happened, never what was said.
--
-- Call logs, SMS and media sessions are the categories where a well-meaning product
-- becomes surveillance. This table is deliberately unable to hold the thing that would
-- make it one: it stores a salted HMAC of the peer (`peer_hash`, 64 hex characters), a
-- direction, a time and a duration. There is no column for a number, a body, a subject,
-- an attachment or an audio file, and the trigger below recursively removes any of those
-- that a future caller tries to smuggle in through `meta`.
--
-- Three keys open the door, and the server can check two of them for itself:
--
--   1. the family's policy opts in (`rules.collection.required` names `comms`, or
--      `rules.comms.enabled` is true);
--   2. the child's own consent for the `comms` category is enabled — the same
--      append-only `permission_consents` record that gates every other category;
--   3. the phone attests that the operating-system permission is held (`p_permission`).
--
-- (3) is an attestation, not a verification: the runtime permission is visible only to
-- the device. The server's part is to refuse to store rows from a phone that has not said
-- it holds the permission, and to say plainly in the RPC's reply what it checked. A
-- server that claimed to verify an OS dialog it cannot see would be lying to a parent.
--
-- Retention follows `usage_buckets` (90 days) rather than the 72-hour event window: these
-- rows are one line per call, not a stream, and are the only record that a call happened.

-- ---------------------------------------------------------------------------
-- The stripper
--
-- Recursive and unforgiving. Arrays are dropped whole because that is where a transcript
-- or a body lands; strings longer than 64 characters are dropped because a body hidden
-- under an innocent key is still a body; and a key naming any content-bearing word is
-- dropped at any depth.
-- ---------------------------------------------------------------------------
create or replace function public.comms_metadata_clean_meta(p_meta jsonb)
returns jsonb
language plpgsql
immutable
as $$
declare
  v_forbidden constant text :=
    '(^|[_-])(body|text|content|snippet|subject|transcript|audio|attachment|attachments|number|numbers|address|sender|recipient|phone|email|message|messages|thread|title)([_-]|$)';
  v_out jsonb := '{}'::jsonb;
  v_key text;
  v_val jsonb;
begin
  if p_meta is null or jsonb_typeof(p_meta) is distinct from 'object' then
    return '{}'::jsonb;
  end if;

  for v_key, v_val in select key, value from jsonb_each(p_meta) loop
    if v_key ~* v_forbidden then
      continue;
    end if;

    if jsonb_typeof(v_val) = 'object' then
      -- A nested object that held nothing but content is not a fact; keeping it as {}
      -- would make the row look like it recorded something.
      v_val := public.comms_metadata_clean_meta(v_val);
      if v_val <> '{}'::jsonb then
        v_out := v_out || jsonb_build_object(v_key, v_val);
      end if;
    elsif jsonb_typeof(v_val) = 'array' then
      continue;
    elsif jsonb_typeof(v_val) = 'string' then
      if length(v_val #>> '{}') > 64 then
        continue;
      end if;
      v_out := v_out || jsonb_build_object(v_key, v_val);
    elsif jsonb_typeof(v_val) = 'number' then
      -- Bounded like a duration or a count, never a timestamp-looking payload.
      if (v_val #>> '{}')::numeric between -1000000000 and 1000000000 then
        v_out := v_out || jsonb_build_object(v_key, v_val);
      end if;
    elsif jsonb_typeof(v_val) = 'boolean' then
      v_out := v_out || jsonb_build_object(v_key, v_val);
    end if;
  end loop;

  return v_out;
end;
$$;

comment on function public.comms_metadata_clean_meta(jsonb) is
  'Strips content-bearing keys, arrays and long strings at any depth. The only untrusted jsonb on the comms path goes through it.';

-- ---------------------------------------------------------------------------
-- The record
-- ---------------------------------------------------------------------------
create table if not exists public.comms_metadata (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  kind text not null check (kind in ('CALL_LIFECYCLE', 'SMS_METADATA', 'MEDIA_SESSION')),
  direction text not null default 'unknown'
    check (direction in ('incoming', 'outgoing', 'missed', 'unknown')),
  occurred_at timestamptz not null,
  duration_seconds integer check (duration_seconds between 0 and 86400),
  -- A salted HMAC-SHA256 of the peer, lowercase hex. Never a number, never a name.
  peer_hash text not null check (peer_hash ~ '^[0-9a-f]{64}$'),
  -- Which salt the phone hashed with, so a rotation is visible rather than silent. The
  -- server cannot check that the phone used it; recording the claim is the honest limit.
  peer_hash_key text not null default 'family-v1'
    check (peer_hash_key ~ '^[a-z0-9-]{1,32}$'),
  package_name text check (package_name is null or package_name ~ '^[A-Za-z0-9_.]{1,128}$'),
  meta jsonb not null default '{}'::jsonb,
  received_at timestamptz not null default now(),
  expires_at timestamptz not null default (now() + interval '90 days'),
  constraint comms_metadata_meta_bytes check (octet_length(meta::text) <= 512),
  constraint comms_metadata_key unique (device_id, kind, occurred_at, peer_hash)
);

comment on table public.comms_metadata is
  'Metadata-only call/SMS/media records: salted peer hash, direction, time, duration. No body, number, audio or attachment column exists.';

create index if not exists comms_metadata_device_time_idx
  on public.comms_metadata (device_id, occurred_at desc);
create index if not exists comms_metadata_expiry_idx
  on public.comms_metadata (expires_at);

alter table public.comms_metadata enable row level security;

drop policy if exists comms_metadata_read on public.comms_metadata;
create policy comms_metadata_read on public.comms_metadata
  for select to authenticated
  using (public.is_family_member(family_id));

revoke all on public.comms_metadata from anon, authenticated;
grant select on public.comms_metadata to authenticated;

-- ---------------------------------------------------------------------------
-- The gate that cannot be skipped
--
-- A trigger rather than a convention: the RPC is not the only possible writer (a future
-- function, a migration, an operator with psql), and the row that gets past this is the
-- one that matters. It normalises hex case and refuses anything that is not a hash.
-- ---------------------------------------------------------------------------
create or replace function public.comms_metadata_strip_bodies_v1()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if new.peer_hash is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'peer_hash is required';
  end if;

  -- Uppercase hex is still hex; a phone that used a different encoder should not lose
  -- its batch. Anything else is a number or a name wearing a hash's clothes.
  if new.peer_hash !~ '^[0-9a-f]{64}$' then
    if new.peer_hash ~* '^[0-9a-f]{64}$' then
      new.peer_hash := lower(new.peer_hash);
    else
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'peer_hash must be 64 hex characters — a salted HMAC, never a raw number';
    end if;
  end if;

  new.meta := public.comms_metadata_clean_meta(new.meta);

  if octet_length(new.meta::text) > 512 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'meta is at most 512 bytes';
  end if;

  if new.occurred_at > now() + interval '5 minutes' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'occurred_at cannot be in the future';
  end if;

  return new;
end;
$$;

drop trigger if exists trg_comms_metadata_strip_bodies_v1 on public.comms_metadata;
create trigger trg_comms_metadata_strip_bodies_v1
  before insert or update on public.comms_metadata
  for each row execute function public.comms_metadata_strip_bodies_v1();

-- A trigger function is not an API: closing it to clients keeps it out of the generated
-- client surface, where a caller could otherwise invoke a row-returning function with no
-- row to return.
revoke all on function public.comms_metadata_strip_bodies_v1() from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The phone reports a batch
-- ---------------------------------------------------------------------------
create or replace function public.rpc_report_comms_metadata_v1(
  p_rows jsonb,
  p_permission text default 'unavailable'
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_policy jsonb;
  v_required jsonb;
  v_consent boolean;
  v_row jsonb;
  v_kind text;
  v_direction text;
  v_occurred timestamptz;
  v_duration integer;
  v_peer text;
  v_key text;
  v_package text;
  v_meta jsonb;
  v_count int;
  v_accepted int := 0;
  v_duplicate int := 0;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_rows) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'rows must be an array';
  end if;

  v_count := jsonb_array_length(p_rows);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'duplicate', 0);
  end if;
  if v_count > 50 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 50 comms rows per batch';
  end if;

  select d.family_id into v_family from public.devices d where d.id = v_device;

  -- Key 1: the family's policy. Read from the device's latest revision, the same row the
  -- phone applies, so "the parent allowed it" means the same thing on both sides.
  select pr.body into v_policy
  from public.policy_revisions pr
  where pr.device_id = v_device
  order by pr.revision desc
  limit 1;

  if v_policy is null then
    raise exception using errcode = 'PT409', message = 'POLICY_REQUIRED',
      detail = 'no policy has been published for this phone';
  end if;

  v_required := coalesce(v_policy #> '{rules,collection,required}', '[]'::jsonb);
  if not (
    coalesce((v_policy #>> '{rules,comms,enabled}')::boolean, false)
    or v_required ? 'comms'
  ) then
    raise exception using errcode = 'PT403', message = 'POLICY_DENIES_CATEGORY',
      detail = 'the published policy does not collect comms metadata';
  end if;

  -- Key 2: the child's consent, as the newest record for the category — consent is
  -- enable-only in this product, so the newest row is the current answer.
  select c.enabled into v_consent
  from public.permission_consents c
  where c.device_id = v_device
    and c.category = 'comms'
  order by c.created_at desc
  limit 1;

  if v_consent is distinct from true then
    raise exception using errcode = 'PT409', message = 'CONSENT_REQUIRED',
      detail = 'the child has not consented to comms metadata';
  end if;

  -- Key 3: the phone's attestation that the OS permission is held.
  if coalesce(p_permission, '') <> 'granted' then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED',
      detail = format('the phone reports the runtime permission as %s', coalesce(nullif(p_permission, ''), 'unknown'));
  end if;

  for v_row in select value from jsonb_array_elements(p_rows) loop
    if jsonb_typeof(v_row) is distinct from 'object' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'each row must be an object';
    end if;

    v_kind := v_row ->> 'kind';
    if v_kind is null or v_kind not in ('CALL_LIFECYCLE', 'SMS_METADATA', 'MEDIA_SESSION') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s is not a comms kind', coalesce(v_kind, 'null'));
    end if;

    v_direction := coalesce(nullif(v_row ->> 'direction', ''), 'unknown');
    if v_direction not in ('incoming', 'outgoing', 'missed', 'unknown') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('%s is not a direction', v_direction);
    end if;

    begin
      v_occurred := (v_row ->> 'occurred_at')::timestamptz;
    exception when others then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'occurred_at must be an ISO timestamp';
    end;

    if v_occurred is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'occurred_at is required';
    end if;
    if v_occurred > now() + interval '5 minutes' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'occurred_at cannot be in the future';
    end if;
    if v_occurred < now() - interval '30 days' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'occurred_at is older than the 30-day backfill window';
    end if;

    v_duration := nullif(v_row ->> 'duration_seconds', '')::int;
    if v_duration is not null and (v_duration < 0 or v_duration > 86400) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'duration_seconds is a length of time in seconds, 0..86400';
    end if;

    v_peer := lower(coalesce(v_row ->> 'peer_hash', ''));
    if v_peer !~ '^[0-9a-f]{64}$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'peer_hash must be 64 hex characters';
    end if;

    v_key := coalesce(nullif(v_row ->> 'peer_hash_key', ''), 'family-v1');
    if v_key !~ '^[a-z0-9-]{1,32}$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'peer_hash_key must be a short lowercase label';
    end if;

    v_package := nullif(v_row ->> 'package_name', '');
    if v_package is not null and v_package !~ '^[A-Za-z0-9_.]{1,128}$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'package_name must be a package name';
    end if;
    if v_kind = 'MEDIA_SESSION' and v_package is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a media session names the app it played in';
    end if;

    v_meta := coalesce(v_row -> 'meta', '{}'::jsonb);
    if jsonb_typeof(v_meta) is distinct from 'object' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'meta must be an object';
    end if;

    insert into public.comms_metadata (
      family_id, device_id, kind, direction, occurred_at, duration_seconds,
      peer_hash, peer_hash_key, package_name, meta, expires_at)
    values (
      v_family, v_device, v_kind, v_direction, v_occurred, v_duration,
      v_peer, v_key, v_package, v_meta, now() + interval '90 days')
    on conflict (device_id, kind, occurred_at, peer_hash) do nothing;

    if found then
      v_accepted := v_accepted + 1;
    else
      v_duplicate := v_duplicate + 1;
    end if;
  end loop;

  return jsonb_build_object('accepted', v_accepted, 'duplicate', v_duplicate);
end;
$$;

revoke all on function public.rpc_report_comms_metadata_v1(jsonb, text) from public, anon;
grant execute on function public.rpc_report_comms_metadata_v1(jsonb, text) to authenticated;
