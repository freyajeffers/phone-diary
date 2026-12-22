-- Read-only lookups for the recovery runbook, docs/14-incident-runbooks.md RB-07.
--
--   docker exec -i supabase_db_phone-diary psql -U postgres \
--     -v family=<family_id> -v device=<device_id> -v install_id=<install_id> \
--     -f - < docs/ops/recovery-ops.sql
--
-- Every statement only selects; nothing here writes. The three variables are
-- required (psql stops with "variable ... is not set" rather than querying a
-- placeholder), and install_id may be any id seen in a refusal's audit detail.

-- 1. Every recovery code ever issued for a device, newest first, with its state.
select a.id as recovery_id,
       a.created_at,
       a.expires_at,
       round(extract(epoch from (a.expires_at - now())))::int as seconds_remaining,
       a.consumed_at,
       a.revoked_at,
       a.revoked_reason,
       a.superseded_by,
       a.reused_count,
       case
         when a.consumed_at is not null then 'consumed'
         when a.revoked_at is not null then 'revoked:' || coalesce(a.revoked_reason, '?')
         when a.expires_at <= now() then 'expired (not yet retired)'
         else 'live'
       end as state
  from public.device_recovery_authorizations a
 where a.device_id = :'device'
 order by a.created_at desc;

-- 2. The recovery half of the family's audit chain, newest first.
--    RECOVER_DEVICE_REJECTED carries the reason the phone was refused.
select x.created_at, x.action, x.actor_type, x.target_id,
       x.detail ->> 'recovery_id' as recovery_id,
       x.detail ->> 'reason'      as reason,
       x.detail ->> 'install_id'  as install_id
  from public.audit_log x
 where x.family_id = :'family'
   and x.action in ('CREATE_DEVICE_RECOVERY_CODE', 'REUSE_DEVICE_RECOVERY_CODE',
                    'REVOKE_DEVICE_RECOVERY_CODE', 'RECOVER_DEVICE',
                    'RECOVER_DEVICE_REJECTED')
 order by x.created_at desc
 limit 100;

-- 3. Is the chain itself intact? {entries, broken}; broken must be 0.
select public.verify_audit_chain(:'family');

-- 4. Which device row holds an install id, and in which family. This is the query
--    behind a CROSS_FAMILY_INSTALL_ID or AMBIGUOUS_INSTALL_ID refusal.
select d.id as device_id, d.family_id, d.nickname, d.model, d.enrollment_state,
       d.user_id is not null as has_session_owner
  from public.devices d
 where d.install_id = :'install_id';
