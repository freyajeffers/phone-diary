-- A recovery pairing reuses the existing device row.  The enrollment RPC updates
-- the key and currently resets policy_state to `none`, which makes a phone lose
-- its active policy even though it never left the family.  Preserve the prior
-- state only for this narrow same-install, same-family key replacement; a move
-- to another family still starts unconfigured.
create or replace function public.pd_preserve_same_family_reenrollment_policy()
returns trigger
language plpgsql
set search_path = public, pg_temp
as $function$
begin
  if old.install_id is not null
     and new.install_id = old.install_id
     and new.family_id = old.family_id
     and old.enrollment_state = 'active'
     and new.enrollment_state = 'active'
     and old.policy_state <> 'none'
     and new.policy_state = 'none' then
    new.policy_state := old.policy_state;
  end if;
  return new;
end;
$function$;

drop trigger if exists devices_preserve_reenrollment_policy on public.devices;
create trigger devices_preserve_reenrollment_policy
  before update on public.devices
  for each row
  execute function public.pd_preserve_same_family_reenrollment_policy();

revoke all on function public.pd_preserve_same_family_reenrollment_policy() from public, anon, authenticated;