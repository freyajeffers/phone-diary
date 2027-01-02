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

import { t, tp } from "../i18n/index.js";
import { escapeHtml, isoDateTime } from "../lib/format.js";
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
  return t("updates.bytes", { count: Math.round(value) });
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
  <h2 id="updates-pin-heading">${t("updates.pinHeading")}</h2>
  <p class="meta">${t("updates.noPin")}</p>
</section>`;
  }
  const matches = gateMatchesCandidate(gate, candidate);
  const expiresAt = String(gate.expires_at ?? "");
  return `<section class="card" aria-labelledby="updates-pin-heading">
  <h2 id="updates-pin-heading">${t("updates.pinHeading")}</h2>
  ${matches ? `<p class="meta">${t("updates.pinMatches")}</p>` : ""}
  <dl class="facts">
    <dt>${t("updates.labelVersionCode")}</dt><dd>${escapeHtml(String(gate.allowed_version_code ?? ""))}</dd>
    <dt>${t("updates.labelApkSha")}</dt><dd><code class="break">${escapeHtml(String(gate.allowed_apk_sha256 ?? ""))}</code></dd>
    <dt>${t("updates.labelSignerSha")}</dt><dd><code class="break">${escapeHtml(String(gate.allowed_signer_sha256 ?? ""))}</code></dd>
    <dt>${t("updates.labelExpires")}</dt><dd><time datetime="${escapeHtml(isoDateTime(expiresAt))}">${escapeHtml(expiresAt || t("updates.unknown"))}</time></dd>
    ${gate.git_tag ? `<dt>${t("updates.labelGitTag")}</dt><dd>${escapeHtml(String(gate.git_tag))}</dd>` : ""}
    ${Number.isInteger(gate.rekor_log_index) ? `<dt>${t("updates.labelRekorIndex")}</dt><dd>${escapeHtml(String(gate.rekor_log_index))}</dd>` : ""}
  </dl>
</section>`;
}

/**
 * The candidate the repository offers, or why it is not shown.
 * @param {{repository: any, candidate: any}} opts
 */
function candidateSection({ repository, candidate }) {
  if (!repository?.ok) {
    return `<section class="card" aria-labelledby="updates-candidate-heading">
  <h2 id="updates-candidate-heading">${t("updates.candidateHeading")}</h2>
  <p class="meta">${escapeHtml(repositoryProblemSentence(repository?.reason ?? ""))}</p>
</section>`;
  }
  if (!candidate) {
    return `<section class="card" aria-labelledby="updates-candidate-heading">
  <h2 id="updates-candidate-heading">${t("updates.candidateHeading")}</h2>
  <p class="meta">${t("updates.noCandidate")}</p>
</section>`;
  }
  const evidenceHref = releaseEvidenceHref(candidate.versionName);
  const size = readableBytes(candidate.size);
  return `<section class="card" aria-labelledby="updates-candidate-heading">
  <h2 id="updates-candidate-heading">${t("updates.candidateHeading")}</h2>
  <p class="meta">${t("updates.candidateDisclaimer")}</p>
  <dl class="facts">
    <dt>${t("updates.labelVersion")}</dt><dd>${escapeHtml(candidate.versionName || t("updates.unknown"))} (${escapeHtml(String(candidate.versionCode))})</dd>
    <dt>${t("updates.labelApkSha")}</dt><dd><code class="break">${escapeHtml(candidate.sha256)}</code></dd>
    <dt>${t("updates.labelSignerSha")}</dt><dd><code class="break">${escapeHtml(candidate.signerDigests.join(", "))}</code></dd>
    ${size ? `<dt>${t("updates.labelSize")}</dt><dd>${escapeHtml(size)}</dd>` : ""}
    <dt>${t("updates.labelFile")}</dt><dd>${escapeHtml(candidate.fileName || t("updates.unknown"))}</dd>
    ${evidenceHref ? `<dt>${t("updates.labelEvidence")}</dt><dd><a href="${escapeHtml(evidenceHref)}">${t("updates.releaseNotesFor", { version: escapeHtml(candidate.versionName) })}</a></dd>` : ""}
  </dl>
</section>`;
}

/**
 * The approval card: the form, or the reason there is no form.
 * @param {{family: any, device: any, csrf: string, candidate: any, repository: any,
 *          policyBody: any, latched: boolean, canApprove: boolean, policyRevision: number}} opts
 */
function approveSection({ family, device, csrf, candidate, repository, policyBody, latched, canApprove, policyRevision }) {
  const heading = `<h2 id="updates-approve-heading">${t("updates.approveHeading")}</h2>`;
  if (!repository?.ok || !candidate) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">${t("updates.approveNoCandidate")}</p>
</section>`;
  }
  if (!canApprove) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">${t("updates.approveRoleRequired")}</p>
</section>`;
  }
  if (!canCarryPin(policyBody)) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">${t("updates.approveNoObject")}</p>
</section>`;
  }
  if (!updateEnabled(policyBody)) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">${t("updates.approveDisabled")}</p>
</section>`;
  }
  const signerTrusted =
    candidate.signerDigests.length === 1 &&
    String(candidate.signerDigests[0]).toLowerCase() === TRUSTED_SELF_SIGNER_SHA256;
  if (!signerTrusted) {
    return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">${t("updates.approveUntrustedSigner")}</p>
</section>`;
  }
  const custodyNote = latched
    ? `<p class="meta">${t("updates.approveCustodyNote")}</p>`
    : "";
  const action = `/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/updates`;
  return `<section class="card" aria-labelledby="updates-approve-heading">
  ${heading}
  <p class="meta">${t("updates.approveExplain", { pkg: escapeHtml(SELF_UPDATE_PACKAGE) })}</p>
  ${custodyNote}
  <form method="post" action="${action}" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="expected_revision" value="${escapeHtml(String(policyRevision))}">
    <label for="pin-days">${t("updates.pinDaysLabel")}</label>
    <select id="pin-days" name="days">
      <option value="${PIN_DEFAULT_DAYS}" selected>${tp("reports.windowDays", PIN_DEFAULT_DAYS)}</option>
      <option value="14">${tp("reports.windowDays", 14)}</option>
      <option value="${PIN_MAX_DAYS}">${tp("reports.windowDays", PIN_MAX_DAYS)}</option>
    </select>
    <button type="submit">${escapeHtml(t("updates.approveSubmit"))}</button>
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
  return `<h1>${t("updates.heading")}</h1>
<p class="lede">${escapeHtml(family.name)} · ${escapeHtml(device.nickname ?? "")}</p>
<p class="meta"><a href="${back}">${t("updates.backToPhone")}</a></p>
${flash ? `<div class="notice" role="status">${escapeHtml(flash)}</div>` : ""}
${problemText ? `<div class="notice bad" role="alert">${escapeHtml(problemText)}</div>` : ""}
${currentPinSection({ gate, candidate })}
${candidateSection({ repository, candidate })}
${approveSection({ family, device, csrf, candidate, repository, policyBody, latched, canApprove, policyRevision })}`;
}
