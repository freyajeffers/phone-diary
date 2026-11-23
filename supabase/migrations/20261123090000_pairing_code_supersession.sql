-- §23.11, the deferred one: a refresh handed out a second live pairing code.
--
-- The "get a code" form renders its result rather than redirecting, which is what keeps
-- the code out of the URL and the browser history. The cost is that pressing refresh
-- re-submits the form and issues another code. Harmless in isolation — both are valid —
-- but it means the page can show a code the parent did not write down while the one on
-- their notes quietly still works, so the wrong code fails later with "expired", and the
-- right one is on a screen they navigated away from.
--
-- Retiring the caller's earlier outstanding codes on each request makes the newest code
-- the only one that can work, without storing anything in plaintext and without widening
-- the URL. Only the caller's own codes are touched: a second parent's code is theirs.
--
-- Rows are retired by bringing `expires_at` forward rather than deleting them, so
-- `attempts` and `created_at` remain as a record of what was issued.

create or replace function public.rpc_create_pairing_code_v1(
  p_family uuid,
  p_ttl_seconds integer default 900
)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_code text;
  v_expires timestamptz;
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_ttl_seconds not between 300 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 300 and 86400 seconds';
  end if;

  update public.enrollment_sessions
     set expires_at = now()
   where family_id = p_family
     and created_by = v_user
     and consumed_at is null
     and expires_at > now();

  select string_agg(
           substr('ABCDEFGHJKLMNPQRSTUVWXYZ23456789',
                  (get_byte(bytes, i) % 32) + 1, 1), '')
    into v_code
  from extensions.gen_random_bytes(8) as bytes,
       generate_series(0, 7) as i;

  v_expires := now() + make_interval(secs => p_ttl_seconds);

  insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
  values (p_family, extensions.digest(v_code, 'sha256'), v_user, v_expires);

  perform public.append_audit(
    p_family, 'user', v_user, 'CREATE_PAIRING_CODE', 'family', p_family,
    jsonb_build_object('expires_at', v_expires));

  return jsonb_build_object('code', v_code, 'expires_at', v_expires);
end;
$function$;

comment on function public.rpc_create_pairing_code_v1(uuid, integer) is
  'Issues a single-use 8-character pairing code. The caller''s earlier unspent codes '
  'for the same family are retired, so a reloaded page cannot leave two live codes.';
