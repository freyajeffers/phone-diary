// @ts-check
// First-party localized Privacy and Security hub (/privacy, /security).
//
// Plain-language, server-rendered, script-free disclosure pages for parents and
// children — reachable before sign-in and after sign-in, in every shipped locale
// and theme. All prose lives in the i18n catalogs (`privacy.*`, `security.*`).

import { t } from "../i18n/index.js";

/** @param {{signedIn?: boolean}} [opts] */
export function privacyPage({ signedIn = false } = {}) {
  const backHref = signedIn ? "/" : "/sign-in";
  const backLabel = signedIn ? t("privacy.backHome") : t("privacy.backSignIn");
  const securityLink = `<a href="/security">${t("shell.nav.security")}</a>`;

  const rows = [
    ["privacy.recorded.apps", "privacy.recorded.appsDetail", "privacy.recorded.appsDefault"],
    ["privacy.recorded.activity", "privacy.recorded.activityDetail", "privacy.recorded.activityDefault"],
    ["privacy.recorded.usage", "privacy.recorded.usageDetail", "privacy.recorded.usageDefault"],
    ["privacy.recorded.notifMeta", "privacy.recorded.notifMetaDetail", "privacy.recorded.notifMetaDefault"],
    ["privacy.recorded.notifText", "privacy.recorded.notifTextDetail", "privacy.recorded.notifTextDefault"],
    ["privacy.recorded.screenText", "privacy.recorded.screenTextDetail", "privacy.recorded.screenTextDefault"],
    ["privacy.recorded.location", "privacy.recorded.locationDetail", "privacy.recorded.locationDefault"],
    ["privacy.recorded.comms", "privacy.recorded.commsDetail", "privacy.recorded.commsDefault"],
    ["privacy.recorded.files", "privacy.recorded.filesDetail", "privacy.recorded.filesDefault"],
    ["privacy.recorded.captures", "privacy.recorded.capturesDetail", "privacy.recorded.capturesDefault"],
    ["privacy.recorded.device", "privacy.recorded.deviceDetail", "privacy.recorded.deviceDefault"],
  ]
    .map(
      ([what, detail, def]) => `<tr>
  <td data-label="${t("privacy.recorded.colWhat")}">${t(what)}</td>
  <td data-label="${t("privacy.recorded.colDetail")}">${t(detail)}</td>
  <td data-label="${t("privacy.recorded.colDefault")}">${t(def)}</td>
</tr>`,
    )
    .join("\n");

  return `<h1>${t("privacy.heading")}</h1>
<p class="lede">${t("privacy.lede")}</p>
<p class="meta">${t("privacy.crossLink", { security: securityLink })}</p>

<section class="panel">
  <h2>${t("privacy.controller.heading")}</h2>
  <p>${t("privacy.controller.body")}</p>
</section>

<section class="panel">
  <h2>${t("privacy.recorded.heading")}</h2>
  <p>${t("privacy.recorded.intro")}</p>
  <table class="table-cards">
    <thead>
      <tr>
        <th scope="col">${t("privacy.recorded.colWhat")}</th>
        <th scope="col">${t("privacy.recorded.colDetail")}</th>
        <th scope="col">${t("privacy.recorded.colDefault")}</th>
      </tr>
    </thead>
    <tbody>
${rows}
    </tbody>
  </table>
</section>

<section class="panel">
  <h2>${t("privacy.never.heading")}</h2>
  <ul>
    <li>${t("privacy.never.passwords")}</li>
    <li>${t("privacy.never.messages")}</li>
    <li>${t("privacy.never.personal")}</li>
    <li>${t("privacy.never.hiddenAv")}</li>
    <li>${t("privacy.never.trackers")}</li>
    <li>${t("privacy.never.otherFamilies")}</li>
  </ul>
</section>

<section class="panel">
  <h2>${t("privacy.access.heading")}</h2>
  <p>${t("privacy.access.body")}</p>
  <p>${t("privacy.access.audit")}</p>
</section>

<section class="panel">
  <h2>${t("privacy.retention.heading")}</h2>
  <ul>
    <li>${t("privacy.retention.live")}</li>
    <li>${t("privacy.retention.rollups")}</li>
    <li>${t("privacy.retention.snapshots")}</li>
    <li>${t("privacy.retention.media")}</li>
    <li>${t("privacy.retention.sessions")}</li>
    <li>${t("privacy.retention.deletion")}</li>
  </ul>
</section>

<section class="panel">
  <h2>${t("privacy.child.heading")}</h2>
  <p>${t("privacy.child.body")}</p>
</section>

<p class="meta"><a href="${backHref}">${backLabel}</a></p>`;
}

/** @param {{signedIn?: boolean}} [opts] */
export function securityPage({ signedIn = false } = {}) {
  const backHref = signedIn ? "/" : "/sign-in";
  const backLabel = signedIn ? t("privacy.backHome") : t("privacy.backSignIn");
  const privacyLink = `<a href="/privacy">${t("shell.nav.privacy")}</a>`;

  return `<h1>${t("security.heading")}</h1>
<p class="lede">${t("security.lede")}</p>
<p class="meta">${t("security.crossLink", { privacy: privacyLink })}</p>

<section class="panel">
  <h2>${t("security.protections.heading")}</h2>
  <ul>
    <li>${t("security.protections.deviceKeys")}</li>
    <li>${t("security.protections.signedPolicies")}</li>
    <li>${t("security.protections.auditChain")}</li>
    <li>${t("security.protections.backups")}</li>
  </ul>
</section>

<section class="panel">
  <h2>${t("security.custody.heading")}</h2>
  <p>${t("security.custody.intro")}</p>
  <ol>
    <li>${t("security.custody.itemPolicy")}</li>
    <li>${t("security.custody.itemUnenroll")}</li>
    <li>${t("security.custody.itemReset")}</li>
    <li>${t("security.custody.itemDelete")}</li>
    <li>${t("security.custody.itemSeed")}</li>
  </ol>
  <p>${t("security.custody.sas")}</p>
</section>

<section class="panel">
  <h2>${t("security.emergency.heading")}</h2>
  <p>${t("security.emergency.body")}</p>
</section>

<section class="panel">
  <h2>${t("security.verify.heading")}</h2>
  <p>${t("security.verify.body")}</p>
</section>

<section class="panel">
  <h2>${t("security.limits.heading")}</h2>
  <p>${t("security.limits.intro")}</p>
  <ul>
    <li>${t("security.limits.origin")}</li>
    <li>${t("security.limits.hostRewrite")}</li>
    <li>${t("security.limits.reflash")}</li>
    <li>${t("security.limits.unlocked")}</li>
    <li>${t("security.limits.snapshots")}</li>
    <li>${t("security.limits.oem")}</li>
    <li>${t("security.limits.lostKeys")}</li>
    <li>${t("security.limits.backups")}</li>
  </ul>
</section>

<p class="meta"><a href="${backHref}">${backLabel}</a></p>`;
}
