-- The offline policy bundle carries what the phone needs to verify a v2 policy.
--
-- `rpc_sneakernet_policy_v1` was written before the v2 envelope cutover: it returned the
-- signature out of `envelope`, but not `envelope_version` or `signed_payload`. After the
-- cutover the signing function emits v2 only, whose signature covers the tagged bytes in
-- `signed_payload` rather than the body -- so a bundle built from this function carried a
-- signature the phone could not check, and the one path built for an air-gapped phone
-- could never apply a current policy. The same two fields `rpc_fetch_policy_v1` returns are
-- added here, unchanged in shape, and the function stays body::text for `canonical`
-- (re-serialising it in JavaScript would break verification for reasons nobody could see).
--
-- A row written before the cutover has envelope_version = 1 and a null signed_payload, which
-- is exactly the pair the phone's retired-v1 allowance on this path exists for.

create or replace function public.rpc_sneakernet_policy_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  r record;
begin
  if (select auth.uid()) is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null or not public.is_family_member(v_family) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select pr.revision, pr.body::text as canonical, pr.body_sha256,
         pr.signing_key_id, sk.public_key_pem, pr.envelope,
         pr.envelope_version, pr.signed_payload
    into r
  from public.policy_revisions pr
  left join public.signing_keys sk on sk.key_id = pr.signing_key_id
  where pr.device_id = p_device
  order by pr.revision desc
  limit 1;

  if not found then
    return jsonb_build_object('revision', 0);
  end if;

  return jsonb_build_object(
    'revision', r.revision,
    'canonical', r.canonical,
    'sha256', r.body_sha256,
    'key_id', r.signing_key_id,
    'signing_key', r.public_key_pem,
    'signature', r.envelope ->> 'signature',
    -- v2: which shape the signature is in, and the exact bytes it covers. A v1 phone
    -- ignores both; a v2 phone refuses a missing signed_payload rather than guessing.
    'envelope_version', r.envelope_version,
    'signed_payload', r.signed_payload
  );
end;
$$;

comment on function public.rpc_sneakernet_policy_v1(uuid) is
  'The latest signed policy for one device, as the exact bytes a phone verifies (body::text plus the v2 signed payload) — the source of a sneakernet policy bundle.';
