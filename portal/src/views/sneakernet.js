// @ts-check
// The offline bundle, as a parent sees it on the phone's page.
//
// Two controls, one passphrase, and an explanation that does not oversell: a policy carried
// out by hand is applied when the phone opens the file, not when this form is submitted,
// and a diary carried back is imported — not deleted from the phone.

import { t } from "../i18n/index.js";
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
  <p class="meta">${t("body.w11b.sneakernet.1")}</p>
</section>`;
  }

  return `<section id="offline-bundle" class="card">
  <h2>Offline bundle</h2>
  <p>${t("body.w11b.sneakernet.2")}</p>

  <form class="stack" method="post" action="${action}/policy">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="bundle-policy-passphrase">${t("body.w11b.sneakernet.3")}</label>
    <input id="bundle-policy-passphrase" name="passphrase" type="password" autocomplete="new-password" minlength="12" required aria-describedby="bundle-policy-help">
    <p class="meta" id="bundle-policy-help">${escapeHtml(passphraseHelp)}</p>
    <button type="submit" class="secondary">${t("body.w11b.sneakernet.4")}</button>
  </form>
  <p class="meta">${t("body.w11b.sneakernet.5")}</p>

  <form class="stack" method="post" enctype="multipart/form-data" action="${action}/events">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="bundle-events-file">${t("body.w11b.sneakernet.6")}</label>
    <input id="bundle-events-file" name="bundle" type="file" accept=".pdsn,application/octet-stream" required>
    <label for="bundle-events-passphrase">${t("body.w11b.sneakernet.7")}</label>
    <input id="bundle-events-passphrase" name="passphrase" type="password" autocomplete="new-password" minlength="12" required aria-describedby="bundle-events-help">
    <p class="meta" id="bundle-events-help">${t("body.w11b.sneakernet.8")}</p>
    <button type="submit" class="secondary">${t("body.w11b.sneakernet.9")}</button>
  </form>
  <p class="meta">${t("body.w11b.sneakernet.10")}</p>
</section>`;
}
