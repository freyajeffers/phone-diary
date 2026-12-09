-- 20261208090000 — Class D reads leave a mark in the family's own audit chain
--
-- §13.5/§17.6: the diary and the export are the two places where a parent sees the
-- child's private content. Both were readable without a trace, which made the audit
-- chain a record of every *change* and of no *look*.
--
-- One function writes the entry, and it takes scalars rather than a jsonb blob on
-- purpose: a caller cannot smuggle a diary line into the audit detail, because there is
-- no parameter that carries text from the content. The detail is built here, from a
-- closed category list and two bounded integers, so "zero payload content" is a property
-- of the signature rather than a promise in a comment.
--
-- Failure is not swallowed. The portal answers 503 when this refuses, because a read
-- that cannot be recorded is exactly the read that must not happen quietly.
begin;

-- ---------------------------------------------------------------------------
-- The categories this product has a sensitive read for
-- ---------------------------------------------------------------------------
-- A closed list: an open one would let a caller invent a category whose meaning nothing
-- enforces, and the audit page would then print a sentence for an action nobody defined.
-- `audit` is the family's own audit view, which is sensitive for the same reason.
create or replace function public.pd_sensitive_read_categories()
returns text[]
language sql
immutable
set search_path = public, pg_temp
as $$
  select array['diary', 'export', 'audit']::text[];
$$;

revoke all on function public.pd_sensitive_read_categories() from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- rpc_log_sensitive_read_v1 — the only writer
-- ---------------------------------------------------------------------------
create or replace function public.rpc_log_sensitive_read_v1(
  p_family uuid,
  p_device uuid,
  p_category text,
  p_rows integer,
  p_window_days integer default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_detail jsonb;
  v_entry text;
begin
  if p_category is null or not (p_category = any (public.pd_sensitive_read_categories())) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown sensitive-read category';
  end if;

  -- Bounded because this number is stored verbatim: an unbounded one is a place a caller
  -- could put a value that is not a row count at all. A page of 500 rows is the widest
  -- read this product performs; a million is already an exaggeration, and anything past
  -- it is not a count.
  if p_rows is null or p_rows < 0 or p_rows > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'row count must be between 0 and 1000000';
  end if;

  if p_window_days is not null and (p_window_days < 1 or p_window_days > 365) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'window must be between 1 and 365 days';
  end if;

  -- Owner and parent may read the diary. `require_family_role` raises PT404 for a
  -- non-member, so this cannot be used to learn whether a family exists.
  perform public.require_family_role(p_family, array['owner', 'parent']);

  -- A device named in the entry has to be in the family the entry is filed under, or the
  -- audit page would point a parent at a phone that was never theirs.
  if p_device is not null
     and not exists (
       select 1 from public.devices d
       where d.id = p_device and d.family_id = p_family
     ) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND',
      detail = 'device is not in this family';
  end if;

  v_detail := jsonb_build_object('category', p_category, 'rows', p_rows);
  if p_window_days is not null then
    v_detail := v_detail || jsonb_build_object('window_days', p_window_days);
  end if;

  v_entry := public.append_audit(
    p_family, 'user', auth.uid(), 'READ_SENSITIVE_DATA', 'device', p_device, v_detail);

  return jsonb_build_object('logged', true, 'entry', v_entry, 'detail', v_detail);
end;
$$;

revoke all on function public.rpc_log_sensitive_read_v1(uuid, uuid, text, integer, integer)
  from public, anon;
grant execute on function public.rpc_log_sensitive_read_v1(uuid, uuid, text, integer, integer)
  to authenticated;

comment on function public.rpc_log_sensitive_read_v1(uuid, uuid, text, integer, integer) is
  'Appends READ_SENSITIVE_DATA to the family chain for a Class D read. Scalars only: the detail is built from a closed category list and bounded integers, never from content.';

commit;
