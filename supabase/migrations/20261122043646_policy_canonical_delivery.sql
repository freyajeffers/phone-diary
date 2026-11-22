-- policy_canonical_delivery — give the device the bytes it must verify
--
-- The fetch RPC returned `sha256` and a signature but not the canonical text,
-- so a device could not actually verify anything: it had a signature and no
-- message. That made §19.3 ("the device verifies the envelope") unimplementable
-- as written, and the device was implicitly trusting the server.
--
-- The fix is to ship the exact text that was hashed at publish time.
-- `body::text` is the same deterministic form used by `digest(p_body::text)` in
-- rpc_publish_policy_v1, so what arrives is byte-identical to what was signed.
-- The pinned public key travels with it; the device still decides for itself by
-- verifying, and still refuses a key id it has not pinned.

create or replace function public.rpc_fetch_policy_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  r record;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select pr.revision, pr.envelope, pr.body_sha256, pr.body,
         pr.signing_key_id, sk.public_key_pem
    into r
  from public.policy_revisions pr
  left join public.signing_keys sk on sk.key_id = pr.signing_key_id
  where pr.device_id = v_device
  order by pr.revision desc
  limit 1;

  if not found then
    return jsonb_build_object('revision', 0, 'envelope', null);
  end if;

  return jsonb_build_object(
    'revision', r.revision,
    -- the message, so a signature can be checked instead of believed
    'canonical', r.body::text,
    'sha256', r.body_sha256,
    'key_id', r.signing_key_id,
    'signing_key', r.public_key_pem,
    'envelope', r.envelope
  );
end;
$$;

revoke all on function public.rpc_fetch_policy_v1() from public, anon;
grant execute on function public.rpc_fetch_policy_v1() to authenticated;
