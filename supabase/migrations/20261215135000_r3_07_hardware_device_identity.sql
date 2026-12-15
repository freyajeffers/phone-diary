-- R3-07: hardware-held ECDSA P-256 device identities.
-- Existing Ed25519 rows remain valid and are explicitly marked legacy.
begin;

alter table public.devices
  add column if not exists device_key_algorithm text not null default 'Ed25519';
alter table public.devices
  drop constraint if exists devices_device_key_algorithm_check;
alter table public.devices
  add constraint devices_device_key_algorithm_check
  check (device_key_algorithm in ('Ed25519', 'ECDSA-P256'));

alter table public.device_sync_proofs
  add column if not exists proof_algorithm text;
alter table public.device_sync_proofs
  drop constraint if exists device_sync_proofs_proof_algorithm_check;
alter table public.device_sync_proofs
  add constraint device_sync_proofs_proof_algorithm_check
  check (proof_algorithm is null or proof_algorithm in ('Ed25519', 'ECDSA-P256'));

create or replace function public.pd_r3_07_key_algorithm()
returns trigger language plpgsql security definer set search_path = public, pg_temp
as $$
declare
  v_der bytea;
begin
  -- SubjectPublicKeyInfo is parsed and classified by its secp256r1 named-curve OID.
  -- This is classification only; cryptographic verification remains in the offline
  -- verifier, which validates the complete SPKI and signature.
  begin
    v_der := decode(regexp_replace(coalesce(new.public_key_pem, ''), '[^A-Za-z0-9+/=]', '', 'g'), 'base64');
  exception when others then
    v_der := null;
  end;
  if v_der is not null and position(decode('06082a8648ce3d030107', 'hex') in v_der) > 0 then
    new.device_key_algorithm := 'ECDSA-P256';
  else
    new.device_key_algorithm := 'Ed25519';
  end if;
  return new;
end;
$$;
revoke all on function public.pd_r3_07_key_algorithm() from public, anon, authenticated;
drop trigger if exists devices_r3_07_key_algorithm on public.devices;
create trigger devices_r3_07_key_algorithm
  before insert or update of public_key_pem on public.devices
  for each row execute function public.pd_r3_07_key_algorithm();

create or replace function public.pd_r3_07_proof_algorithm()
returns trigger language plpgsql security definer set search_path = public, pg_temp
as $$
begin
  select d.device_key_algorithm into new.proof_algorithm
    from public.devices d where d.id = new.device_id;
  return new;
end;
$$;
revoke all on function public.pd_r3_07_proof_algorithm() from public, anon, authenticated;
drop trigger if exists device_sync_proofs_r3_07_algorithm on public.device_sync_proofs;
create trigger device_sync_proofs_r3_07_algorithm
  before insert on public.device_sync_proofs
  for each row execute function public.pd_r3_07_proof_algorithm();

comment on column public.devices.device_key_algorithm is
  'ECDSA-P256 for API-33+ Keystore-held identities; Ed25519 is the dual-accept legacy window.';
comment on column public.device_sync_proofs.proof_algorithm is
  'Algorithm bound to the registered device key when the proof was accepted.';

commit;
