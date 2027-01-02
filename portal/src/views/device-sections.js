// @ts-check
// Identity, capture and location: the sections a phone page reads.

import { t } from "../i18n/index.js";
import { duration, escapeHtml, relativeTime } from "../lib/format.js";
import { trustDisclosure } from "./primitives.js";

export const deviceInfoLabels = [
  ["manufacturer", "Manufacturer"],
  ["model", "Model"],
  ["brand", "Brand"],
  ["hardware", "Hardware"],
  ["release", "Android"],
  ["sdk_int", "SDK"],
  ["security_patch", "Security patch"],
  ["locale", "Locale"],
  ["timezone", "Time zone"],
  ["screen_width_px", "Screen width"],
  ["screen_height_px", "Screen height"],
  ["density_dpi", "Density"],
  ["abi", "ABI"],
  ["app_version", "App version"],
  ["device_owner_hardening_profile", "Device Owner hardening"],
  ["device_owner_affiliation_ids", "Device Owner affiliation IDs"],
  ["device_owner_expected_affiliation_id", "Expected affiliation ID"],
  ["device_owner_affiliation_verified", "Device Owner affiliation"],
  ["device_owner_restrictions", "Device Owner restrictions"],
  ["device_owner_update_outcome", "Device Owner update"],
  ["device_owner_update_checked_at", "Device Owner update checked"],
  ["device_owner_update_candidate_version", "Device Owner candidate version"],
];

/** What the phone says it is — enough to confirm it is the right phone. */
export function deviceIdentitySection(device) {
  const info = device.info ?? {};
  const labelledRows = deviceInfoLabels
    .filter(([key]) => info[key] !== undefined && info[key] !== "")
    .map(
      ([key, label]) =>
        `<tr><th scope="row">${escapeHtml(label)}</th><td data-label="${escapeHtml(label)}">${escapeHtml(String(info[key]))}</td></tr>`,
    )
    .join("");

  if (!labelledRows) {
    return `<h2>This phone</h2><p class="meta">${t("body.device-sections.1")}</p>`;
  }
  return `<h2>This phone</h2><table class="table-cards"><tbody>${labelledRows}</tbody></table>`;
}

/** Where one blocked row came from, so a parent can tell a policy from a click. */
function captureSourceLabel(capture) {
  const policyRevision = capture?.policy_revision;
  if (capture?.policy_source !== "signed policy" || policyRevision === null || policyRevision === undefined) {
    return "direct write (not from policy)";
  }
  const sha = typeof capture?.policy_sha256 === "string" && capture.policy_sha256
    ? ` · ${capture.policy_sha256.slice(0, 12)}`
    : "";
  return `from policy rev ${policyRevision}${sha}`;
}

/**
 * The retry a failed reconcile gets. It pushes the signed policy into the projection
 * again; it does not publish a new revision, so it cannot move the phone's policy.
 */
function reconcileRetryForm(device, family, csrf) {
  return `<div class="notice bad">
    <p>${escapeHtml(t("body.device-sections.reconcile-failed-inline"))}</p>
    <form method="post" action="/f/${family.id}/devices/${device.id}/capture/apply" class="row">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <button type="submit">${escapeHtml(t("body.device-sections.reconcile-retry"))}</button>
    </form>
    <p class="meta">${escapeHtml(t("body.device-sections.reconcile-retry-help"))}</p>
  </div>`;
}

/** Which data is retained, and which apps are never read. */
export function captureSection(device, family, csrf, capture, installedApps, readOnly = false, reconcile = null) {
  const days = capture?.retention_days ?? 7;
  const snapshotTtlHours = capture?.snapshot_ttl_hours ?? 72;
  const screenshotTtlHours = Math.min(72, Math.max(1, Number(capture?.screenshot_ttl_hours ?? 72)));
  const blocked = capture?.blocked ?? [];
  const policyRevision = capture?.policy_revision;
  const policySource = capture?.policy_source ?? "projection";
  const fromPolicy = policySource === "signed policy" && policyRevision !== null && policyRevision !== undefined;
  const sourceLabel = captureSourceLabel(capture);
  const choices = [1, 7, 14, 30, 90]
    .map(
      (d) =>
        `<option value="${d}" ${Number(days) === d ? "selected" : ""}>${d} day${d === 1 ? "" : "s"}</option>`,
    )
    .join("");
  const formatHours = (h) => (h >= 24 && h % 24 === 0 ? `${h / 24} day${h === 24 ? "" : "s"}` : `${h} hour${h === 1 ? "" : "s"}`);
  const snapshotTtlChoices = [12, 24, 48, 72, 168, 336, 720]
    .map(
      (h) =>
        `<option value="${h}" ${Number(snapshotTtlHours) === h ? "selected" : ""}>${formatHours(h)}</option>`,
    )
    .join("");
  const screenshotTtlChoices = [1, 6, 12, 24, 48, 72]
    .map(
      (h) =>
        `<option value="${h}" ${Number(screenshotTtlHours) === h ? "selected" : ""}>${formatHours(h)}</option>`,
    )
    .join("");

  const blockedRows = blocked.length
    ? blocked
        .map(
          (/** @type {string} */ pkg) => `<tr><td data-label="App">${escapeHtml(pkg)}<div class="meta">${escapeHtml(sourceLabel)}</div></td>
      <td data-label="Action">${readOnly
        ? `<span class="meta">blocked</span>`
        : `<form method="post" action="/f/${family.id}/devices/${device.id}/capture">
        <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
        <input type="hidden" name="action" value="unblock">
        ${policyRevision ? `<input type="hidden" name="expected_revision" value="${escapeHtml(String(policyRevision))}">` : ""}
        <input type="hidden" name="package" value="${escapeHtml(pkg)}">
        <button type="submit" class="plain">Stop blocking</button>
      </form>`}</td></tr>`,
        )
        .join("")
    : `<tr><td class="meta" colspan="2">Nothing is blocked.</td></tr>`;

  const options = (installedApps ?? [])
    .filter((a) => !a.removed && !blocked.includes(a.package))
    .map(
      (a) =>
        `<option value="${escapeHtml(a.package)}">${escapeHtml(a.label || a.package)}</option>`,
    )
    .join("");

  return `<h2>${t("body.w11b.device-sections.1")}</h2>
${readOnly ? "" : `<form method="post" action="/f/${family.id}/devices/${device.id}/capture" class="row">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="retention">
  <label>Keep
    <select name="days">${choices}</select>
  </label>
  <label>Snapshot TTL
    <select name="snapshot_ttl_hours">${snapshotTtlChoices}</select>
  </label>
  <label>Screenshot TTL (max 72h)
    <select name="screenshot_ttl_hours">${screenshotTtlChoices}</select>
  </label>
  <button type="submit">Save</button>
</form>`}
<p class="meta">${t("body.device-sections.3")}</p>
${trustDisclosure({
  summary: t("trust.retention.summary"),
  items: [
    t("trust.sensitive.plaintext"),
    t("trust.retention.snapshotExpiry"),
    t("trust.sensitive.audit"),
  ],
})}

<h2>Not recorded</h2>
<p class="meta">${t("body.device-sections.4")}</p>
${reconcile?.failed ? reconcileRetryForm(device, family, csrf) : ""}
${reconcile?.ok
  ? `<p class="meta">${escapeHtml(t("body.device-sections.reconciled", {
      revision: String(reconcile.revision),
      applied: String(reconcile.applied),
      added: String(reconcile.added),
      removed: String(reconcile.removed),
    }))}</p>`
  : ""}
<p class="meta">${fromPolicy
  ? t("body.device-sections.policy-blocks", { revision: String(policyRevision) })
  : t("body.device-sections.projection-blocks")}</p>
<table class="table-cards">
  <thead><tr><th scope="col">App</th><th scope="col">Action</th></tr></thead>
  <tbody>${blockedRows}</tbody>
</table>
${options && !readOnly ? `<form method="post" action="/f/${family.id}/devices/${device.id}/capture" class="row">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="block">
  ${policyRevision ? `<input type="hidden" name="expected_revision" value="${escapeHtml(String(policyRevision))}">` : ""}
  <label>Block <select name="package">${options}</select></label>
  <button type="submit">Block this app</button>
</form>` : ""}`;
}

/** Where it last was, and how precisely anyone is entitled to know. */
export function locationSection(location, { locationRequired = false } = {}) {
  if (!location || !location.available) {
    // Two different silences, and the parent cannot tell them apart from one sentence.
    // "Off" is a decision they can change; "on, waiting for a fix" is weather.
    return locationRequired
      ? `<h2>Last location</h2><p class="meta">${t("body.device-sections.5")}</p>`
      : `<h2>Last location</h2><p class="meta">${t("body.device-sections.6")}</p>`;
  }

  const coords = `${location.latitude}, ${location.longitude}`;
  const parts = [
    location.precision === "exact" ? "exact" : "approximate (~1 km)",
    location.accuracy_m ? `±${location.accuracy_m} m` : null,
    location.provider,
    location.altitude_m ? `${location.altitude_m} m altitude` : null,
    location.speed_mps ? `${location.speed_mps} m/s` : null,
  ].filter(Boolean);

  // A cached fix replayed by the provider is still a real position — at the time it was
  // measured. Saying how old it is costs one sentence and stops the page implying she is
  // there now.
  const ageSeconds = Number(location.fix_age_seconds ?? 0);
  const ageNote = ageSeconds > 90
    ? `<p class="meta">Measured ${escapeHtml(duration(ageSeconds))} before it was read — this is where the phone last got a fix, not necessarily where it is now.</p>`
    : "";

  return `<h2>Last location</h2>
${location.is_mocked ? `<div class="notice warn">${t("body.device-sections.7")}</div>` : ""}
<p><strong>${escapeHtml(coords)}</strong></p>
<p class="meta">${parts.map((p) => escapeHtml(String(p))).join(" · ")}</p>
<p class="meta"><time datetime="${escapeHtml(location.observed_at ?? "")}">${escapeHtml(relativeTime(location.observed_at))}</time></p>
${ageNote}`;
}
