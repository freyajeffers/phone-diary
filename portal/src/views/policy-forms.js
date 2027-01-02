// @ts-check
// The capture, collection, location and Device Owner field groups.

import { t } from "../i18n/index.js";
import { COLLECTION_CATEGORIES } from "../lib/collection-categories.js";
import { escapeHtml } from "../lib/format.js";
import { managedDevicePolicyDefaults, policyEditorDefaults } from "../lib/policy-editor.js";
import { CAPTURE_INTERVAL_FIELDS, LOCATION_INTERVAL_FIELD } from "../lib/policy-errors.js";
import {
  CAPTURE_FIELD_LABELS,
  bedtimeBar,
  dayWindowSentence,
  draftValue,
  draftValues,
  fieldAria,
  fieldErrorHtml,
  fieldProblem,
  hintHtml,
} from "./policy-fields.js";

/**
 * The intervals the advanced page edits.
 *
 * The bounds and the unit come from `policy-errors.js`, which is the same table the route
 * range-checks against, so the hint a screen reader reads, the `min`/`max` the browser
 * enforces and the sentence a refusal shows are one opinion rather than three.
 *
 * @param {any} body
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
export function captureFieldsHtml(body, { draft = null, problems = [] } = {}) {
  const capture = policyEditorDefaults(body).capture;
  return CAPTURE_INTERVAL_FIELDS.map((item) => {
    const name = item.field;
    const problem = fieldProblem(problems, name);
    const shown = draftValue(draft, name) ?? String(capture[item.key] ?? "");
    const hint = `${name}-hint`;
    return `<label class="block" for="${name}">
        <span class="meta">${escapeHtml(CAPTURE_FIELD_LABELS[name] ?? item.label)}</span>
        <input id="${name}" name="${name}" type="number" inputmode="numeric" min="${item.min}" max="${item.max}" step="1" value="${escapeHtml(shown)}"${fieldAria(problem, name, [hint])}>
        ${fieldErrorHtml(problem, name)}
        ${hintHtml(hint, `Between ${item.min} and ${item.max} ${item.unit}.`)}
      </label>`;
  }).join("");
}

/**
 * The nine collection switches, and the phone's own view of them.
 *
 * The switch answers "does this policy ask her phone to collect this"; the card beside
 * it answers the question a parent actually has, which is "so what will it collect".
 * Both are drawn from `COLLECTION_CATEGORIES`, and the stylesheet decides which mirror
 * lines are visible from the state of the inputs — so the preview cannot disagree with
 * the switches, because it is not a second copy of anything.
 *
 * @param {any} body
 */
export function collectionBoxesHtml(body) {
  const required = new Set(Array.isArray(body?.rules?.collection?.required) ? body.rules.collection.required : []);
  /** @type {Record<string, [string, string]>} */
  const i18nCategoryKeys = {
    call_log: ["body.w11b.policy-forms.call-log-label", "body.w11b.policy-forms.call-log-mirror"],
    file_system: ["body.w11b.policy-forms.file-system-label", "body.w11b.policy-forms.file-system-mirror"],
    sms_metadata: ["body.w11b.policy-forms.sms-metadata-label", "body.w11b.policy-forms.sms-metadata-mirror"],
    sms_text: ["body.w11b.policy-forms.sms-text-label", "body.w11b.policy-forms.sms-text-mirror"],
  };
  const switches = COLLECTION_CATEGORIES.map(
    ([category, token, label]) => `<label class="switch">
          <input type="checkbox" name="require_category" value="${token}" ${required.has(category) ? "checked" : ""}>
          <span class="switch-track" aria-hidden="true"></span>
          <span>${escapeHtml(i18nCategoryKeys[category] ? t(i18nCategoryKeys[category][0]) : label)}</span>
        </label>`,
  ).join("");
  // `data-mirror` is the token the stylesheet asks about: one attribute, so the
  // generated rules in the components layer and these lines cannot name different things.
  const mirrorLines = COLLECTION_CATEGORIES.map(
    ([category, token, , collecting]) => `<li data-mirror="${token}">${escapeHtml(i18nCategoryKeys[category] ? t(i18nCategoryKeys[category][1]) : collecting)}</li>`,
  ).join("");
  return `<div class="collection-editor">
      <div class="stack">${switches}</div>
      <aside class="mirror" aria-labelledby="mirror-heading">
        <h3 id="mirror-heading">On the phone</h3>
        <ul>${mirrorLines}<li class="mirror-none">${t("body.w11b.policy-forms.1")}</li></ul>
      </aside>
    </div>`;
}

/**
 * @param {any} body
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
export function locationFieldsHtml(body, { draft = null, problems = [] } = {}) {
  const capture = body?.rules?.capture ?? {};
  const minutes = Math.round(Number(capture.location_seconds ?? 900) / 60);
  // A posted form carries every checkbox it showed and none it did not, so an empty
  // list is a real answer ("collect from no provider") and must not fall back to the
  // document's list — that would silently re-tick a box she had just cleared.
  const postedProviders = draftValues(draft, "location_provider");
  const chosen = new Set(
    draft
      ? postedProviders
      : Array.isArray(capture.location_providers) ? capture.location_providers : ["gps", "network"],
  );
  const boxes = [
    ["gps", "GPS — accurate, costs battery"],
    ["network", "Network — coarse, cheap"],
    ["passive", "Passive — only when something else asks"],
    ["fused", "Fused — only on devices with Play services"],
  ]
    .map(
      ([value, label]) => `<label class="check">
        <input type="checkbox" name="location_provider" value="${value}" aria-describedby="location-provider-hint" ${chosen.has(value) ? "checked" : ""}>
        <span>${escapeHtml(label)}</span>
      </label>`,
    )
    .join("");
  const problem = fieldProblem(problems, LOCATION_INTERVAL_FIELD.field);
  const shown = draftValue(draft, LOCATION_INTERVAL_FIELD.field) ?? String(minutes);
  return `<label class="block" for="${LOCATION_INTERVAL_FIELD.field}">
    <span class="meta">Every how many minutes (${LOCATION_INTERVAL_FIELD.min}–${LOCATION_INTERVAL_FIELD.max})</span>
    <input id="${LOCATION_INTERVAL_FIELD.field}" name="${LOCATION_INTERVAL_FIELD.field}" type="number" inputmode="numeric" min="${LOCATION_INTERVAL_FIELD.min}" max="${LOCATION_INTERVAL_FIELD.max}" step="1" value="${escapeHtml(shown)}"${fieldAria(problem, LOCATION_INTERVAL_FIELD.field, ["capture_location_minutes-hint"])}>
    ${fieldErrorHtml(problem, LOCATION_INTERVAL_FIELD.field)}
    ${hintHtml("capture_location_minutes-hint", "How often the phone reads its location. A shorter interval shows more and costs more battery.")}
  </label>
  <p class="meta field-hint" id="location-provider-hint">${t("body.w11b.policy-forms.2")}</p>
  <div class="stack">${boxes}</div>`;
}

/** @param {boolean} value */
function checkedAttr(value) {
  return value ? "checked" : "";
}

/**
 * Schedules tab fields: Bedtime and Focus time in a two-column card layout.
 *
 * @param {any} body
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
export function scheduleFieldsHtml(body, { draft = null, problems = [] } = {}) {
  const managed = managedDevicePolicyDefaults(body);
  const focusStart = draftValue(draft, "device_owner_focus_start") ?? managed.focus_start;
  const focusEnd = draftValue(draft, "device_owner_focus_end") ?? managed.focus_end;
  const focusStartProblem = fieldProblem(problems, "device_owner_focus_start");
  const focusEndProblem = fieldProblem(problems, "device_owner_focus_end");
  const focusEnabled = draft ? Boolean(draft.get("device_owner_focus_enabled")) : managed.focus_enabled;
  const focusPackages = draftValue(draft, "device_owner_focus_packages") ?? managed.focus_packages.join("\n");
  const bedtimeStart = draftValue(draft, "device_owner_bedtime_start") ?? managed.bedtime_start;
  const bedtimeEnd = draftValue(draft, "device_owner_bedtime_end") ?? managed.bedtime_end;
  const bedtimeStartProblem = fieldProblem(problems, "device_owner_bedtime_start");
  const bedtimeEndProblem = fieldProblem(problems, "device_owner_bedtime_end");
  const cameraBedtime = draft ? Boolean(draft.get("device_owner_camera_bedtime")) : managed.camera_bedtime;

  return `<div class="policy-cards">
    <section class="policy-card stack" aria-labelledby="bedtime-heading">
      <h2 id="bedtime-heading">Bedtime</h2>
      <p class="meta field-hint" id="bedtime-hint">${t("body.w11b.policy-forms.28")}</p>
      <div class="policy-time-grid">
        <label class="block" for="device_owner_bedtime_start"><span class="meta">${t("body.w11b.policy-forms.29")}</span>
          <input id="device_owner_bedtime_start" name="device_owner_bedtime_start" type="time" value="${escapeHtml(bedtimeStart)}"${fieldAria(bedtimeStartProblem, "device_owner_bedtime_start", ["bedtime-hint"])}>
          ${fieldErrorHtml(bedtimeStartProblem, "device_owner_bedtime_start")}
        </label>
        <label class="block" for="device_owner_bedtime_end"><span class="meta">${t("body.w11b.policy-forms.30")}</span>
          <input id="device_owner_bedtime_end" name="device_owner_bedtime_end" type="time" value="${escapeHtml(bedtimeEnd)}"${fieldAria(bedtimeEndProblem, "device_owner_bedtime_end", ["bedtime-hint"])}>
          ${fieldErrorHtml(bedtimeEndProblem, "device_owner_bedtime_end")}
        </label>
      </div>
      ${bedtimeBar({ start: bedtimeStart, end: bedtimeEnd })}
      ${dayWindowSentence({ start: bedtimeStart, end: bedtimeEnd }, "Bedtime", "bedtime-window")}
      <div class="policy-card-footer stack">
        <label class="check"><input type="checkbox" name="device_owner_camera_bedtime" value="on" ${checkedAttr(cameraBedtime)}><span>${t("body.w11b.policy-forms.31")}</span></label>
        <p class="meta">${t("body.w11b.policy-forms.32")}</p>
      </div>
    </section>

    <section class="policy-card stack" aria-labelledby="focus-heading">
      <h2 id="focus-heading">Focus time</h2>
      <label class="switch">
        <input type="checkbox" name="device_owner_focus_enabled" value="on" ${checkedAttr(focusEnabled)}>
        <span class="switch-track" aria-hidden="true"></span>
        <span>${t("body.w11b.policy-forms.23")}</span>
      </label>
      <p class="meta field-hint" id="focus-window-hint">${t("body.w11b.policy-forms.25")}</p>
      <div class="policy-time-grid">
        <label class="block" for="device_owner_focus_start"><span class="meta">${t("body.w11b.policy-forms.26")}</span>
          <input id="device_owner_focus_start" name="device_owner_focus_start" type="time" value="${escapeHtml(focusStart)}"${fieldAria(focusStartProblem, "device_owner_focus_start", ["focus-window-hint"])}>
          ${fieldErrorHtml(focusStartProblem, "device_owner_focus_start")}
        </label>
        <label class="block" for="device_owner_focus_end"><span class="meta">${t("body.w11b.policy-forms.27")}</span>
          <input id="device_owner_focus_end" name="device_owner_focus_end" type="time" value="${escapeHtml(focusEnd)}"${fieldAria(focusEndProblem, "device_owner_focus_end", ["focus-window-hint"])}>
          ${fieldErrorHtml(focusEndProblem, "device_owner_focus_end")}
        </label>
      </div>
      ${dayWindowSentence({ start: focusStart, end: focusEnd }, "Focus time", "focus-window")}
      <label class="block" for="device_owner_focus_packages"><span class="meta">${t("body.w11b.policy-forms.24")}</span>
        <textarea id="device_owner_focus_packages" name="device_owner_focus_packages" rows="3" placeholder="com.example.study">${escapeHtml(focusPackages)}</textarea>
      </label>
      <p class="meta policy-card-footer">${t("policy.hub.focusEmergencyNote")}</p>
    </section>
  </div>`;
}

/**
 * Safety rules tab fields: new-app quarantine, pending approvals, browser safety,
 * and lock-screen emergency contact.
 *
 * @param {any} body
 * @param {{installedApps?: any[], draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
export function safetyFieldsHtml(body, { installedApps = [], draft = null } = {}) {
  const managed = managedDevicePolicyDefaults(body);
  const quarantineEnabled = draft ? Boolean(draft.get("device_owner_quarantine_enabled")) : managed.quarantine_enabled;
  const quarantineApproved = draftValue(draft, "device_owner_quarantine_approved") ?? managed.quarantine_approved.join("\n");
  const iceContact = draftValue(draft, "device_owner_ice_contact") ?? managed.ice_contact;
  const browserEnabled = draft ? Boolean(draft.get("device_owner_browser_enabled")) : managed.browser_enabled;
  const browserPackages = draftValue(draft, "device_owner_browser_packages") ?? managed.browser_packages.join("\n");
  const browserSafeSearch = draft ? Boolean(draft.get("device_owner_browser_safe_search")) : managed.browser_safe_search;
  const browserYoutubeRestricted = draft
    ? Boolean(draft.get("device_owner_browser_youtube_restricted"))
    : managed.browser_youtube_restricted;

  const pendingApps = installedApps.filter(function isPending(app) { return Boolean(app && !app.removed && app.quarantined); });
  const pendingHtml = pendingApps.length
    ? `<div class="stack" aria-label="Pending app approvals">
        <p class="meta"><strong>Waiting for approval (${pendingApps.length})</strong></p>
        <ul class="list-plain">
          ${pendingApps
            .map(
              (app) => `<li class="row">
                <span><strong>${escapeHtml(app.label || app.package)}</strong> <span class="meta">${escapeHtml(app.package)}</span></span>
                <button type="submit" name="approve" value="${escapeHtml(app.package)}" class="link">Approve</button>
              </li>`,
            )
            .join("")}
        </ul>
      </div>`
    : `<p class="meta">${t("policy.hub.noPendingApps")}</p>`;

  return `<div class="policy-cards">
    <section class="policy-card stack" aria-labelledby="safety-new-apps-heading">
      <h2 id="safety-new-apps-heading">New apps</h2>
      <p class="meta">${t("body.w11b.policy-forms.16")}</p>
      <label class="switch">
        <input type="checkbox" name="device_owner_quarantine_enabled" value="on" ${checkedAttr(quarantineEnabled)}>
        <span class="switch-track" aria-hidden="true"></span>
        <span>${t("body.w11b.policy-forms.17")}</span>
      </label>
      ${pendingHtml}
      <label class="block" for="device_owner_quarantine_approved"><span class="meta">${t("body.w11b.policy-forms.18")}</span>
        <textarea id="device_owner_quarantine_approved" name="device_owner_quarantine_approved" rows="3" placeholder="com.example.reader">${escapeHtml(quarantineApproved)}</textarea>
      </label>
    </section>

    <section class="policy-card stack" aria-labelledby="safety-browser-heading">
      <h2 id="safety-browser-heading">Browser safety</h2>
      <p class="meta field-hint" id="browser-policy-hint">${t("body.w11b.policy-forms.39")}</p>
      <label class="switch">
        <input type="checkbox" name="device_owner_browser_enabled" value="on" aria-describedby="browser-policy-hint" ${checkedAttr(browserEnabled)}>
        <span class="switch-track" aria-hidden="true"></span>
        <span>${t("body.w11b.policy-forms.40")}</span>
      </label>
      <label class="check"><input type="checkbox" name="device_owner_browser_safe_search" value="on" ${checkedAttr(browserSafeSearch)}><span>Force Google SafeSearch</span></label>
      <label class="check"><input type="checkbox" name="device_owner_browser_youtube_restricted" value="on" ${checkedAttr(browserYoutubeRestricted)}><span>${t("body.w11b.policy-forms.42")}</span></label>
      <label class="block" for="device_owner_browser_packages"><span class="meta">${t("body.w11b.policy-forms.41")}</span>
        <textarea id="device_owner_browser_packages" name="device_owner_browser_packages" rows="2" placeholder="com.android.chrome" aria-describedby="browser-policy-hint">${escapeHtml(browserPackages)}</textarea>
      </label>
    </section>
  </div>

  <section class="policy-card stack" aria-labelledby="safety-ice-heading">
    <h2 id="safety-ice-heading">Lock-screen emergency contact</h2>
    <label class="block" for="device_owner_ice_contact"><span class="meta">${t("body.w11b.policy-forms.15")}</span>
      <input id="device_owner_ice_contact" name="device_owner_ice_contact" type="text" maxlength="80" value="${escapeHtml(iceContact)}" placeholder="Parent, 555-0100">
    </label>
  </section>`;
}

/**
 * Device Owner hardening, system apps, VPN/DNS, Wi-Fi guardrails, and OS updates for
 * the Data & device tab. Everyday controls (bedtime, focus, quarantine, emergency
 * contact, browser safety) live on the Schedules and Safety rules tabs.
 *
 * @param {any} body @param {any} device @param {any} family
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
export function deviceOwnerHardeningFieldsHtml(body, device, family, { draft = null, problems = [] } = {}) {
  const managed = managedDevicePolicyDefaults(body);
  /** @param {boolean} value */
  function checked(value) { return value ? "checked" : ""; }
  /** @param {string[]} values */
  function text(values) { return escapeHtml(values.join("\n")); }
  const owner = String(device?.info?.device_owner ?? "") === "true";
  const updateStart = draftValue(draft, "device_owner_os_update_start") ?? managed.os_update_start;
  const updateEnd = draftValue(draft, "device_owner_os_update_end") ?? managed.os_update_end;
  const updateStartProblem = fieldProblem(problems, "device_owner_os_update_start");
  const updateEndProblem = fieldProblem(problems, "device_owner_os_update_end");
  return `<fieldset class="stack">
    <legend>Managed device controls</legend>
    <p class="meta">${t("body.w11b.policy-forms.3")}</p>
    ${owner
      ? `<div class="notice ok" role="status">This phone reports itself as fully managed.</div>`
      : `<div class="notice warn" role="status">This phone is not fully managed yet. Saving these settings records them safely,
         but Android will not apply Device Owner controls until the lifecycle gate and provisioning steps are complete.</div>`}
    <label class="check">
      <input type="checkbox" name="managed_device_owner" value="on" ${checked(managed.enabled)}>
      <span>${t("body.w11b.policy-forms.4")}</span>
    </label>
    <p class="meta">${owner
      ? `Unchecking this changes the policy controls only; it does not remove Android Device Owner management. To stop managing this phone, use <a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}#unenroll">Stop managing this phone</a>. The diary stays intact.`
      : "Leave this unchecked to remove the managed-device block without changing limits or collection."}</p>

    <label class="block" for="device_owner_hardening_profile"><span class="meta">Hardening profile</span>
      <select id="device_owner_hardening_profile" name="device_owner_hardening_profile">
        <option value="dev" ${managed.hardening_profile === "dev" ? "selected" : ""}>${t("body.w11b.policy-forms.5")}</option>
        <option value="standard" ${managed.hardening_profile === "standard" ? "selected" : ""}>${t("body.w11b.policy-forms.6")}</option>
        <option value="strict" ${managed.hardening_profile === "strict" ? "selected" : ""}>${t("body.w11b.policy-forms.7")}</option>
      </select>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_auto_update" value="on" ${checked(managed.auto_update)}><span>${t("body.w11b.policy-forms.8")}</span></label>
    <label class="block" for="device_owner_update_repository_url"><span class="meta">${t("body.w11b.policy-forms.9")}</span>
      <input id="device_owner_update_repository_url" name="device_owner_update_repository_url" type="url" value="${escapeHtml(managed.update_repository_url || "https://fdroid.freyajeffers.rocks/repo/")}" readonly>
    </label>
    <label class="block" for="device_owner_curated_update_packages"><span class="meta">${t("body.w11b.policy-forms.10")}</span>
      <textarea id="device_owner_curated_update_packages" name="device_owner_curated_update_packages" rows="2" placeholder="com.jeffers.pantrycraft">${text(managed.curated_update_packages)}</textarea>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_lock_debugging" value="on" ${checked(managed.lock_debugging)}><span>Block debugging features</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_factory_reset" value="on" ${checked(managed.lock_factory_reset)}><span>${t("body.w11b.policy-forms.11")}</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_tethering" value="on" ${checked(managed.lock_tethering)}><span>${t("body.w11b.policy-forms.12")}</span></label>
    <label class="block" for="device_owner_enforcement_mode"><span class="meta">App enforcement mode</span>
      <select id="device_owner_enforcement_mode" name="device_owner_enforcement_mode">
        <option value="overlay" ${managed.enforcement_mode === "overlay" ? "selected" : ""}>${t("body.w11b.policy-forms.13")}</option>
        <option value="suspend" ${managed.enforcement_mode === "suspend" ? "selected" : ""}>Android package suspension</option>
        <option value="hybrid" ${managed.enforcement_mode === "hybrid" ? "selected" : ""}>${t("body.w11b.policy-forms.14")}</option>
      </select>
    </label>

    <h3>${t("body.w11b.policy-forms.19")}</h3>
    <label class="check"><input type="checkbox" name="device_owner_restore_system_apps" value="on" ${checked(managed.restore_system_apps)}><span>${t("body.w11b.policy-forms.20")}</span></label>
    <label class="block" for="device_owner_allowed_system_apps"><span class="meta">${t("body.w11b.policy-forms.21")}</span>
      <textarea id="device_owner_allowed_system_apps" name="device_owner_allowed_system_apps" rows="3" placeholder="com.android.camera">${text(managed.allowed_system_apps)}</textarea>
    </label>
    <label class="block" for="device_owner_hidden_system_apps"><span class="meta">${t("body.w11b.policy-forms.22")}</span>
      <textarea id="device_owner_hidden_system_apps" name="device_owner_hidden_system_apps" rows="3" placeholder="com.example.package">${text(managed.hidden_system_apps)}</textarea>
    </label>

    <h3>Network and recovery</h3>
    <label class="block" for="device_owner_private_dns_host"><span class="meta">${t("body.w11b.policy-forms.33")}</span>
      <input id="device_owner_private_dns_host" name="device_owner_private_dns_host" type="text" inputmode="url" value="${escapeHtml(managed.private_dns_host)}" placeholder="dns.example.test" autocomplete="off">
    </label>
    <label class="block" for="device_owner_vpn_package"><span class="meta">${t("body.w11b.policy-forms.34")}</span>
      <input id="device_owner_vpn_package" name="device_owner_vpn_package" type="text" value="${escapeHtml(managed.vpn_package)}" placeholder="com.example.vpn" autocomplete="off">
    </label>
    <label class="block" for="device_owner_vpn_signer_sha256"><span class="meta">${t("body.w11b.policy-forms.60")}</span>
      <input id="device_owner_vpn_signer_sha256" name="device_owner_vpn_signer_sha256" type="text" value="${escapeHtml(managed.vpn_signer_sha256)}" placeholder="AA:BB:CC:…" autocomplete="off" spellcheck="false">
    </label>
    <label class="check"><input type="checkbox" name="device_owner_vpn_lockdown" value="on" ${checked(managed.vpn_lockdown)}><span>${t("body.w11b.policy-forms.35")}</span></label>
    <label class="block" for="device_owner_vpn_allowlist"><span class="meta">${t("body.w11b.policy-forms.36")}</span>
      <textarea id="device_owner_vpn_allowlist" name="device_owner_vpn_allowlist" rows="3" placeholder="com.jeffers.phonediary">${text(managed.vpn_allowlist)}</textarea>
    </label>
    <label class="block" for="device_owner_frp_accounts"><span class="meta">${t("body.w11b.policy-forms.37")}</span>
      <textarea id="device_owner_frp_accounts" name="device_owner_frp_accounts" rows="2" placeholder="parent@example.test">${text(managed.frp_account_ids)}</textarea>
    </label>

    <p class="meta field-hint" id="wifi-floor-hint">${t("body.w11b.policy-forms.43")}</p>
    <label class="block" for="device_owner_wifi_security"><span class="meta">${t("body.w11b.policy-forms.44")}</span>
      <select id="device_owner_wifi_security" name="device_owner_wifi_security" aria-describedby="wifi-floor-hint">
        <option value="open" ${managed.wifi_security === "open" ? "selected" : ""}>${t("body.w11b.policy-forms.45")}</option>
        <option value="personal" ${managed.wifi_security === "personal" ? "selected" : ""}>${t("body.w11b.policy-forms.46")}</option>
        <option value="enterprise" ${managed.wifi_security === "enterprise" ? "selected" : ""}>${t("body.w11b.policy-forms.47")}</option>
      </select>
    </label>
    <label class="block" for="device_owner_wifi_ssids"><span class="meta">${t("body.w11b.policy-forms.48")}</span>
      <textarea id="device_owner_wifi_ssids" name="device_owner_wifi_ssids" rows="2" placeholder="Home Wi-Fi" aria-describedby="wifi-floor-hint">${text(managed.wifi_ssids)}</textarea>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_lock_wifi_config" value="on" ${checked(managed.lock_wifi_config)}><span>${t("body.w11b.policy-forms.49")}</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_airplane_mode" value="on" ${checked(managed.lock_airplane_mode)}><span>Block airplane mode</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_data_roaming" value="on" ${checked(managed.lock_data_roaming)}><span>Block data roaming</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_mobile_network_config" value="on" ${checked(managed.lock_mobile_network_config)}><span>${t("body.w11b.policy-forms.50")}</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_location_config" value="on" ${checked(managed.lock_location_config)}><span>${t("body.w11b.policy-forms.51")}</span></label>

    <p class="meta field-hint" id="os-update-hint">${t("body.w11b.policy-forms.52")}</p>
    <label class="block" for="device_owner_os_update_mode"><span class="meta">Android system updates</span>
      <select id="device_owner_os_update_mode" name="device_owner_os_update_mode" aria-describedby="os-update-hint">
        <option value="automatic" ${managed.os_update_mode === "automatic" ? "selected" : ""}>${t("body.w11b.policy-forms.53")}</option>
        <option value="windowed" ${managed.os_update_mode === "windowed" ? "selected" : ""}>${t("body.w11b.policy-forms.54")}</option>
        <option value="freeze" ${managed.os_update_mode === "freeze" ? "selected" : ""}>${t("body.w11b.policy-forms.55")}</option>
      </select>
    </label>
    <div class="row">
      <label class="block" for="device_owner_os_update_start"><span class="meta">${t("body.w11b.policy-forms.56")}</span>
        <input id="device_owner_os_update_start" name="device_owner_os_update_start" type="time" step="1800" value="${escapeHtml(updateStart)}"${fieldAria(updateStartProblem, "device_owner_os_update_start", ["os-update-hint"])}>
        ${fieldErrorHtml(updateStartProblem, "device_owner_os_update_start")}
      </label>
      <label class="block" for="device_owner_os_update_end"><span class="meta">${t("body.w11b.policy-forms.57")}</span>
        <input id="device_owner_os_update_end" name="device_owner_os_update_end" type="time" step="1800" value="${escapeHtml(updateEnd)}"${fieldAria(updateEndProblem, "device_owner_os_update_end", ["os-update-hint"])}>
        ${fieldErrorHtml(updateEndProblem, "device_owner_os_update_end")}
      </label>
    </div>
    ${dayWindowSentence({ start: updateStart, end: updateEnd }, "The update window", "update-window")}
    <label class="block" for="device_owner_os_update_stale_days"><span class="meta">${t("body.w11b.policy-forms.58")}</span>
      <input id="device_owner_os_update_stale_days" name="device_owner_os_update_stale_days" type="number" inputmode="numeric" min="1" max="90" step="1" value="${escapeHtml(String(managed.os_update_stale_days))}" aria-describedby="os-update-hint">
    </label>

    <p class="meta">${t("body.w11b.policy-forms.59")}</p>
  </fieldset>`;
}

/**
 * Combined managed-device block (retained for backward compatibility with direct callers).
 *
 * @param {any} body @param {any} device @param {any} family
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
export function deviceOwnerFieldsHtml(body, device, family, opts = {}) {
  return `${deviceOwnerHardeningFieldsHtml(body, device, family, opts)}
${scheduleFieldsHtml(body, opts)}
${safetyFieldsHtml(body, opts)}`;
}
