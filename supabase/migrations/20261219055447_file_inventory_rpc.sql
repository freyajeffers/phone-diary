-- KB-FS-01 — audited parent read of the file inventory a phone reports.
--
-- FILE_INVENTORY events landed in `20261219053700_file_event_types.sql`: the phone
-- reports one scanned file per event, the metadata passing untouched to
-- `device_events.payload`. This migration gives parents the matching read path.
--
-- The source is a view, not a table. The event buffer already holds every row, it is
-- append-only with retention and consent handled by the existing machinery, and a
-- second copy of the file metadata would drift behind the buffer the moment retention
-- offloaded a row or a consent redaction stripped one. `public.file_inventory` reads
-- live and archived events through `public.all_device_events` — the same one-shape
-- reader every other Class-D read uses, so an offloaded file entry stays visible for
-- as long as the archived row itself does.
--
-- Only `FILE_INVENTORY` is exposed. `FILE_ACTIVITY` entries are per-action events
-- (same payload shape plus an `action` discriminator); exposing them here would
-- double-report renamed/deleted files as distinct entries. An activity feed is a
-- separate reader's contract, not this one.

begin;

-- ---------------------------------------------------------------------------
-- The queryable source
-- ---------------------------------------------------------------------------

create or replace view public.file_inventory
with (security_invoker = true) as
select e.id          as event_row_id,
       e.family_id,
       e.device_id,
       e.event_id,
       e.observed_at,
       e.recorded_at,
       e.payload ->> 'file_name'      as file_name,
       e.payload ->> 'relative_path'  as relative_path,
       case
         when e.payload ->> 'size_bytes' ~ '^[0-9]{1,18}$'
           then (e.payload ->> 'size_bytes')::bigint
         else null
       end                            as size_bytes,
       e.payload ->> 'mime_type'      as mime_type,
       case
         when e.payload ->> 'sha256' ~ '^[0-9a-f]{64}$'
           then e.payload ->> 'sha256'
         else null
       end                            as sha256,
       case
         when e.payload ->> 'modified_at' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}'
           then (e.payload ->> 'modified_at')::timestamptz
         else null
       end                            as modified_at,
       case
         when e.payload ->> 'is_directory' in ('true', 'false')
           then (e.payload ->> 'is_directory')::boolean
         else false
       end                            as is_directory
from public.all_device_events e
where e.event_type = 'FILE_INVENTORY';

comment on view public.file_inventory is
  'Every file entry a device has reported, one row per FILE_INVENTORY event, live and '
  'archived through all_device_events. Reads go through the audited RPC; the view is '
  'granted to nobody.';

revoke all on public.file_inventory from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The closed category list gains 'files'
--
-- Forward-only replacement from the newest body (`20261218015837_retain_call_contracts.sql`):
-- every existing category keeps its place verbatim and 'files' joins at the end.
-- ---------------------------------------------------------------------------

create or replace function public.pd_sensitive_read_categories()
returns text[] language sql immutable set search_path = public, pg_temp
as $$ select array['diary', 'export', 'audit', 'location', 'calls', 'media', 'sms', 'files']::text[]; $$;

revoke all on function public.pd_sensitive_read_categories() from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- rpc_file_inventory_v1 — the only read path
--
-- Mirrors the audited Class-D readers (`rpc_call_log_v1`, `rpc_sms_threads_v1`):
-- SECURITY DEFINER with a pinned search_path, family derived from the device so a
-- caller cannot name a family, owner/parent membership through require_family_role
-- (PT404 for a non-member, so a stranger learns nothing), bounded pagination, and one
-- audit entry before the rows are handed back.
--
-- The audit entry is written through append_audit directly rather than through
-- pd_audit_sensitive_read: the card's contract requires the call params (path,
-- limit, offset) in the entry, and the shared helper's detail is deliberately closed
-- to category/rows/window_days. `pd_audit_device_export` set the precedent for a
-- purpose-built, still-scalar writer. The detail here is built only from the
-- validated, clamped params — never from payload content — and the rows figure is
-- the page size actually returned, not a total, so the entry cannot be used to
-- count the family's files by a caller paging blind.
-- ---------------------------------------------------------------------------

create or replace function public.rpc_file_inventory_v1(
  p_device uuid,
  p_path text default null,
  p_limit integer default 50,
  p_offset integer default 0
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_path text := nullif(btrim(coalesce(p_path, '')), '');
  v_limit integer;
  v_result jsonb;
begin
  -- Clamp first: the ceiling is a product decision, not a caller's.
  v_limit := greatest(1, least(coalesce(p_limit, 50), 200));

  if p_offset is null or p_offset < 0 or p_offset > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'offset must be between 0 and 1000000';
  end if;

  select d.family_id into v_family
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- jsonb_build_object names the seven contract columns explicitly, so the
  -- ordering key inside the page never leaks into the response objects.
  select coalesce(
           jsonb_agg(jsonb_build_object(
             'file_name', t.file_name,
             'relative_path', t.relative_path,
             'size_bytes', t.size_bytes,
             'mime_type', t.mime_type,
             'sha256', t.sha256,
             'modified_at', t.modified_at,
             'is_directory', t.is_directory
           ) order by t.relative_path, t.event_row_id),
           '[]'::jsonb)
    into v_result
  from (
    select f.file_name,
           f.relative_path,
           f.size_bytes,
           f.mime_type,
           f.sha256,
           f.modified_at,
           f.is_directory,
           f.event_row_id
    from public.file_inventory f
    where f.device_id = p_device
      and (v_path is null or f.relative_path like v_path || '%')
    order by f.relative_path, f.event_row_id
    limit v_limit offset p_offset
  ) t;

  perform public.append_audit(
    v_family, 'user', auth.uid(), 'READ_SENSITIVE_DATA', 'device', p_device,
    jsonb_build_object(
      'category', 'files',
      'path', v_path,
      'limit', v_limit,
      'offset', p_offset,
      'rows', jsonb_array_length(coalesce(v_result, '[]'::jsonb))));

  return jsonb_build_object('results', v_result);
end;
$function$;

revoke all on function public.rpc_file_inventory_v1(uuid, text, integer, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_file_inventory_v1(uuid, text, integer, integer)
  to authenticated;

comment on function public.rpc_file_inventory_v1(uuid, text, integer, integer) is
  'Owner/parent-only audited paginated file inventory metadata for one device. '
  'Every call appends one READ_SENSITIVE_DATA entry in the files category carrying '
  'the call params and the page size; raw event-table reads stay closed.';
commit;
