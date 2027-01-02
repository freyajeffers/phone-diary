-- w12_02b_prepared_canonical_cosign — bind v2 co-signatures to the exact bytes
-- the parent signed, without changing the legacy payload-sha256 path.
--
-- `rpc_prepare_unenroll_v1` returns PostgreSQL-rendered canonical text. The v2
-- envelope normalizes its timestamp, so the exact text must travel in
-- authorization.prepared_canonical and be hashed here rather than reconstructed
-- from the envelope.

create or replace function public.pd_command_requires_cosign()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_latched boolean;
  v_cosign jsonb;
  v_challenge_hex text;
  v_prepared_canonical text;
  v_prepared jsonb;
  v_prepared_policy_revision integer;
  v_device_key_fingerprint text;
  v_policy_revision integer;
begin
  if new.kind not in ('unenroll_device_owner', 'UNENROLL_DEVICE_OWNER', 'reset_device') then
    return new;
  end if;

  v_latched := public.pd_custody_enforced(new.family_id);
  if not v_latched then
    return new;
  end if;

  -- A reset has no signed authorization to bind a signature to — the command's payload is
  -- empty in the product — so its co-signature normally names a *prepared action*:
  -- `rpc_prepare_destructive_action_v1('reset_device', device)` writes the canonical, the
  -- parent signs it, and this trigger consumes the row. Without this arm a latched household
  -- could never reset a phone, and a reset is the recovery path for a lost or compromised
  -- handset. A payload that carries its own bound co-signature is still accepted below, and
  -- is checked there, so the digest comparison stays the one definition of "for this
  -- command".
  if new.kind = 'reset_device' and (new.payload -> 'parent_cosignature') is null then
    if public.pd_take_action_challenge(
         new.family_id, 'reset_device',
         encode(extensions.digest(new.device_id::text, 'sha256'), 'hex')) is not null then
      return new;
    end if;
    raise exception using errcode = 'PT403', message = 'PARENT_COSIGNATURE_REQUIRED',
      detail = 'this household is in split custody: co-sign the reset with a parent key first';
  end if;

  v_cosign := new.payload -> 'parent_cosignature';
  if v_cosign is null or jsonb_typeof(v_cosign) <> 'object' then
    raise exception using errcode = 'PT403', message = 'PARENT_COSIGNATURE_REQUIRED',
      detail = 'this household is in split custody: both parents must sign this command';
  end if;

  -- The co-signature must name an active key of this household.
  if not exists (select 1 from public.family_parent_keys k
                  where k.family_id = new.family_id
                    and k.key_fingerprint = coalesce(v_cosign ->> 'parent_key_id', '')
                    and k.scheme = coalesce(v_cosign ->> 'scheme', '')
                    and k.status = 'active') then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'that is not an active custody key of this household';
  end if;

  -- v2 unenrollment carries the exact PostgreSQL canonical text that was co-signed. It is
  -- authoritative for the digest; do not fall back to payload.sha256 when this field is
  -- present. The semantic fields are checked against the command and its live device/policy
  -- state as well, so a valid signature cannot be replayed for another target or revision.
  v_prepared_canonical := new.payload -> 'authorization' ->> 'prepared_canonical';
  if v_prepared_canonical is not null then
    begin
      v_prepared := v_prepared_canonical::jsonb;
      if jsonb_typeof(v_prepared) <> 'object' then
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = 'prepared authorization is not an object';
      end if;
      v_prepared_policy_revision := (v_prepared ->> 'policy_revision')::integer;
    exception when others then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'prepared authorization is invalid';
    end;

    select d.key_fingerprint
      into v_device_key_fingerprint
      from public.devices d
     where d.id = new.device_id;

    select pr.revision
      into v_policy_revision
      from public.policy_revisions pr
     where pr.device_id = new.device_id
     order by pr.revision desc
     limit 1;

    if (v_prepared ->> 'command_id') is distinct from new.id::text
       or (v_prepared ->> 'device_id') is distinct from new.device_id::text
       or (v_prepared ->> 'kind') is distinct from new.kind
       or (v_prepared ->> 'device_key_fingerprint') is null
       or (v_prepared ->> 'device_key_fingerprint') is distinct from v_device_key_fingerprint
       or v_prepared_policy_revision is null
       or v_policy_revision is null
       or v_prepared_policy_revision is distinct from v_policy_revision then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'prepared authorization is not bound to this command';
    end if;

    v_challenge_hex := encode(public.pd_b64url_bytes(v_cosign ->> 'challenge_b64url'), 'hex');
    if v_challenge_hex is null
       or v_challenge_hex <> encode(extensions.digest(v_prepared_canonical, 'sha256'), 'hex') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'the co-signature was made for a different command';
    end if;
  else
    -- Legacy v1 path: preserve the existing challenge-versus-payload.sha256 check exactly.
    v_challenge_hex := encode(public.pd_b64url_bytes(v_cosign ->> 'challenge_b64url'), 'hex');
    if v_challenge_hex is null or v_challenge_hex <> coalesce(new.payload ->> 'sha256', '') then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'the co-signature was made for a different command';
    end if;
  end if;

  return new;
end;
$$;

drop trigger if exists commands_require_cosign on public.commands;
create trigger commands_require_cosign
  before insert on public.commands
  for each row execute function public.pd_command_requires_cosign();

alter table public.commands enable always trigger commands_require_cosign;
