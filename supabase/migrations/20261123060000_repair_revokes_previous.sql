-- A phone that moves household leaves the old one.

-- Adoption on re-enrolment is scoped to the enrolling family, so the same installation
-- pairing with a second household created a second device row while the first stayed
-- `active`. Two consequences, both real: the old family's portal kept listing a phone as
-- if it were still reporting, and that row still held a public key this server would
-- accept signed ingest from. Seen live on this host: one phone, two families, both rows
-- active.

-- Rebuilt from the *current* definition (20261123051000), not from the original, so the
-- pairing-code normalisation it added is not silently dropped — the first draft of this
-- migration did exactly that and broke 35_pairing_code_normalisation.

-- The fix is one statement inside the existing RPC rather than a trigger, because the
-- rule needs the enrolling user (for `revoked_by`) and the target family, and both exist
-- only in that call.

CREATE OR REPLACE FUNCTION public.rpc_enroll_device_v1(p_code text, p_nickname text, p_public_key_pem text, p_key_fingerprint text, p_install_id text DEFAULT NULL::text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'pg_temp'
AS $function$
declare
  v_user uuid;
  v_session public.enrollment_sessions;
  v_device uuid;
  v_family_name text;
  v_install text := nullif(btrim(coalesce(p_install_id, '')), '');
  v_nickname text := btrim(coalesce(p_nickname, ''));
begin
  v_user := public.ensure_user('Device');

  if p_code is null or length(btrim(p_code)) = 0 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'pairing code required';
  end if;
  if length(v_nickname) < 1 or length(v_nickname) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'nickname must be 1..60 characters';
  end if;
  -- The public key is what later lets the family verify policy envelopes, so a
  -- placeholder must not be acceptable here.
  if p_public_key_pem is null or length(p_public_key_pem) < 32
     or p_public_key_pem not like '-----BEGIN PUBLIC KEY-----%' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'public key must be a PEM SubjectPublicKeyInfo';
  end if;
  if p_key_fingerprint is null or length(p_key_fingerprint) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'key fingerprint required';
  end if;
  if v_install is not null and length(v_install) < 8 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'install id must be at least 8 characters';
  end if;

  select * into v_session
  from public.enrollment_sessions
  where code_hash = extensions.digest(public.normalise_pairing_code(p_code), 'sha256')
  for update;
  if not found then
    -- Unknown is PT404; a code that existed but can no longer be used is
    -- PT410 (next check). The distinction tells a caller only whether the code
    -- was ever real, which a 40-bit single-use code can afford to reveal.
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_session.consumed_at is not null or v_session.expires_at <= now() then
    raise exception using errcode = 'PT410', message = 'EXPIRED';
  end if;

  select f.name into v_family_name from public.families f where f.id = v_session.family_id;

  -- A phone belongs to one household at a time, and `devices.user_id` is unique, so the
  -- same installation enrolling again must *adopt* its row wherever that row currently
  -- is — not insert beside it, and not leave a copy behind. Adoption used to be scoped to
  -- the enrolling family, so a phone that moved household either failed with a unique
  -- violation (same account) or left the old family holding an active device whose key
  -- this server would still accept (different anonymous accounts). Reproduced live: one
  -- phone, two families, both rows active.
  if v_install is not null then
    select d.id into v_device
    from public.devices d
    where d.install_id = v_install
    for update;
  end if;

  if v_device is not null then
    update public.devices
       set user_id = v_user,
           family_id = v_session.family_id,
           nickname = v_nickname,
           public_key_pem = p_public_key_pem,
           key_fingerprint = p_key_fingerprint,
           enrollment_state = 'active',
           policy_state = 'none',
           revoked_at = null,
           revoked_by = null
     where id = v_device;

    update public.enrollment_sessions
       set consumed_at = now(), device_id = v_device
     where id = v_session.id;

    perform public.append_audit(
      v_session.family_id, 'device', v_user, 'REENROLL_DEVICE', 'device', v_device,
      jsonb_build_object('nickname', v_nickname, 'install_id', v_install));

    return jsonb_build_object(
      'device_id', v_device,
      'family_id', v_session.family_id,
      'family_name', v_family_name,
      'enrollment_state', 'active',
      'reused', true);
  end if;

  -- Only an *active* binding blocks a new one. Counting revoked rows made a phone that
  -- had legitimately moved household unable to enrol anywhere: the departure recorded a
  -- moment earlier read as a binding still in force.
  if exists (
    select 1 from public.devices
    where user_id = v_user and enrollment_state = 'active'
  ) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this account is already bound to a device';
  end if;

  insert into public.devices (
    family_id, user_id, nickname, public_key_pem, key_fingerprint,
    enrollment_state, policy_state, install_id
  ) values (
    v_session.family_id, v_user, v_nickname, p_public_key_pem, p_key_fingerprint,
    'active', 'none', v_install
  )
  returning id into v_device;

  update public.enrollment_sessions
     set consumed_at = now(), device_id = v_device
   where id = v_session.id;

  perform public.append_audit(
    v_session.family_id, 'device', v_user, 'ENROLL_DEVICE', 'device', v_device,
    jsonb_build_object('nickname', v_nickname, 'fingerprint', p_key_fingerprint));

  return jsonb_build_object(
    'device_id', v_device,
    'family_id', v_session.family_id,
    'family_name', v_family_name,
    'enrollment_state', 'active',
    'reused', false);
end;
$function$;

grant execute on function public.rpc_enroll_device_v1(text, text, text, text, text) to authenticated;
