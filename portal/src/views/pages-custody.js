// @ts-check
// The custody pages: the parent key registry, and the step where a second parent's key
// authorises something that one parent must not do alone.
//
// Two constraints shape both pages and neither is negotiable in this portal:
//
//   * no inline script and no inline style (`a11y-csp-audit.test.mjs` holds the CSP), so the
//     browser ceremony lives in `/assets/portal-cosign.js` and arrives as data — the challenge,
//     the key list — through a `type="application/json"` block;
//   * the page has to be usable with scripts switched off. Every co-sign step therefore also
//     carries the sha256, a QR of the challenge, and a textarea for the signature an offline
//     key card produces (`tools/signing/cosign-offline.mjs`). The script is the convenience;
//     the card is the fallback, and a household whose recoveries depend on JavaScript would
//     not have a recovery.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { keyDescription } from "../lib/custody.js";
import { badNotice } from "./copy.js";
import { jsonBlock, timeElement } from "./primitives.js";
import { qrSvg } from "../lib/qr-svg.js";

/**
 * The key registry: who holds which key, what the household can still do, and the two ways
 * to add one.
 *
 * @param {{
 *   family: any,
 *   csrf: string,
 *   listing: any,
 *   standing: {active: number, holders: number, latched: boolean, ready: boolean,
 *              missingKeys: number, missingHolders: number, myKeys: any[]},
 *   rpId: string,
 *   stepUpSecondsLeft?: number,
 *   canManage?: boolean,
 *   error?: string,
 *   notice?: string,
 * }} opts
 */
export function custodyPage({
  family,
  csrf,
  listing,
  standing,
  rpId,
  stepUpSecondsLeft = 0,
  canManage = true,
  error = "",
  notice = "",
}) {
  const keys = Array.isArray(listing?.keys) ? listing.keys : [];

  const rows = keys
    .map((/** @type {any} */ key) => {
      const active = key.status === "active";
      const canRetire = canManage && active && (key.mine === true || listing?.isOwner === true);
      const added = key.created_at ? timeElement(key.created_at) : t("custody.notRecorded");
      const status = active
        ? `<span class="pill">${t("custody.status.active")}</span>`
        : `<span class="pill">${escapeHtml(key.status === "revoked" ? t("custody.status.revoked") : t("custody.status.retired"))}</span>`;
      return `<tr>
  <td>${escapeHtml(keyDescription(key))}${key.mine ? ` <span class="pill">${t("custody.yoursPill")}</span>` : ""}</td>
  <td>${status}</td>
  <td class="meta">${added}</td>
  <td>${
    canRetire
      ? `<form method="post" action="/f/${family.id}/custody/keys/${encodeURIComponent(key.parent_key_id)}/retire" class="inline">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit" class="link">${t("custody.retireButton")}</button>
  </form>`
      : ""
  }</td>
</tr>`;
    })
    .join("");

  // The standing sentence is the thing a parent actually needs: not "you have two keys"
  // but "this household needs a second person's key, and it does/does not have one".
  const standingParts = [
    t("custody.standing.needsSecond"),
    standing.missingHolders === 1 ? t("custody.standing.oneMoreParent") : "",
    standing.active > standing.holders ? t("custody.standing.samePersonOnce") : "",
  ].filter(Boolean);
  const standingSentence = standing.ready
    ? t("custody.standing.ready")
    : standingParts.join(" ");

  const latchNote = standing.latched
    ? `<div class="notice warn" role="status">
    <p><strong>${t("body.w11b.pages-custody.1")}</strong>${t("body.w11b.pages-custody.2")}</p>
  </div>`
    : `<p class="meta">${t("body.w11b.pages-custody.3")}</p>`;

  const stepUp = stepUpSecondsLeft > 0
    ? `<p class="meta">${t("custody.stepUpConfirmed", { minutes: String(Math.max(1, Math.round(stepUpSecondsLeft / 60))) })}</p>`
    : `<p class="meta">${t("body.w11b.pages-custody.4")}</p>
       <p><a href="/account/passkeys">${t("body.w11b.pages-custody.5")}</a></p>`;

  return `
<h1>${t("custody.heading")}</h1>
<p class="lede">${escapeHtml(family.name)}</p>
${
    error
      ? badNotice(error)
      : notice
        ? `<div class="notice ok" role="status"><p>${escapeHtml(notice)}</p></div>`
        : ""
  }
<div class="notice" role="status">
  <p><strong>${t("custody.holdersCount", { count: String(standing.holders) })}</strong> ${standingSentence}</p>
</div>
${latchNote}
<h2>${t("custody.keysHeading")}</h2>
${
    rows
      ? `<table>
  <thead><tr><th>${t("custody.colKey")}</th><th>${t("custody.colStatus")}</th><th>${t("custody.colAdded")}</th><th><span class="sr-only">${t("custody.colActions")}</span></th></tr></thead>
  <tbody>${rows}</tbody>
</table>`
      : `<p class="meta">${t("custody.noKeysYet")}</p>`
  }

<h2>${t("custody.addHardwareHeading")}</h2>
${
    canManage
      ? `<div id="pd-cosign-panel" aria-busy="false">
  <p class="meta">${t("custody.addHardwareHint")}</p>
  ${stepUp}
  <button type="button" id="pd-custody-register">${t("custody.createHardwareButton")}</button>
  <p class="meta" id="pd-custody-status" data-enhance-only role="status"></p>
  <div class="notice bad" id="pd-custody-error" data-enhance-only hidden></div>
</div>
<noscript>
  <div class="notice warn" role="status">
    <p>${t("custody.noscriptHardware", { lead: `<strong>${t("custody.noscriptHardwareLead")}</strong>`, cmd: `<code>tools/signing/cosign-offline.mjs keygen</code>` })}</p>
  </div>
</noscript>`
      : `<p class="meta">${t("custody.readOnlyHint")}</p>`
  }

<h2>${t("body.w11b.pages-custody.6")}</h2>
${
    canManage
      ? `<form method="post" action="/f/${family.id}/custody/keys" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="scheme" value="ed25519">
  <label for="key-label">${t("custody.keyLabel")}</label>
  <input id="key-label" name="label" maxlength="60" placeholder="${escapeHtml(t("custody.keyLabelPlaceholder"))}" autocomplete="off">
  <label for="key-pem">${t("custody.keyPemLabel")}</label>
  <textarea id="key-pem" name="public_key_pem" rows="4" required
    aria-describedby="key-pem-help" spellcheck="false"></textarea>
  <p class="meta" id="key-pem-help">${t("custody.keyPemHelp", { header: `<code>-----BEGIN PUBLIC KEY-----</code>` })}</p>
  <button type="submit">${t("custody.registerCardButton")}</button>
</form>

<script type="application/json" id="pd-custody-config">${jsonBlock({
        action: "custody-register",
        csrf,
        rpId,
        keysUrl: `/f/${family.id}/custody/keys`,
        challengeUrl: `/f/${family.id}/custody/keys/challenge`,
      })}</script>
<script src="/assets/portal-cosign.js"></script>`
      : ""
  }`;
}

/**
 * The co-sign step.
 *
 * `intent` says what is being authorised and carries the fields the POST needs — the body
 * being published, or the prepared challenge for a destructive action. `challenge` is the
 * value a WebAuthn assertion must echo; `offline` is the exact text an offline key card
 * signs. Both are shown: a parent with a card needs to see the bytes, and a parent with a
 * phone needs the QR.
 *
 * @param {{
 *   family: any,
 *   csrf: string,
 *   action: string,
 *   title: string,
 *   summary: string,
 *   challengeId?: string,
 *   challenge: string,
 *   sha256: string,
 *   offline: string,
 *   keys: any[],
 *   returnPath: string,
 *   postPath?: string,
 *   intent: Record<string, string>,
 *   sas?: string[],
 *   confirmPhrase?: string,
 *   consequence?: string,
 *   error?: string,
 *   latched?: boolean,
 * }} opts
 */
export function coSignPage({
  family,
  csrf,
  action,
  title,
  summary,
  challengeId = "",
  challenge,
  sha256,
  offline,
  keys,
  returnPath,
  // Where the finished signature is posted. A prepared destructive action finishes on the
  // custody route, which hands it to `sign-policy` and records it; a policy finishes on the
  // policy page it was drawn from, because publishing it there is what the second
  // signature authorises. One page, two destinations, chosen by the caller that knows
  // which action it is — a single hard-coded action would silently post a policy
  // co-signature to a route that only understands deletions.
  postPath = `/f/${family.id}/custody/cosign`,
  intent,
  sas = [],
  confirmPhrase = "",
  consequence = "",
  error = "",
  // Only a latched household needs the co-sign note; the page can also be reached for a
  // household that has not latched, where "this household is in split custody" is false.
  latched = true,
}) {
  const keyOptions = keys
    .map((key) => `<option value="${escapeHtml(key.parent_key_id)}">${escapeHtml(keyDescription(key))}</option>`)
    .join("");

  const intentFields = Object.entries(intent)
    .map(([name, value]) => `<input type="hidden" name="${escapeHtml(name)}" value="${escapeHtml(value)}">`)
    .join("\n  ");

  // The QR carries the challenge, so a parent can hold a phone up to the screen. The
  // caption says what it is: a code with no explanation is a code nobody scans.
  let challengeQr = "";
  try {
    challengeQr = qrSvg(challenge, { label: t("custody.cosign.qrLabel") });
  } catch {
    challengeQr = "";
  }

  return `
<h1>${escapeHtml(title)}</h1>
<p class="lede">${escapeHtml(family.name)}</p>
${error ? badNotice(error) : ""}
<div class="notice" role="status">
  <p>${latched ? `<strong>${t("body.w11b.pages-custody.7")}</strong> ` : ""}${escapeHtml(summary)}</p>
  <p class="meta">${t("body.w11b.pages-custody.8")}</p>
</div>
${
  sas.length > 0
    ? `<section class="sas" aria-labelledby="cosign-sas-heading">
  <h2 id="cosign-sas-heading">${t("cosign.sas.heading")}</h2>
  <p class="meta">${t("cosign.sas.body")}</p>
  <ol class="sas-words">${sas.map((label) => `<li class="sas-word">${escapeHtml(label)}</li>`).join("")}</ol>
</section>`
    : ""
}
${confirmPhrase ? `<p class="consequence" id="cosign-consequence">${escapeHtml(consequence)}</p>` : ""}

<div id="pd-cosign-panel" aria-busy="false">
  <h2>${t("body.w11b.pages-custody.9")}</h2>
  ${
    confirmPhrase
      ? `<label for="cosign_confirm">${t("cosign.confirm.label", { name: `<strong>${escapeHtml(confirmPhrase)}</strong>` })}</label>
  <input id="cosign_confirm" name="cosign_confirm" autocomplete="off" spellcheck="false" required>
  <p class="meta">${t("cosign.confirm.hint")}</p>`
      : ""
  }
  <label for="pd-cosign-key">${t("custody.cosign.whichKeyLabel")}</label>
  <select id="pd-cosign-key" name="cosign_key_id">
    ${keyOptions}
  </select>
  <button type="button" id="pd-cosign-button" ${confirmPhrase ? "disabled" : ""}>${t("custody.cosign.signButton")}</button>
  <p class="meta" id="pd-cosign-status" data-enhance-only role="status"></p>
  <div class="notice bad" id="pd-cosign-error" data-enhance-only hidden></div>
</div>

<h2>${t("body.w11b.pages-custody.10")}</h2>
<details>
  <summary>${t("body.w11b.pages-custody.11")}</summary>
  ${challengeQr ? `<div class="cosign-qr">${challengeQr}</div>` : ""}
  <p class="meta">${t("custody.cosign.sha256Line", { sha256: `<code class="break">${escapeHtml(sha256)}</code>` })}</p>
  <pre id="pd-cosign-canonical">${escapeHtml(offline)}</pre>
  <p class="meta">${t("custody.cosign.offlineCommandHint", { cmd: `<code>${t("body.w11b.pages-custody.14")}</code>` })}</p>
</details>

<form method="post" action="${escapeHtml(postPath)}" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="pd_action" value="${escapeHtml(action)}">
  <input type="hidden" name="pd_return" value="${escapeHtml(returnPath)}">
  <input type="hidden" name="pd_challenge" value="${escapeHtml(challenge)}">
  ${challengeId ? `<input type="hidden" name="pd_challenge_id" value="${escapeHtml(challengeId)}">` : ""}
  ${intentFields}
  <label for="cosign_key_id">${t("custody.cosign.yourKeyLabel")}</label>
  <select id="cosign_key_id" name="cosign_key_id" required>
    <option value="">${t("body.w11b.pages-custody.16")}</option>
    ${keyOptions}
  </select>
  <input type="hidden" name="cosign_scheme" id="cosign_scheme" value="ed25519">
  <input type="hidden" name="cosign_authenticator_data" id="cosign_authenticator_data" value="">
  <input type="hidden" name="cosign_client_data" id="cosign_client_data" value="">
  <label for="cosign_signature">${t("custody.cosign.signatureLabel")}</label>
  <textarea id="cosign_signature" name="cosign_signature" rows="3" required spellcheck="false"
    aria-describedby="cosign-signature-help"></textarea>
  <p class="meta" id="cosign-signature-help">${t("body.w11b.pages-custody.17")}</p>
  <button type="submit">${t("body.w11b.pages-custody.18")}</button>
</form>

<noscript>
  <div class="notice warn" role="status">
    <p><strong>${t("body.w11b.pages-custody.19")}</strong>${t("body.w11b.pages-custody.20")}</p>
  </div>
</noscript>

<script type="application/json" id="pd-cosign-config">${jsonBlock({
    action: "cosign",
    csrf,
    challenge,
    ...(confirmPhrase ? { confirmPhrase } : {}),
  })}</script>
<script src="/assets/portal-cosign.js"></script>`;
}
