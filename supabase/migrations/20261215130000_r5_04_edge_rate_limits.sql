-- r5_04_edge_rate_limits — Postgres RPC rate limits for the signing edge functions (R5-04).
--
-- `sign-policy` is the one function that performs bounded-but-worth-a-limit work on a parent's
-- session: reading the signing context on every seal/publish/unenroll request, and recording a
-- destructive action's co-signature. The edge function refuses oversized bodies, compares
-- secrets in constant time and sanitises its errors; this is the piece an edge function cannot
-- do itself, because several isolates ask the same database and only the database counts.
--
-- One row per (bucket, window) in `rpc_rate_limits`, touched only by the security-definer
-- helper. The bucket names who and which surface, the window is a fixed-sized slot of epoch
-- seconds, and crossing the limit is PT429 RATE_LIMITED so `contract.js` maps it to 429.

create table if not exists public.rpc_rate_limits (
  bucket text not null,
  window_start bigint not null,
  hits int not null check (hits >= 0),
  primary key (bucket, window_start)
);

comment on table public.rpc_rate_limits is
  'Per-bucket fixed-window counters for signing RPCs (R5-04). No API role reads or writes it; pd_rpc_throttle is the only door.';

alter table public.rpc_rate_limits enable row level security;
revoke all on table public.rpc_rate_limits from public, anon, authenticated;

create or replace function public.pd_rpc_throttle(
  p_bucket text,
  p_limit int,
  p_window_seconds int
)
returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_window bigint;
  v_hits int;
begin
  if p_bucket is null or length(p_bucket) = 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a throttle bucket is required';
  end if;
  if p_limit < 1 or p_window_seconds < 1 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a throttle limit and window must be positive';
  end if;

  v_window := floor(extract(epoch from clock_timestamp()))::bigint / p_window_seconds;

  insert into public.rpc_rate_limits (bucket, window_start, hits)
  values (p_bucket, v_window, 1)
  on conflict (bucket, window_start)
    do update set hits = public.rpc_rate_limits.hits + 1
  returning hits into v_hits;

  if v_hits > p_limit then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format('too many requests in this window (%s per %s seconds)', p_limit, p_window_seconds);
  end if;

  -- Housekeeping for windows long past: a request's own bucket only, so the delete cannot
  -- contend across unrelated callers. A day of five-minute windows is 288 rows.
  delete from public.rpc_rate_limits r
   where r.bucket = p_bucket
     and r.window_start < v_window - 288;
end;
$$;

revoke all on function public.pd_rpc_throttle(text, int, int) from public, anon, authenticated;

-- Rebuilt from the newest definition (`20261211083000_w12_02b_parent_keys_cosign`), unchanged
-- except for becoming volatile (it now writes a counter) and taking the throttle. Every seal
-- and publish request reaches this context read, so it is the choke point that does not
-- depend on which operation the caller names.
create or replace function public.rpc_signing_context_v1(p_device uuid)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_revision integer;
  v_key text;
  v_latched boolean;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  perform public.pd_rpc_throttle(
    'signing_context:' || coalesce(auth.uid()::text, 'unknown'),
    240,
    300);

  select coalesce((select p.current_revision from public.policies p where p.device_id = p_device), 0)
    into v_revision;
  select k.key_id into v_key from public.signing_keys k where k.status = 'active' limit 1;
  v_latched := public.pd_custody_enforced(v_family);

  return jsonb_build_object(
    'family_id', v_family,
    'signing_key_id', v_key,
    'current_revision', v_revision,
    'envelope_v2', exists (
      select 1 from public.device_capabilities c
       where c.device_id = p_device
         and c.capability = 'envelope_v2'
         and c.state = 'granted'
    ),
    'split_custody_latched', v_latched,
    'required_parent_key_ids',
      case when v_latched then to_jsonb(public.pd_active_parent_key_ids(v_family))
           else '[]'::jsonb end
  );
end;
$$;

revoke all on function public.rpc_signing_context_v1(uuid) from public, anon;
grant execute on function public.rpc_signing_context_v1(uuid) to authenticated;

-- Destructive-action co-sign records are rare and deliberate; sixty in five minutes is far
-- above a household's real use and far below a script's.
create or replace function public.rpc_record_action_cosignature_v1(
  p_challenge uuid,
  p_parent_key_id text,
  p_scheme text,
  p_signature_b64 text,
  p_authenticator_data_b64url text default null,
  p_client_data_json_b64url text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_row public.family_action_challenges;
  v_latched boolean;
begin
  perform public.pd_rpc_throttle('cosign_action:' || v_user::text, 60, 300);

  select * into v_row from public.family_action_challenges c
   where c.id = p_challenge
   for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if not public.is_family_member(v_row.family_id) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_row.consumed_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'that action has already been taken';
  end if;
  if v_row.expires_at <= clock_timestamp() then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'that challenge has expired';
  end if;
  if v_row.cosigned_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'that action is already co-signed';
  end if;

  v_latched := public.pd_custody_enforced(v_row.family_id);
  if not v_latched then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this household is not in split custody';
  end if;
  if v_row.requested_by = v_user then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'the second signature has to come from the other parent';
  end if;
  if not exists (select 1 from public.family_parent_keys k
                  where k.family_id = v_row.family_id
                    and k.user_id = v_user
                    and k.key_fingerprint = p_parent_key_id
                    and k.status = 'active'
                    and k.scheme = p_scheme) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this key is not an active custody key of the household';
  end if;
  if p_signature_b64 is null
     or length(p_signature_b64) not between 16 and 4096
     or p_signature_b64 !~ '^[A-Za-z0-9_+/=-]+$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a co-signature is required';
  end if;

  update public.family_action_challenges
     set cosigned_by = v_user,
         cosigned_at = clock_timestamp(),
         cosignature = jsonb_build_object(
           'parent_key_id', p_parent_key_id,
           'scheme', p_scheme,
           'signature_b64', p_signature_b64,
           'authenticator_data_b64url', p_authenticator_data_b64url,
           'client_data_json_b64url', p_client_data_json_b64url,
           'challenge_b64url', public.pd_challenge_for(v_row.canonical))
   where id = v_row.id;

  perform public.append_audit(
    v_row.family_id, 'user', v_user, 'PARENT_COSIGNED_ACTION', 'family', v_row.family_id,
    jsonb_build_object('action', v_row.action, 'challenge', v_row.id,
                       'parent_key_id', p_parent_key_id, 'scheme', p_scheme));

  return jsonb_build_object('challenge_id', v_row.id, 'cosigned_by', v_user,
                            'action', v_row.action);
end;
$$;

revoke all on function public.rpc_record_action_cosignature_v1(uuid, text, text, text, text, text)
  from public, anon;
grant execute on function public.rpc_record_action_cosignature_v1(uuid, text, text, text, text, text)
  to authenticated;
