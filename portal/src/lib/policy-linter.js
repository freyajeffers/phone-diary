// @ts-check
// The pre-publish safety linter: the combinations that take a phone away from the family
// that owns it.
//
// Why this exists at all: every other check on this path asks "is this document
// well-formed". A well-formed document can still be a phone nobody can unlock, a home
// screen with nothing on it, or a phone that can never install a fix. Those are the
// mistakes that are expensive *because* they look like ordinary settings, so they are
// caught here — before the body is signed, and long before a phone applies it.
//
// Two severities, and the difference is deliberate:
//
//   block — the published policy would leave the phone in a state this product cannot
//           talk itself out of: no way to reset it, no launcher, no emergency dialer, no
//           network at all. Publishing stops.
//   warn  — the policy is legitimate but has a consequence worth one sentence. A parent
//           who means it publishes anyway; nothing is hidden from her.
//
// The linter is a pure function over the policy body, so the conflict matrix is tested
// directly (`portal/test/policy-linter.test.mjs`) rather than through a browser.
//
// One rule this file deliberately does NOT contain: "no_install_unknown_sources_globally
// with auto_update.enabled=false". On this product the restriction is only applied while
// the self-updater is ready (`DeviceOwnerDecision.restrictions(updaterReady=…)`), so that
// pair is the safe state, not the dangerous one. The dangerous pair is below: an updater
// that cannot deliver and debugging switched off.

/** @typedef {"block" | "warn"} LintSeverity */

/**
 * @typedef {object} LintFinding
 * @property {LintSeverity} severity
 * @property {string} code stable machine name, pinned by tests
 * @property {string} path the policy field the sentence is about
 * @property {string} sentence one plain-language sentence for a parent
 */

/** Home-screen packages shipped by AOSP, Google, Samsung and Motorola images. */
const LAUNCHER_PACKAGES = Object.freeze([
  "com.android.launcher",
  "com.android.launcher3",
  "com.android.launcher4",
  "com.google.android.apps.nexuslauncher",
  "com.google.android.apps.launcher3",
  "com.sec.android.app.launcher",
  "com.motorola.launcher3",
  "com.miui.home",
  "com.bbk.launcher2",
  "com.huawei.android.launcher",
  "com.oneplus.launcher",
]);

/** Dialers and telephony packages shipped by AOSP, Google, Samsung, Motorola, Xiaomi and OnePlus images. */
const DIALER_PACKAGES = Object.freeze([
  "com.android.dialer",
  "com.android.phone",
  "com.android.server.telecom",
  "com.android.emergency",
  "com.google.android.dialer",
  "com.samsung.android.dialer",
  "com.samsung.android.incallui",
  "com.samsung.android.phone",
  "com.motorola.dialer",
  "com.motorola.incallui",
  "com.miui.dialer",
  "com.miui.incall",
  "com.huawei.contacts",
  "com.oneplus.dialer",
  "com.android.incallui",
]);

/** Default SMS apps backing Text-to-911, 988 and 741741, aligned with Android EmergencySafetyFloor. */
const MESSAGING_PACKAGES = Object.freeze([
  "com.android.messaging",
  "com.google.android.apps.messaging",
  "com.samsung.android.messaging",
  "com.android.mms",
  "com.android.mms.service",
]);

/** System UI hosts lock-screen emergency calling and status controls. */
const SYSTEM_UI_PACKAGES = Object.freeze(["com.android.systemui"]);

/** Storage Access Framework document picker, required for graduation export and Sneakernet sync. */
const DOCUMENTS_UI_PACKAGES = Object.freeze([
  "com.android.documentsui",
  "com.google.android.documentsui",
]);

const SETTINGS_PACKAGE = "com.android.settings";

/** @param {unknown} value @param {any} [fallback] @returns {any} */
function objectOr(value, fallback = {}) {
  return value && typeof value === "object" && !Array.isArray(value) ? value : fallback;
}

/** @param {unknown} value @returns {string[]} */
function strings(value) {
  return Array.isArray(value) ? value.filter((item) => typeof item === "string" && item.length > 0) : [];
}

/**
 * A certificate SHA-256 in any of the shapes a tool prints it, as 64 lower-case hex digits.
 *
 * The Android side normalises the same way, and for the same reason: a parent pasting what
 * `apksigner` or the portal showed them must not be contradicted by a colon (R12-AN-03).
 *
 * @param {unknown} value
 * @returns {string | null}
 */
export function normaliseDigest(value) {
  if (typeof value !== "string") return null;
  const stripped = value.replace(/[:\s-]/g, "").toLowerCase();
  return /^[0-9a-f]{64}$/.test(stripped) ? stripped : null;
}

/**
 * The device_owner block, wherever this document version keeps it.
 *
 * Policies written before the `rules` wrapper keep the block at the root. Reading both is
 * not politeness: a raw-body publish of an older document must still be linted, or the one
 * editor that can produce any shape would be the one the linter never sees.
 *
 * @param {any} body
 */
export function deviceOwnerBlock(body) {
  const rules = objectOr(body?.rules, {});
  const atRoot = objectOr(body?.device_owner, null);
  if (atRoot) return atRoot;
  return objectOr(rules.device_owner, {});
}

/**
 * The on-device web_filter block, read from `rules.web_filter` with fallback to
 * `device_owner.web_filter`.
 *
 * @param {any} body
 */
export function webFilterBlock(body) {
  const rules = objectOr(body?.rules, {});
  const onRules = objectOr(rules.web_filter, null);
  if (onRules) return onRules;
  return objectOr(deviceOwnerBlock(body).web_filter, {});
}

/** @param {any} clock @returns {number | null} minutes since midnight, or null */
export function clockMinutes(clock) {
  const match = /^([01][0-9]|2[0-3]):([0-5][0-9])$/.exec(String(clock ?? ""));
  if (!match) return null;
  return Number(match[1]) * 60 + Number(match[2]);
}

/**
 * How long a daily window lasts, in minutes, from its start to its end.
 *
 * A window that ends before it starts runs past midnight ("22:00–07:00"), which is the
 * normal way to write bedtime, so the result is the remainder of a day rather than a
 * negative number. Equal ends mean a full day: the editor refuses to write that pair, and
 * a raw body that carries it should be read as "always" rather than "never".
 *
 * @param {any} window @returns {number | null}
 */
export function windowMinutes(window) {
  const start = clockMinutes(window?.start);
  const end = clockMinutes(window?.end);
  if (start === null || end === null) return null;
  if (end === start) return 24 * 60;
  return end > start ? end - start : 24 * 60 - start + end;
}

/**
 * @param {Set<string>} packages @param {readonly string[]} candidates
 * @returns {string[]}
 */
function intersections(packages, candidates) {
  return candidates.filter((candidate) => packages.has(candidate));
}

/**
 * The safety findings for one policy body, worst first and stable in order.
 *
 * @param {any} body the policy document about to be signed
 * @returns {LintFinding[]}
 */
export function lintPolicy(body) {
  /** @type {LintFinding[]} */
  const findings = [];
  const owner = deviceOwnerBlock(body);
  const managed = Object.keys(owner).length > 0;
  if (!managed) return findings;

  const profile = String(owner.hardening_profile ?? "standard").toLowerCase();
  const strict = profile === "strict";
  const frp = strings(owner.frp_account_ids);
  const lockedReset = owner.lock_factory_reset === true || strict;
  const debuggingLocked = owner.lock_debugging === true || strict;
  const update = objectOr(owner.auto_update, owner.auto_update === false ? { enabled: false } : { enabled: true });
  const autoUpdate = update.enabled !== false;
  const repository = typeof update.repo_url === "string" ? update.repo_url.trim() : "";
  const systemApps = objectOr(owner.system_apps, {});
  const hidden = new Set(strings(systemApps.hidden ?? systemApps.hide));
  const vpn = objectOr(owner.always_on_vpn, {});
  const network = objectOr(owner.network_guardrails, {});
  const osUpdate = objectOr(owner.os_update, {});
  const focus = objectOr(owner.focus_lock_task, {});
  const webFilter = webFilterBlock(body);
  const webFilterEnabled = webFilter.enabled === true;
  const vpnPackage = typeof vpn.package === "string" ? vpn.package.trim() : "";
  const privateDnsHost = typeof owner.private_dns_host === "string" ? owner.private_dns_host.trim() : "";

  // ------------------------------------------------------------------ block
  // A phone locked against a factory reset, with no recovery account on it, can only be
  // revived by this portal. Losing the account then loses the hardware.
  if (lockedReset && frp.length === 0) {
    findings.push({
      severity: "block",
      code: "FACTORY_RESET_LOCKED_WITHOUT_RECOVERY",
      path: "device_owner.lock_factory_reset",
      sentence: strict
        ? "Strict hardening locks the factory reset, so add a recovery account or the phone can never be reset without this portal."
        : "Add a recovery account, or the phone can never be reset without this portal.",
    });
  }

  // No launcher means no home screen: the phone is on, and there is nothing to press.
  const hiddenLaunchers = intersections(hidden, LAUNCHER_PACKAGES);
  if (hiddenLaunchers.length > 0) {
    findings.push({
      severity: "block",
      code: "HIDDEN_LAUNCHER",
      path: "device_owner.system_apps.hidden",
      sentence: `The home screen itself is hidden (${hiddenLaunchers.join(", ")}); hide something else.`,
    });
  }

  // Emergency calls are a promise this product makes on the block screen, in the policy
  // page and in the README. Hiding the dialer breaks it.
  const hiddenDialers = intersections(hidden, DIALER_PACKAGES);
  if (hiddenDialers.length > 0) {
    findings.push({
      severity: "block",
      code: "HIDDEN_DIALER",
      path: "device_owner.system_apps.hidden",
      sentence: `The dialer is hidden (${hiddenDialers.join(", ")}), so emergency calls would not be possible.`,
    });
  }

  // Text-to-911, 988 and 741741 run through the default messaging app (Android EmergencySafetyFloor).
  const hiddenMessaging = intersections(hidden, MESSAGING_PACKAGES);
  if (hiddenMessaging.length > 0) {
    findings.push({
      severity: "block",
      code: "HIDDEN_MESSAGING",
      path: "device_owner.system_apps.hidden",
      sentence: `The messaging app is hidden (${hiddenMessaging.join(", ")}), which blocks crisis texting (988, 741741, Text-to-911).`,
    });
  }

  // System UI hosts lock-screen emergency info and the emergency dialer.
  const hiddenSystemUi = intersections(hidden, SYSTEM_UI_PACKAGES);
  if (hiddenSystemUi.length > 0) {
    findings.push({
      severity: "block",
      code: "HIDDEN_SYSTEM_UI",
      path: "device_owner.system_apps.hidden",
      sentence: "Android System UI is hidden (com.android.systemui), which breaks lock-screen emergency access.",
    });
  }

  // DocumentsUI backs Android's Storage Access Framework picker, needed for graduation hand-back
  // archive exports, diary/proof self-exports and Sneakernet offline bundles.
  const hiddenDocumentsUi = intersections(hidden, DOCUMENTS_UI_PACKAGES);
  if (hiddenDocumentsUi.length > 0) {
    findings.push({
      severity: "block",
      code: "HIDDEN_DOCUMENTS_UI",
      path: "device_owner.system_apps.hidden",
      sentence: `The system file picker is hidden (${hiddenDocumentsUi.join(", ")}), which breaks graduation exports and offline bundles.`,
    });
  }

  // Lockdown with no VPN to carry traffic: the phone has no network, including the one
  // that would let it be fixed.
  if (vpn.lockdown === true && typeof vpn.package !== "string") {
    findings.push({
      severity: "block",
      code: "VPN_LOCKDOWN_WITHOUT_VPN",
      path: "device_owner.always_on_vpn.lockdown",
      sentence: "Lockdown needs a VPN app to carry the traffic; without one the phone has no network at all.",
    });
  }

  // A VPN with no signing key named is a policy the phone refuses (R12-AN-03): a package
  // name is not a publisher, and lockdown hands the phone's whole network path to whatever
  // is installed under that name. Blocking it here means the parent finds out at publish
  // time instead of at the next sync, when the phone keeps its previous VPN and says so.
  if (typeof vpn.package === "string" && vpn.package.trim() !== "" && normaliseDigest(vpn.signer_sha256) === null) {
    findings.push({
      severity: "block",
      code: "VPN_SIGNER_MISSING",
      path: "device_owner.always_on_vpn.signer_sha256",
      sentence:
        "Name the SHA-256 of the certificate that signs the VPN app, or the phone will not lock itself into it.",
    });
  }

  // The VPN app hidden while lockdown is on is the same dead end, one step later: the
  // traffic cannot leave and the app that would fix it cannot be opened.
  if (vpn.lockdown === true && typeof vpn.package === "string" && hidden.has(vpn.package)) {
    findings.push({
      severity: "block",
      code: "VPN_LOCKDOWN_HIDING_VPN",
      path: "device_owner.always_on_vpn.package",
      sentence: "The VPN app is in the hidden list while lockdown is on, so the phone cannot connect or be repaired.",
    });
  }

  // Android allows only one active VpnService at a time. Pinning a third-party Always-On VPN
  // prevents Phone Diary's local DNS filter from running, so the two cannot be active together.
  if (webFilterEnabled && vpnPackage !== "" && vpnPackage !== "com.jeffers.phonediary") {
    findings.push({
      severity: "block",
      code: "WEB_FILTER_CONFLICTS_WITH_VPN",
      path: "rules.web_filter.enabled",
      sentence:
        `On-device domain filtering uses Phone Diary's local VPN and cannot run alongside ${vpnPackage}; turn off one of them.`,
    });
  }

  // An update window Android cannot express. The editor already refuses a window that is
  // not a half hour long; this is the same rule for a raw document.
  if (String(osUpdate.mode ?? "") === "windowed") {
    const length = windowMinutes(objectOr(osUpdate.window, {}));
    if (length === null || length < 30 || length >= 24 * 60) {
      findings.push({
        severity: "block",
        code: "OS_UPDATE_WINDOW_TOO_SHORT",
        path: "device_owner.os_update.window",
        sentence: "An update window has to be at least half an hour long, like 02:00 to 02:30.",
      });
    }
  }

  // ------------------------------------------------------------------- warn
  // No self-update and no debugging: the only way to install a fix is a person holding
  // the phone, and they will have to allow an unknown source by hand.
  if (!autoUpdate && debuggingLocked && repository === "") {
    findings.push({
      severity: "warn",
      code: "NO_UPDATE_PATH",
      path: "device_owner.auto_update",
      sentence: "Automatic updates are off and debugging is locked, so a future fix would have to be installed by hand on the phone.",
    });
  }

  // A Wi-Fi floor above "open" with no allowed networks refuses every Wi-Fi network the
  // phone meets. Cellular survives it; a tablet may not.
  const floor = String(network.min_wifi_security ?? "open");
  const ssids = strings(network.wifi_ssid_allowlist ?? network.ssids);
  if (floor !== "open" && ssids.length === 0) {
    findings.push({
      severity: "warn",
      code: "WIFI_FLOOR_WITHOUT_NETWORKS",
      path: "device_owner.network_guardrails.wifi_ssid_allowlist",
      sentence: "Every Wi-Fi network is below the security level you chose; list the allowed networks or the phone will only have mobile data.",
    });
  }

  const allNetworkLocks =
    network.lock_wifi_config === true &&
    network.lock_airplane_mode === true &&
    network.lock_mobile_network_config === true;
  if (allNetworkLocks) {
    findings.push({
      severity: "warn",
      code: "ALL_NETWORK_SETTINGS_LOCKED",
      path: "device_owner.network_guardrails",
      sentence: "Wi-Fi, airplane mode and mobile networks are all locked; if the phone loses its network, nobody on the phone can get it back.",
    });
  }

  if (String(osUpdate.mode ?? "") === "freeze") {
    findings.push({
      severity: "warn",
      code: "OS_UPDATES_FROZEN",
      path: "device_owner.os_update.mode",
      sentence: "Android updates are frozen, so the phone will stop receiving security patches.",
    });
  }

  // Focus with no packages allowed leaves the phone as Phone Diary and nothing else for
  // the whole window. Sometimes that is the point; it should still be said out loud.
  if (focus.enabled === true && strings(focus.packages ?? focus.allow_packages).length === 0) {
    findings.push({
      severity: "warn",
      code: "FOCUS_LOCKS_EVERYTHING",
      path: "device_owner.focus_lock_task.packages",
      sentence: "Focus is on with no apps allowed, so the phone can only use Phone Diary while Focus lasts.",
    });
  }

  const bedtime = windowMinutes(objectOr(owner.bedtime, {}));
  if (bedtime !== null && bedtime >= 23 * 60) {
    findings.push({
      severity: "warn",
      code: "BEDTIME_ALMOST_ALL_DAY",
      path: "device_owner.bedtime",
      sentence: "Bedtime lasts almost the whole day; check the start and end times.",
    });
  }

  if (hidden.has(SETTINGS_PACKAGE)) {
    findings.push({
      severity: "warn",
      code: "HIDDEN_SETTINGS",
      path: "device_owner.system_apps.hidden",
      sentence: "Android Settings is hidden, so the child cannot fix a permission from the phone; a parent has to do it from here.",
    });
  }

  // Android Private DNS (DNS-over-TLS) resolves queries outside the local VPN DNS server,
  // which can bypass on-device domain filtering.
  if (webFilterEnabled && privateDnsHost !== "") {
    findings.push({
      severity: "warn",
      code: "WEB_FILTER_CONFLICTS_WITH_PRIVATE_DNS",
      path: "device_owner.private_dns_host",
      sentence:
        `Private DNS (${privateDnsHost}) sends DNS queries directly over TLS and may bypass Phone Diary's on-device domain filter.`,
    });
  }

  // Blocking findings first: the page's summary leads with what actually stops a publish.
  return findings.sort((a, b) => (a.severity === b.severity ? 0 : a.severity === "block" ? -1 : 1));
}

/**
 * The findings this publish would *introduce*, which is the only set that can stop it.
 *
 * A phone can already be carrying a blocking combination published before this check
 * existed, and refusing every later edit would leave the family unable to change the one
 * document they need to change. So a finding is compared against the policy in force: a
 * block that is already there is reported as "already in force" and does not stop the
 * publish; the same block appearing for the first time does.
 *
 * @param {any} body the document about to be signed
 * @param {any} inForce the document currently in force, when it is known
 * @returns {(LintFinding & {inForce: boolean})[]}
 */
export function lintPolicyChange(body, inForce = null) {
  const already = new Set(
    (inForce ? lintPolicy(inForce) : []).filter((finding) => finding.severity === "block").map((finding) => finding.code),
  );
  return lintPolicy(body).map((finding) => ({
    ...finding,
    inForce: finding.severity === "block" && already.has(finding.code),
  }));
}

/** @param {LintFinding[]} findings @returns {LintFinding[]} */
export function blockingFindings(findings) {
  return findings.filter((finding) => finding.severity === "block" && !("inForce" in finding && finding.inForce === true));
}

/** @param {LintFinding[]} findings @returns {string} */
export function lintSummarySentence(findings) {
  const blocks = blockingFindings(findings).length;
  const warnings = findings.length - blocks;
  if (blocks === 0 && warnings === 0) return "";
  if (blocks === 0) return warnings === 1 ? "One thing to know before you publish:" : `${warnings} things to know before you publish:`;
  if (blocks === 1) return "This policy cannot be published yet:";
  return `This policy cannot be published (${blocks} problems):`;
}
