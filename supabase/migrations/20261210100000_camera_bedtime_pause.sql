-- Phase 19 adaptive controls: the bedtime camera switch.
--
-- Additive, like every earlier policy migration: the body of `policy_device_owner_issues`
-- from 20261209170000 is reproduced here unchanged and one block is added. The camera is a
-- boolean inside an object (`camera.disabled_during_bedtime`) rather than a bare boolean,
-- because a bare `camera: true` would be a switch whose meaning changed the day a second
-- camera rule arrived — and a policy document is read by phones that are years old.
--
-- A block that cannot be read is an error rather than a silent default: this switch turns a
-- camera off, so a typo has to be refused at publish time instead of quietly doing nothing
-- while the portal shows a checked box.
begin;

create or replace function public.policy_device_owner_issues(p_body jsonb)
returns jsonb
language plpgsql
immutable
as $$
declare
  v_owner jsonb := p_body -> 'device_owner';
  v_issues jsonb := '[]'::jsonb;
  v_value jsonb;
  v_item text;
  v_pattern constant text := '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$';
  v_clock constant text := '^([01][0-9]|2[0-3]):[0-5][0-9]$';
begin
  if v_owner is null then
    return v_issues;
  end if;
  if jsonb_typeof(v_owner) <> 'object' then
    return jsonb_build_array(jsonb_build_object(
      'path', 'device_owner', 'code', 'NOT_OBJECT', 'severity', 'error'));
  end if;

  v_value := v_owner -> 'auto_update';
  if v_value is not null then
    if jsonb_typeof(v_value) = 'boolean' then
      null;
    elsif jsonb_typeof(v_value) = 'object' then
      if v_value -> 'enabled' is not null and jsonb_typeof(v_value -> 'enabled') <> 'boolean' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.auto_update.enabled', 'code', 'NOT_BOOLEAN', 'severity', 'error');
      end if;
      if v_value -> 'repo_url' is not null and (
        jsonb_typeof(v_value -> 'repo_url') <> 'string'
        or v_value ->> 'repo_url' !~ '^https://fdroid\.freyajeffers\.rocks/repo/?$'
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.auto_update.repo_url', 'code', 'INVALID_REPOSITORY', 'severity', 'error');
      end if;
      if v_value -> 'curated_pkgs' is not null and jsonb_typeof(v_value -> 'curated_pkgs') <> 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.auto_update.curated_pkgs', 'code', 'NOT_ARRAY', 'severity', 'error');
      elsif v_value -> 'curated_pkgs' is not null and exists (
        select 1 from jsonb_array_elements_text(v_value -> 'curated_pkgs') p where p !~ v_pattern
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.auto_update.curated_pkgs', 'code', 'INVALID_PACKAGE', 'severity', 'error');
      end if;
    else
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.auto_update', 'code', 'NOT_BOOLEAN_OR_OBJECT', 'severity', 'error');
    end if;
  end if;

  v_value := v_owner -> 'hardening_profile';
  if v_value is not null and (jsonb_typeof(v_value) <> 'string'
      or v_value #>> '{}' not in ('dev', 'standard', 'strict')) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.hardening_profile', 'code', 'UNKNOWN_PROFILE', 'severity', 'error');
  end if;

  foreach v_item in array array['lock_debugging', 'lock_factory_reset', 'lock_tethering'] loop
    v_value := v_owner -> v_item;
    if v_value is not null and jsonb_typeof(v_value) <> 'boolean' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.' || v_item, 'code', 'NOT_BOOLEAN', 'severity', 'error');
    end if;
  end loop;

  v_value := v_owner -> 'enforcement_mode';
  if v_value is not null and (jsonb_typeof(v_value) <> 'string'
      or v_value #>> '{}' not in ('overlay', 'suspend', 'hybrid')) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.enforcement_mode', 'code', 'UNKNOWN_ENFORCEMENT_MODE', 'severity', 'error');
  end if;

  v_value := v_owner -> 'private_dns_host';
  if v_value is not null and v_value <> 'null'::jsonb then
    if jsonb_typeof(v_value) <> 'string'
       or length(v_value #>> '{}') not between 1 and 253
       or v_value #>> '{}' ~ '[[:space:]/:]'
       or v_value #>> '{}' ~ '^[0-9]+(\.[0-9]+){3}$'
       or v_value #>> '{}' !~ '^[A-Za-z0-9][A-Za-z0-9-]*(\.[A-Za-z0-9][A-Za-z0-9-]*)+$'
       or v_value #>> '{}' ~ '(^|\.)-'
       or v_value #>> '{}' ~ '-(\.|$)'
       or exists (
         select 1
         from regexp_split_to_table(v_value #>> '{}', '\.') as dns_label
         where length(dns_label) > 63
       ) then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.private_dns_host', 'code', 'INVALID_HOSTNAME', 'severity', 'error');
    end if;
  end if;

  v_value := v_owner -> 'system_apps';
  if v_value is not null then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.system_apps', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      if v_value -> 'restore' is not null and jsonb_typeof(v_value -> 'restore') <> 'boolean' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.system_apps.restore', 'code', 'NOT_BOOLEAN', 'severity', 'error');
      end if;
      foreach v_item in array array['hidden', 'hide'] loop
        if v_value -> v_item is not null and jsonb_typeof(v_value -> v_item) <> 'array' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.system_apps.' || v_item, 'code', 'NOT_ARRAY', 'severity', 'error');
        elsif v_value -> v_item is not null and exists (
          select 1 from jsonb_array_elements_text(v_value -> v_item) p
          where p !~ v_pattern
        ) then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.system_apps.' || v_item, 'code', 'INVALID_PACKAGE', 'severity', 'error');
        end if;
      end loop;
      if v_value -> 'allow' is not null and jsonb_typeof(v_value -> 'allow') <> 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.system_apps.allow', 'code', 'NOT_ARRAY', 'severity', 'error');
      elsif v_value -> 'allow' is not null and exists (
        select 1 from jsonb_array_elements_text(v_value -> 'allow') p where p !~ v_pattern
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.system_apps.allow', 'code', 'INVALID_PACKAGE', 'severity', 'error');
      end if;
    end if;
  end if;

  v_value := v_owner -> 'focus_lock_task';
  if v_value is not null then
    if jsonb_typeof(v_value) = 'boolean' then
      null;
    elsif jsonb_typeof(v_value) = 'object' then
      if v_value -> 'enabled' is not null and jsonb_typeof(v_value -> 'enabled') <> 'boolean' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.focus_lock_task.enabled', 'code', 'NOT_BOOLEAN', 'severity', 'error');
      end if;
      foreach v_item in array array['packages', 'allow_packages'] loop
        if v_value -> v_item is not null and jsonb_typeof(v_value -> v_item) <> 'array' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.focus_lock_task.' || v_item, 'code', 'NOT_ARRAY', 'severity', 'error');
        elsif v_value -> v_item is not null and exists (
          select 1 from jsonb_array_elements_text(v_value -> v_item) p where p !~ v_pattern
        ) then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.focus_lock_task.' || v_item, 'code', 'INVALID_PACKAGE', 'severity', 'error');
        end if;
      end loop;
    else
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.focus_lock_task', 'code', 'NOT_BOOLEAN_OR_OBJECT', 'severity', 'error');
    end if;
  end if;

  v_value := v_owner -> 'bedtime';
  if v_value is not null and (
    jsonb_typeof(v_value) <> 'object'
    or jsonb_typeof(v_value -> 'start') <> 'string'
    or jsonb_typeof(v_value -> 'end') <> 'string'
    or v_value ->> 'start' !~ v_clock
    or v_value ->> 'end' !~ v_clock
    or v_value ->> 'start' = v_value ->> 'end'
  ) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.bedtime', 'code', 'INVALID_WINDOW', 'severity', 'error');
  end if;

  v_value := null;
  if jsonb_typeof(v_owner -> 'focus_lock_task') = 'object' then
    v_value := v_owner #> '{focus_lock_task,schedule}';
  end if;
  if v_value is not null and (
    jsonb_typeof(v_value) <> 'object'
    or jsonb_typeof(v_value -> 'start') <> 'string'
    or jsonb_typeof(v_value -> 'end') <> 'string'
    or v_value ->> 'start' !~ v_clock
    or v_value ->> 'end' !~ v_clock
    or v_value ->> 'start' = v_value ->> 'end'
  ) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'device_owner.focus_lock_task.schedule', 'code', 'INVALID_WINDOW', 'severity', 'error');
  end if;

  v_value := v_owner -> 'always_on_vpn';
  if v_value is not null and v_value <> 'null'::jsonb then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.always_on_vpn', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      if v_value -> 'package' is null or jsonb_typeof(v_value -> 'package') <> 'string'
         or v_value ->> 'package' !~ v_pattern then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.always_on_vpn.package', 'code', 'INVALID_PACKAGE', 'severity', 'error');
      end if;
      if v_value -> 'lockdown' is not null and jsonb_typeof(v_value -> 'lockdown') <> 'boolean' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.always_on_vpn.lockdown', 'code', 'NOT_BOOLEAN', 'severity', 'error');
      end if;
      foreach v_item in array array['allowlist', 'exempt'] loop
        if v_value -> v_item is not null and jsonb_typeof(v_value -> v_item) <> 'array' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.always_on_vpn.' || v_item, 'code', 'NOT_ARRAY', 'severity', 'error');
        elsif v_value -> v_item is not null and exists (
          select 1 from jsonb_array_elements_text(v_value -> v_item) p where p !~ v_pattern
        ) then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.always_on_vpn.' || v_item, 'code', 'INVALID_PACKAGE', 'severity', 'error');
        end if;
      end loop;
    end if;
  end if;

  v_value := v_owner -> 'frp_account_ids';
  if v_value is not null then
    if jsonb_typeof(v_value) <> 'array' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.frp_account_ids', 'code', 'NOT_ARRAY', 'severity', 'error');
    elsif jsonb_array_length(v_value) > 10 or exists (
      select 1 from jsonb_array_elements_text(v_value) account_id
      where account_id !~ '^[^@[:space:]]+@[^@[:space:]]+\.[^@[:space:]]+$'
    ) then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.frp_account_ids', 'code', 'INVALID_ACCOUNT_ID', 'severity', 'error');
    end if;
  end if;

  -- 2.1 Browser and third-party managed application configuration.
  -- `setApplicationRestrictions` writes a typed bundle into a package the policy does not
  -- own. The shape is closed here because the browser reads it blindly: an unknown key is
  -- ignored by the browser, so a typo would leave incognito available with no error anywhere.
  v_value := v_owner -> 'browser_policy';
  if v_value is not null then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.browser_policy', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      foreach v_item in array array['enabled', 'safe_search', 'youtube_restricted'] loop
        if v_value -> v_item is not null and jsonb_typeof(v_value -> v_item) <> 'boolean' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.browser_policy.' || v_item, 'code', 'NOT_BOOLEAN', 'severity', 'error');
        end if;
      end loop;
      if v_value -> 'packages' is not null and jsonb_typeof(v_value -> 'packages') <> 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.browser_policy.packages', 'code', 'NOT_ARRAY', 'severity', 'error');
      elsif v_value -> 'packages' is not null and jsonb_array_length(v_value -> 'packages') > 8 then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.browser_policy.packages', 'code', 'TOO_MANY', 'severity', 'error');
      elsif v_value -> 'packages' is not null and exists (
        select 1 from jsonb_array_elements_text(v_value -> 'packages') p where p !~ v_pattern
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.browser_policy.packages', 'code', 'INVALID_PACKAGE', 'severity', 'error');
      end if;
    end if;
  end if;

  -- 2.3 Wi-Fi, eSIM and prepaid-data guardrails.
  -- The five booleans become user restrictions; the floor and the allowlist are the Android
  -- 13 network-policy calls. A network name is the platform's own bound (1-32 characters,
  -- no control characters) — spaces and punctuation are legitimate in an SSID.
  v_value := v_owner -> 'network_guardrails';
  if v_value is not null then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.network_guardrails', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      if v_owner #> '{network_guardrails,min_wifi_security}' is not null and (
        jsonb_typeof(v_owner #> '{network_guardrails,min_wifi_security}') <> 'string'
        or v_owner #>> '{network_guardrails,min_wifi_security}' not in ('open', 'personal', 'enterprise')
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.network_guardrails.min_wifi_security',
          'code', 'UNKNOWN_WIFI_SECURITY', 'severity', 'error');
      end if;
      foreach v_item in array array[
        'lock_wifi_config', 'lock_airplane_mode', 'lock_data_roaming',
        'lock_mobile_network_config', 'lock_location_config'
      ] loop
        if v_owner #> ('{network_guardrails,' || v_item || '}')::text[] is not null then
          if jsonb_typeof(v_owner #> ('{network_guardrails,' || v_item || '}')::text[]) <> 'boolean' then
            v_issues := v_issues || jsonb_build_object(
              'path', 'device_owner.network_guardrails.' || v_item,
              'code', 'NOT_BOOLEAN', 'severity', 'error');
          end if;
        end if;
      end loop;
      foreach v_item in array array['wifi_ssid_allowlist', 'ssids'] loop
        if v_owner #> ('{network_guardrails,' || v_item || '}')::text[] is not null then
          if jsonb_typeof(v_owner #> ('{network_guardrails,' || v_item || '}')::text[]) <> 'array' then
            v_issues := v_issues || jsonb_build_object(
              'path', 'device_owner.network_guardrails.' || v_item,
              'code', 'NOT_ARRAY', 'severity', 'error');
          elsif jsonb_array_length(v_owner #> ('{network_guardrails,' || v_item || '}')::text[]) > 8 then
            v_issues := v_issues || jsonb_build_object(
              'path', 'device_owner.network_guardrails.' || v_item,
              'code', 'TOO_MANY', 'severity', 'error');
          elsif exists (
            select 1
            from jsonb_array_elements_text(
              v_owner #> ('{network_guardrails,' || v_item || '}')::text[]
            ) as ssid
            where length(ssid) not between 1 and 32
               or ssid ~ '[[:cntrl:]]'
          ) then
            v_issues := v_issues || jsonb_build_object(
              'path', 'device_owner.network_guardrails.' || v_item,
              'code', 'INVALID_SSID', 'severity', 'error');
          end if;
        end if;
      end loop;
    end if;
  end if;

  -- 2.4 The Android update policy.
  -- A windowed policy must name a window the platform accepts: a real clock time whose
  -- minutes are 00 or 30, and a start that differs from its end. Everything else can only
  -- be expressed as the fallback window, and a fallback the parent did not choose is exactly
  -- the silent difference this validator exists to prevent.
  v_value := v_owner -> 'os_update';
  if v_value is not null then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.os_update', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      if v_value -> 'mode' is not null and (
        jsonb_typeof(v_value -> 'mode') <> 'string'
        or v_value ->> 'mode' not in ('automatic', 'windowed', 'freeze')
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.os_update.mode', 'code', 'UNKNOWN_UPDATE_MODE', 'severity', 'error');
      end if;
      if v_value -> 'stale_after_days' is not null then
        if jsonb_typeof(v_value -> 'stale_after_days') <> 'number' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.os_update.stale_after_days',
            'code', 'OUT_OF_RANGE', 'severity', 'error');
        elsif (v_value ->> 'stale_after_days')::numeric not between 1 and 90 then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.os_update.stale_after_days',
            'code', 'OUT_OF_RANGE', 'severity', 'error');
        end if;
      end if;
      if v_value -> 'window' is not null then
        if jsonb_typeof(v_value -> 'window') <> 'object'
           or jsonb_typeof(v_value #> '{window,start}') <> 'string'
           or jsonb_typeof(v_value #> '{window,end}') <> 'string'
           or v_value #>> '{window,start}' !~ v_clock
           or v_value #>> '{window,end}' !~ v_clock
           or v_value #>> '{window,start}' = v_value #>> '{window,end}' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.os_update.window', 'code', 'INVALID_WINDOW', 'severity', 'error');
        elsif substring(v_value #>> '{window,start}' from 4 for 2) not in ('00', '30')
           or substring(v_value #>> '{window,end}' from 4 for 2) not in ('00', '30') then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.os_update.window', 'code', 'WINDOW_NOT_ON_HALF_HOUR', 'severity', 'error');
        end if;
      end if;
    end if;
  end if;

  -- 2.5 The bedtime camera switch.
  -- One boolean inside an object, and the object is refused rather than coerced: `"true"`,
  -- `1` and `"yes"` are all what a JSON writer produces by accident, and none of them is what
  -- the phone reads. A `false` here is explicit permission and is accepted.
  v_value := v_owner -> 'camera';
  if v_value is not null then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.camera', 'code', 'NOT_OBJECT', 'severity', 'error');
    elsif v_value -> 'disabled_during_bedtime' is not null
          and jsonb_typeof(v_value -> 'disabled_during_bedtime') <> 'boolean' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.camera.disabled_during_bedtime',
        'code', 'NOT_BOOLEAN', 'severity', 'error');
    end if;
  end if;

  return v_issues;
end;
$$;

revoke all on function public.policy_device_owner_issues(jsonb) from public, anon;
grant execute on function public.policy_device_owner_issues(jsonb) to authenticated;

commit;
