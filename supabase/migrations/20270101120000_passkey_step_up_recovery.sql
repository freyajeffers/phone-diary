-- Passkey step-up recovery: time-bounded, single-use `enrol_passkey` authorization
-- in `family_authorizations`, plus account-scoped read/consume RPCs.
--
-- Why this exists:
--   Once a household latches into split custody, enrolling a new passkey requires a fresh
--   WebAuthn assertion from an existing passkey (not a mailbox magic link). If a parent
--   has zero passkeys or loses all of them, mailbox fallback would defeat split custody;
--   instead, active household custody keys (`family_parent_keys`, including offline
--   Ed25519 recovery key cards) co-sign a single-use, user-scoped `enrol_passkey`
--   authorization via `rpc_authorize_family_action_v1`.
--
--   * `rpc_account_custody_v1()` also reports `passkey_recovery_authorized` so the portal
--     checks both the latch and any approved recovery authorization in one round-trip
--     without consuming it on GET or /options.
--   * `rpc_has_passkey_recovery_v1()` answers the same read-only question on its own.
--   * `rpc_consume_passkey_recovery_v1()` atomically locks (`FOR UPDATE`) and consumes
--     exactly one approved, unexpired `enrol_passkey` authorization for `ensure_user()`
--     upon successful WebAuthn registration verification.

begin;

-- ---------------------------------------------------------------------------
-- 1. Extend family_authorizations_action_check with 'enrol_passkey'
-- ---------------------------------------------------------------------------
do $$
declare
  v_def text;
begin
  select pg_get_constraintdef(c.oid) into v_def
  from pg_constraint c
  where c.conrelid = 'public.family_authorizations'::regclass
    and c.conname = 'family_authorizations_action_check';

  if v_def is null then
    raise exception 'family_authorizations has no action check';
  end if;

  if strpos(v_def, 'enrol_passkey') = 0 then
    alter table public.family_authorizations drop constraint family_authorizations_action_check;
    alter table public.family_authorizations
      add constraint family_authorizations_action_check
      check (action in (
        'add_parent', 'remove_parent', 'demote_parent',
        'claim_same_email', 'device_key_swap', 'device_transfer',
        'unenroll', 'rotate_breakglass_seed',
        'revoke_device', 'set_home', 'clear_home', 'set_retention',
        'delete_child_entity', 'merge_child_entities',
        'enrol_passkey'));
  end if;
end
$$;

-- ---------------------------------------------------------------------------
-- 2. Rebuild rpc_authorize_family_action_v1 to accept 'enrol_passkey'
-- ---------------------------------------------------------------------------
do $$
declare
  v_source text;
  v_def text;
  v_list text;
begin
  select pg_get_functiondef(p.oid) into v_source
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and p.proname = 'rpc_authorize_family_action_v1'
  order by p.oid desc
  limit 1;

  if v_source is null then
    raise exception 'rpc_authorize_family_action_v1 is missing';
  end if;

  select pg_get_constraintdef(c.oid) into v_def
  from pg_constraint c
  where c.conrelid = 'public.family_authorizations'::regclass
    and c.conname = 'family_authorizations_action_check';

  select string_agg(quote_literal(m[1]), ', ' order by m[1])
    into v_list
  from regexp_matches(v_def, '''([a-z_]+)''', 'g') as m;

  if v_list is null then
    raise exception 'family_authorizations_action_check listed no actions';
  end if;

  if strpos(v_source, 'enrol_passkey') > 0 then
    return;
  end if;
  if v_source !~ 'p_action not in \([^)]*\)' then
    raise exception 'the action list of rpc_authorize_family_action_v1 no longer matches';
  end if;

  v_source := regexp_replace(
    v_source,
    'p_action not in \([^)]*\)',
    'p_action not in (' || v_list || ')');

  execute v_source;
end
$$;

-- ---------------------------------------------------------------------------
-- 3. Read-only check: does the signed-in user have an approved enrol_passkey?
-- ---------------------------------------------------------------------------
create or replace function public.rpc_has_passkey_recovery_v1()
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_user uuid := public.ensure_user();
  v_expires_at timestamptz;
begin
  select a.expires_at
    into v_expires_at
    from public.family_authorizations a
   where a.action = 'enrol_passkey'
     and a.target_user = v_user
     and a.state = 'approved'
     and a.expires_at > now()
     and public.is_family_member(a.family_id)
   order by a.approved_at asc nulls last, a.created_at asc
   limit 1;

  return jsonb_build_object(
    'authorized', v_expires_at is not null,
    'expires_at', v_expires_at
  );
end;
$function$;

revoke all on function public.rpc_has_passkey_recovery_v1() from public, anon;
grant execute on function public.rpc_has_passkey_recovery_v1() to authenticated;

comment on function public.rpc_has_passkey_recovery_v1() is
  'Read-only check for an approved, unexpired co-signed enrol_passkey authorization scoped to the signed-in user.';

-- ---------------------------------------------------------------------------
-- 4. Atomic single-use consumption on successful passkey registration verify
-- ---------------------------------------------------------------------------
create or replace function public.rpc_consume_passkey_recovery_v1()
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_user uuid := public.ensure_user();
  v_id uuid;
  v_family uuid;
begin
  select a.id, a.family_id
    into v_id, v_family
    from public.family_authorizations a
   where a.action = 'enrol_passkey'
     and a.target_user = v_user
     and a.state = 'approved'
     and a.expires_at > now()
     and public.is_family_member(a.family_id)
   order by a.approved_at asc nulls last, a.created_at asc
   limit 1
   for update;

  if v_id is null then
    return jsonb_build_object(
      'consumed', false,
      'authorization_id', null
    );
  end if;

  update public.family_authorizations
     set state = 'consumed',
         consumed_at = now()
   where id = v_id;

  perform public.append_audit(
    v_family, 'user', v_user, 'PASSKEY_RECOVERY_CONSUMED', 'user', v_user,
    jsonb_build_object('authorization_id', v_id, 'action', 'enrol_passkey'));

  return jsonb_build_object(
    'consumed', true,
    'authorization_id', v_id
  );
end;
$function$;

revoke all on function public.rpc_consume_passkey_recovery_v1() from public, anon;
grant execute on function public.rpc_consume_passkey_recovery_v1() to authenticated;

comment on function public.rpc_consume_passkey_recovery_v1() is
  'Atomically consumes one approved, unexpired co-signed enrol_passkey authorization for the signed-in user and records an audit entry.';

-- ---------------------------------------------------------------------------
-- 5. Extend rpc_account_custody_v1() to also report passkey_recovery_authorized
-- ---------------------------------------------------------------------------
create or replace function public.rpc_account_custody_v1()
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_user uuid := public.ensure_user();
  v_latched boolean;
  v_recovery boolean;
begin
  select exists (
    select 1
      from public.families f
     where f.split_custody_latched
       and public.is_family_member(f.id)
  ) into v_latched;

  select exists (
    select 1
      from public.family_authorizations a
     where a.action = 'enrol_passkey'
       and a.target_user = v_user
       and a.state = 'approved'
       and a.expires_at > now()
       and public.is_family_member(a.family_id)
  ) into v_recovery;

  return jsonb_build_object(
    'latched', coalesce(v_latched, false),
    'passkey_recovery_authorized', coalesce(v_recovery, false)
  );
end;
$function$;

revoke all on function public.rpc_account_custody_v1() from public, anon;
grant execute on function public.rpc_account_custody_v1() to authenticated;

commit;
