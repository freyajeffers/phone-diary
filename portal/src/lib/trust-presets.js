// @ts-check
// Trust-level presets: the four postures a family moves through as a child grows.
//
// The vocabulary is the feature. "Guided" and "graduated" are the ends of a story a parent
// is already telling — my child is nine, my child is sixteen — and a settings page that
// speaks only in booleans asks her to translate. This module holds the ladder, the one
// sentence per rung, and the small, explicit set of device-owner changes each rung makes.
//
// Two deliberate limits on what a preset may do:
//
//   * It never publishes. It pre-fills the advanced editor and says which fields it would
//     change, field by field, before anything is signed. A preset that silently rewrote a
//     document is a parent losing a setting she cannot name.
//   * It never touches per-app limits, bedtime or collection. Those are decisions about a
//     particular child on a particular week; a ladder that guessed them would be wrong in
//     the one place being wrong is expensive. What a rung changes is the *shape* of the
//     management — debugging, enforcement, updates — and the recorded level.
//
// Graduation is the last rung because it ends the ladder: the archive download and the
// Device Owner hand-back live on the policy page beside it, and the preset itself only
// records the level so the portal can say "this phone has graduated" rather than guessing.

export const TRUST_LEVELS = Object.freeze([
  {
    id: "guided",
    name: "Guided",
    summary: "A parent sets the limits; the phone keeps debugging and updates out of a child's reach.",
    sentence: "Best for a younger child: every app limit is yours, and the phone will not let the child install or debug a way around them.",
    managed: true,
  },
  {
    id: "balanced",
    name: "Balanced",
    summary: "Limits stay, but the phone stops treating the child as a suspect.",
    sentence: "Best for a child who keeps to the rules: the same limits, with debugging left available so a broken app can be fixed.",
    managed: true,
  },
  {
    id: "autonomous",
    name: "Autonomous",
    summary: "The child manages their own time; the guard is a safety net rather than a wall.",
    sentence: "Best for a teenager: limits are still there if you set them, but the phone is no longer locked down.",
    managed: true,
  },
  {
    id: "graduated",
    name: "Graduated",
    summary: "Take the archive and hand the phone back.",
    sentence: "The last step: download the diary and policy history, then remove Device Owner from the phone. Nothing is deleted by this rung.",
    managed: false,
  },
]);

/** @param {string} id */
export function trustLevel(id) {
  return TRUST_LEVELS.find((level) => level.id === String(id ?? "")) ?? null;
}

/**
 * The device-owner fields a rung changes. Each value is the level's posture; `undefined`
 * means "leave what the family chose".
 *
 * `lock_debugging` is the one field that moves in both directions: guided turns it on, and
 * every later rung turns it off, because debugging is how a person fixes a phone without
 * this portal. It never touches `lock_factory_reset`: that setting is guarded by the linter
 * and is not a thing a growth milestone should flip.
 *
 * @param {string} id
 * @returns {Record<string, any> | null}
 */
export function trustLevelChanges(id) {
  switch (id) {
    case "guided":
      return {
        lock_debugging: true,
        enforcement_mode: "overlay",
        hardening_profile: "standard",
        auto_update: true,
        quarantine_enabled: true,
      };
    case "balanced":
      return {
        lock_debugging: false,
        enforcement_mode: "overlay",
        auto_update: true,
        quarantine_enabled: true,
      };
    case "autonomous":
      return {
        lock_debugging: false,
        enforcement_mode: "overlay",
        auto_update: true,
        quarantine_enabled: false,
      };
    case "graduated":
      // The rung records itself; the archive and the hand-back are explicit actions on the
      // page, not something a preset does to a signed document.
      return {};
    default:
      return null;
  }
}

/** @param {any} body */
function rulesOf(body) {
  return body && typeof body === "object" && !Array.isArray(body) && body.rules && typeof body.rules === "object"
    ? body.rules
    : {};
}

/**
 * Apply a rung to a document, returning the new document and the changes it would make.
 *
 * The result is a *draft*: the caller renders it, the parent reads the change list and
 * presses Publish, and the ordinary path (signature, revision, linter) runs unchanged.
 *
 * @param {any} body the policy body currently in force, or the current draft
 * @param {string} id
 * @returns {{body: any, level: any, changes: Array<{path: string, before: any, after: any, sentence: string}>} | null}
 */
export function applyTrustPreset(body, id) {
  const level = trustLevel(id);
  const changes = trustLevelChanges(id);
  if (!level || changes === null) return null;

  const source = body && typeof body === "object" ? body : {};
  const next = { ...source, rules: { ...rulesOf(source) } };
  const before = next.rules.trust_level ?? "";
  next.rules.trust_level = level.id;

  /** @type {Array<{path: string, before: any, after: any, sentence: string}>} */
  const list = [];
  if (before !== level.id) {
    list.push({
      path: "rules.trust_level",
      before,
      after: level.id,
      sentence: `Trust level ${before ? `moves from “${before}”` : "is set"} to “${level.id}”.`,
    });
  }

  const owner = next.device_owner && typeof next.device_owner === "object" && !Array.isArray(next.device_owner)
    ? { ...next.device_owner }
    : null;
  if (owner) {
    for (const [key, value] of Object.entries(changes)) {
      if (key === "quarantine_enabled") {
        // Quarantine lives under `device_owner.quarantine.enabled` and defaults to on when
        // absent, matching `managedDevicePolicyDefaults` so an approved allowlist survives.
        const existingQuarantine =
          owner.quarantine && typeof owner.quarantine === "object" && !Array.isArray(owner.quarantine)
            ? owner.quarantine
            : null;
        const current = existingQuarantine ? existingQuarantine.enabled !== false : true;
        if (current === value) continue;
        owner.quarantine = { ...(existingQuarantine ?? {}), enabled: value };
        list.push({
          path: "device_owner.quarantine_enabled",
          before: current,
          after: value,
          sentence: describeOwnerChange(key, value),
        });
        continue;
      }
      const existing = owner[key];
      // `auto_update` is a boolean or an object in the document; both mean the same switch
      // here, and rewriting an object to a bare boolean would drop a repository URL.
      const current = key === "auto_update" && existing && typeof existing === "object" ? existing.enabled !== false : existing;
      if (current === value) continue;
      owner[key] = key === "auto_update" && existing && typeof existing === "object" ? { ...existing, enabled: value } : value;
      list.push({
        path: `device_owner.${key}`,
        before: current,
        after: value,
        sentence: describeOwnerChange(key, value),
      });
    }
    next.device_owner = owner;
  }

  return { body: next, level, changes: list };
}

/** @param {string} key @param {any} value */
export function describeOwnerChange(key, value) {
  switch (key) {
    case "lock_debugging":
      return value ? "Debugging is locked, so the phone cannot be attached to a computer to install an app." : "Debugging is unlocked, so a broken app can be repaired from a computer.";
    case "enforcement_mode":
      return "Over-budget apps are covered by the block screen and keep their saved state, rather than being suspended.";
    case "hardening_profile":
      return "Hardening returns to the standard profile.";
    case "auto_update":
      return value ? "Phone Diary keeps itself up to date." : "Phone Diary no longer updates itself.";
    case "quarantine_enabled":
      return value
        ? "Newly installed apps wait for a parent's approval before they can open."
        : "Newly installed apps open right away without waiting for a parent's approval.";
    default:
      return `${key} is set to ${String(value)}.`;
  }
}

/**
 * The one sentence the page shows above the change list, for the level being previewed.
 * @param {string} id
 */
export function trustPresetLede(id) {
  return trustLevel(id)?.sentence ?? "";
}
