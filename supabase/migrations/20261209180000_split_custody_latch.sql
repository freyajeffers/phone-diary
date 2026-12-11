-- ---------------------------------------------------------------------------
-- Split-custody latch: the database half of "a passkey cannot be added by whoever
-- happens to hold the magic link".
--
-- `R6-04` asks for passkey enrolment to be gated on `K_parent` once a household is
-- latched into split custody. The portal-side gate (a step-up re-assertion within five
-- minutes) is only as good as the fact it reads, so the fact lives here: one column, one
-- one-way trigger, one reader.
--
-- Why the flip lives in this migration and the ceremony does not: `KB-W12-02B` owns the
-- `family_parent_keys` registry and the co-signing UI that will actually set this, and
-- `KB-W12-02C` owns the device-side `split_custody_latched` that mirrors it. There is
-- deliberately **no RPC to set it here** — flipping a household into split custody without
-- the key ceremony would leave it latched with nothing to satisfy the latch. The column and
-- its guard are the contract those cards write to; the portal only ever reads it.
--
-- One-way, and enforced rather than promised: unlatching would be the whole attack
-- ("un-enrol the parent's key, then enrol mine"), so a `true -> false` update raises.
-- ENABLE ALWAYS because a replica applying an update is still an update.
-- ---------------------------------------------------------------------------

alter table public.families
  add column if not exists split_custody_latched boolean not null default false;

comment on column public.families.split_custody_latched is
  'One-way latch. Once true, enrolling a new passkey requires an existing hardware '
  'credential re-asserted within five minutes. Set by the W12-02B custody ceremony, never '
  'cleared.';

create or replace function public.pd_guard_custody_latch()
returns trigger
language plpgsql
as $function$
begin
  if old.split_custody_latched and not new.split_custody_latched then
    raise exception using
      errcode = 'PT403',
      message = 'FORBIDDEN',
      detail = 'split custody cannot be switched off';
  end if;
  return new;
end;
$function$;

drop trigger if exists families_latch_one_way on public.families;
create trigger families_latch_one_way
  before update of split_custody_latched on public.families
  for each row execute function public.pd_guard_custody_latch();
alter table public.families enable always trigger families_latch_one_way;

-- ---------------------------------------------------------------------------
-- What the portal asks: is this account in a latched household?
--
-- Account-scoped rather than family-scoped because a passkey belongs to the account, not
-- to a household, and one portal page lists them all. `exists` over the caller's own live
-- memberships: a lapsed caregiver is not "in" the household for this question any more than
-- for any other, so the expiry rule is inherited rather than restated.
--
-- No arguments and no family id: a caller cannot ask about a household it is not in, and
-- cannot learn anything about one either.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_account_custody_v1()
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid := public.ensure_user();
  v_latched boolean;
begin
  -- `is_family_member` rather than an inline membership test: it is the function every table
  -- policy already asks, so it carries the expiry rule (a lapsed caregiver is a stranger) and
  -- there is one definition of "in this household" rather than two that can drift.
  select exists (
    select 1
      from public.families f
     where f.split_custody_latched
       and public.is_family_member(f.id)
  ) into v_latched;

  return jsonb_build_object('latched', coalesce(v_latched, false));
end;
$function$;

revoke all on function public.rpc_account_custody_v1() from public;
grant execute on function public.rpc_account_custody_v1() to authenticated;
