// @ts-check
// Guided post-pairing policy setup wizard: pure state, starter presets, validation,
// policy document assembly, and plain-language preview descriptions.
//
// All wizard outputs map onto existing policy fields (`rules.trust_level`, `rules.apps`,
// `rules.exceptions`, and `device_owner`) with no schema additions.

import {
  APP_BUDGET_EXACT,
  APP_BUDGET_PRESETS,
  BEDTIME_WINDOW,
  appBudgetPreset,
  readAppBudget,
  readDailyWindow,
} from "./policy-editor.js";
import { TRUST_LEVELS, applyTrustPreset, describeOwnerChange, trustLevel } from "./trust-presets.js";
import { packageDisplayLabel } from "./usage.js";

/** Package id of Phone Diary itself, excluded from starter per-app limits. */
const SELF_PACKAGE = "com.jeffers.phonediary";

/** The three starter postures offered in Step 1 (excluding Graduated). */
export const SETUP_POSTURES = Object.freeze(
  TRUST_LEVELS.filter((level) => level.id !== "graduated").map((level) => {
    switch (level.id) {
      case "guided":
        return Object.freeze({
          ...level,
          bedtimeStart: "20:30",
          bedtimeEnd: "07:00",
          defaultAppMinutes: 30,
          defaultBudgetPreset: "30",
        });
      case "balanced":
        return Object.freeze({
          ...level,
          bedtimeStart: "21:30",
          bedtimeEnd: "07:00",
          defaultAppMinutes: 60,
          defaultBudgetPreset: "60",
        });
      case "autonomous":
        return Object.freeze({
          ...level,
          bedtimeStart: "22:30",
          bedtimeEnd: "07:00",
          defaultAppMinutes: null,
          defaultBudgetPreset: "unlimited",
        });
      default:
        return Object.freeze({
          ...level,
          bedtimeStart: "21:30",
          bedtimeEnd: "07:00",
          defaultAppMinutes: 60,
          defaultBudgetPreset: "60",
        });
    }
  }),
);

/** @param {string} id */
export function setupPosture(id) {
  return SETUP_POSTURES.find((item) => item.id === String(id ?? "").trim()) ?? null;
}

/**
 * Whether a device still needs initial policy setup.
 *
 * True when the latest revision has no per-app limits (`apps.length === 0`) and no
 * recorded `rules.trust_level`.
 *
 * @param {any} revisionOrBody
 * @returns {boolean}
 */
export function needsPolicySetup(revisionOrBody) {
  const body =
    revisionOrBody && typeof revisionOrBody === "object" && !Array.isArray(revisionOrBody) && "body" in revisionOrBody
      ? revisionOrBody.body
      : revisionOrBody;
  const rules =
    body && typeof body === "object" && !Array.isArray(body) && body.rules && typeof body.rules === "object"
      ? body.rules
      : {};
  const apps = Array.isArray(rules.apps) ? rules.apps : [];
  const level = String(rules.trust_level ?? "").trim();
  return apps.length === 0 && level === "";
}

/**
 * Form-safe key for a package name, matching `views/device-summary.js#fieldKey`.
 * @param {string} pkg
 */
export function setupAppKey(pkg) {
  return String(pkg ?? "").replace(/[^A-Za-z0-9]/g, "_");
}

/**
 * Reported non-system apps eligible for starter daily limits.
 *
 * @param {any[]} installedApps
 * @returns {Array<{package: string, label: string}>}
 */
export function starterAppsForDevice(installedApps = []) {
  const seen = new Set();
  /** @type {Array<{package: string, label: string}>} */
  const list = [];
  for (const app of Array.isArray(installedApps) ? installedApps : []) {
    if (!app || app.removed || app.is_system) continue;
    const pkg = String(app.package ?? app.package_name ?? "").trim();
    if (!pkg || pkg === SELF_PACKAGE || seen.has(pkg)) continue;
    seen.add(pkg);
    list.push({
      package: pkg,
      label: packageDisplayLabel(pkg, app.label),
    });
  }
  return list;
}

/**
 * Build initial Step 2 draft selections from a chosen posture and device inventory.
 *
 * @param {string} levelId
 * @param {{installedApps?: any[], managed?: boolean}} [opts]
 * @returns {{trustLevel: string, bedtimeStart: string, bedtimeEnd: string, apps: Array<{package: string, label: string, key: string, preset: string, exact: string, minutes: number | null}>}}
 */
export function starterDraftForPosture(levelId, { installedApps = [], managed = false } = {}) {
  const posture = setupPosture(levelId) ?? SETUP_POSTURES[1];
  const reported = starterAppsForDevice(installedApps);
  return {
    trustLevel: posture.id,
    bedtimeStart: managed ? posture.bedtimeStart : "",
    bedtimeEnd: managed ? posture.bedtimeEnd : "",
    apps: reported.map((app) => ({
      package: app.package,
      label: app.label,
      key: setupAppKey(app.package),
      preset: posture.defaultBudgetPreset,
      exact: "",
      minutes: posture.defaultAppMinutes,
    })),
  };
}

/**
 * Parse and validate Step 2 form fields into a normalized setup draft.
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} form
 * @param {{installedApps?: any[], managed?: boolean}} [opts]
 * @returns {{draft: {trustLevel: string, bedtimeStart: string, bedtimeEnd: string, apps: Array<{package: string, label: string, key: string, preset: string, exact: string, minutes: number | null}>}, problems: Array<{field: string, message: string}>}}
 */
export function parseStep2Form(form, { installedApps = [], managed = false } = {}) {
  const rawLevel = String(form?.get?.("trust_level") ?? "").trim();
  const posture = setupPosture(rawLevel) ?? SETUP_POSTURES[1];
  const reported = starterAppsForDevice(installedApps);
  /** @type {Array<{field: string, message: string}>} */
  const problems = [];

  let bedtimeStart = "";
  let bedtimeEnd = "";
  if (managed) {
    bedtimeStart = String(form?.get?.(BEDTIME_WINDOW.startField) ?? "").trim();
    bedtimeEnd = String(form?.get?.(BEDTIME_WINDOW.endField) ?? "").trim();
    const bedtime = readDailyWindow(form, BEDTIME_WINDOW);
    problems.push(...bedtime.problems);
  }

  const presetValues = new Set([APP_BUDGET_EXACT, ...APP_BUDGET_PRESETS.map((item) => item.value)]);
  const apps = reported.map((app) => {
    const key = setupAppKey(app.package);
    const rawPreset = String(form?.get?.(`minutes_${key}`) ?? "").trim();
    const rawExact = String(form?.get?.(`minutes_exact_${key}`) ?? "").trim();
    if (rawPreset === "") {
      return {
        package: app.package,
        label: app.label,
        key,
        preset: "unlimited",
        exact: "",
        minutes: null,
      };
    }
    const budget = readAppBudget(form, key);
    if (budget.limit === "invalid") {
      problems.push({
        field: `minutes_${key}`,
        message: `Minutes for ${app.label} must be between 0 and 1440`,
      });
      return {
        package: app.package,
        label: app.label,
        key,
        preset: presetValues.has(rawPreset) ? rawPreset : APP_BUDGET_EXACT,
        exact: rawExact || (presetValues.has(rawPreset) ? "" : rawPreset),
        minutes: null,
      };
    }
    if (budget.limit === "unlimited") {
      return {
        package: app.package,
        label: app.label,
        key,
        preset: "unlimited",
        exact: "",
        minutes: null,
      };
    }
    const resolvedPreset = presetValues.has(rawPreset) ? rawPreset : appBudgetPreset(budget.minutes);
    return {
      package: app.package,
      label: app.label,
      key,
      preset: resolvedPreset,
      exact: resolvedPreset === APP_BUDGET_EXACT ? String(budget.minutes) : "",
      minutes: budget.minutes,
    };
  });

  return {
    draft: {
      trustLevel: posture.id,
      bedtimeStart,
      bedtimeEnd,
      apps,
    },
    problems,
  };
}

/**
 * Assemble the candidate policy body from the current revision and wizard draft.
 *
 * Uses only existing policy fields (`rules.trust_level`, `rules.apps`, `rules.exceptions`,
 * and `device_owner`). Never invents `device_owner` for an unmanaged phone.
 *
 * @param {any} currentBody
 * @param {{trustLevel: string, bedtimeStart?: string, bedtimeEnd?: string, apps?: Array<{package: string, minutes: number | null}>}} draft
 * @param {{managed?: boolean, installedApps?: any[]}} [opts]
 * @returns {any}
 */
export function buildSetupPolicyBody(currentBody, draft, { managed = false, installedApps = [] } = {}) {
  const source = currentBody && typeof currentBody === "object" && !Array.isArray(currentBody) ? currentBody : {};
  const existingRules = source.rules && typeof source.rules === "object" && !Array.isArray(source.rules) ? source.rules : {};
  const exceptions = Array.isArray(existingRules.exceptions) ? [...existingRules.exceptions] : [];
  if (!exceptions.some((item) => item && item.kind === "emergency_calling")) {
    exceptions.push({ kind: "emergency_calling" });
  }

  /** @type {Array<{package: string, daily_budget_seconds: number}>} */
  const apps = [];
  for (const item of Array.isArray(draft?.apps) ? draft.apps : []) {
    if (!item?.package || item.minutes === null || item.minutes === undefined) continue;
    const minutes = Number(item.minutes);
    if (!Number.isFinite(minutes) || minutes < 0 || minutes > 1440) continue;
    apps.push({ package: item.package, daily_budget_seconds: Math.round(minutes * 60) });
  }

  // Carry forward any pre-existing rules for packages not in the reported list.
  const reportedPackages = new Set(starterAppsForDevice(installedApps).map((a) => a.package));
  for (const prior of Array.isArray(existingRules.apps) ? existingRules.apps : []) {
    const pkg = prior?.package;
    if (!pkg || reportedPackages.has(pkg) || apps.some((a) => a.package === pkg)) continue;
    apps.push(prior);
  }

  const hasOwnerBlock =
    source.device_owner && typeof source.device_owner === "object" && !Array.isArray(source.device_owner);
  /** @type {any} */
  const seeded = {
    ...source,
    rules: {
      ...existingRules,
      apps,
      exceptions,
    },
  };
  if (managed || hasOwnerBlock) {
    seeded.device_owner = hasOwnerBlock ? { ...source.device_owner } : {};
  }

  const preset = applyTrustPreset(seeded, draft.trustLevel);
  const next = preset ? preset.body : { ...seeded, rules: { ...seeded.rules, trust_level: draft.trustLevel } };

  if (next.device_owner && typeof next.device_owner === "object") {
    const start = String(draft?.bedtimeStart ?? "").trim();
    const end = String(draft?.bedtimeEnd ?? "").trim();
    if (start && end) {
      next.device_owner = { ...next.device_owner, bedtime: { start, end } };
    } else {
      const updatedOwner = { ...next.device_owner };
      delete updatedOwner.bedtime;
      next.device_owner = updatedOwner;
    }
  }

  return next;
}

/**
 * Plain-text field-by-field preview of what Step 3 will publish.
 *
 * @param {any} beforeBody
 * @param {any} afterBody
 * @param {{levelId: string, installedApps?: any[], managed?: boolean}} opts
 * @returns {Array<{path: string, sentence: string}>}
 */
export function describeSetupChanges(beforeBody, afterBody, { levelId, installedApps = [], managed = false }) {
  /** @type {Array<{path: string, sentence: string}>} */
  const items = [];
  const level = trustLevel(levelId);
  const beforeRules =
    beforeBody && typeof beforeBody === "object" && beforeBody.rules && typeof beforeBody.rules === "object"
      ? beforeBody.rules
      : {};
  const beforeLevel = String(beforeRules.trust_level ?? "");

  items.push({
    path: "rules.trust_level",
    sentence: level
      ? `Trust level ${beforeLevel && beforeLevel !== level.id ? `moves from “${beforeLevel}”` : "is set"} to “${level.name}” — ${level.summary}`
      : `Trust level is set to “${levelId}”.`,
  });

  // Include managed-device preset changes, explicitly naming quarantine posture so
  // switching between Balanced and Autonomous shows distinct preview items.
  if (managed || (afterBody?.device_owner && typeof afterBody.device_owner === "object")) {
    const ownerAfter = afterBody?.device_owner ?? {};
    const ownerBefore =
      beforeBody && typeof beforeBody === "object" && beforeBody.device_owner && typeof beforeBody.device_owner === "object"
        ? beforeBody.device_owner
        : null;

    if (typeof ownerAfter.lock_debugging === "boolean") {
      items.push({
        path: "device_owner.lock_debugging",
        sentence: describeOwnerChange("lock_debugging", ownerAfter.lock_debugging),
      });
    }
    if (typeof ownerAfter.enforcement_mode === "string") {
      items.push({
        path: "device_owner.enforcement_mode",
        sentence: describeOwnerChange("enforcement_mode", ownerAfter.enforcement_mode),
      });
    }
    if (typeof ownerAfter.hardening_profile === "string") {
      items.push({
        path: "device_owner.hardening_profile",
        sentence: describeOwnerChange("hardening_profile", ownerAfter.hardening_profile),
      });
    }
    if (ownerAfter.auto_update !== undefined) {
      const enabled = typeof ownerAfter.auto_update === "object"
        ? ownerAfter.auto_update.enabled !== false
        : ownerAfter.auto_update !== false;
      items.push({
        path: "device_owner.auto_update",
        sentence: describeOwnerChange("auto_update", enabled),
      });
    }
    const quarantineEnabled =
      ownerAfter.quarantine && typeof ownerAfter.quarantine === "object"
        ? ownerAfter.quarantine.enabled !== false
        : true;
    items.push({
      path: "device_owner.quarantine_enabled",
      sentence: describeOwnerChange("quarantine_enabled", quarantineEnabled),
    });

    const bedtime = ownerAfter.bedtime;
    if (bedtime?.start && bedtime?.end) {
      items.push({
        path: "device_owner.bedtime",
        sentence: `Bedtime runs from ${bedtime.start} to ${bedtime.end}.`,
      });
    } else if (ownerBefore?.bedtime?.start && ownerBefore?.bedtime?.end) {
      items.push({
        path: "device_owner.bedtime",
        sentence: "Bedtime is cleared.",
      });
    }
  }

  const labelByPkg = new Map(starterAppsForDevice(installedApps).map((app) => [app.package, app.label]));
  const apps = Array.isArray(afterBody?.rules?.apps) ? afterBody.rules.apps : [];
  if (apps.length > 0) {
    for (const app of apps) {
      const label = labelByPkg.get(app.package) || packageDisplayLabel(app.package, "");
      const minutes = Math.round(Number(app.daily_budget_seconds ?? 0) / 60);
      const budgetText = minutes === 0 ? "blocked for the day" : `${minutes} minutes per day`;
      items.push({
        path: `rules.apps.${app.package}`,
        sentence: `${label} (${app.package}): ${budgetText}.`,
      });
    }
  } else {
    items.push({
      path: "rules.apps",
      sentence:
        starterAppsForDevice(installedApps).length === 0
          ? "No per-app limits yet — you can add them on the Limits page after this phone checks in."
          : "No per-app daily limits set.",
    });
  }

  return items;
}
