// @ts-check
// Collection requirements, permission gaps, and the remedy for each.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";

/** @type {Readonly<Record<string, string>>} */
export const collectionLabels = Object.freeze({
  usage: "App usage",
  screen: "Screen on and off",
  notifications: "Notification activity",
  notification_text: "Notification text/content",
  location: "Approximate location",
  screen_text: "Text visible on the screen",
  location_precise: "Precise location (GPS-level detail)",
  file_system: "File names and storage details",
});

/** @param {string} category */
export function collectionLabel(category) {
  return collectionLabels[category] ?? "Other requested collection";
}

/** @param {string[]} categories */
export function collectionLabelList(categories) {
  return [...new Set(categories)].map(collectionLabel).join(", ");
}

/** @type {Readonly<Record<string, string>>} */
export const permissionGapExplanations = Object.freeze({
  usage: "the Usage access setting is switched off in Android settings",
  screen: "the accessibility service is switched off",
  screen_text: "the accessibility service is switched off",
  notifications: "Android notification access is not enabled for this app",
  notification_text: "Android notification access is not enabled for this app",
  location: "the location permission is switched off for this app",
  location_precise: "the location permission is switched off for this app",
  file_system: "the all-files access setting is switched off for this app",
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
    return "Android's location switch is turned off for the whole phone, so the app cannot read a position even though it has permission";
  }
  return permissionGapExplanations[category] ?? "the required Android permission is not enabled";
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
    return "Turn Location on for the phone itself, then reload here after the phone's next check-in. The app already holds the permission; the phone's Location switch is what is off.";
  }
  // All-files access is special access, not a permission dialog: Android offers it only
  // as a switch on the app's own Settings page, so "allow in Android" would open a prompt
  // that does not exist for it.
  if (categories.includes("file_system") && states.get("file_system") !== "granted") {
    return "Ask the child to open Phone Diary → Collection access → Allow all files access, turn on “All files access” for Phone Diary in Android Settings, and come back to the app. Nothing is read until it is on; reload here after the phone's next check-in.";
  }
  return "Ask the child to open Phone Diary → Collection access, choose Allow in Android, complete the Android Settings screen, and return to the app. Nothing is recorded until the permission is on; reload here after the phone's next check-in.";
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
    ? `<div class="notice warn">Not yet available because this phone has not agreed to it in these areas:
       <strong>${collectionLabelList(consentGaps)}</strong>. The phone must show and accept a consent
       prompt before it records this. Ask the child to open <strong>Phone Diary → Collection access</strong>,
       choose <strong>Enable collection</strong>, and accept the prompt. Then return here and reload
       after the phone's next check-in.</div>`
    : ""}
${permissionGaps.length > 0
    ? `<div class="notice warn"><p><strong>This phone cannot collect everything your policy asks for.</strong></p>
       <p>An Android permission is not ready for:
       <strong>${collectionLabelList(permissionGaps)}</strong>. ${escapeHtml(collectionPermissionExplanation(permissionGaps, capabilities))}.</p>
       <p>${escapeHtml(collectionPermissionRemedy(permissionGaps, capabilities))}</p></div>`
    : ""}
${waiting.length > 0
    ? `<div class="notice warn">The phone agreed to <strong>${collectionLabelList(waiting)}</strong>,
       but nothing arrived in the last day. That is usually a permission or battery setting,
       not a quiet day — the diary below stays empty until the phone reports.</div>`
    : ""}
${missing.length === 0 && waiting.length === 0
    ? (backgroundLimited
      ? `<p class="meta">Everything the policy requires is being collected while the app is open.</p>`
      : `<p class="meta">Everything required is being collected.</p>`)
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
export const capabilitySentence = {
  location: "location — the location permission is switched off for this app",
  location_precise: "precise location — the location permission is switched off for this app",
  usage_access: "app use — “Usage access” is switched off in Android settings",
  notification_access: "notifications — notification access is switched off",
  notification_text: "notification text — notification access is switched off",
  accessibility: "which apps are open, and any blocking — the accessibility service is switched off",
  screen_text: "screen text — the accessibility service is switched off",
  file_system: "file details — “All files access” is switched off for this app in Android settings",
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
 * The one location limitation that is not a missing permission and has no policy category
 * of its own: the grant covers "while using the app" only, so every sync that runs with
 * the app closed records nothing. The phone reports it as `location_background`, which
 * exists so this can be said without marking a working permission as not granted — that
 * would have stopped the family enabling location collection at all.
 */
export const LOCATION_BACKGROUND_SENTENCE =
  "location while the app is closed — Android only lets this app use location while it is open. " +
  "To collect while the phone is closed, allow “All the time” in Settings → Apps → Phone Diary → " +
  "Permissions → Location";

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
      ? "precise location — Android's location switch is turned off for the whole phone"
      : "location — Android's location switch is turned off for the whole phone";
  }
  return capabilitySentence[category] ?? capabilitySentence[capability];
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
      ? [...missing, LOCATION_BACKGROUND_SENTENCE]
      : missing;

  if (lines.length === 0) return "";
  return `<div class="notice warn" role="status">
  <p><strong>${t("body.w11b.capabilities.4")}</strong></p>
  <ul>${lines.map((s) => `<li>${escapeHtml(s)}</li>`).join("")}</ul>
  <p class="meta">${t("body.w11b.capabilities.5")}</p>
</div>`;
}
