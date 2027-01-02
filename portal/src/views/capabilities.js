// @ts-check
// Collection requirements, permission gaps, and the remedy for each.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";

/** @type {Readonly<Record<string, string>>} */
const COLLECTION_LABEL_KEYS = Object.freeze({
  usage: "capabilities.collection.usage",
  screen: "capabilities.collection.screen",
  notifications: "capabilities.collection.notifications",
  notification_text: "capabilities.collection.notificationText",
  location: "capabilities.collection.location",
  screen_text: "capabilities.collection.screenText",
  location_precise: "capabilities.collection.locationPrecise",
  file_system: "capabilities.collection.fileSystem",
});

/** @param {string} category */
export function collectionLabel(category) {
  const key = COLLECTION_LABEL_KEYS[category];
  return key ? t(key) : t("capabilities.collection.other");
}

/** @param {string[]} categories */
export function collectionLabelList(categories) {
  return [...new Set(categories)].map(collectionLabel).join(", ");
}

/** @type {Readonly<Record<string, string>>} */
const PERMISSION_GAP_KEYS = Object.freeze({
  usage: "capabilities.gap.usage",
  screen: "capabilities.gap.accessibility",
  screen_text: "capabilities.gap.accessibility",
  notifications: "capabilities.gap.notifications",
  notification_text: "capabilities.gap.notifications",
  location: "capabilities.gap.location",
  location_precise: "capabilities.gap.location",
  file_system: "capabilities.gap.fileSystem",
});

/** @param {string[]} categories @param {any[]} capabilities */
export function collectionPermissionExplanation(categories, capabilities = []) {
  const states = capabilityStates(capabilities);
  const explanations = [...new Set(categories)]
    .map((category) => permissionGapExplanation(category, states));
  return [...new Set(explanations)].join("; ");
}

/** @param {any[]} capabilities @returns {Map<string, string>} */
export function capabilityStates(capabilities) {
  return new Map((capabilities ?? []).map((c) => [c.capability, c.state]));
}

/**
 * Why Android is refusing one policy category.
 *
 * The state matters as much as the category. "The permission is switched off" is the
 * right sentence for `denied` and the wrong one for `unavailable`: a phone reports
 * `unavailable` when its own Location switch is off, and the fix is in the phone's quick
 * settings, not the app's permission page. One sentence for both sent a parent to the
 * screen that already said "allowed".
 *
 * @param {string} category
 * @param {Map<string, string>} states
 */
export function permissionGapExplanation(category, states) {
  const capability = requiredCapability[category];
  const switchOff =
    (capability === "location" || capability === "location_precise") &&
    states.get(capability) === "unavailable";
  if (switchOff) {
    return t("capabilities.gap.locationSwitchOff");
  }
  const key = PERMISSION_GAP_KEYS[category];
  return key ? t(key) : t("capabilities.gap.default");
}

/**
 * What to do about a permission gap, which depends on which refusal it is.
 *
 * A switch in the phone's own settings is not something a child can "allow in Android":
 * the app already holds the permission, so sending them through the permission prompt
 * fixes nothing. Both used to get the same paragraph.
 *
 * @param {string[]} categories
 * @param {any[]} capabilities
 */
export function collectionPermissionRemedy(categories, capabilities) {
  const states = capabilityStates(capabilities);
  const switchOff = categories.some((category) => {
    const capability = requiredCapability[category];
    return (
      (capability === "location" || capability === "location_precise") &&
      states.get(capability) === "unavailable"
    );
  });
  if (switchOff) {
    return t("capabilities.remedy.locationSwitchOff");
  }
  // All-files access is special access, not a permission dialog: Android offers it only
  // as a switch on the app's own Settings page, so "allow in Android" would open a prompt
  // that does not exist for it.
  if (categories.includes("file_system") && states.get("file_system") !== "granted") {
    return t("capabilities.remedy.fileSystem");
  }
  return t("capabilities.remedy.default");
}

/** @param {any} gaps @param {boolean} unavailable @param {any[]} capabilities */
export function collectionSection(gaps, unavailable = false, capabilities = []) {
  if (unavailable) {
    return `<div class="notice bad" role="alert">
  <p><strong>${t("body.w11b.capabilities.1")}</strong></p>
  <p>${t("body.w11b.capabilities.2")}</p>
</div>`;
  }
  if (!gaps) return "";
  const required = Array.isArray(gaps.required) ? gaps.required : [];
  if (required.length === 0) return "";

  // `unsatisfied` is the union retained for compatibility. The two specific arrays are
  // what a parent needs: a missing consent decision is not the same thing as an Android
  // permission that the child has not enabled.
  const consentGaps = Array.isArray(gaps.consent_gaps)
    ? gaps.consent_gaps
    : (Array.isArray(gaps.unsatisfied) ? gaps.unsatisfied : []);
  const permissionGaps = Array.isArray(gaps.permission_gaps) ? gaps.permission_gaps : [];
  const missing = [...new Set([...consentGaps, ...permissionGaps])];
  // Consented and still silent. Reported separately because the sentence that used to
  // stand here — "Everything required is being collected" — was true of the permission
  // and false of the delivery, so an empty timeline read as a quiet evening.
  const waiting = (Array.isArray(gaps.awaiting) ? gaps.awaiting : []).filter(
    (c) => !missing.includes(c),
  );
  // The one limitation that is neither a consent gap nor a permission gap: a foreground
  // grant collects nothing while the app is closed. Saying "everything is being collected"
  // over that would be the contradiction this section exists to avoid, in a new place.
  const states = capabilityStates(capabilities);
  const backgroundLimited =
    (required.includes("location") || required.includes("location_precise")) &&
    states.get("location") === "granted" &&
    states.get("location_background") === "denied";

  return `
<h2>${t("body.w11b.capabilities.3")}</h2>
<p class="meta">${collectionLabelList(required)}</p>
${consentGaps.length > 0
    ? `<div class="notice warn">${t("capabilities.consentGaps", {
        areas: `<strong>${collectionLabelList(consentGaps)}</strong>`,
        path: `<strong>${t("capabilities.consentGaps.path")}</strong>`,
        action: `<strong>${t("capabilities.consentGaps.action")}</strong>`,
      })}</div>`
    : ""}
${permissionGaps.length > 0
    ? `<div class="notice warn"><p><strong>${t("capabilities.permissionGaps.heading")}</strong></p>
       <p>${t("capabilities.permissionGaps.detail", {
         areas: `<strong>${collectionLabelList(permissionGaps)}</strong>`,
         explanation: escapeHtml(collectionPermissionExplanation(permissionGaps, capabilities)),
       })}</p>
       <p>${escapeHtml(collectionPermissionRemedy(permissionGaps, capabilities))}</p></div>`
    : ""}
${waiting.length > 0
    ? `<div class="notice warn">${t("capabilities.waiting", { areas: `<strong>${collectionLabelList(waiting)}</strong>` })}</div>`
    : ""}
${missing.length === 0 && waiting.length === 0
    ? (backgroundLimited
      ? `<p class="meta">${t("capabilities.allCollectedWhileOpen")}</p>`
      : `<p class="meta">${t("capabilities.allCollected")}</p>`)
    : ""}`;
}

/** @param {{device: any, policy: any, revision: any, usageRows: any[], commands: any[], family: any, email: string, csrf: string, ack?: any, timeRequests?: any[], collectionGaps?: any, flash?: string, error?: string}} opts */
/**
 * A capability the policy needs and the phone does not have.
 *
 * The collection-gaps mechanism already covers "the family has not consented"; this is
 * the other half — consent given, operating system refusing — which produced exactly
 * this silence on the test device: location required, nothing ever arriving, and no
 * sentence anywhere to explain it.
 */
/** @type {Record<string, string>} */
const CAPABILITY_SENTENCE_KEYS = {
  location: "capabilities.missing.location",
  location_precise: "capabilities.missing.locationPrecise",
  usage_access: "capabilities.missing.usageAccess",
  notification_access: "capabilities.missing.notificationAccess",
  notification_text: "capabilities.missing.notificationText",
  accessibility: "capabilities.missing.accessibility",
  screen_text: "capabilities.missing.screenText",
  file_system: "capabilities.missing.fileSystem",
};

/** @type {Record<string, string>} */
export const requiredCapability = {
  location: "location",
  location_precise: "location_precise",
  usage: "usage_access",
  notification_text: "notification_access",
  notifications: "notification_access",
  screen: "accessibility",
  screen_text: "accessibility",
  file_system: "file_system",
};

/**
 * Why one policy category cannot be collected, in the parent's terms.
 *
 * The state decides the sentence, not only the capability: `unavailable` is the phone's own
 * Location switch, `denied` is the permission. Printing the permission sentence for both
 * sent a parent to the app's permission page, which already said "allowed".
 *
 * @param {string} category
 * @param {Map<string, string>} denied
 */
export function capabilityMissingSentence(category, denied) {
  const capability = requiredCapability[category] ?? category;
  if (denied.get(capability) === "unavailable") {
    return capability === "location_precise"
      ? t("capabilities.missing.locationPreciseUnavailable")
      : t("capabilities.missing.locationUnavailable");
  }
  const key = CAPABILITY_SENTENCE_KEYS[category] ?? CAPABILITY_SENTENCE_KEYS[capability];
  return key ? t(key) : "";
}

/**
 * @param {string[]} required
 * @param {any[]} capabilities
 * @param {any} collectionGaps
 * @param {boolean} collectionGapsUnavailable
 */
export function capabilityWarnings(required = [], capabilities = [], collectionGaps = null, collectionGapsUnavailable = false) {
  const denied = new Map(
    capabilities.filter((c) => c.state !== "granted").map((c) => [c.capability, c.state]),
  );
  // When the gap RPC succeeded, its permission_gaps result is the authoritative
  // parent-facing explanation for the OS state it covers. Rendering the lower-level
  // capability sentence as well would tell the parent two different things for one
  // category.
  const gapCategories = !collectionGapsUnavailable && collectionGaps
    ? new Set(Array.isArray(collectionGaps.permission_gaps) ? collectionGaps.permission_gaps : [])
    : new Set();
  const missing = [...new Set(required)]
    .filter((category) => !gapCategories.has(category))
    .filter((category) => requiredCapability[category] && denied.has(requiredCapability[category]))
    .map((category) => capabilityMissingSentence(category, denied));

  // Only when location is actually asked for and the permission itself is fine: a family
  // that collects no location is not warned about a location setting, and a phone whose
  // location is refused outright already gets the sentence above instead of two.
  const locationAsked = required.includes("location") || required.includes("location_precise");
  const lines =
    locationAsked && denied.has("location_background") && !denied.has("location")
      ? [...missing, t("capabilities.missing.locationBackground")]
      : missing;

  if (lines.length === 0) return "";
  return `<div class="notice warn" role="status">
  <p><strong>${t("body.w11b.capabilities.4")}</strong></p>
  <ul>${lines.map((s) => `<li>${escapeHtml(s)}</li>`).join("")}</ul>
  <p class="meta">${t("body.w11b.capabilities.5")}</p>
</div>`;
}
