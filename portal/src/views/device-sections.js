// @ts-check
// Identity, capture and location: the sections a phone page reads.

import { duration, escapeHtml, relativeTime } from "../lib/format.js";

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
  const rows = deviceInfoLabels
    .filter(([key]) => info[key] !== undefined && info[key] !== "")
    .map(
      ([key, label]) =>
        `<tr><th>${escapeHtml(label)}</th><td>${escapeHtml(String(info[key]))}</td></tr>`,
    )
    .join("");

  if (!rows) {
    return `<h2>This phone</h2><p class="meta">It has not reported its details yet — they arrive with the next sync.</p>`;
  }
  return `<h2>This phone</h2><table><tbody>${rows}</tbody></table>`;
}

/** How long things are kept, and which apps are never read. */
export function captureSection(device, family, csrf, capture, installedApps, readOnly = false) {
  const days = capture?.retention_days ?? 7;
  const blocked = capture?.blocked ?? [];
  const policyRevision = capture?.policy_revision;
  const policySource = capture?.policy_source ?? "projection";
  const choices = [1, 7, 14, 30, 90]
    .map(
      (d) =>
        `<option value="${d}" ${Number(days) === d ? "selected" : ""}>${d} day${d === 1 ? "" : "s"}</option>`,
    )
    .join("");

  const blockedRows = blocked.length
    ? blocked
        .map(
          (pkg) => `<tr><td class="meta">${escapeHtml(pkg)}</td>
      <td>${readOnly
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

  return `<h2>How long things are kept</h2>
${readOnly ? "" : `<form method="post" action="/f/${family.id}/devices/${device.id}/capture" class="row">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="retention">
  <label>Keep
    <select name="days">${choices}</select>
  </label>
  <button type="submit">Save</button>
</form>`}
<p class="meta">Once an entry passes this window it moves out of the live set and stays readable —
search and the diary still find it. The maximum is 90 days; shorter is safer.</p>

<h2>Not recorded</h2>
<p class="meta">A blocked app is skipped before anything is read, and nothing new is recorded for it.
What was already recorded is kept — a block is about what happens next, not about rewriting
the past. The phone shows this same list to whoever uses it.</p>
<p class="meta">${policySource === "signed policy"
    ? `These blocks come from signed policy revision ${escapeHtml(String(policyRevision))}; the phone applies them on its next check-in.`
    : "This list is the server projection until this phone has a signed policy."}</p>
<table><tbody>${blockedRows}</tbody></table>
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
      ? `<h2>Last location</h2><p class="meta">Location is switched on for this phone, but no position has arrived yet. A phone reports when it gets a fix — indoors, that can take a while.</p>`
      : `<h2>Last location</h2><p class="meta">Location is switched off for this phone. Turn it on in the phone's limits if you want to know where it is.</p>`;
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
${location.is_mocked ? `<div class="notice warn">This position is marked as a mock location by the device, so it may not be real.</div>` : ""}
<p><strong>${escapeHtml(coords)}</strong></p>
<p class="meta">${parts.map((p) => escapeHtml(String(p))).join(" · ")}</p>
<p class="meta"><time datetime="${escapeHtml(location.observed_at ?? "")}">${escapeHtml(relativeTime(location.observed_at))}</time></p>
${ageNote}`;
}
