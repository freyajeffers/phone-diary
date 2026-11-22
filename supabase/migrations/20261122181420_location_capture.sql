-- location_capture — how often a position is taken, and from which sensor
--
-- Location was one sample per sync cycle, which quietly made the sync interval the
-- sampling interval: a parent could not ask for a fix every five minutes without
-- also quintupling every other upload, and could not ask for one an hour.
--
-- Two settings now:
--   location_seconds    how often a position is attempted (60 s .. 24 h)
--   location_providers  which sources may be used (gps, network, passive, fused)
--
-- `fused` is accepted because some devices expose it, but on a de-Googled phone it
-- is simply absent — the collector falls back to what exists rather than failing.
-- A provider the platform does not have is dropped on the device, not treated as
-- an error: the alternative is a policy that records nothing because one name was
-- wrong for one phone.

-- ---------------------------------------------------------------------------
-- Reading the provider list
-- ---------------------------------------------------------------------------
create or replace function public.policy_location_providers_v1(p_body jsonb)
returns text[]
language sql
immutable
as $$
  with allowed as (
    select unnest(array['gps', 'network', 'passive', 'fused']) as provider
  ), requested as (
    select distinct lower(trim(value)) as provider
    from jsonb_array_elements_text(
           case
             when jsonb_typeof(p_body #> '{rules,capture,location_providers}') = 'array'
               then p_body #> '{rules,capture,location_providers}'
             when (p_body #>> '{rules,capture,location_providers}') is not null
               then jsonb_build_array(p_body #>> '{rules,capture,location_providers}')
             else '[]'::jsonb
           end)
  )
  select coalesce(
    array_agg(r.provider order by array_position(array['gps','network','passive','fused'], r.provider)),
    -- No usable provider given: a fix from either of the two that every phone has.
    array['gps', 'network']
  )
  from requested r
  join allowed a on a.provider = r.provider;
$$;

comment on function public.policy_location_providers_v1(jsonb) is
  'Providers the policy allows, filtered to the known set. Unknown names are dropped.';

-- ---------------------------------------------------------------------------
-- The capture block gains the two location settings
-- ---------------------------------------------------------------------------
create or replace function public.policy_capture_v1(p_body jsonb)
returns jsonb
language sql
immutable
as $$
  select jsonb_build_object(
    'screen_text_seconds', public.policy_capture_interval(p_body, 'screen_text_seconds', 10, 5, 600),
    'app_open_seconds', public.policy_capture_interval(p_body, 'app_open_seconds', 10, 1, 3600),
    'usage_reseed_seconds', public.policy_capture_interval(p_body, 'usage_reseed_seconds', 600, 60, 3600),
    'sync_minutes', public.policy_capture_interval(p_body, 'sync_minutes', 15, 15, 240),
    -- Fifteen minutes: frequent enough to answer "where is she now", sparse enough
    -- that a day is 96 points rather than a track.
    'location_seconds', public.policy_capture_interval(p_body, 'location_seconds', 900, 60, 86400),
    'location_providers', to_jsonb(public.policy_location_providers_v1(p_body))
  );
$$;

revoke all on function public.policy_capture_v1(jsonb) from public, anon;
grant execute on function public.policy_capture_v1(jsonb) to authenticated;

revoke all on function public.policy_location_providers_v1(jsonb) from public, anon;
grant execute on function public.policy_location_providers_v1(jsonb) to authenticated;
