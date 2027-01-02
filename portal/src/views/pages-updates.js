// @ts-check
// The phone's own update approval page (KB-W12-02D).
//
// A Device Owner installs for the family, so "the repository signed this APK" says who
// published the bytes, not who agreed to run them. This page is where the parents agree:
// the repository's candidate is shown, and approving writes one exact archive, version and
// signer into the signed policy with an expiry. In split custody the approval goes through
// the same second-parent co-sign step every other policy publication uses.
//
// The page is honest about what it is: it displays what the repository advertises and writes
// the pin. The phone verifies `entry.jar` against its own pinned repository key, checks the
// archive against the pin, and refuses an expired or unanchored clock — none of that is
// delegated to the browser.

import { escapeHtml, formatTimestamp, isoDateTime } from "../lib/format.js";
import { technicalDetails } from "./primitives.js";
import {
  PIN_DEFAULT_DAYS,
  PIN_MAX_DAYS,
  SELF_UPDATE_PACKAGE,
  TRUSTED_SELF_SIGNER_SHA256,
  canCarryPin,
  gateMatchesCandidate,
  pinProblemSentence,
  repositoryProblemSentence,
  updateEnabled,
} from "../lib/updates.js";

/**
 * A byte count in a size a person reads at a glance.
 * @param {unknown} bytes
 */
function readableBytes(bytes) {
  const value = Number(bytes);
  if (!Number.isFinite(value) || value <= 0) return "";
  if (value >= 1024 * 1024) return `${(value / (1024 * 1024)).toFixed(1)} MB`;
  if (value >= 1024) return `${Math.round(value / 1024)} KB`;
  return `${Math.round(value)} bytes`;
}

/**
 * The evidence link for a release, when the version name is a release tag.
 * @param {string} versionName
 */
function releaseEvidenceHref(versionName) {
  return /^[0-9]+\.[0-9]+\.[0-9]+$/.test(versionName)
    ? `https://github.com/freyajeffers/phone-diary/releases/tag/v${versionName}`
    : "";
}

/**
 * What the policy currently pins, or the absence of a pin.
 * @param {{gate: any, candidate: any}} opts
 */
function currentPinSection({ gate, candidate }) {
  if (!gate) {
    return `<section class="card" aria-labelledby="updates-pin-heading">
  <h2 id="updates-pin-heading">What this phone is pinned to</h2>
  <p class="meta">No release pin is set in this phone's policy.</p>
</section>`;
  }
  const matches = gateMatchesCandidate(gate, candidate);
  const expiresAt = String(gate.expires_at ?? "");
  const expiresHuman = formatTimestamp(expiresAt, "UTC", "Unknown");
  const versionLabel = gate.git_tag ? String(gate.git_tag) : `Build ${String(gate.allowed_version_code ?? "")}`;
  return `<section class="card" aria-labelledby="updates-pin-heading">
  <h2 id="updates-pin-heading">What this phone is pinned to</h2>
  ${matches ? `<p class="meta">This is the build the policy currently pins.</p>` : ""}
  <dl class="facts">
    <dt>Approved version</dt><dd>${escapeHtml(versionLabel)}</dd>
    <dt>Expires</dt><dd><time datetime="${escapeHtml(isoDateTime(expiresAt))}">${escapeHtml(expiresHuman)}</time></dd>
  </dl>
  ${technicalDetails({
    summary: "Technical details",
    className: "",
    body: `<dl class="facts">
    <dt>Version code</dt><dd>${escapeHtml(String(gate.allowed_version_code ?? ""))}</dd>
    <dt>APK SHA-256</dt><dd><code class="break">${escapeHtml(String(gate.allowed_apk_sha256 ?? ""))}</code></dd>
    <dt>Signer SHA-256</dt><dd><code class="break">${escapeHtml(String(gate.allowed_signer_sha256 ?? ""))}</code></dd>
    ${expiresAt ? `<dt>Expires (UTC)</dt><dd><code>${escapeHtml(expiresAt)}</code></dd>` : ""}
    ${gate.git_tag ? `<dt>Git tag</dt><dd>${escapeHtml(String(gate.git_tag))}</dd>` : ""}
    ${Number.isInteger(gate.rekor_log_index) ? `<dt>Rekor log index</dt><dd>${escapeHtml(String(gate.rekor_log_index))}</dd>` : ""}
  </dl>`,
  })}
</section>`;
}

/**
 * The candidate the repository offers, or why it is not shown.
 * @param {{repository: any, candidate: any}} opts
 */
function candidateSection({ repository, candidate }) {
  if (!repository?.ok) {
    return `<section class="card" aria-labelledby="updates-candidate-heading">
  <h2 id="updates-candidate-heading">What the repository advertises</h2>
  <p class="meta">${escapeHtml(repositoryProblemSentence(repository?.reason ?? ""))}</p>
</section>`;
  }
  if (!candidate) {
    return `<section class="card" aria-labelledby="updates-candidate-heading">
  <h2 id="updates-candidate-heading">What the repository advertises</h2>
  <p class="meta">The repository lists no release for this app right now.</p>
</section>`;
  }
  const evidenceHref = releaseEvidenceHref(candidate.versionName);
  const size = readableBytes(candidate.size);
  return `<section class="card" aria-labelledby="updates-candidate-heading">
  <h2 id="updates-candidate-heading">Available app update</h2>
  <p class="meta">The phone verifies the signed release before downloading or installing anything.</p>
  <dl class="facts">
    <dt>Version</dt><dd>${escapeHtml(candidate.versionName || "unknown")}</dd>
    ${size ? `<dt>Size</dt><dd>${escapeHtml(size)}</dd>` : ""}
    ${evidenceHref ? `<dt>Release notes</dt><dd><a href="${escapeHtml(evidenceHref)}">Release notes for v${escapeHtml(candidate.versionName)}</a></dd>` : ""}
  </dl>
  ${technicalDetails({
    summary: "Technical details",
    className: "",
    body: `<dl class="facts">
    <dt>Version code</dt><dd>${escapeHtml(String(candidate.versionCode))}</dd>
    <dt>APK SHA-256</dt><dd><code class="break">${escapeHtml(candidate.sha256)}</code></dd>
    <dt>Signer SHA-256</dt><dd><code class="break">${escapeHtml(candidate.signerDigests.join(", "))}</code></dd>
    <dt>File</dt><dd><code>${escapeHtml(candidate.fileName || "unknown")}</code></dd>
  </dl>`,
  })}
</section>`;
}

/**
 * The approval card: the form, or the reason there is no form.
 * @param {{family: any, device: any, csrf: string, candidate: any, repository: any,
 *          policyBody: any, latched: boolean, canApprove: boolean, policyRevision: number}} opts
 */
function approveSection({ family, device, csrf, candidate, repository, policyBody, latched, canApprove, policyRevision }) {
  const heading = `<h2 id="updates-approve-heading">Approve this build</h2>`;
  if (!repository?.ok || !candidate) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">There is no candidate to approve until the repository can be read.</p>
</section>`;
  }
  if (!canApprove) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">Only an owner or a parent can approve an update for this phone.</p>
</section>`;
  }
  if (!canCarryPin(policyBody)) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">Automatic update settings are not set up for this phone yet.
  Save the advanced settings page once, then come back to approve this update.</p>
</section>`;
  }
  if (!updateEnabled(policyBody)) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">Automatic updates are switched off in this phone's policy, so a pin would not
  install anything until updates are switched back on.</p>
</section>`;
  }
  const signerTrusted =
    candidate.signerDigests.length === 1 &&
    String(candidate.signerDigests[0]).toLowerCase() === TRUSTED_SELF_SIGNER_SHA256;
  if (!signerTrusted) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">The repository's candidate is not signed by the key this build trusts, so it
  cannot be pinned. Nothing can be approved here until the repository publishes a build
  signed by that key.</p>
</section>`;
  }
  const custodyNote = latched
    ? `<p class="meta">This household is in split custody: approving this build also needs the other parent's key.</p>`
    : "";
  const action = `/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/updates`;
  return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">Approving lets Phone Diary install this exact verified version while the approval
  has not expired.</p>
  ${technicalDetails({
    summary: "Technical details",
    className: "",
    body: `<dl class="facts"><dt>Package</dt><dd><code>${escapeHtml(SELF_UPDATE_PACKAGE)}</code></dd></dl>`,
  })}
  ${custodyNote}
  <form method="post" action="${action}" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="expected_revision" value="${escapeHtml(String(policyRevision))}">
    <label for="pin-days">How long this approval lasts</label>
    <select id="pin-days" name="days">
      <option value="${PIN_DEFAULT_DAYS}" selected>${PIN_DEFAULT_DAYS} days</option>
      <option value="14">14 days</option>
      <option value="${PIN_MAX_DAYS}">${PIN_MAX_DAYS} days</option>
    </select>
    <button type="submit">Approve &amp; Pin Update</button>
  </form>
</section>`;
}

/**
 * The whole update-approval page body.
 * @param {{family: any, device: any, email: string, csrf: string, gate: any,
 *          candidate: any, repository: any, policyBody: any, latched: boolean,
 *          canApprove: boolean, policyRevision: number, flash?: string, error?: string,
 *          problems?: string[]}} opts
 */
export function updatesPage({
  family,
  device,
  csrf,
  gate,
  candidate,
  repository,
  policyBody,
  latched = false,
  canApprove = false,
  policyRevision = 0,
  flash = "",
  error = "",
  problems = [],
}) {
  const problemText = problems.length ? pinProblemSentence(problems) : error;
  const back = `/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}`;
  return `<h1>Update approval</h1>
<p class="lede">${escapeHtml(family.name)} · ${escapeHtml(device.nickname ?? "")}</p>
<p class="meta"><a href="${back}">Back to the phone</a></p>
${flash ? `<div class="notice" role="status">${escapeHtml(flash)}</div>` : ""}
${problemText ? `<div class="notice bad" role="alert">${escapeHtml(problemText)}</div>` : ""}
${currentPinSection({ gate, candidate })}
${candidateSection({ repository, candidate })}
${approveSection({ family, device, csrf, candidate, repository, policyBody, latched, canApprove, policyRevision })}`;
}
