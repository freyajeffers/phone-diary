-- 20261220050000 — S0-1B2 / Packet 26 Part B2
-- Purge the legacy break-glass, deletion-receipt, and attestation GUC plumbing.
-- Host keys are read only from public.host_secrets by the existing definer helpers.
-- Attestation remains optional: an absent/invalid verdict is recorded as unverified,
-- rather than being controlled by a session/database setting.

-- Remove database- and role-level copies of the retired settings. A custom GUC may
-- still be SET by a session, but no schema object below reads it.
do $$
declare
  v_db text := current_database();
  r record;
begin
  execute format('alter database %I reset app.breakglass_kek', v_db);
  execute format('alter database %I reset app.deletion_receipt_key', v_db);
  execute format('alter database %I reset app.attestation_secret', v_db);
  execute format('alter database %I reset app.attestation_required', v_db);

  for r in
    select distinct ro.rolname
      from pg_db_role_setting s
      join pg_roles ro on ro.oid = s.setrole
     where exists (
       select 1
         from unnest(coalesce(s.setconfig, array[]::text[])) setting
        where setting ~ '^(app\.(breakglass_kek|deletion_receipt_key|attestation_secret|attestation_required))='
     )
  loop
    begin
      execute format('alter role %I reset app.breakglass_kek', r.rolname);
      execute format('alter role %I reset app.deletion_receipt_key', r.rolname);
      execute format('alter role %I reset app.attestation_secret', r.rolname);
      execute format('alter role %I reset app.attestation_required', r.rolname);
    exception when insufficient_privilege then
      raise notice 'role-level legacy GUC reset skipped for %: insufficient privilege', r.rolname;
    end;
  end loop;
exception when insufficient_privilege then
  raise notice 'database-level legacy GUC reset skipped: insufficient privilege';
end
$$;

-- Rebuild the live enrollment function without the old attestation_required branch.
-- Using its current catalog definition preserves all later enrollment/custody fixes;
-- the guarded replacements fail loudly if migration order presents an unexpected body.
do $$
declare
  v_def text;
  v_decl constant text := '  v_required text := coalesce(current_setting(''app.attestation_required'', true), ''off'');';
  v_gate constant text := $gate$  -- Fail closed only where an operator asked for it. A phone that cannot attest — an
  -- emulator, a vendor without keymaster attestation, a build with no portal URL — then
  -- cannot enroll at all, which is the point of turning it on.
  if v_level is null and v_required in ('on', 'true', '1') then
    raise exception using errcode = 'PT422', message = 'ATTESTATION_REQUIRED',
      detail = 'this deployment requires a hardware attestation verdict';
  end if;
$gate$;
  v_oid oid := 'public.rpc_enroll_device_v1(text,text,text,text,text,text)'::regprocedure;
begin
  select pg_get_functiondef(v_oid) into v_def;
  if position(v_decl in v_def) = 0 and position(v_gate in v_def) = 0 then
    -- Already purged: keep replays inert.
    null;
  elsif position(v_decl in v_def) > 0 and position(v_gate in v_def) > 0 then
    v_def := replace(v_def, v_decl || chr(10), '');
    v_def := replace(v_def, v_gate, '');
    execute v_def;
  else
    raise exception using errcode = 'P0001',
      message = 'R12_PG_02_ENROLLMENT_BODY_DRIFT',
      detail = 'rpc_enroll_device_v1 no longer matches the expected pre-purge definition';
  end if;
end
$$;

-- The effective schema must contain no read or write of any retired GUC. This catches
-- a later CREATE OR REPLACE definition accidentally reintroducing the old plumbing.
do $$
declare
  v_hit record;
begin
  select n.nspname || '.' || p.proname || '(' || pg_get_function_identity_arguments(p.oid) || ')' as name,
         p.prosrc
    into v_hit
    from pg_proc p
    join pg_namespace n on n.oid = p.pronamespace
   where p.prosrc ~ 'app\.(breakglass_kek|deletion_receipt_key|attestation_secret|attestation_required)'
   limit 1;
  if found then
    raise exception using errcode = 'P0001',
      message = 'R12_PG_02_LEGACY_GUC_REFERENCE',
      detail = v_hit.name;
  end if;
end
$$;

comment on function public.pd_breakglass_kek() is
  'Reads break-glass KEK only from the revoked public.host_secrets table; no app.* GUC fallback.';
comment on function public.pd_deletion_receipt_key() is
  'Reads deletion receipt key only from the revoked public.host_secrets table; no app.* GUC fallback.';
comment on function public.pd_attestation_level(text) is
  'Verifies attestation using only public.host_secrets; an absent key yields no verdict.';
