-- consent_payload_redaction — keep the deployed trigger history intact
--
-- The original trigger predated the screen_text payload key and only knew the
-- notification text/big_text fields. This forward-only replacement protects all
-- sensitive fields emitted by current and legacy producers on every insert path.

create or replace function public.device_events_enforce_consent()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_category text;
  v_granted boolean;
begin
  -- Infer the sensitive category from the event itself when an older client omits
  -- consent_category, and override a misleading metadata-only label when text
  -- keys are present. The gate must not depend on a client-supplied string.
  v_category := case
    when new.event_type = 'SCREEN_TEXT' then 'screen_text'
    when new.event_type = 'NOTIFICATION_POSTED'
      and (coalesce(new.payload, '{}'::jsonb) ?| array['title', 'text', 'big_text', 'sub_text'])
      then 'notification_text'
    else new.consent_category
  end;

  if v_category is null
     or v_category not in ('notification_text', 'screen_text') then
    return new;
  end if;

  -- The newest consent row wins; absence means not granted.
  select c.enabled into v_granted
  from public.permission_consents c
  where c.device_id = new.device_id
    and c.category = v_category
  order by c.created_at desc
  limit 1;

  if coalesce(v_granted, false) then
    return new;
  end if;

  -- Without consent the metadata still arrives — that a screen was read, when,
  -- and in which app — but none of the text. Keep every producer's sensitive
  -- field name here so direct inserts and future ingestors cannot bypass the gate.
  new.payload := new.payload - 'title' - 'text' - 'big_text' - 'sub_text' - 'screen_text';
  return new;
end;
$$;
