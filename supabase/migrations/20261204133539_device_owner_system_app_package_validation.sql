-- Tighten allowed system-app package validation without editing an applied migration.
begin;

do $migration$
declare
  v_definition text;
  v_old text := $$select 1 from jsonb_array_elements_text(v_value -> 'allow') p where length(trim(p)) = 0$$;
  v_new text := $$select 1 from jsonb_array_elements_text(v_value -> 'allow') p where p !~ v_pattern$$;
begin
  select pg_get_functiondef('public.policy_device_owner_issues(jsonb)'::regprocedure)
    into v_definition;
  if position(v_old in v_definition) = 0 then
    raise exception using
      errcode = 'PT500',
      message = 'policy_device_owner_issues definition drifted',
      detail = 'expected allowed-system-app validation clause was not found';
  end if;
  execute replace(v_definition, v_old, v_new);
end
$migration$;

commit;
