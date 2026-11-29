-- Push endpoints are attacker-controlled strings that make the Edge Function
-- perform an outbound POST. An https:// prefix alone still permits the cloud
-- metadata address and every private range, so registration now refuses them.

-- A push endpoint must be a public HTTPS URL. Shared by registration so a bad
-- endpoint never reaches the delivery worker.
create or replace function public.is_public_push_endpoint(p_endpoint text)
returns boolean
language plpgsql
immutable
set search_path = public, pg_temp
as $$
declare
  v_url text := lower(btrim(coalesce(p_endpoint, '')));
  v_rest text;
  v_host text;
  v_octets text[];
  v_a int;
  v_b int;
begin
  if v_url !~ '^https://' then return false; end if;
  v_rest := substring(v_url from '^https://(.*)$');
  v_host := split_part(v_rest, '/', 1);
  if v_host like '%@%' then v_host := split_part(v_host, '@', 2); end if;
  if v_host like '[%' then
    v_host := substring(v_host from '^\[([^]]+)\]');
  else
    v_host := split_part(v_host, ':', 1);
  end if;
  if v_host is null or v_host = '' then return false; end if;
  if v_host = 'localhost' or v_host like '%.localhost' or v_host like '%.internal' then
    return false;
  end if;

  if v_host ~ '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$' then
    v_octets := string_to_array(v_host, '.');
    if array_length(v_octets, 1) <> 4 then return false; end if;
    if exists (select 1 from unnest(v_octets) o where o::int > 255) then return false; end if;
    v_a := v_octets[1]::int;
    v_b := v_octets[2]::int;
    if v_a = 0 or v_a = 10 or v_a = 127
       or (v_a = 100 and v_b between 64 and 127)
       or (v_a = 169 and v_b = 254)
       or (v_a = 172 and v_b between 16 and 31)
       or (v_a = 192 and v_b = 168)
       or (v_a = 198 and v_b in (18, 19))
       or v_a >= 224 then
      return false;
    end if;
  elsif v_host like '%:%' then
    if v_host in ('::', '::1') or v_host like 'fc%' or v_host like 'fd%'
       or v_host like 'fe8%' or v_host like 'fe9%' or v_host like 'fea%'
       or v_host like 'feb%' or v_host like '::ffff:%' then
      return false;
    end if;
  end if;
  return true;
end;
$$;

comment on function public.is_public_push_endpoint(text) is
  'True only for an HTTPS URL without a literal private, loopback, link-local or reserved host.';

create or replace function public.rpc_register_push_v1(
  p_distributor text,
  p_endpoint text,
  p_auth_secret text default null,
  p_p256dh text default null,
  p_auth text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_distributor text := btrim(coalesce(p_distributor, ''));
  v_endpoint text := btrim(coalesce(p_endpoint, ''));
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if length(v_distributor) < 1 or length(v_distributor) > 64 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'distributor must be 1..64 characters';
  end if;

  -- A push endpoint is an HTTPS URL by definition; anything else is either a
  -- mistake or an attempt to make the server POST somewhere it should not.
  if v_endpoint not like 'https://%' or length(v_endpoint) < 12 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'endpoint must be an https URL';
  end if;

  -- https:// is necessary but not sufficient: 169.254.169.254 is HTTPS-shaped
  -- and is the cloud metadata service. Refuse literal private, loopback,
  -- link-local and reserved addresses before the row is stored. DNS names that
  -- later resolve inward must be handled by egress policy; the Edge Function
  -- revalidates at delivery time and disables redirects.
  if not public.is_public_push_endpoint(v_endpoint) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'endpoint must be a public https URL';
  end if;

  if (p_p256dh is null) <> (p_auth is null) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'webpush keys must be supplied together';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  insert into public.push_endpoints (
    device_id, family_id, distributor, endpoint, auth_secret, p256dh, auth
  ) values (
    v_device, v_family, v_distributor, v_endpoint,
    nullif(btrim(coalesce(p_auth_secret, '')), ''),
    nullif(btrim(coalesce(p_p256dh, '')), ''),
    nullif(btrim(coalesce(p_auth, '')), '')
  )
  on conflict (device_id) do update
    set distributor = excluded.distributor,
        endpoint = excluded.endpoint,
        auth_secret = excluded.auth_secret,
        p256dh = excluded.p256dh,
        auth = excluded.auth,
        status = 'active',
        failure_count = 0,
        updated_at = now();

  perform public.append_audit(
    v_family, 'device', v_device, 'REGISTER_PUSH', 'device', v_device,
    jsonb_build_object('distributor', v_distributor,
                       'encrypted', p_p256dh is not null));

  return jsonb_build_object('ok', true, 'distributor', v_distributor,
                            'encrypted', p_p256dh is not null);
end;
$$;
