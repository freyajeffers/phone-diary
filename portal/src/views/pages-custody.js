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
      const added = key.created_at ? timeElement(key.created_at) : "Not recorded";
      const status = active
        ? `<span class="pill">Active</span>`
        : `<span class="pill">${escapeHtml(key.status === "revoked" ? "Revoked" : "Retired")}</span>`;
      return `<tr>
  <td>${escapeHtml(keyDescription(key))}${key.mine ? " <span class=\"pill\">Yours</span>" : ""}</td>
  <td>${status}</td>
  <td class="meta">${added}</td>
  <td>${
    canRetire
      ? `<form method="post" action="/f/${family.id}/custody/keys/${encodeURIComponent(key.parent_key_id)}/retire" class="inline">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit" class="link">Retire this key</button>
  </form>`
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
    <p><strong>This household is in split custody.</strong> It cannot be switched off, and
    the last two keys cannot be retired: they are how the household acts.</p>
  </div>`
    : `<p class="meta">Split custody starts the moment two parents have registered a key.</p>`;

  const stepUp = stepUpSecondsLeft > 0
    ? `<p class="meta">Confirmed with a passkey. You can add or retire a key for the next
       ${Math.max(1, Math.round(stepUpSecondsLeft / 60))} minutes.</p>`
    : `<p class="meta">If this household is in split custody, confirm it is you with a passkey
       before adding a key.</p>
       <p><a href="/account/passkeys">Confirm it's you with a passkey</a></p>`;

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

<h2>Add an offline key card</h2>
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
 *   error?: string,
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
  error = "",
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
  <p><strong>This household is in split custody, so a second parent has to sign too.</strong>
  ${escapeHtml(summary)}</p>
  <p class="meta">Nothing has changed yet. Nothing changes until both signatures exist.</p>
</div>

<div id="pd-cosign-panel" aria-busy="false">
  <h2>Sign with a hardware key</h2>
  <label for="pd-cosign-key">Which of your keys</label>
  <select id="pd-cosign-key" name="cosign_key_id">
    ${keyOptions}
  </select>
  <button type="button" id="pd-cosign-button">Sign with this key</button>
  <p class="meta" id="pd-cosign-status" data-enhance-only role="status"></p>
  <div class="notice bad" id="pd-cosign-error" data-enhance-only hidden></div>
</div>

<h2>Or sign with an offline key card</h2>
<details>
  <summary>Sign this on a machine that is not online</summary>
  ${challengeQr ? `<div class="cosign-qr">${challengeQr}</div>` : ""}
  <p class="meta">The exact text the card signs. Its sha256 is
    <code class="break">${escapeHtml(sha256)}</code>.</p>
  <pre id="pd-cosign-canonical">${escapeHtml(offline)}</pre>
  <p class="meta">On an offline machine, run
    <code>tools/signing/cosign-offline.mjs sign --key card.key --file action.txt</code>
    and paste the signature it prints.</p>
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
    <option value="">Choose the key you are signing with</option>
    ${keyOptions}
  </select>
  <input type="hidden" name="cosign_scheme" id="cosign_scheme" value="ed25519">
  <input type="hidden" name="cosign_authenticator_data" id="cosign_authenticator_data" value="">
  <input type="hidden" name="cosign_client_data" id="cosign_client_data" value="">
  <label for="cosign_signature">Signature</label>
  <textarea id="cosign_signature" name="cosign_signature" rows="3" required spellcheck="false"
    aria-describedby="cosign-signature-help"></textarea>
  <p class="meta" id="cosign-signature-help">With a hardware key, the button above fills
  this in. With an offline card, paste what the tool printed.</p>
  <button type="submit">Finish with both signatures</button>
</form>

<noscript>
  <div class="notice warn" role="status">
    <p><strong>Signing with a hardware key needs JavaScript.</strong> The offline key card
    above works without it — sign the text on an offline machine and paste the signature.</p>
  </div>
</noscript>

<script type="application/json" id="pd-cosign-config">${jsonBlock({
    action: "cosign",
    csrf,
    challenge,
  })}</script>
<script src="/assets/portal-cosign.js"></script>`;
}
