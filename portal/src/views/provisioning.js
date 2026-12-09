// @ts-check
// The zero-touch setup page: one square, one phone, fifteen minutes.

import { escapeHtml, timeUntil } from "../lib/format.js";
import { badNotice } from "./copy.js";
import { timeElement } from "./primitives.js";

/**
 * "Set up a fully managed phone."
 *
 * This page exists because the alternative is a keyboard. A Device Owner phone is
 * provisioned from a factory reset, before any account exists; typing an eight-character
 * pairing code there is the step this replaces with a photograph.
 *
 * Two states, one page. Before a square exists it is the form that makes one — a name for
 * the phone, and optionally the phone it is replacing, because a parent whose handset broke
 * is holding the new one and wants it to inherit the old one's name and policy rather than
 * appear beside a device that no longer exists. After it exists the form stays (a second
 * square is one button) and the square itself is shown once, with the way to withdraw it.
 *
 * The square is rendered inline, never fetched: the token in it is a credential, and an
 * image from someone else's QR service would hand that credential to a third party.
 *
 * @param {{familyId: string, csrf: string, devices?: {id: string, nickname: string}[],
 *   token?: string, tokenId?: string, expiresAt?: string, qr?: string, error?: string,
 *   notice?: string, nickname?: string, unconfigured?: boolean}} opts
 */
export function provisionPage({
  familyId,
  csrf,
  devices = [],
  token = "",
  tokenId = "",
  expiresAt = "",
  qr = "",
  error = "",
  notice = "",
  nickname = "",
  unconfigured = false,
}) {
  const base = `/f/${escapeHtml(familyId)}/devices/provision-qr`;
  const failure = error ? badNotice(error) : "";
  const confirmation = notice
    ? `<div class="notice ok" role="status">${escapeHtml(notice)}</div>`
    : "";
  const csrfField = `<input type="hidden" name="csrf" value="${escapeHtml(csrf)}">`;
  const replacements = devices
    .map((device) => `<option value="${escapeHtml(device.id)}">${escapeHtml(device.nickname)}</option>`)
    .join("");

  const square =
    token && qr
      ? `<div class="notice ok" role="status">
  <div class="pair">
    <div class="pair-qr provision-qr">${qr}</div>
    <div class="pair-words">
      <p><strong>Zero-touch setup code</strong></p>
      <p class="meta">On the new phone: finish the factory reset, tap the welcome screen six times,
        and scan this square. The phone downloads Phone Diary, becomes its Device Owner, and pairs
        itself — no code to type and no account to create.</p>
      <p class="meta">It works once and expires ${timeElement(expiresAt, timeUntil(expiresAt))}.
        Anyone who photographs the square can pair one phone into this family, so keep it off
        screenshots and out of chat.</p>
      <form method="post" action="${base}/revoke">
        ${csrfField}
        <input type="hidden" name="token_id" value="${escapeHtml(tokenId)}">
        <button type="submit" class="secondary">Withdraw this square</button>
      </form>
    </div>
  </div>
</div>`
      : "";

  if (unconfigured) {
    // A square that cannot provision is worse than no square: the wizard scans it, does
    // nothing, and the parent has no way to tell whether the phone or the page is wrong.
    return `${confirmation}${failure}
<section class="card" aria-labelledby="provision-heading">
  <h1 id="provision-heading">Set up a fully managed phone</h1>
  <p>Zero-touch setup is not configured on this portal yet. An operator needs the release's
    download address and its signer digest — the two values <code>tools/generate_device_owner_qr.py</code>
    prints — set as <code>PORTAL_DPC_DOWNLOAD_URL</code> and <code>PORTAL_DPC_SIGNER_CHECKSUM</code>.
    Until then this page cannot draw a square that a setup wizard would act on.</p>
  <p class="meta">A phone can still be paired by typing a code from the family's overview page.</p>
</section>`;
  }

  return `${confirmation}${failure}${square}
<section class="card" aria-labelledby="provision-heading">
  <h1 id="provision-heading">Set up a fully managed phone</h1>
  <p>A fully managed phone lets Phone Diary hold the settings a child cannot undo: the
    accessibility service, the app limits, DNS filtering. It needs a factory reset, and it
    needs one scan instead of a typed code.</p>
  <form method="post" action="${base}" class="stack">
    ${csrfField}
    <label for="provision-nickname">What to call this phone</label>
    <input id="provision-nickname" name="nickname" value="${escapeHtml(nickname)}"
      maxlength="60" autocomplete="off" required>
    <label for="provision-replaces">Is it replacing a phone?</label>
    <select id="provision-replaces" name="replaces">
      <option value="">No, this is an additional phone</option>
      ${replacements}
    </select>
    <button type="submit">${token ? "Show a new square" : "Show the QR code"}</button>
  </form>
  <p class="meta">A square lasts fifteen minutes and pairs one phone. Asking again replaces it;
    the phone can only use the newest one.</p>
</section>`;
}
