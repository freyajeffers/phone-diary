-- lock_device_owner_package_helper — keep inventory validation behind the
-- family-authorized policy validator. Direct calls let an authenticated client
-- probe another device's installed package inventory.

revoke all on function public.policy_device_owner_package_issues(uuid, jsonb)
  from public, anon, authenticated;
