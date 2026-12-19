-- file_system collection category — the policy may ask for file metadata
--
-- The storage/filesystem feature (KB-FS-01) needs a policy that can require the
-- phone's file inventory: without a category the policy cannot ask for the
-- collection, and the request is refused before any of the file RPCs matter.
-- The contract (`contracts/policy.schema.json`) and the database predicate are
-- one list in two places; this migration moves the database half so the two
-- cannot disagree, in the same change set as the contract edit.
--
-- This is a forward-only replacement of `policy_category_allowed()` from its
-- newest body (`20261209220000_s0_1b2_r12_p1p2.sql`): every existing category
-- keeps its place, and `file_system` joins at the end. Everything downstream of
-- the predicate is untouched on purpose:
--
--   * `rpc_validate_policy_v1` calls the predicate, so a policy body whose
--     `rules.collection.required` names `file_system` validates and publishes.
--   * `rpc_record_consent_v1` calls the same predicate, so the child can
--     consent to the category. Its capability `case` maps `file_system` to no
--     Android capability yet — the media/file storage permissions land with the
--     consent-category card (KB-FS-01 §2) — so a consent row is recorded the
--     same way `comms` is: the gap surfaces in `device_collection_gaps` rather
--     than being invented away.
--   * `device_collection_gaps` and the awaiting reporting treat a required
--     category with no matching event as "awaiting", which is the honest state
--     for a phone that has not reported a FILE_INVENTORY yet; those event types
--     arrive with the event-ingest card.
--   * Pre-existing categories still validate, and unknown categories are still
--     rejected: the predicate stays a closed allowlist.

create or replace function public.policy_category_allowed(p_category text)
returns boolean
language sql
immutable
set search_path = public, pg_temp
as $$
  select p_category in (
    'usage', 'screen', 'notifications', 'notification_text',
    'location', 'location_precise', 'location_coarse', 'screen_text',
    'sms_metadata', 'sms_text', 'call_log',
    'comms',
    'file_system'
  );
$$;

comment on function public.policy_category_allowed(text) is
  'The closed set of collection categories: what a policy may require and what a child may consent to. One list, so the two can never disagree.';
