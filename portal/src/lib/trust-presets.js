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

/**
 * Age-tiered starter policy templates for the Limits page.
 *
 * Unlike the trust-level presets on `/policy/advanced` (which leave app budgets and
 * bedtime untouched), starter templates give a parent a ready-made draft for a newly
 * paired phone: daily budgets for detected non-system apps, an optional managed bedtime
 * window, and the matching trust level. They still only build a draft preview — nothing
 * is published until the parent reviews and submits the Limits form.
 */
export const STARTER_TEMPLATES = Object.freeze([
  {
    id: "guided",
    name: "Guided",
    audience: "Younger child",
    dailyBudgetMinutes: 30,
    bedtime: Object.freeze({ start: "20:00", end: "07:00" }),
    summary: "30m/day per app, 20:00–07:00 bedtime on managed phones, and locked debugging.",
  },
  {
    id: "balanced",
    name: "Balanced",
    audience: "Pre-teen",
    dailyBudgetMinutes: 60,
    bedtime: Object.freeze({ start: "21:30", end: "07:00" }),
    summary: "1h/day per app, 21:30–07:00 bedtime on managed phones, and new-app approval on.",
  },
  {
    id: "autonomous",
    name: "Autonomous",
    audience: "Teen",
    dailyBudgetMinutes: 120,
    bedtime: Object.freeze({ start: "22:30", end: "07:00" }),
    summary: "2h/day per app, 22:30–07:00 bedtime on managed phones, and new-app quarantine off.",
  },
]);

/** @param {string} id */
export function starterTemplate(id) {
  return STARTER_TEMPLATES.find((template) => template.id === String(id ?? "")) ?? null;
}

/** @param {any} body */
function rulesOf(body) {
  return body && typeof body === "object" && !Array.isArray(body) && body.rules && typeof body.rules === "object"
    ? body.rules
    : {};
}

/**
 * Apply trust-level device_owner changes to a shallow copy of `owner`, preserving
 * nested structures like `auto_update.repo_url` and `quarantine.approved`.
 *
 * @param {Record<string, any>} owner
 * @param {Record<string, any>} changes
 * @returns {{owner: Record<string, any>, changes: Array<{path: string, before: any, after: any, sentence: string}>}}
 */
export function applyTrustOwnerChanges(owner, changes) {
  const nextOwner = { ...owner };
  /** @type {Array<{path: string, before: any, after: any, sentence: string}>} */
  const list = [];
  for (const [key, value] of Object.entries(changes)) {
    if (key === "quarantine_enabled") {
      const existingQuarantine =
        nextOwner.quarantine && typeof nextOwner.quarantine === "object" && !Array.isArray(nextOwner.quarantine)
          ? nextOwner.quarantine
          : null;
      // Absent quarantine means enabled by default (matches managedDevicePolicyDefaults).
      const current = existingQuarantine ? existingQuarantine.enabled !== false : true;
      if (current === value) continue;
      nextOwner.quarantine = { ...(existingQuarantine ?? {}), enabled: value };
      list.push({
        path: "device_owner.quarantine.enabled",
        before: current,
        after: value,
        sentence: describeOwnerChange(key, value),
      });
      continue;
    }
    const existing = nextOwner[key];
    // `auto_update` is a boolean or an object in the document; both mean the same switch
    // here, and rewriting an object to a bare boolean would drop a repository URL.
    const current = key === "auto_update" && existing && typeof existing === "object" ? existing.enabled !== false : existing;
    if (current === value) continue;
    nextOwner[key] = key === "auto_update" && existing && typeof existing === "object" ? { ...existing, enabled: value } : value;
    list.push({
      path: `device_owner.${key}`,
      before: current,
      after: value,
      sentence: describeOwnerChange(key, value),
    });
  }
  return { owner: nextOwner, changes: list };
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
    const applied = applyTrustOwnerChanges(owner, changes);
    next.device_owner = applied.owner;
    list.push(...applied.changes);
  }

  return { body: next, level, changes: list };
}

/**
 * Build a draft starter policy for the Limits page.
 *
 * Preserves `rules.exceptions` (including `emergency_calling`), `rules.collection`,
 * `rules.capture`, off-phone app limits, and all existing `device_owner` blocks
 * (including `CARRIED_OWNER_BLOCKS` like `calendar`, `location_profiles`, `study_presets`).
 *
 * @param {any} body
 * @param {string} id
 * @param {{installedApps?: any[], usageOnlyApps?: string[], managed?: boolean}} [opts]
 * @returns {{body: any, template: any, level: any, changes: Array<{path: string, before: any, after: any, sentence: string}>, bedtime: {start: string, end: string} | null, noAppsYet: boolean} | null}
 */
export function applyStarterTemplate(body, id, { installedApps = [], usageOnlyApps = [], managed = false } = {}) {
  const template = starterTemplate(id);
  const level = trustLevel(id);
  const ownerChanges = trustLevelChanges(id);
  if (!template || !level || ownerChanges === null) return null;

  const source = body && typeof body === "object" && !Array.isArray(body) ? body : {};
  const priorRules = rulesOf(source);
  const exceptions = Array.isArray(priorRules.exceptions) ? [...priorRules.exceptions] : [];
  if (!exceptions.some((entry) => entry && entry.kind === "emergency_calling")) {
    exceptions.push({ kind: "emergency_calling" });
  }

  const next = {
    ...source,
    rules: {
      ...priorRules,
      exceptions,
    },
  };

  /** @type {Array<{path: string, before: any, after: any, sentence: string}>} */
  const list = [];

  const beforeLevel = next.rules.trust_level ?? "";
  next.rules.trust_level = level.id;
  if (beforeLevel !== level.id) {
    list.push({
      path: "rules.trust_level",
      before: beforeLevel,
      after: level.id,
      sentence: `Trust level ${beforeLevel ? `moves from “${beforeLevel}”` : "is set"} to “${level.id}”.`,
    });
  }

  const listed = new Set(installedApps.map((app) => app?.package).filter(Boolean));
  const targetPackages = [
    ...installedApps
      .filter((app) => app && app.package && !app.removed && !app.is_system)
      .map((app) => String(app.package)),
    ...usageOnlyApps.filter((pkg) => pkg && !listed.has(pkg)).map((pkg) => String(pkg)),
  ].filter((pkg, index, all) => all.indexOf(pkg) === index);

  const existingApps = Array.isArray(priorRules.apps) ? priorRules.apps : [];
  const noAppsYet = targetPackages.length === 0;
  if (!noAppsYet) {
    const budgetSeconds = template.dailyBudgetMinutes * 60;
    const priorByPkg = new Map(existingApps.map((entry) => [entry?.package, Number(entry?.daily_budget_seconds)]));
    const targetSet = new Set(targetPackages);
    const preservedApps = existingApps.filter((entry) => entry?.package && !targetSet.has(entry.package));
    const starterApps = targetPackages.map((pkg) => ({
      package: pkg,
      daily_budget_seconds: budgetSeconds,
    }));
    next.rules.apps = [...starterApps, ...preservedApps];

    const changedCount = targetPackages.filter((pkg) => priorByPkg.get(pkg) !== budgetSeconds).length;
    if (changedCount > 0) {
      list.push({
        path: "rules.apps",
        before: existingApps.length,
        after: next.rules.apps.length,
        sentence: `Daily limit set to ${template.dailyBudgetMinutes} minutes for ${changedCount === 1 ? "1 app" : `${changedCount} apps`}.`,
      });
    }
  } else {
    next.rules.apps = [...existingApps];
  }

  const existingOwner =
    next.device_owner && typeof next.device_owner === "object" && !Array.isArray(next.device_owner)
      ? { ...next.device_owner }
      : null;
  let bedtime = null;
  if (existingOwner || managed) {
    const applied = applyTrustOwnerChanges(existingOwner ?? {}, ownerChanges);
    const nextOwner = applied.owner;
    list.push(...applied.changes);

    const priorBedtime = nextOwner.bedtime && typeof nextOwner.bedtime === "object" ? nextOwner.bedtime : null;
    bedtime = { start: template.bedtime.start, end: template.bedtime.end };
    if (priorBedtime?.start !== bedtime.start || priorBedtime?.end !== bedtime.end) {
      nextOwner.bedtime = bedtime;
      list.push({
        path: "device_owner.bedtime",
        before: priorBedtime ? `${priorBedtime.start}–${priorBedtime.end}` : "",
        after: `${bedtime.start}–${bedtime.end}`,
        sentence: `Bedtime is set to ${bedtime.start}–${bedtime.end}.`,
      });
    }
    next.device_owner = nextOwner;
  }

  return { body: next, template, level, changes: list, bedtime, noAppsYet };
}

/** @param {string} key @param {any} value */
function describeOwnerChange(key, value) {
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
        ? "New apps are held for parent approval before they can open."
        : "New apps are no longer held for approval before they can open.";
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
