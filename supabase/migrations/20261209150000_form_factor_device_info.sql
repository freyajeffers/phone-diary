-- Multi-form-factor evidence: what kind of device this is, beside what it can collect.
--
-- A phone application that is installed on a tablet has one recurring problem and one
-- silent one. The recurring problem is layout, and the frame answers it. The silent one is
-- the portal's: a parent looking at a phone-shaped row cannot tell that this is a Wi-Fi
-- tablet with no SIM (so the SMS-shaped silence is hardware, not permission), or a shared
-- tablet where a policy provisioned for one user does not cover the other profile, or a
-- foldable whose posture decided the layout they are reading.
--
-- These fields join `devices.info` rather than a new table because they are the same class
-- of fact as `model` and `sdk_int`: bounded, non-identifying claims the phone makes about
-- itself, refreshed each sync. A new table would be a second place to look for "what is
-- this phone".
--
-- Rebuilt from the live definition (20261207122000), not from an older copy: the
-- device_owner_* fields and `battery_pct` were added to the whitelist after the first
-- version of this function was written, and a hand-retyped body once silently dropped a
-- later addition in this repository. Every key below is a closed vocabulary, validated the
-- way `battery_pct` is — a typo is dropped rather than stored, so a dashboard never has to
-- render a word nobody defined.
create or replace function public.rpc_update_device_info_v1(p_info jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_clean jsonb := '{}'::jsonb;
  v_key text;
  v_value text;
  v_allowed text[] := array[
    'manufacturer', 'model', 'device', 'product', 'brand', 'hardware',
    'sdk_int', 'release', 'security_patch', 'locale', 'timezone',
    'screen_width_px', 'screen_height_px', 'density_dpi', 'abi',
    'app_version', 'install_id', 'device_owner',
    'device_owner_hardening_profile', 'device_owner_affiliation_ids',
    'device_owner_expected_affiliation_id', 'device_owner_affiliation_verified',
    'device_owner_restrictions', 'device_owner_update_outcome',
    'device_owner_update_checked_at', 'device_owner_update_candidate_version',
    'battery_pct',
    -- W10-02: the form-factor snapshot.
    'form_factor', 'window_size_class', 'telephony_capabilities',
    'fold_capable', 'freeform_windows', 'multi_user_posture',
    'attestation_posture', 'fold_posture', 'fold_posture_at'
  ];
  -- The words each of those keys may carry. An empty object means "any bounded text".
  v_vocabulary jsonb := jsonb_build_object(
    'form_factor', '["phone", "tablet", "desktop", "unknown"]'::jsonb,
    'window_size_class', '["compact", "medium", "expanded", "large", "extra_large"]'::jsonb,
    'telephony_capabilities', '["none", "voice_sms", "voice_sms_data"]'::jsonb,
    'fold_capable', '["true", "false"]'::jsonb,
    'freeform_windows', '["true", "false"]'::jsonb,
    'multi_user_posture',
      '["single_user", "primary_of_many", "secondary_user", "managed_profile", "unknown"]'::jsonb,
    'attestation_posture', '["strongbox", "tee", "virtual", "unknown"]'::jsonb,
    'fold_posture',
      '["folded", "unfolded_flat", "tabletop", "book", "not_foldable", "unknown"]'::jsonb
  );
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_info) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'info must be an object';
  end if;

  foreach v_key in array v_allowed loop
    v_value := nullif(btrim(p_info ->> v_key), '');
    if v_value is not null then
      -- A percentage is 0..100 and nothing else. A malformed value is dropped rather than
      -- stored, because the silence alert reads this column to decide whether to speak.
      if v_key = 'battery_pct' and v_value !~ '^(100|[0-9]{1,2})$' then
        continue;
      end if;
      -- An epoch that is not digits is not a time. Bounded length as well: this is a
      -- reading of the phone's own clock, not a place to paste a date string.
      if v_key = 'fold_posture_at' and v_value !~ '^[0-9]{1,14}$' then
        continue;
      end if;
      -- A closed vocabulary is closed: the phone's client and this function agree on the
      -- words, and a future client that invents one gets it dropped, not rendered.
      if v_vocabulary ? v_key then
        if not ((v_vocabulary -> v_key) ? v_value) then
          continue;
        end if;
      end if;
      -- Bound every value: this is metadata, not a place to hide a payload.
      v_clean := v_clean || jsonb_build_object(v_key, left(v_value, 128));
    end if;
  end loop;

  if v_clean = '{}'::jsonb then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'no recognised fields';
  end if;

  update public.devices
     set info = info || v_clean,
         -- Keep the columns the rest of the system reads in step with the bag.
         model = coalesce(nullif(v_clean ->> 'model', ''), model),
         app_version = coalesce(nullif(v_clean ->> 'app_version', ''), app_version),
         os_version = coalesce(nullif(v_clean ->> 'release', ''), os_version),
         timezone = coalesce(nullif(v_clean ->> 'timezone', ''), timezone),
         last_seen_at = now()
   where id = v_device;

  return jsonb_build_object('ok', true, 'fields', (select count(*) from jsonb_object_keys(v_clean)));
end;
$$;

comment on function public.rpc_update_device_info_v1(jsonb) is
  'Updates bounded device metadata, including Device Owner evidence and the W10-02 form-factor snapshot.';

revoke all on function public.rpc_update_device_info_v1(jsonb) from public, anon;
grant execute on function public.rpc_update_device_info_v1(jsonb) to authenticated;
