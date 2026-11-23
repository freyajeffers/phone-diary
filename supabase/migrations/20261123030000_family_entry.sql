-- §23.3 An entry point.
--
-- The backend could already create a family — `rpc_create_family_v1` has existed since
-- the first migration — but nothing in the product called it. The portal told a
-- signed-in stranger to "create one from the app", and the app is installed on the
-- child's phone; the app told them to ask "the parent". A parent could not start.
--
-- Exposing it behind a button makes one property newly important: a second tap must not
-- make a second family. So a caller who already owns a family gets that family back
-- with `created: false`. The advisory lock is per user because two taps racing each
-- other would both pass the "no membership yet" check and each insert a family; a
-- lock in one transaction is cheaper than a uniqueness rule that would also forbid a
-- parent legitimately belonging to two households.

create or replace function public.rpc_create_family_v1(p_name text)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_name text := btrim(coalesce(p_name, ''));
  v_family uuid;
  v_existing uuid;
begin
  v_user := public.ensure_user('Parent');

  if length(v_name) < 1 or length(v_name) > 80 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'family name must be 1..80 characters';
  end if;

  -- Serialise per user, then answer a repeat tap with the family it already made.
  perform pg_advisory_xact_lock(hashtextextended(v_user::text, 0));

  select m.family_id into v_existing
  from public.family_memberships m
  where m.user_id = v_user
    and m.status = 'active'
    and m.role = 'owner'
  order by m.created_at
  limit 1;

  if v_existing is not null then
    return jsonb_build_object(
      'family_id', v_existing,
      'role', 'owner',
      'created', false);
  end if;

  insert into public.families (name, created_by)
  values (v_name, v_user)
  returning id into v_family;

  insert into public.family_memberships (family_id, user_id, role, status)
  values (v_family, v_user, 'owner', 'active');

  perform public.append_audit(
    v_family, 'user', v_user, 'CREATE_FAMILY', 'family', v_family,
    jsonb_build_object('name', v_name));

  return jsonb_build_object(
    'family_id', v_family,
    'role', 'owner',
    'created', true);
end;
$function$;

comment on function public.rpc_create_family_v1(text) is
  'Creates the caller''s family and owner membership. Idempotent per caller: a repeat '
  'call returns the existing owned family with created=false, so a double-tapped form '
  'cannot produce two households.';

grant execute on function public.rpc_create_family_v1(text) to authenticated;
