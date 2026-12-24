-- SS-06 forward correction: make the two accepted snapshot envelope keys explicit.
--
-- The live ingest implementation is replaced here rather than rewriting an
-- already-applied migration. Keep the complete current function body intact and
-- add the key-presence predicate before validating the coalesced canonical
-- payload. This prevents a future change to the coalesce expression from
-- accidentally treating an unrelated value as a snapshot.

do $$
declare
  v_definition text;
  v_old text := $needle$
            and l.snapshot_payload is not null
            and not public.pd_content_should_strip($needle$;
  v_new text := $needle$
            and l.final_payload ?| array['snapshot', 'screen_snapshot']
            and l.snapshot_payload is not null
            and not public.pd_content_should_strip($needle$;
begin
  select pg_get_functiondef(
    'public.ingest_events_for_device(uuid, jsonb)'::regprocedure
  ) into v_definition;

  if position(v_old in v_definition) = 0 then
    raise exception
      'ingest_events_for_device definition did not contain the expected snapshot validation';
  end if;

  v_definition := replace(v_definition, v_old, v_new);
  execute v_definition;
end
$$;

-- Keep the device-facing RPC definition explicit. Snapshot extraction and
-- storage happen in ingest_events_for_device above; this wrapper remains the
-- authenticated device entry point and preserves its existing error contract.
create or replace function public.rpc_ingest_events_v1(p_batch jsonb)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_device uuid := public.current_device_id();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  return public.ingest_events_for_device(v_device, p_batch);
end;
$$;

revoke all on function public.rpc_ingest_events_v1(jsonb) from public, anon;
grant execute on function public.rpc_ingest_events_v1(jsonb) to authenticated;
