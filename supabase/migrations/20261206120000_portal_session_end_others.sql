-- §13.11 — end every browser signed in to this account except the one asking.
--
-- The session list has had two ways to end a session: the row's own form, which needs the
-- parent to identify the browser they no longer trust, and "sign out everywhere", which
-- ends the session they are reading the page in. Neither is the ordinary case. A parent
-- who has lost a laptop and is holding the phone is looking at a list that contains the
-- browser they want to keep as well as the one they want to lose, and the safe action
-- should not cost them the session in their hand.
--
-- Ending the session in hand is not dangerous — it is just inconvenient, and a control
-- that costs it anyway teaches a parent to leave a lost laptop signed in. So the second
-- bulk action is a separate operation rather than a flag on end-all: `p_session` is the
-- caller's own session id, and the update is scoped to the rows that are not it.
--
-- Security definer and scoped to auth.uid(), like every other operation on this table:
-- authenticated clients hold no grant on portal_sessions at all, and a "keep this one"
-- parameter that could name another account's session would be a way to leave that
-- session alive, so the `user_id = v_user` predicate comes first and `p_session` can only
-- ever subtract from the caller's own rows.

create or replace function public.rpc_portal_session_end_others_v1(p_session uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_count int;
begin
  v_user := public.ensure_user();
  update public.portal_sessions
     set revoked_at = now(), revoked_reason = 'signed out other sessions'
   where user_id = v_user
     and revoked_at is null
     and id is distinct from p_session;
  get diagnostics v_count = row_count;
  return jsonb_build_object('ended', v_count);
end;
$function$;

grant execute on function public.rpc_portal_session_end_others_v1(uuid) to authenticated;

comment on function public.rpc_portal_session_end_others_v1(uuid) is
  'Revokes every live portal session for the caller except p_session. The caller''s own '
  'session is the keep-this-one argument, so the safe bulk action never signs a parent '
  'out of the browser they are using.';
