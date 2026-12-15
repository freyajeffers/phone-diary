#!/usr/bin/env python3
"""Assemble the R6 migration from the live definitions of the functions it replaces.

Every rebuilt function is extracted verbatim from the newest migration that defines it,
patched in one place, and written into the new file. Hand-retyping a body is how this
repository has silently dropped a guard before.
"""

from __future__ import annotations

import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
MIG = ROOT / "supabase" / "migrations"


def extract(path: pathlib.Path, signature: str) -> str:
    lines = path.read_text(encoding="utf-8").splitlines()
    start = None
    for i, line in enumerate(lines):
        if signature.lower() in line.lower():
            start = i
            break
    if start is None:
        raise SystemExit(f"{signature} not found in {path.name}")
    for j in range(start + 1, len(lines)):
        if lines[j].strip() == "$$;":
            return "\n".join(lines[start : j + 1])
    raise SystemExit(f"{signature} has no closing $$; in {path.name}")


def must_replace(body: str, old: str, new: str) -> str:
    if body.count(old) != 1:
        raise SystemExit(f"expected exactly one occurrence of:\n{old[:200]}\ngot {body.count(old)}")
    return body.replace(old, new)


def newest(pattern: str) -> pathlib.Path:
    found = sorted(MIG.glob(pattern))
    if not found:
        raise SystemExit(f"no migration matches {pattern}")
    return found[-1]


def newest_defining(function_name: str) -> pathlib.Path:
    """The newest migration that defines a function — not the newest that also created it once.

    A later migration may rebuild a body to add a guard (as 20261209220000 and 20261215090000 did
    for `rpc_update_device_info_v1`); extracting an older copy silently reverts it.
    """
    target = MIG / "20261215120000_r6_audit_hash_v2_clock_skew.sql"
    found = [
        path
        for path in sorted(MIG.glob("*.sql"))
        if path != target
        and f"function public.{function_name}".lower() in path.read_text(encoding="utf-8").lower()
    ]
    if not found:
        raise SystemExit(f"no migration defines {function_name}")
    return found[-1]


append_audit = extract(
    newest_defining("append_audit"), "create or replace function public.append_audit("
)
verify_audit = extract(
    newest_defining("verify_audit_chain"), "create or replace function public.verify_audit_chain("
)
bundle = extract(
    newest_defining("rpc_verification_bundle_v1"),
    "create or replace function public.rpc_verification_bundle_v1(",
)
ingest = extract(
    newest_defining("ingest_events_for_device"), "create or replace function public.ingest_events_for_device("
)
device_info = extract(
    newest_defining("rpc_update_device_info_v1"), "create or replace function public.rpc_update_device_info_v1("
)

# --- append_audit: hash_version 2, and the two columns the old formula omitted ---------
append_audit = must_replace(
    append_audit,
    """  v_payload := v_prev || '|' || p_action || '|' || coalesce(p_actor::text, '')
            || '|' || coalesce(p_target::text, '') || '|' || p_detail::text
            || '|' || v_created::text;""",
    """  -- v2 (R6-06): the historical formula carries neither `actor_type` nor `target_type`, so
  -- an entry rewritten from 'user' to 'device' — or retargeted from one device to another —
  -- kept a valid hash. v2 hashes every identity column the row carries, in a fixed order,
  -- behind a version tag so the two formulas can never be mistaken for one another. Rows
  -- written before this migration keep hash_version = 1 and the old formula, because a chain
  -- that cannot verify its own history is not evidence of anything.
  v_payload := 'v2|' || v_prev || '|' || coalesce(p_actor_type, '')
            || '|' || coalesce(p_actor::text, '') || '|' || p_action
            || '|' || coalesce(p_target_type, '')
            || '|' || coalesce(p_target::text, '') || '|' || p_detail::text
            || '|' || v_created::text;""",
)
append_audit = must_replace(
    append_audit,
    """  insert into public.audit_log (
    family_id, actor_type, actor_id, action, target_type, target_id,
    request_id, ip_hash, detail, prev_hash, entry_hash, created_at
  ) values (
    p_family, p_actor_type, p_actor, p_action, p_target_type, p_target,
    v_request_id, v_ip_hash, p_detail, v_prev, v_hash, v_created
  );""",
    """  insert into public.audit_log (
    family_id, actor_type, actor_id, action, target_type, target_id,
    request_id, ip_hash, detail, prev_hash, entry_hash, created_at, hash_version
  ) values (
    p_family, p_actor_type, p_actor, p_action, p_target_type, p_target,
    v_request_id, v_ip_hash, p_detail, v_prev, v_hash, v_created, 2
  );""",
)

# --- verify_audit_chain: recompute by version ------------------------------------------
verify_audit = must_replace(
    verify_audit,
    """    v_expect := encode(extensions.digest(
      v_prev || '|' || r.action || '|' || coalesce(r.actor_id::text, '')
      || '|' || coalesce(r.target_id::text, '') || '|' || r.detail::text
      || '|' || r.created_at::text, 'sha256'), 'hex');""",
    """    -- The row says which formula wrote it. Recomputing a v2 row with the v1 formula would
    -- report a faithful chain as broken, and the reverse; the tag is the only thing keeping
    -- the two worlds apart.
    if coalesce(r.hash_version, 1) >= 2 then
      v_expect := encode(extensions.digest(
        'v2|' || v_prev || '|' || coalesce(r.actor_type, '')
        || '|' || coalesce(r.actor_id::text, '') || '|' || r.action
        || '|' || coalesce(r.target_type, '')
        || '|' || coalesce(r.target_id::text, '') || '|' || r.detail::text
        || '|' || r.created_at::text, 'sha256'), 'hex');
    else
      v_expect := encode(extensions.digest(
        v_prev || '|' || r.action || '|' || coalesce(r.actor_id::text, '')
        || '|' || coalesce(r.target_id::text, '') || '|' || r.detail::text
        || '|' || r.created_at::text, 'sha256'), 'hex');
    end if;""",
)

# --- bundle: carry the version tag so an offline verifier can pick the formula ---------
bundle = must_replace(
    bundle,
    """           'prev_hash', k.prev_hash,
           'entry_hash', k.entry_hash""",
    """           'prev_hash', k.prev_hash,
           'entry_hash', k.entry_hash,
           'hash_version', k.hash_version""",
)

# --- ingest: server-anchored retention, and skew reported in the answer ----------------
ingest = must_replace(
    ingest,
    """  v_retention_days int;
begin""",
    """  v_retention_days int;
  v_skew interval;
  v_skew_ahead int := 0;
  v_skew_behind int := 0;
  v_skew_worst int := 0;
begin""",
)
ingest = must_replace(
    ingest,
    """  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = p_device), 7);""",
    """  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = p_device), 7);

  -- How far a client clock may drift before the batch's answer says so (R6-07). Configurable
  -- so a test can prove the report with a one-second budget, and floored so a phone whose NTP
  -- is a moment late does not look like one whose clock is wrong.
  v_skew := make_interval(secs => greatest(1, least(
    coalesce(nullif(current_setting('app.clock_skew_budget_seconds', true), '')::int, 7200),
    604800)));""",
)
ingest = must_replace(
    ingest,
    """           l.final_payload,
           -- The parent's choice. A blocked app is dropped here rather than
           -- stored and filtered on read: content never written cannot leak
           -- through an export, a backup, or a support request.
           l.observed_at + make_interval(days => v_retention_days)""",
    """           l.final_payload,
           -- The parent's choice, anchored to the SERVER's clock (R6-07). It used to be
           -- `observed_at + days`, which let a phone that reports a window closing tomorrow
           -- delete its own history today: retention_expires_at was the one field a client
           -- could set to erase evidence. A blocked app is still dropped here rather than
           -- stored and filtered on read: content never written cannot leak through an
           -- export, a backup, or a support request.
           now() + make_interval(days => v_retention_days)""",
)
ingest = must_replace(
    ingest,
    """  select count(*) into v_accepted from inserted;

  update public.devices set last_seen_at = now() where id = p_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days
  );""",
    """  select count(*) into v_accepted from inserted;

  -- Clock skew (R6-07), counted from the batch that was just offered.
  --
  -- No row is written for this, deliberately. A batch that is hours old is what a phone back
  -- from a dead battery looks like, and a receipt per such batch would manufacture a diary
  -- entry that describes the phone rather than the child — the one place this product refuses
  -- to invent data. The counts travel back in the answer, where the phone and the portal's
  -- sync state can act on them, and the durable control is the retention anchor above: a wrong
  -- clock can no longer shorten how long a row is kept. Telling a backlog apart from a clock
  -- that is simply wrong needs the phone's monotonic `elapsedRealtime` and boot counter, which
  -- is the half of R6-07 that lives on the device.
  with skewed as (
    select count(*) filter (where s.observed_at > now() + v_skew) as ahead,
           count(*) filter (where s.observed_at < now() - v_skew) as behind,
           coalesce(max(abs(extract(epoch from (s.observed_at - now())))::int), 0) as worst
    from jsonb_to_recordset(p_batch) as s(observed_at timestamptz)
    where s.observed_at is not null
  )
  select ahead, behind, worst into v_skew_ahead, v_skew_behind, v_skew_worst
  from skewed;

  update public.devices set last_seen_at = now() where id = p_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days,
    'clock_skew', jsonb_build_object(
      'ahead', coalesce(v_skew_ahead, 0),
      'behind', coalesce(v_skew_behind, 0),
      'budget_seconds', extract(epoch from v_skew)::int)
  );""",
)

# --- device info vocabulary ------------------------------------------------------------
device_info = must_replace(
    device_info,
    """    'apk_sha256'
  ];""",
    """    'apk_sha256',
    -- R4-02: battery-kill and standby evidence. A phone a vendor's battery manager has stopped
    -- waking looks exactly like a dead one to the silence watchdog; these two fields are how a
    -- parent — and the alert reader — can tell the difference.
    'battery_unrestricted', 'standby_bucket'
  ];""",
)
device_info = must_replace(
    device_info,
    """    'fold_posture',
      '[\"folded\", \"unfolded_flat\", \"tabletop\", \"book\", \"not_foldable\", \"unknown\"]'::jsonb
  );""",
    """    'fold_posture',
      '[\"folded\", \"unfolded_flat\", \"tabletop\", \"book\", \"not_foldable\", \"unknown\"]'::jsonb,
    'battery_unrestricted', '[\"true\", \"false\"]'::jsonb,
    'standby_bucket',
      '[\"active\", \"working_set\", \"frequent\", \"rare\", \"restricted\", \"never\", \"unknown\"]'::jsonb
  );""",
)

HEADER = """-- 20261215120000 — Rounds 3–6 hardening: a versioned audit hash, server-anchored
-- retention with a skew answer, and battery evidence on the device row.
--
-- Three findings from the Rounds 3–6 consolidation (reference/
-- R3-R6-AUDIT-CONSOLIDATION-AND-API33-BASELINE.md), each one a case where the database was the
-- half of the control that was missing:
--
--   R6-06  append_audit hashed neither `actor_type` nor `target_type`, so an entry could be
--          rewritten from a parent to the phone — or retargeted to another device — and the
--          chain still verified. New rows are hash_version 2 and cover every identity column
--          the row carries; rows written before this migration keep version 1 and the old
--          formula, because the history has to stay verifiable.
--   R6-07  `retention_expires_at` was `observed_at + days`, so the phone's own clock chose
--          when its history disappeared. The anchor is the server's `now()`, and every sync
--          answer says how far the batch's observed times sat from the server's clock.
--   R4-02  `devices.info` gains `battery_unrestricted` and `standby_bucket`, so the silence
--          watchdog and the portal can tell an OEM battery manager from a switched-off phone.
--
-- Every function below is rebuilt from the newest definition in this repository, not from an
-- older copy: a hand-retyped body once silently dropped a guard a later migration had added,
-- and pgTAP 13/48 is what caught it.

-- ---------------------------------------------------------------------------
-- 1. A versioned audit hash (R6-06)
-- ---------------------------------------------------------------------------
alter table public.audit_log
  add column if not exists hash_version smallint not null default 1;

alter table public.audit_log
  drop constraint if exists audit_log_hash_version_known;

alter table public.audit_log
  add constraint audit_log_hash_version_known check (hash_version in (1, 2));

comment on column public.audit_log.hash_version is
  'Which formula produced entry_hash: 1 = the historical prev|action|actor|target|detail|created payload, 2 = the same chain link plus actor_type and target_type behind a v2 tag (R6-06).';

"""

SECTIONS = {
    "append": """
-- append_audit writes version 2 from here on. The seven-argument signature is unchanged, so
-- every existing caller keeps working and nothing has to be re-plumbed.
""",
    "verify": """
-- verify_audit_chain recomputes each entry with the formula its own row names.
""",
    "bundle": """
-- The verification bundle carries `hash_version` beside each entry, so an offline verifier can
-- choose the formula instead of guessing it.
""",
    "ingest": """
-- ---------------------------------------------------------------------------
-- 2. Server-anchored retention and the skew answer (R6-07)
-- ---------------------------------------------------------------------------
""",
    "device_info": """
-- ---------------------------------------------------------------------------
-- 3. Battery evidence on the device row (R4-02)
-- ---------------------------------------------------------------------------
""",
}

out = [
    HEADER,
    SECTIONS["append"],
    append_audit,
    "\n",
    SECTIONS["verify"],
    verify_audit,
    "\n",
    SECTIONS["bundle"],
    bundle,
    "\n-- The bundle stays callable by any family member and nobody else.\n"
    "revoke all on function public.rpc_verification_bundle_v1(uuid, integer, integer)\n"
    "  from public, anon, authenticated;\n"
    "grant execute on function public.rpc_verification_bundle_v1(uuid, integer, integer)\n"
    "  to authenticated;\n",
    "\n",
    SECTIONS["ingest"],
    ingest,
    "\n",
    SECTIONS["device_info"],
    device_info,
    "\n",
    "\n-- The grants the patched function carried are restated beside it: `create or replace` does\n"
    "-- not reset an ACL, and a migration that forgets one leaves a previous grant in place by\n"
    "-- accident rather than on purpose.\n"
    "revoke all on function public.rpc_update_device_info_v1(jsonb) from public, anon;\n"
    "grant execute on function public.rpc_update_device_info_v1(jsonb) to authenticated;\n",
]

target = MIG / "20261215120000_r6_audit_hash_v2_clock_skew.sql"
target.write_text("\n".join(out), encoding="utf-8")
print(f"wrote {target.name} ({len(target.read_text(encoding='utf-8'))} bytes)")
for name, body in (
    ("append_audit", append_audit),
    ("verify_audit_chain", verify_audit),
    ("rpc_verification_bundle_v1", bundle),
    ("ingest_events_for_device", ingest),
    ("rpc_update_device_info_v1", device_info),
):
    print(f"  {name}: {len(body.splitlines())} lines")
