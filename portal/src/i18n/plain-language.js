// @ts-check
// Shared plain-language copy registry for Parent Portal.
//
// Mirrors `contracts/plain-language-copy.json` (enforced for exact equality by
// `portal/test/jargon-lint.test.mjs`) so Portal and Android use the exact same
// plain-language labels without requiring out-of-tree filesystem access at runtime
// (e.g., in isolated red-team harnesses, Docker Compose profiles, or Workers).

/**
 * @typedef {{
 *   version: number,
 *   commandKinds: Record<string, string>,
 *   commandStates: Record<string, string>,
 *   sensitiveReadCategories: Record<string, string>,
 *   custodyActions: Record<string, string>,
 *   updateOutcomes: Record<string, string>,
 *   auditTables: Record<string, string>,
 *   hardeningProfiles: Record<string, string>,
 *   attestationLevels: Record<string, string>,
 * }} PlainLanguageRegistry
 */

/** @type {Readonly<PlainLanguageRegistry>} */
export const PLAIN_LANGUAGE_REGISTRY = Object.freeze({
  version: 1,
  commandKinds: Object.freeze({
    pause: "Pause phone",
    resume: "Resume phone",
    lost_mode: "Lost mode",
    bonus_time: "Grant bonus time",
    override_allow: "Allow app temporarily",
    check_update: "Check for app update",
    day_override: "Change today's schedule",
    unenroll_device_owner: "Stop managing this phone",
    reset_device: "Reset phone",
    sync_now: "Check in now",
  }),
  commandStates: Object.freeze({
    pending: "Waiting",
    queued: "Waiting",
    delivered: "Received",
    applied: "Applied",
    rejected: "Not applied",
    expired: "Expired",
    failed: "Could not apply",
  }),
  sensitiveReadCategories: Object.freeze({
    diary: "Diary",
    export: "Data export",
    audit: "Integrity log",
    location: "Location",
    calls: "Call log",
    media: "Photos and media",
    sms: "Text messages",
    screen_text: "Screen text",
    records: "Records",
  }),
  custodyActions: Object.freeze({
    publish_policy: "Updating phone limits",
    delete_family: "Deleting the family",
    unenroll_device_owner: "Stopping phone management",
    reset_device: "Resetting the phone",
  }),
  updateOutcomes: Object.freeze({
    NEVER_CHECKED: "Never checked",
    NO_UPDATE: "Up to date",
    AVAILABLE: "Update available",
    AWAITING_PARENT: "Waiting for a parent to approve the update",
    AWAITING_PARENT_PIN: "Waiting for a parent to approve the next update",
    SUBMITTED: "Installing update",
    USER_ACTION_REQUIRED: "Waiting for confirmation on this phone",
    INSTALLED: "Installed",
    FAILED: "Update failed",
    HALTED: "Updates paused after repeated failures",
  }),
  auditTables: Object.freeze({
    events: "Activity record",
    captures: "Captured item",
    dead_letters: "Set-aside record",
    policy: "Limits policy",
    meta: "Phone note",
  }),
  hardeningProfiles: Object.freeze({
    minimal: "Basic",
    standard: "Standard",
    strict: "Strict",
    hardened: "Strict",
  }),
  attestationLevels: Object.freeze({
    strongbox: "Dedicated security chip",
    tee: "Built-in security hardware",
    software: "Software key (not hardware-backed)",
    unknown: "Not reported yet",
  }),
});

/**
 * Convert an unknown snake_case or kebab-case identifier into plain words as a safe fallback
 * so raw enum tokens never leak into primary family copy.
 *
 * @param {unknown} raw
 * @param {string} fallback
 * @returns {string}
 */
function humanizeFallback(raw, fallback) {
  const cleaned = String(raw ?? "")
    .trim()
    .replace(/[_-]+/g, " ")
    .replace(/\s+/g, " ");
  if (!cleaned) return fallback;
  return cleaned.charAt(0).toUpperCase() + cleaned.slice(1).toLowerCase();
}

/**
 * @param {Record<string, string>} map
 * @param {unknown} key
 * @param {string} fallback
 * @param {{ caseMode?: "lower" | "upper" }} [options]
 * @returns {string}
 */
function lookup(map, key, fallback, { caseMode = "lower" } = {}) {
  const text = String(key ?? "").trim();
  if (!text) return fallback;
  const normalized = caseMode === "upper" ? text.toUpperCase() : text.toLowerCase();
  if (Object.hasOwn(map, normalized)) return map[normalized];
  if (Object.hasOwn(map, text)) return map[text];
  return humanizeFallback(text, fallback);
}

/** @param {unknown} kind */
export function commandKindLabel(kind) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.commandKinds, kind, "Phone action");
}

/** @param {unknown} state */
export function commandStateLabel(state) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.commandStates, state, "Unknown");
}

/** @param {unknown} category */
export function sensitiveReadCategoryLabel(category) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.sensitiveReadCategories, category, "Records");
}

/** @param {unknown} action */
export function custodyActionLabel(action) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.custodyActions, action, "Family change");
}

/** @param {unknown} outcome */
export function updateOutcomeLabel(outcome) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.updateOutcomes, outcome, "Unknown", { caseMode: "upper" });
}

/** @param {unknown} table */
export function auditTableLabel(table) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.auditTables, table, "Record");
}

/** @param {unknown} profile */
export function hardeningProfileLabel(profile) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.hardeningProfiles, profile, "Unknown");
}

/** @param {unknown} level */
export function attestationLevelLabel(level) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.attestationLevels, level, "Not reported yet");
}
