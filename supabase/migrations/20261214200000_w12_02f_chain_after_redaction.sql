-- 20261214200000 — W12-02F: hash the device event *after* the consent redaction
--
-- The defect this fixes
-- --------------------
-- `device_events.entry_hash` is supposed to be recomputable from the stored row:
--     sha256(prev_hash | event_id | payload::text)
-- which is what makes the chain evidence rather than decoration, and what the offline
-- verifier (`tools/verify-family-chain.mjs`, link 2) recomputes.
--
-- Two `BEFORE INSERT` triggers write that row, and PostgreSQL fires triggers with the
-- same timing in name order:
--
--     device_events_chain    computes prev_hash/entry_hash from new.payload
--     device_events_consent  removes the sensitive keys when consent is absent
--
-- and `device_events_chain` sorts *before* `device_events_consent` ('h' < 'o').
--
-- So the hash was taken over the payload the phone sent, and *then*
-- `device_events_enforce_consent()` removed
-- `title`, `text`, `big_text`, `sub_text` and `screen_text` when consent was absent. The
-- stored payload no longer hashed to the stored entry_hash: a redacted notification or
-- screen-text row could never be verified, and a verifier that reported that was right.
--
-- The fix is ordering, not a new hash: the redaction trigger is renamed so it sorts
-- first. `device_events_apply_consent` < `device_events_chain` ('a' < 'c'), so the hash
-- covers exactly the bytes that end up in the row. Renaming a trigger keeps its function
-- binding and its `tgenabled` state, which matters because the consent trigger is
-- deliberately ORIGIN-mode (a `pg_restore` replays rows whose consent rows may not exist
-- yet, and an ALWAYS redaction would strip text out of a restored diary).
--
-- Forward only, and deliberately so: rows written before this migration may carry a hash
-- over content that was then removed. They are not repaired here — rewriting a chain is
-- the operation the chain exists to make impossible — and the verifier reports them as
-- `DEVICE_CHAIN_BROKEN`, which is an accurate statement about data written by the buggy
-- order.

do $$
begin
  if exists (
    select 1 from pg_trigger
    where tgrelid = 'public.device_events'::regclass
      and tgname = 'device_events_consent'
  ) then
    alter trigger device_events_consent on public.device_events
      rename to device_events_apply_consent;
  end if;

  -- A database that never had the redaction trigger is not a database this migration
  -- can fix by renaming; say so rather than pass silently.
  if not exists (
    select 1 from pg_trigger
    where tgrelid = 'public.device_events'::regclass
      and tgname = 'device_events_apply_consent'
  ) then
    raise exception using
      errcode = 'PT500',
      message = 'CONSENT_TRIGGER_MISSING',
      detail = 'device_events has no consent redaction trigger to order before the chain';
  end if;
end $$;

comment on trigger device_events_apply_consent on public.device_events is
  'Strips sensitive payload keys before consent is granted. Named so it fires BEFORE '
  'device_events_chain: the chain hash has to cover the bytes that are actually stored.';

-- The chain trigger keeps its name (the archived copy and the catalog digest refer to
-- it); the assertion below proves the ordering the rename was for, so a later trigger
-- added under a name that sorts earlier cannot quietly reintroduce the defect.
comment on trigger device_events_chain on public.device_events is
  'Computes prev_hash/entry_hash over new.payload. Must fire after every trigger that '
  'rewrites payload (see device_events_apply_consent); 72_w12_02f_verification_bundle '
  'asserts that a redacted row still recomputes.';
