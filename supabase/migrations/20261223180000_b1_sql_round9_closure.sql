-- Round-9 P1/P2 closure, SQL surface (B1-sql).
--
-- One migration because these changes share one gate (`tools/migrate/run.sh`) and
-- several share roles or files; each section names the audit id it closes and the
-- test that proves it (88_b1_sql_round9.sql, 89_b1_sql_round9_embeddings.sql).
--
--   R9-PG-04  PUBLIC/anon can execute SECURITY DEFINER functions.
--   R9-PG-06  `pg_temp` in every search_path; the auth shim hands out auth.users.
--   R9-CR-05  policy canonicalization is jsonb::text, not RFC 8785 JCS.
--   R9-CR-06  the audit hash is `|`-joined with coalesce, so NULL and '' collide.
--   R9-SM-06  time_requests: no expiry sweep, no immutability, no rolling cap.
--   R9-VF-04  the export RPC is a capped OFFSET read over the live table with no
--             truncation signal.
--   R9-WO-08  job_push_due_v1 has no cap and no cooldown; push re-registration
--             has no rate limit.
--   R9-WO-11  push registration accepts malformed WebPush material; the SSRF
--             check strips userinfo instead of rejecting it, and misses NAT64,
--             discard, site-local and non-canonical IPv4 forms.
--   R9-WO-09  one malformed event starves the embedding queue forever.
--   R9-WO-10  the embedding writer accepts zero/NaN vectors and overwrites a model.
--
-- R9-PG-05's anonymous-session work is in 20261223200000_s0_1b2_anonymous_sessions.sql.

-- ---------------------------------------------------------------------------
-- R9-PG-06 (1/3): the auth shim stops handing out auth.users
-- ---------------------------------------------------------------------------
-- The shim exists so migrations and pgTAP can run on bare PostgreSQL. Granting SELECT
-- on auth.users to `authenticated` gave every signed-in caller the platform's user
-- table; no function needs it (they are SECURITY DEFINER and read it as owner).
-- Applied only on the shim: on Supabase the schema is platform-owned and skipped.

do $migration$
begin
  if exists (select 1 from pg_namespace where nspname = 'auth')
     and (select obj_description(oid, 'pg_namespace') from pg_namespace where nspname = 'auth')
         like 'LOCAL SHIM ONLY%' then
    execute 'revoke select on auth.users from authenticated, anon';
  end if;
end
$migration$;

-- ---------------------------------------------------------------------------
-- R9-PG-06 (2/2): no pg_temp in a SECURITY DEFINER search_path
-- ---------------------------------------------------------------------------
-- `set search_path = public, pg_temp` was the house pattern, and it is backwards:
-- Postgres searches pg_temp FIRST when it is named anywhere, and also when it is
-- omitted entirely (probe: a temp `sp_real` shadows a public one only when pg_temp
-- is absent from an explicit list). The fix is not to remove pg_temp but to pin the
-- path to `pg_catalog, public`: pg_catalog is then always first, and the implicit
-- pg_temp lookup that follows applies only to relations the function does not name
-- in public. pg_catalog is also where the `digest`/`hmac` wrappers live on a hosted
-- project, and pg_trgm/vector are in public here, so both resolve.
--
-- Functions are rewritten from their live definitions so nothing else can drift.

do $migration$
declare
  r record;
  v_source text;
begin
  for r in
    select p.oid::regprocedure as sig, pg_get_functiondef(p.oid) as def
    from pg_proc p
    join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public'
      and p.prosecdef
      and coalesce(array_to_string(p.proconfig, ','), '') like '%pg_temp%'
  loop
    -- The SET line is one line of the header; replace just that line's list.
    v_source := regexp_replace(r.def, 'SET search_path TO [^\n]*', 'SET search_path TO ''pg_catalog'', ''public''');
    if strpos(v_source, 'pg_temp') > 0 then
      raise exception 'cannot safely rewrite the search_path of %', r.sig;
    end if;
    execute v_source;
  end loop;
end
$migration$;

-- ---------------------------------------------------------------------------
-- R9-PG-04: functions that are not client API stop being reachable by anon
-- ---------------------------------------------------------------------------
-- 2026-12-18's revoke_public_rpc_execute covered every `rpc_*` except the documented
-- attestation burn. It did not cover the rest of the SECURITY DEFINER surface: the
-- `pd_*` internal helpers and the trigger guards kept the implicit PUBLIC execute that
-- Postgres grants by default.
--
-- The `pd_*` helpers and trigger guards are definer-internal: 88_b1_sql_round9.sql shows
-- that a parent RPC still works with anon and authenticated both revoked, because the
-- definer body runs as its owner. A few `pd_*` functions are real client API
-- (`pd_device_stream`, `pd_resolve_device`): they carry an explicit `authenticated`
-- grant, so the criterion is that grant, not the name prefix.

do $migration$
declare
  r record;
begin
  for r in
    select p.oid::regprocedure as sig
    from pg_proc p
    join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public'
      and p.prosecdef
      and ((p.proname like 'pd\_%'
            and not has_function_privilege('authenticated', p.oid, 'execute'))
           or p.proname in (
        'guard_update', 'guard_tenant_delete', 'deny_update', 'deny_truncate',
        'guard_signing_key_transition', 'guard_command_transition',
        'guard_media_artifact_delete', 'guard_media_request_transition',
        'chain_device_events'))
  loop
    execute format('revoke execute on function %s from public, anon, authenticated', r.sig);
    execute format('grant execute on function %s to service_role', r.sig);
  end loop;
end
$migration$;

-- The deletion receipt is looked up by the portal (authenticated) on behalf of a
-- parent; anon has no reason to call it, and its code is unguessable anyway.
revoke execute on function public.rpc_deletion_receipt_v1(text) from public, anon;
grant execute on function public.rpc_deletion_receipt_v1(text) to authenticated, service_role;

-- ---------------------------------------------------------------------------
-- R9-CR-05: one canonical form for policy bytes (RFC 8785)
-- ---------------------------------------------------------------------------
-- `p_body::text` is jsonb's own rendering: keys sorted by length then lexically, with
-- spaces. RFC 8785 (JCS) sorts by UTF-16 code units and emits no whitespace. The Deno
-- signer, the portal and Kotlin already speak JCS, so a hash computed here never
-- matched one computed there.
--
-- Strings and numbers are the two places Postgres and JavaScript can disagree, and both
-- are handled explicitly:
--   * jsonb's string rendering is byte-identical to JSON.stringify for keys and values
--     (same short escapes, \\u00xx lower-case for other controls, non-ASCII left raw),
--     so strings reuse it;
--   * float8::text is not ECMAScript's number formatting (1e+16 vs 10000000000000000),
--     so pd_jcs_number reformats it with the ECMAScript rules.

create or replace function public.pd_jcs_number(p_value numeric)
returns text
language plpgsql
immutable
set extra_float_digits = 3
set search_path = pg_catalog, public
as $$
declare
  v double precision := p_value::double precision;
  s text; neg boolean := v < 0; digits text; n int; k int; t text; e int; mant text; ex int;
begin
  if v = 0 then return '0'; end if;
  -- Shortest round-trip digits (Ryu) with extra_float_digits = 3, then the ECMAScript
  -- Number::toString layout: plain for 1e-6 <= |v| < 1e21, exponent form outside.
  s := abs(v)::text;
  if strpos(s, 'e') > 0 then
    mant := split_part(s, 'e', 1); ex := split_part(s, 'e', 2)::int;
    if strpos(mant, '.') > 0 then n := strpos(mant, '.') - 1; digits := replace(mant, '.', '');
    else n := length(mant); digits := mant; end if;
    n := n + ex;
  elsif strpos(s, '.') > 0 then
    n := strpos(s, '.') - 1; digits := replace(s, '.', '');
  else
    n := length(s); digits := s;
  end if;
  while length(digits) > 1 and left(digits, 1) = '0' loop digits := substr(digits, 2); n := n - 1; end loop;
  digits := rtrim(digits, '0');
  if digits = '' then digits := '0'; end if;
  k := length(digits);
  if k <= n and n <= 21 then
    t := digits || repeat('0', n - k);
  elsif 0 < n and n <= 21 then
    t := left(digits, n) || '.' || substr(digits, n + 1);
  elsif -6 < n and n <= 0 then
    t := '0.' || repeat('0', -n) || digits;
  else
    e := n - 1;
    t := case when k = 1 then digits else left(digits, 1) || '.' || substr(digits, 2) end
         || 'e' || case when e < 0 then '-' else '+' end || abs(e)::text;
  end if;
  return case when neg then '-' else '' end || t;
end;
$$;

revoke all on function public.pd_jcs_number(numeric) from public, anon, authenticated;
grant execute on function public.pd_jcs_number(numeric) to service_role;

create or replace function public.pd_jcs(p_value jsonb)
returns text
language plpgsql
immutable
set search_path = pg_catalog, public
as $$
declare
  v_kind text := jsonb_typeof(p_value);
  v_out text;
begin
  case v_kind
    when 'null' then return 'null';
    when 'boolean' then return p_value::text;
    when 'number' then return public.pd_jcs_number((p_value #>> '{}')::numeric);
    when 'string' then return to_jsonb(p_value #>> '{}')::text;
    when 'array' then
      select '[' || coalesce(string_agg(public.pd_jcs(e.v), ',' order by e.i), '') || ']'
        into v_out
        from jsonb_array_elements(p_value) with ordinality as e(v, i);
      return v_out;
    when 'object' then
      -- JCS orders member names by their UTF-16 code units. Every name this product
      -- signs is ASCII, where the C collation is exactly that order; 88_b1_sql_round9.sql
      -- pins the ASCII vectors shared with the JS implementation.
      select '{' || coalesce(string_agg(
               to_jsonb(k.key)::text || ':' || public.pd_jcs(k.value),
               ',' order by k.key collate "C"), '') || '}'
        into v_out
        from jsonb_each(p_value) as k(key, value);
      return v_out;
    else
      raise exception 'pd_jcs: unsupported jsonb type %', v_kind;
  end case;
end;
$$;

revoke all on function public.pd_jcs(jsonb) from public, anon, authenticated;
grant execute on function public.pd_jcs(jsonb) to service_role;

-- The canonical RPC takes the caller's promise about the wire format: hash_version 1
-- keeps the historical `jsonb::text` byte for byte (anything already signed), 2 means
-- JCS. The two-argument form stays and delegates with 1, so an old client is unchanged.
create or replace function public.rpc_policy_canonical_v2(
  p_device uuid,
  p_body jsonb,
  p_hash_version integer default 2
)
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog, public
as $$
declare
  v_family uuid;
  v_version integer := case when coalesce(p_hash_version, 2) >= 2 then 2 else 1 end;
  v_canonical text;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  v_canonical := case when v_version = 2 then public.pd_jcs(p_body) else p_body::text end;

  return jsonb_build_object(
    'canonical', v_canonical,
    'sha256', encode(extensions.digest(v_canonical, 'sha256'), 'hex'),
    'hash_version', v_version);
end;
$$;

revoke all on function public.rpc_policy_canonical_v2(uuid, jsonb, integer) from public, anon;
grant execute on function public.rpc_policy_canonical_v2(uuid, jsonb, integer) to authenticated;

-- ---------------------------------------------------------------------------
-- R9-CR-06: the audit hash is typed and unambiguous
-- ---------------------------------------------------------------------------
-- The version-2 payload is `'v2|' || prev || '|' || coalesce(actor_type, '') || ...`: a
-- NULL and an empty string hash identically, and a '|' inside a field is
-- indistinguishable from a separator. Version 3 hashes the JCS form of a typed array,
-- where null is not "" and every member is quoted.
--
-- Rows written before this keep hash_version 1 or 2 and verify with the formula their
-- own tag names, so the chain still verifies.

create or replace function public.pd_audit_payload_v3(
  p_prev text, p_actor_type text, p_actor uuid, p_action text,
  p_target_type text, p_target uuid, p_detail jsonb, p_created timestamptz)
returns text
language sql
immutable
set search_path = pg_catalog, public
as $$
  select public.pd_jcs(jsonb_build_array(
    'PD_AUDIT_V3', p_prev, p_actor_type, p_actor::text, p_action,
    p_target_type, p_target::text, p_detail,
    to_char(p_created at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')));
$$;

revoke all on function public.pd_audit_payload_v3(text, text, uuid, text, text, uuid, jsonb, timestamptz)
  from public, anon, authenticated;
grant execute on function public.pd_audit_payload_v3(text, text, uuid, text, text, uuid, jsonb, timestamptz)
  to service_role;
