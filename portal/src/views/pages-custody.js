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

  const baseNames = keys.map((/** @type {any} */ key) => keyDescription(key));
  /** @type {Map<string, number>} */
  const baseCounts = new Map();
  for (const name of baseNames) {
    baseCounts.set(name, (baseCounts.get(name) ?? 0) + 1);
  }
  const datedNames = keys.map((/** @type {any} */ key, index) => {
    const baseName = baseNames[index];
    if ((baseCounts.get(baseName) ?? 0) <= 1) return baseName;
    const shortDate = typeof key.created_at === "string" && key.created_at.length >= 10
      ? key.created_at.slice(0, 10)
      : "";
    return shortDate ? `${baseName} (${shortDate})` : baseName;
  });
  /** @type {Map<string, number>} */
  const datedCounts = new Map();
  for (const name of datedNames) {
    datedCounts.set(name, (datedCounts.get(name) ?? 0) + 1);
  }

  const rows = keys
    .map((/** @type {any} */ key, index) => {
      const keyName = baseNames[index];
      let retireLabel = datedNames[index];
      if ((datedCounts.get(retireLabel) ?? 0) > 1) {
        const shortId = typeof key.parent_key_id === "string" && key.parent_key_id.length > 0
          ? key.parent_key_id.slice(0, 8)
          : `#${index + 1}`;
        retireLabel = `${retireLabel} · ${shortId}`;
      }
      const active = key.status === "active";
      const canRetire = canManage && active && (key.mine === true || listing?.isOwner === true);
      const added = key.created_at ? timeElement(key.created_at) : "Not recorded";
      const status = active
        ? `<span class="pill">Active</span>`
        : `<span class="pill">${escapeHtml(key.status === "revoked" ? "Revoked" : "Retired")}</span>`;
      return `<tr>
  <td>${escapeHtml(keyName)}${key.mine ? " <span class=\"pill\">Yours</span>" : ""}</td>
  <td>${status}</td>
  <td class="meta">${added}</td>
  <td>${
    canRetire
      ? `<details class="confirm">
    <summary aria-label="Retire this key: ${escapeHtml(retireLabel)}">Retire this key</summary>
    <p class="meta">${t("body.w11b.pages-custody.21")}</p>
    <form method="post" action="/f/${family.id}/custody/keys/${encodeURIComponent(key.parent_key_id)}/retire" class="inline">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <button type="submit" class="secondary" aria-label="Confirm retiring key: ${escapeHtml(retireLabel)}">Confirm retiring key</button>
    </form>
  </details>`
      : ""
  }</td>
</tr>`;
    })
    .join("");

  // The standing sentence is the thing a parent actually needs: not "you have two keys"
  // but "this household needs a second person's key, and it does/does not have one".
  const standingSentence = standing.ready
    ? `Two parents hold active keys, so this household needs both of them for a policy, an
       unenrollment or a deletion.`
    : `This household needs a second parent's key before split custody protects it.
       ${standing.missingHolders === 1 ? "One more parent needs a key." : ""}
       ${standing.active > standing.holders ? "Keys held by the same person count once." : ""}`;

  const latchNote = standing.latched
    ? `<div class="notice warn" role="status">
    <p><strong>${t("body.w11b.pages-custody.1")}</strong>${t("body.w11b.pages-custody.2")}</p>
  </div>`
    : `<p class="meta">${t("body.w11b.pages-custody.3")}</p>`;

  const stepUp = stepUpSecondsLeft > 0
    ? `<p class="meta">Confirmed with a passkey. You can add or retire a key for the next
       ${Math.max(1, Math.round(stepUpSecondsLeft / 60))} minutes.</p>`
    : `<p class="meta">${t("body.w11b.pages-custody.4")}</p>
       <p><a href="/account/passkeys">${t("body.w11b.pages-custody.5")}</a></p>`;

  return `
<h1>Custody keys</h1>
<p class="lede">${escapeHtml(family.name)}</p>
${
    error
      ? badNotice(error)
      : notice
        ? `<div class="notice ok" role="status"><p>${escapeHtml(notice)}</p></div>`
        : ""
  }
<div class="notice" role="status">
  <p><strong>${standing.holders} of 2 parents hold a key.</strong> ${standingSentence}</p>
</div>
${latchNote}
<h2>Keys</h2>
${
    rows
      ? `<table>
  <thead><tr><th>Key</th><th>Status</th><th>Added</th><th><span class="sr-only">Actions</span></th></tr></thead>
  <tbody>${rows}</tbody>
</table>`
      : `<p class="meta">No keys yet. Each parent who should be able to authorise a
         destructive action adds one below.</p>`
  }

<h2>Add a hardware key</h2>
${
    canManage
      ? `<div id="pd-cosign-panel" aria-busy="false">
  <p class="meta">Your browser creates the key on this device and asks for your fingerprint,
  face or PIN. Only the public half reaches this server, and the key never leaves the
  authenticator.</p>
  ${stepUp}
  <button type="button" id="pd-custody-register">Create a hardware key</button>
  <p class="meta" id="pd-custody-status" data-enhance-only role="status"></p>
  <div class="notice bad" id="pd-custody-error" data-enhance-only hidden></div>
</div>
<noscript>
  <div class="notice warn" role="status">
    <p><strong>Creating a hardware key needs JavaScript</strong>, because the browser runs
    the ceremony. An offline key card works with scripts switched off: use the form below,
    and make the card with <code>tools/signing/cosign-offline.mjs keygen</code>.</p>
  </div>
</noscript>`
      : `<p class="meta">An owner or a parent adds keys here. You can see which keys this
  household is protected by, and what they are for.</p>`
  }

<h2>${t("body.w11b.pages-custody.6")}</h2>
${
    canManage
      ? `<form method="post" action="/f/${family.id}/custody/keys" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="scheme" value="ed25519">
  <label for="key-label">What to call it</label>
  <input id="key-label" name="label" maxlength="60" placeholder="Kitchen drawer card" autocomplete="off">
  <label for="key-pem">The public key from the card</label>
  <textarea id="key-pem" name="public_key_pem" rows="4" required
    aria-describedby="key-pem-help" spellcheck="false"></textarea>
  <p class="meta" id="key-pem-help">One block, beginning <code>-----BEGIN PUBLIC KEY-----</code>.
  The private half stays on the printed card.</p>
  <button type="submit">Register this card</button>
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
    challengeQr = qrSvg(challenge, { label: "Co-sign challenge for this action" });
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
  <label for="pd-cosign-key">Which of your keys</label>
  <select id="pd-cosign-key" name="cosign_key_id">
    ${keyOptions}
  </select>
  <button type="button" id="pd-cosign-button" ${confirmPhrase ? "disabled" : ""}>Sign with this key</button>
  <p class="meta" id="pd-cosign-status" data-enhance-only role="status"></p>
  <div class="notice bad" id="pd-cosign-error" data-enhance-only hidden></div>
</div>

<h2>${t("body.w11b.pages-custody.10")}</h2>
<details>
  <summary>${t("body.w11b.pages-custody.11")}</summary>
  ${challengeQr ? `<div class="cosign-qr">${challengeQr}</div>` : ""}
  <p class="meta">${t("body.w11b.pages-custody.12")}<code class="break">${escapeHtml(sha256)}</code>.</p>
  <pre id="pd-cosign-canonical">${escapeHtml(offline)}</pre>
  <p class="meta">${t("body.w11b.pages-custody.13")}<code>${t("body.w11b.pages-custody.14")}</code>${t("body.w11b.pages-custody.15")}</p>
</details>

<form method="post" action="${escapeHtml(postPath)}" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="pd_action" value="${escapeHtml(action)}">
  <input type="hidden" name="pd_return" value="${escapeHtml(returnPath)}">
  <input type="hidden" name="pd_challenge" value="${escapeHtml(challenge)}">
  ${challengeId ? `<input type="hidden" name="pd_challenge_id" value="${escapeHtml(challengeId)}">` : ""}
  ${intentFields}
  <label for="cosign_key_id">Your key</label>
  <select id="cosign_key_id" name="cosign_key_id" required>
    <option value="">${t("body.w11b.pages-custody.16")}</option>
    ${keyOptions}
  </select>
  <input type="hidden" name="cosign_scheme" id="cosign_scheme" value="ed25519">
  <input type="hidden" name="cosign_authenticator_data" id="cosign_authenticator_data" value="">
  <input type="hidden" name="cosign_client_data" id="cosign_client_data" value="">
  <label for="cosign_signature">Signature</label>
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
