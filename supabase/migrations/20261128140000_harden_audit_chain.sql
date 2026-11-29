-- 20261128140000 — harden audit-chain mutation, verification, and request metadata
--
-- The audit entry hash deliberately retains the historical payload formula. Request
-- metadata is provenance, not part of the chain payload, so this migration does not
-- invalidate entries written by earlier migrations.

-- Append-only means both kinds of row mutation are forbidden.
drop trigger if exists audit_log_append_only on public.audit_log;

create trigger audit_log_append_only
  before update or delete on public.audit_log
  for each row execute function public.deny_update();

-- Keep the existing seven-argument API stable while recording ingress metadata.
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
  v_headers jsonb := '{}'::jsonb;
  v_request_id text;
  v_ip text;
  v_ip_hash bytea;
begin
  -- PostgREST/Supabase supplies request.headers as JSON. A malformed or absent
  -- setting must not make a server-side audit append fail closed.
  begin
    v_headers := coalesce(
      nullif(current_setting('request.headers', true), '')::jsonb,
      '{}'::jsonb
    );
  exception when others then
    v_headers := '{}'::jsonb;
  end;

  v_request_id := left(coalesce(
    nullif(trim(v_headers ->> 'x-request-id'), ''),
    nullif(trim(v_headers ->> 'cf-ray'), '')
  ), 255);

  -- Prefer the ingress-provided client address. For a forwarded list, retain
  -- only the first address before hashing; the raw value is never persisted.
  v_ip := split_part(coalesce(
    nullif(trim(v_headers ->> 'cf-connecting-ip'), ''),
    nullif(trim(v_headers ->> 'x-real-ip'), ''),
    nullif(trim(v_headers ->> 'x-forwarded-for'), '')
  ), ',', 1);
  v_ip := nullif(trim(v_ip), '');
  if v_ip is not null then
    v_ip_hash := extensions.digest(v_ip, 'sha256');
  end if;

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

  -- Do not add request metadata to this payload: historical entries must remain
  -- verifiable with the original chain formula.
  v_payload := v_prev || '|' || p_action || '|' || coalesce(p_actor::text, '')
            || '|' || coalesce(p_target::text, '') || '|' || p_detail::text
            || '|' || v_created::text;
  v_hash := encode(extensions.digest(v_payload, 'sha256'), 'hex');

  insert into public.audit_log (
    family_id, actor_type, actor_id, action, target_type, target_id,
    request_id, ip_hash, detail, prev_hash, entry_hash, created_at
  ) values (
    p_family, p_actor_type, p_actor, p_action, p_target_type, p_target,
    v_request_id, v_ip_hash, p_detail, v_prev, v_hash, v_created
  );

  update public.family_chain
     set seq = v_seq + 1, head_hash = v_hash, updated_at = clock_timestamp()
   where family_id = p_family;

  return v_hash;
end;
$$;

-- Only family owners and parents may inspect the chain through an authenticated
-- API request. Internal postgres/service-role verification remains available for
-- maintenance and tests that do not carry an authenticated JWT role.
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
  if current_setting('role', true) = 'authenticated' then
    perform public.require_family_role(p_family, array['owner', 'parent']);
  end if;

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

create or replace function public.verify_device_chain(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  r record;
  v_family uuid;
  v_prev text := null;
  v_broken int := 0;
  v_entries int := 0;
begin
  select family_id into v_family
  from public.devices
  where id = p_device;

  if current_setting('role', true) = 'authenticated' then
    perform public.require_family_role(v_family, array['owner', 'parent']);
  end if;

  for r in
    select event_id, prev_hash, entry_hash
    from public.device_events
    where device_id = p_device
    order by received_at, event_id
  loop
    if v_prev is not null and r.prev_hash <> v_prev then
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

revoke all on function public.verify_device_chain(uuid) from public, anon;
grant execute on function public.verify_device_chain(uuid) to authenticated;
