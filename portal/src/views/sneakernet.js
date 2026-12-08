// @ts-check
// The offline bundle, as a parent sees it on the phone's page.
//
// Two controls, one passphrase, and an explanation that does not oversell: a policy carried
// out by hand is applied when the phone opens the file, not when this form is submitted,
// and a diary carried back is imported — not deleted from the phone.

import { escapeHtml } from "../lib/format.js";

/**
 * @param {{ device: any, family: any, csrf: string, readOnly?: boolean, demo?: boolean }} input
 */
export function sneakernetSection({ device, family, csrf, readOnly = false, demo = false }) {
  const action = `/f/${family.id}/devices/${device.id}/sneakernet`;
  const passphraseHelp = "At least 12 characters. Type the same one on the phone.";

  // The demo has no phone and no session behind it: two forms posting to a family that does
  // not exist would be a control that only looks real, which is the one thing the demo page
  // is not allowed to be.
  if (demo) return "";

  if (readOnly) {
    return `<section id="offline-bundle" class="card">
  <h2>Offline bundle</h2>
  <p class="meta">This phone is no longer in the family, so a bundle cannot be created or imported for it.</p>
</section>`;
  }

  return `<section id="offline-bundle" class="card">
  <h2>Offline bundle</h2>
  <p>For a phone with no signal. Both files are encrypted with a passphrase you type here and on the phone, so nobody carrying the file can read it.</p>

  <form class="stack" method="post" action="${action}/policy">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="bundle-policy-passphrase">Passphrase for the policy file</label>
    <input id="bundle-policy-passphrase" name="passphrase" type="password" autocomplete="new-password" minlength="12" required aria-describedby="bundle-policy-help">
    <p class="meta" id="bundle-policy-help">${escapeHtml(passphraseHelp)}</p>
    <button type="submit" class="secondary">Download the policy bundle</button>
  </form>
  <p class="meta">The phone applies it when the file is opened there, and confirms on its next check-in — this file does not travel over the network.</p>

  <form class="stack" method="post" enctype="multipart/form-data" action="${action}/events">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="bundle-events-file">Bundle carried off the phone</label>
    <input id="bundle-events-file" name="bundle" type="file" accept=".pdsn,application/octet-stream" required>
    <label for="bundle-events-passphrase">Passphrase for that bundle</label>
    <input id="bundle-events-passphrase" name="passphrase" type="password" autocomplete="new-password" minlength="12" required aria-describedby="bundle-events-help">
    <p class="meta" id="bundle-events-help">The one that was typed on the phone when the bundle was saved.</p>
    <button type="submit" class="secondary">Import the diary bundle</button>
  </form>
  <p class="meta">Imported entries follow the same rules as a normal upload: text the phone has not opted to share is dropped, a blocked app is not stored, and locations are coarsened without precise-location consent.</p>
</section>`;
}
