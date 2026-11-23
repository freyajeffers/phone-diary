-- §13.11 — server-side portal sessions.
--
-- Until now the portal's cookie *was* the session: a base64 envelope of the Supabase
-- tokens, valid for twelve hours, with no server-side record. That has three
-- consequences a parent would care about:
--
--   * "sign out" only deleted their own cookie — a copy taken from a shared laptop kept
--     working for the rest of the twelve hours;
--   * there was no way to end a session on another device;
--   * there was no idle timeout at all, only a fixed lifetime.
--
-- Tokens still ride in an HttpOnly cookie; what changes is that each cookie now names a
-- row here, and every request checks it. The row is the authority: revoke it and the
-- cookie is inert.
--
-- The idle window is deliberately short and slides: half an hour of no requests ends the
-- session even though the tokens are still valid, because a parent portal left open on a
-- kitchen tablet is the likeliest way this leaks.

create table if not exists public.portal_sessions (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.users (id) on delete cascade,
  created_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now(),
  idle_expires_at timestamptz not null,
  absolute_expires_at timestamptz not null,
  revoked_at timestamptz,
  revoked_reason text,
  user_agent text not null default ''
);

create index if not exists portal_sessions_user_live_idx
  on public.portal_sessions (user_id)
  where revoked_at is null;

alter table public.portal_sessions enable row level security;

-- Clients never touch the table: no grants to authenticated, and every operation below
-- is a security-definer function scoped to auth.uid().
revoke all on public.portal_sessions from anon, authenticated;

comment on table public.portal_sessions is
  'A revocable server-side record per portal sign-in. The cookie carries the session id; '
  'revoking the row makes that cookie inert on its next request.';

-- ---------------------------------------------------------------------------
-- start
-- ---------------------------------------------------------------------------
create or replace function public.rpc_portal_session_start_v1(
  p_user_agent text default '',
  p_idle_seconds integer default 1800,
  p_absolute_seconds integer default 43200
) returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_id uuid;
  v_idle timestamptz;
  v_absolute timestamptz;
begin
  v_user := public.ensure_user();

  if p_idle_seconds not between 300 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'idle window must be 5 minutes to 24 hours';
  end if;
  if p_absolute_seconds not between p_idle_seconds and 2592000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'absolute lifetime must be at least the idle window';
  end if;

  v_idle := now() + make_interval(secs => p_idle_seconds);
  v_absolute := now() + make_interval(secs => p_absolute_seconds);

  insert into public.portal_sessions
    (user_id, idle_expires_at, absolute_expires_at, user_agent)
  values
    (v_user, v_idle, v_absolute, left(btrim(coalesce(p_user_agent, '')), 200))
  returning id into v_id;

  return jsonb_build_object(
    'session_id', v_id,
    'idle_expires_at', v_idle,
    'absolute_expires_at', v_absolute);
end;
$function$;

-- ---------------------------------------------------------------------------
-- touch: the check every request makes
--
-- Returns ok=false with a reason rather than raising, because the caller's job is to
-- sign the person out with a sentence, not to render an error page.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_portal_session_touch_v1(
  p_session uuid,
  p_idle_seconds integer default 1800
) returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_row public.portal_sessions;
  v_idle timestamptz;
begin
  v_user := public.ensure_user();

  select * into v_row
  from public.portal_sessions
  where id = p_session
  for update;

  if not found then
    return jsonb_build_object('ok', false, 'reason', 'unknown');
  end if;
  if v_row.user_id <> v_user then
    -- Not an error page: a session id belonging to someone else is simply not yours.
    return jsonb_build_object('ok', false, 'reason', 'not_yours');
  end if;
  if v_row.revoked_at is not null then
    return jsonb_build_object('ok', false, 'reason', 'revoked');
  end if;
  if v_row.absolute_expires_at <= now() then
    return jsonb_build_object('ok', false, 'reason', 'expired');
  end if;
  if v_row.idle_expires_at <= now() then
    return jsonb_build_object('ok', false, 'reason', 'idle');
  end if;

  v_idle := least(now() + make_interval(secs => p_idle_seconds), v_row.absolute_expires_at);

  update public.portal_sessions
     set last_seen_at = now(),
         idle_expires_at = v_idle
   where id = p_session;

  return jsonb_build_object('ok', true, 'idle_expires_at', v_idle);
end;
$function$;

-- ---------------------------------------------------------------------------
-- end one, end all
-- ---------------------------------------------------------------------------
create or replace function public.rpc_portal_session_end_v1(p_session uuid)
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
     set revoked_at = now(), revoked_reason = 'signed out'
   where id = p_session
     and user_id = v_user
     and revoked_at is null;
  get diagnostics v_count = row_count;
  return jsonb_build_object('ended', v_count);
end;
$function$;

create or replace function public.rpc_portal_session_end_all_v1()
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
     set revoked_at = now(), revoked_reason = 'signed out everywhere'
   where user_id = v_user
     and revoked_at is null;
  get diagnostics v_count = row_count;
  -- Not written to append_audit: that chain is per family (family_chain is keyed by
  -- family_id), and signing out of a portal belongs to no family — a parent can be a
  -- member of two. The portal logs it; putting it in a family chain would mean picking
  -- one, which would be a lie in the record.
  return jsonb_build_object('ended', v_count);
end;
$function$;

-- ---------------------------------------------------------------------------
-- the list a parent sees: which devices are signed in
-- ---------------------------------------------------------------------------
create or replace function public.rpc_portal_sessions_v1()
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
begin
  v_user := public.ensure_user();
  return jsonb_build_object('sessions', coalesce((
    select jsonb_agg(jsonb_build_object(
             'id', s.id,
             'started_at', s.created_at,
             'last_seen_at', s.last_seen_at,
             'idle_expires_at', s.idle_expires_at,
             'user_agent', s.user_agent,
             'current', false)
           order by s.last_seen_at desc)
    from public.portal_sessions s
    where s.user_id = v_user
      and s.revoked_at is null
      and s.idle_expires_at > now()
      and s.absolute_expires_at > now()
  ), '[]'::jsonb));
end;
$function$;

grant execute on function public.rpc_portal_session_start_v1(text, integer, integer) to authenticated;
grant execute on function public.rpc_portal_session_touch_v1(uuid, integer) to authenticated;
grant execute on function public.rpc_portal_session_end_v1(uuid) to authenticated;
grant execute on function public.rpc_portal_session_end_all_v1() to authenticated;
grant execute on function public.rpc_portal_sessions_v1() to authenticated;
