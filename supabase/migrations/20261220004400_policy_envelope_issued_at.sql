-- Keep the outer v2 policy envelope's issued_at identical to the signed value.
-- The historical publish function stamped the outer field with a second now(),
-- producing an unsigned timestamp that disagreed with signed_payload.

do $migration$
declare
  v_def text;
  v_old_declaration text := $old_declaration$
  v_cosign jsonb;
$old_declaration$;
  v_new_declaration text := $new_declaration$
  v_cosign jsonb;
  v_signed_issued_at text;
$new_declaration$;
  v_old_gate text := $old_gate$
  v_cosign := public.pd_policy_cosignature_gate(v_family, p_body, p_parent_cosignature);
$old_gate$;
  v_new_gate text := $new_gate$
  v_cosign := public.pd_policy_cosignature_gate(v_family, p_body, p_parent_cosignature);

  -- Copy the exact RFC 3339 text from the bytes that were signed. Do not
  -- re-render through timestamptz: that would discard the signed precision and
  -- spelling. The v2 entry point validates this payload before delegation.
  if p_envelope_version = 2 and p_signed_payload is not null then
    v_signed_issued_at :=
      convert_from(
        substring(
          decode(p_signed_payload, 'base64')
          from octet_length(convert_to('PD_POLICY_V1', 'UTF8')) + 2
        ),
        'UTF8'
      )::jsonb ->> 'issued_at';
  end if;
$new_gate$;
  v_old_issued_at text := $old_issued_at$
      'issued_at', now(),
      'envelope_version', p_envelope_version
$old_issued_at$;
  v_new_issued_at text := $new_issued_at$
      'issued_at', coalesce(to_jsonb(v_signed_issued_at), to_jsonb(now())),
      'envelope_version', p_envelope_version
$new_issued_at$;
begin
  select pg_get_functiondef(
    'public.pd_publish_policy_cosigned(uuid,integer,jsonb,text,text,integer,text,jsonb)'::regprocedure
  ) into v_def;

  if position(v_old_declaration in v_def) = 0
     or position(v_old_gate in v_def) = 0
     or position(v_old_issued_at in v_def) = 0 then
    raise exception 'policy publish function drifted; refusing issued_at patch';
  end if;

  v_def := replace(v_def, v_old_declaration, v_new_declaration);
  v_def := replace(v_def, v_old_gate, v_new_gate);
  v_def := replace(v_def, v_old_issued_at, v_new_issued_at);
  execute v_def;
end;
$migration$;
