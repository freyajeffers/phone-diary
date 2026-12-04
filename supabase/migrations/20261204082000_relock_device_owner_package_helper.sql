-- Keep the installed-package validator private to security-definer policy validation.
-- The contract migration recreated the function after the original privilege lock;
-- reapply the lock as a forward migration without rewriting migration history.
begin;

revoke all on function public.policy_device_owner_package_issues(uuid, jsonb)
  from public, anon, authenticated;

commit;
