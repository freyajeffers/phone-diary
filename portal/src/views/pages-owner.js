// @ts-check
// The Device Owner page.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { deviceNavigation } from "./frame.js";

/**
 * How a parent gets a phone the app can actually hold on to.
 *
 * Without Device Owner, "time limits" are an accessibility service anybody can switch off,
 * and the app can only say so. Provisioning is the one operation that changes that — and it
 * costs a factory reset, so the page has to say what will be lost and what will be gained
 * before it says how.
 */
export function deviceOwnerPage({ device, family, email, isOwner }) {
  if (isOwner) {
    return `<h1>${t("owner.managedHeading", { name: escapeHtml(device.nickname) })}</h1>
${deviceNavigation(family, device, "status")}
<div class="notice ok" role="status">
  <p><strong>${t("body.w11b.pages-owner.1")}</strong></p>
  <p class="meta">${t("body.w11b.pages-owner.2")}</p>
</div>
<p>${t("body.w11b.pages-owner.3")}</p>
<p><a class="button" href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}#unenroll">${t("body.w11b.pages-owner.4")}</a></p>
<p><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">${t("owner.backToPhone")}</a></p>`;
  }

  const command = "adb shell dpm set-device-owner com.jeffers.phonediary/.admin.PhoneDiaryAdmin";
  return `<h1>${t("owner.makeEnforceableHeading", { name: escapeHtml(device.nickname) })}</h1>
${deviceNavigation(family, device, "status")}
<p class="lede">${t("body.w11b.pages-owner.5")}</p>

<h2>${t("body.w11b.pages-owner.6")}</h2>
<ul>
  <li>${t("owner.cost.factoryReset", { lead: `<strong>${t("owner.cost.factoryResetLead")}</strong>` })}</li>
  <li>${t("owner.cost.managed", { lead: `<strong>${t("body.w11b.pages-owner.8")}</strong>` })}</li>
  <li>${t("owner.cost.undo", { lead: `<strong>${t("body.w11b.pages-owner.10")}</strong>`, flag: `<code>--remove</code>` })}</li>
</ul>

<h2>${t("owner.whatToDoHeading")}</h2>
<ol>
  <li>${t("body.w11b.pages-owner.13")}</li>
  <li>${t("owner.step.skipGoogle", { emphasis: `<strong>${t("body.w11b.pages-owner.15")}</strong>` })}</li>
  <li>${t("body.w11b.pages-owner.16")}</li>
  <li>${t("body.w11b.pages-owner.17")}</li>
</ol>
<pre class="command" tabindex="0"><code>${escapeHtml(command)}</code></pre>
<p class="meta">${t("owner.expectedAnswer", { answer: `<code>${t("body.w11b.pages-owner.18")}</code>` })}</p>
<ol start="5">
  <li>${t("body.w11b.pages-owner.20")}</li>
</ol>

<div class="notice warn">
  <p>${t("owner.cannotVerifyNotice", {
    lead: `<strong>${t("body.w11b.pages-owner.21")}</strong>`,
    phrase: `<em>${t("body.w11b.pages-owner.23")}</em>`,
  })}</p>
</div>

<p><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">${t("owner.backToPhone")}</a></p>`;
}
