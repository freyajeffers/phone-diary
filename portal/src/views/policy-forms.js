// @ts-check
// The capture, collection, location and Device Owner field groups.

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
 * The seven collection switches, and the phone's own view of them.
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
  const switches = COLLECTION_CATEGORIES.map(
    ([category, token, label]) => `<label class="switch">
          <input type="checkbox" name="require_category" value="${token}" ${required.has(category) ? "checked" : ""}>
          <span class="switch-track" aria-hidden="true"></span>
          <span>${escapeHtml(label)}</span>
        </label>`,
  ).join("");
  // `data-mirror` is the token the stylesheet asks about: one attribute, so the seven
  // rules in the components layer and these seven lines cannot name different things.
  const mirrorLines = COLLECTION_CATEGORIES.map(
    ([, token, , collecting]) => `<li data-mirror="${token}">${escapeHtml(collecting)}</li>`,
  ).join("");
  return `<div class="collection-editor">
      <div class="stack">${switches}</div>
      <aside class="mirror" aria-labelledby="mirror-heading">
        <h3 id="mirror-heading">On the phone</h3>
        <ul>${mirrorLines}<li class="mirror-none">Nothing yet. The phone collects only what has been consented to on the phone itself.</li></ul>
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
  <p class="meta field-hint" id="location-provider-hint">Tick every source the phone may use. The phone still needs the child's location permission.</p>
  <div class="stack">${boxes}</div>`;
}

/**
 * The managed-device block.
 *
 * `draft` and `problems` are a refused publish: the posted body, so a half-typed bedtime
 * keeps the time she chose even though the managed block drops an incomplete window, and
 * the sentences to put beside the field they came from. Both are optional — a GET renders
 * from the document alone.
 *
 * @param {any} body @param {any} device @param {any} family
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
export function deviceOwnerFieldsHtml(body, device, family, { draft = null, problems = [] } = {}) {
  const managed = managedDevicePolicyDefaults(body);
  const checked = (value) => value ? "checked" : "";
  const text = (values) => escapeHtml(values.join("\\n"));
  const owner = String(device?.info?.device_owner ?? "") === "true";
  // A refused publish can carry a window the managed block would not keep, so the inputs
  // read the posted body first and the document second.
  const focusStart = draftValue(draft, "device_owner_focus_start") ?? managed.focus_start;
  const focusEnd = draftValue(draft, "device_owner_focus_end") ?? managed.focus_end;
  const bedtimeStart = draftValue(draft, "device_owner_bedtime_start") ?? managed.bedtime_start;
  const bedtimeEnd = draftValue(draft, "device_owner_bedtime_end") ?? managed.bedtime_end;
  const bedtimeStartProblem = fieldProblem(problems, "device_owner_bedtime_start");
  const bedtimeEndProblem = fieldProblem(problems, "device_owner_bedtime_end");
  const updateStart = draftValue(draft, "device_owner_os_update_start") ?? managed.os_update_start;
  const updateEnd = draftValue(draft, "device_owner_os_update_end") ?? managed.os_update_end;
  const updateStartProblem = fieldProblem(problems, "device_owner_os_update_start");
  const updateEndProblem = fieldProblem(problems, "device_owner_os_update_end");
  return `<fieldset class="stack">
    <legend>Managed device controls</legend>
    <p class="meta">These settings apply only when this phone is a fully managed Device Owner.
    A regular installation remains unchanged. The child-facing status screen names every active
    restriction, suspended or hidden package, DNS host, VPN lockdown state, and FRP account count.</p>
    ${owner
      ? `<div class="notice ok" role="status">This phone reports itself as fully managed.</div>`
      : `<div class="notice warn" role="status">This phone is not fully managed yet. Saving these settings records them safely,
         but Android will not apply Device Owner controls until the lifecycle gate and provisioning steps are complete.</div>`}
    <label class="check">
      <input type="checkbox" name="managed_device_owner" value="on" ${checked(managed.enabled)}>
      <span>Use managed-device controls for this phone</span>
    </label>
    <p class="meta">${owner
      ? `Unchecking this changes the policy controls only; it does not remove Android Device Owner management. To stop managing this phone, use <a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}#unenroll">Stop managing this phone</a>. The diary stays intact.`
      : "Leave this unchecked to remove the managed-device block without changing limits or collection."}</p>

    <label class="block" for="device_owner_hardening_profile"><span class="meta">Hardening profile</span>
      <select id="device_owner_hardening_profile" name="device_owner_hardening_profile">
        <option value="dev" ${managed.hardening_profile === "dev" ? "selected" : ""}>Development — no restrictive defaults</option>
        <option value="standard" ${managed.hardening_profile === "standard" ? "selected" : ""}>Standard — protect the guard and updater</option>
        <option value="strict" ${managed.hardening_profile === "strict" ? "selected" : ""}>Strict — add the selected OS controls below</option>
      </select>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_auto_update" value="on" ${checked(managed.auto_update)}><span>Allow signed F-Droid self-updates</span></label>
    <label class="block" for="device_owner_update_repository_url"><span class="meta">Trusted update repository (fixed)</span>
      <input id="device_owner_update_repository_url" name="device_owner_update_repository_url" type="url" value="${escapeHtml(managed.update_repository_url || "https://fdroid.freyajeffers.rocks/repo/")}" readonly>
    </label>
    <label class="block" for="device_owner_curated_update_packages"><span class="meta">Additional signed app packages to keep curated, one per line</span>
      <textarea id="device_owner_curated_update_packages" name="device_owner_curated_update_packages" rows="2" placeholder="com.jeffers.pantrycraft">${text(managed.curated_update_packages)}</textarea>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_lock_debugging" value="on" ${checked(managed.lock_debugging)}><span>Block debugging features</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_factory_reset" value="on" ${checked(managed.lock_factory_reset)}><span>Block factory reset from the child-facing settings</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_tethering" value="on" ${checked(managed.lock_tethering)}><span>Block changes to tethering settings</span></label>
    <label class="block" for="device_owner_enforcement_mode"><span class="meta">App enforcement mode</span>
      <select id="device_owner_enforcement_mode" name="device_owner_enforcement_mode">
        <option value="overlay" ${managed.enforcement_mode === "overlay" ? "selected" : ""}>Visible Phone Diary block screen</option>
        <option value="suspend" ${managed.enforcement_mode === "suspend" ? "selected" : ""}>Android package suspension</option>
        <option value="hybrid" ${managed.enforcement_mode === "hybrid" ? "selected" : ""}>Hybrid native suspension with visible fallback</option>
      </select>
    </label>

    <label class="block" for="device_owner_ice_contact"><span class="meta">Who to call if this phone is found (shown on its lock screen)</span>
      <input id="device_owner_ice_contact" name="device_owner_ice_contact" type="text" maxlength="80" value="${escapeHtml(managed.ice_contact)}" placeholder="Mum, 555-0100">
    </label>

    <h3>New apps</h3>
    <p class="meta">An app installed after this policy is applied waits for approval instead of running
    straight away. Apps that came with the phone, the home screen, the keyboard and the dialer
    are never held, and naming an app in the limits counts as approval.</p>
    <label class="check"><input type="checkbox" name="device_owner_quarantine_enabled" value="on" ${checked(managed.quarantine_enabled)}><span>Hold newly installed apps until a parent approves them</span></label>
    <label class="block" for="device_owner_quarantine_approved"><span class="meta">Apps already approved, one package per line</span>
      <textarea id="device_owner_quarantine_approved" name="device_owner_quarantine_approved" rows="3" placeholder="com.example.reader">${text(managed.quarantine_approved)}</textarea>
    </label>

    <h3>System apps and Focus Mode</h3>
    <label class="check"><input type="checkbox" name="device_owner_restore_system_apps" value="on" ${checked(managed.restore_system_apps)}><span>Restore system apps during managed-policy application and offboarding</span></label>
    <label class="block" for="device_owner_allowed_system_apps"><span class="meta">Allowed system-app packages to enable, one per line</span>
      <textarea id="device_owner_allowed_system_apps" name="device_owner_allowed_system_apps" rows="3" placeholder="com.android.camera">${text(managed.allowed_system_apps)}</textarea>
    </label>
    <label class="block" for="device_owner_hidden_system_apps"><span class="meta">Packages to hide or suspend, one per line</span>
      <textarea id="device_owner_hidden_system_apps" name="device_owner_hidden_system_apps" rows="3" placeholder="com.example.package">${text(managed.hidden_system_apps)}</textarea>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_focus_enabled" value="on" ${checked(managed.focus_enabled)}><span>Enable Focus Mode lock task</span></label>
    <label class="block" for="device_owner_focus_packages"><span class="meta">Focus Mode allowlist packages, one per line (dialer remains available)</span>
      <textarea id="device_owner_focus_packages" name="device_owner_focus_packages" rows="3" placeholder="com.example.study">${text(managed.focus_packages)}</textarea>
    </label>
    <p class="meta field-hint" id="focus-window-hint">Both times use the phone's own clock. A Focus window may cross midnight.</p>
    <div class="row">
      <label class="block" for="device_owner_focus_start"><span class="meta">Focus starts (local time)</span>
        <input id="device_owner_focus_start" name="device_owner_focus_start" type="time" value="${escapeHtml(focusStart)}"${fieldAria(null, "device_owner_focus_start", ["focus-window-hint"])}>
      </label>
      <label class="block" for="device_owner_focus_end"><span class="meta">Focus ends (local time)</span>
        <input id="device_owner_focus_end" name="device_owner_focus_end" type="time" value="${escapeHtml(focusEnd)}"${fieldAria(null, "device_owner_focus_end", ["focus-window-hint"])}>
      </label>
    </div>
    <fieldset class="stack">
      <legend>Bedtime</legend>
      <p class="meta field-hint" id="bedtime-hint">Both times use the phone's own clock. A bedtime may cross midnight — 21:00 to 07:00 is one night, not a mistake. Leave both blank for no bedtime.</p>
      <div class="row">
        <label class="block" for="device_owner_bedtime_start"><span class="meta">Bedtime starts (local time)</span>
          <input id="device_owner_bedtime_start" name="device_owner_bedtime_start" type="time" value="${escapeHtml(bedtimeStart)}"${fieldAria(bedtimeStartProblem, "device_owner_bedtime_start", ["bedtime-hint"])}>
          ${fieldErrorHtml(bedtimeStartProblem, "device_owner_bedtime_start")}
        </label>
        <label class="block" for="device_owner_bedtime_end"><span class="meta">Bedtime ends (local time)</span>
          <input id="device_owner_bedtime_end" name="device_owner_bedtime_end" type="time" value="${escapeHtml(bedtimeEnd)}"${fieldAria(bedtimeEndProblem, "device_owner_bedtime_end", ["bedtime-hint"])}>
          ${fieldErrorHtml(bedtimeEndProblem, "device_owner_bedtime_end")}
        </label>
      </div>
      ${bedtimeBar({ start: bedtimeStart, end: bedtimeEnd })}
      ${dayWindowSentence({ start: bedtimeStart, end: bedtimeEnd }, "Bedtime", "bedtime-window")}
      <label class="check"><input type="checkbox" name="device_owner_camera_bedtime" value="on" ${checked(managed.camera_bedtime)}><span>Turn the camera off during bedtime</span></label>
      <p class="meta">The camera needs a bedtime to follow: with both times blank this switch does nothing. It
      reopens on its own when bedtime ends, and offboarding the phone turns it back on.</p>
    </fieldset>

    <h3>Network and recovery</h3>
    <label class="block" for="device_owner_private_dns_host"><span class="meta">Private DNS hostname only (blank returns to automatic)</span>
      <input id="device_owner_private_dns_host" name="device_owner_private_dns_host" type="text" inputmode="url" value="${escapeHtml(managed.private_dns_host)}" placeholder="dns.example.test" autocomplete="off">
    </label>
    <label class="block" for="device_owner_vpn_package"><span class="meta">Always-on VPN package (blank clears it)</span>
      <input id="device_owner_vpn_package" name="device_owner_vpn_package" type="text" value="${escapeHtml(managed.vpn_package)}" placeholder="com.example.vpn" autocomplete="off">
    </label>
    <label class="check"><input type="checkbox" name="device_owner_vpn_lockdown" value="on" ${checked(managed.vpn_lockdown)}><span>VPN lockdown — block network traffic outside the VPN</span></label>
    <label class="block" for="device_owner_vpn_allowlist"><span class="meta">VPN lockdown allowlist packages, one per line</span>
      <textarea id="device_owner_vpn_allowlist" name="device_owner_vpn_allowlist" rows="3" placeholder="com.jeffers.phonediary">${text(managed.vpn_allowlist)}</textarea>
    </label>
    <label class="block" for="device_owner_frp_accounts"><span class="meta">Factory-reset protection parent accounts, one per line</span>
      <textarea id="device_owner_frp_accounts" name="device_owner_frp_accounts" rows="2" placeholder="parent@example.test">${text(managed.frp_account_ids)}</textarea>
    </label>

    <h3>Browsers, wireless and Android updates</h3>
    <p class="meta field-hint" id="browser-policy-hint">Chrome, Brave and Edge read these settings through Android's managed
    configuration. Firefox for Android has no equivalent switch, so it is not listed rather than silently unmanaged.
    A browser that is not installed yet keeps the settings for when it is.</p>
    <label class="check">
      <input type="checkbox" name="device_owner_browser_enabled" value="on" aria-describedby="browser-policy-hint" ${checked(managed.browser_enabled)}>
      <span>Turn off the browsers' own DNS-over-HTTPS and incognito mode</span>
    </label>
    <label class="block" for="device_owner_browser_packages"><span class="meta">Browsers to configure, one package per line (blank configures Chrome, Brave and Edge)</span>
      <textarea id="device_owner_browser_packages" name="device_owner_browser_packages" rows="2" placeholder="com.android.chrome" aria-describedby="browser-policy-hint">${text(managed.browser_packages)}</textarea>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_browser_safe_search" value="on" ${checked(managed.browser_safe_search)}><span>Force Google SafeSearch</span></label>
    <label class="check"><input type="checkbox" name="device_owner_browser_youtube_restricted" value="on" ${checked(managed.browser_youtube_restricted)}><span>Force YouTube Restricted Mode</span></label>

    <p class="meta field-hint" id="wifi-floor-hint">The security floor and the network list are Android 13 and later. On an older
    release the phone still applies the switches below and records that the floor could not be set.</p>
    <label class="block" for="device_owner_wifi_security"><span class="meta">Wi-Fi security floor</span>
      <select id="device_owner_wifi_security" name="device_owner_wifi_security" aria-describedby="wifi-floor-hint">
        <option value="open" ${managed.wifi_security === "open" ? "selected" : ""}>No floor — open networks are allowed</option>
        <option value="personal" ${managed.wifi_security === "personal" ? "selected" : ""}>Password required — blocks open hotspots</option>
        <option value="enterprise" ${managed.wifi_security === "enterprise" ? "selected" : ""}>Managed network only — school or district Wi-Fi</option>
      </select>
    </label>
    <label class="block" for="device_owner_wifi_ssids"><span class="meta">Networks the phone may join, one name per line (blank allows every network)</span>
      <textarea id="device_owner_wifi_ssids" name="device_owner_wifi_ssids" rows="2" placeholder="Home Wi-Fi" aria-describedby="wifi-floor-hint">${text(managed.wifi_ssids)}</textarea>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_lock_wifi_config" value="on" ${checked(managed.lock_wifi_config)}><span>Block adding or changing Wi-Fi networks</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_airplane_mode" value="on" ${checked(managed.lock_airplane_mode)}><span>Block airplane mode</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_data_roaming" value="on" ${checked(managed.lock_data_roaming)}><span>Block data roaming</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_mobile_network_config" value="on" ${checked(managed.lock_mobile_network_config)}><span>Block changes to mobile network settings (protects a prepaid eSIM)</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_location_config" value="on" ${checked(managed.lock_location_config)}><span>Block changes to location settings</span></label>

    <p class="meta field-hint" id="os-update-hint">App updates are the self-updater's business; this is Android's own
    system update. A window installs overnight and keeps a school morning free of restarts; a freeze holds updates
    until a parent lifts it. A window starts and ends on the half hour, because that is all Android accepts.</p>
    <label class="block" for="device_owner_os_update_mode"><span class="meta">Android system updates</span>
      <select id="device_owner_os_update_mode" name="device_owner_os_update_mode" aria-describedby="os-update-hint">
        <option value="automatic" ${managed.os_update_mode === "automatic" ? "selected" : ""}>Install automatically, whenever Android decides</option>
        <option value="windowed" ${managed.os_update_mode === "windowed" ? "selected" : ""}>Install only inside an overnight window</option>
        <option value="freeze" ${managed.os_update_mode === "freeze" ? "selected" : ""}>Freeze updates until a parent lifts the freeze</option>
      </select>
    </label>
    <div class="row">
      <label class="block" for="device_owner_os_update_start"><span class="meta">Window starts (phone's clock)</span>
        <input id="device_owner_os_update_start" name="device_owner_os_update_start" type="time" step="1800" value="${escapeHtml(updateStart)}"${fieldAria(updateStartProblem, "device_owner_os_update_start", ["os-update-hint"])}>
        ${fieldErrorHtml(updateStartProblem, "device_owner_os_update_start")}
      </label>
      <label class="block" for="device_owner_os_update_end"><span class="meta">Window ends (phone's clock)</span>
        <input id="device_owner_os_update_end" name="device_owner_os_update_end" type="time" step="1800" value="${escapeHtml(updateEnd)}"${fieldAria(updateEndProblem, "device_owner_os_update_end", ["os-update-hint"])}>
        ${fieldErrorHtml(updateEndProblem, "device_owner_os_update_end")}
      </label>
    </div>
    ${dayWindowSentence({ start: updateStart, end: updateEnd }, "The update window", "update-window")}
    <label class="block" for="device_owner_os_update_stale_days"><span class="meta">Tell me when a security patch has waited (days, 1–90)</span>
      <input id="device_owner_os_update_stale_days" name="device_owner_os_update_stale_days" type="number" inputmode="numeric" min="1" max="90" step="1" value="${escapeHtml(String(managed.os_update_stale_days))}" aria-describedby="os-update-hint">
    </label>

    <p class="meta">Android validates package names, DNS hostnames, account addresses, signer continuity,
    and Device Owner status before applying these settings. Offboarding restores controls before ownership is removed.</p>
  </fieldset>`;
}
