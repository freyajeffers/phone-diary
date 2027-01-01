// @ts-check
// Public user guides and documentation pages (no auth required), plus the
// logged-in exhaustive Zero-Touch / Device Owner QR code generator on `/docs/provisioning`.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { DEFAULT_FDROID_PACKAGE, DEFAULT_FDROID_REPO_URL } from "../lib/fdroid-repo.js";
import { ADMIN_COMPONENT, WIFI_SECURITY_TYPES } from "../lib/provision-qr.js";

export const GITHUB_REPO_URL = "https://github.com/freyajeffers/phone-diary";

/** @param {string} current */
function docsSubNav(current) {
  const links = [
    [t("docs.navHub"), "/docs", "hub"],
    [t("docs.navGettingStarted"), "/docs/getting-started", "getting-started"],
    [t("docs.navProvisioning"), "/docs/provisioning", "provisioning"],
    [t("docs.navPrivacy"), "/docs/privacy", "privacy"],
    [t("docs.navChangelogs"), "/docs/changelogs", "changelogs"],
  ];
  return `<nav class="subnav" aria-label="${escapeHtml(t("docs.navLabel"))}">${links
    .map(([label, href, key]) => `<a href="${href}" ${current === key ? 'aria-current="page"' : ""}>${escapeHtml(label)}</a>`)
    .join(" · ")}</nav>`;
}

/** @param {{signedIn?: boolean}} [opts] */
export function docsIndexPage({ signedIn = false } = {}) {
  return `
${docsSubNav("hub")}
<h1>${escapeHtml(t("docs.hubTitle"))}</h1>
<p class="lede">${escapeHtml(t("docs.hubLede"))}</p>

<div class="docs-grid">
  <section class="panel stack">
    <h2>${escapeHtml(t("docs.navGettingStarted"))}</h2>
    <p>${escapeHtml(t("docs.hubGettingStartedDesc"))}</p>
    <p><a class="button secondary" href="/docs/getting-started">${escapeHtml(t("docs.openGuide"))}</a></p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.navProvisioning"))}</h2>
    <p>${escapeHtml(t("docs.hubProvisioningDesc"))}</p>
    <p><a class="button" href="/docs/provisioning">${escapeHtml(t("docs.openGuide"))}</a></p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.navPrivacy"))}</h2>
    <p>${escapeHtml(t("docs.hubPrivacyDesc"))}</p>
    <p><a class="button secondary" href="/docs/privacy">${escapeHtml(t("docs.openGuide"))}</a></p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.navChangelogs"))}</h2>
    <p>${escapeHtml(t("docs.hubChangelogsDesc"))}</p>
    <p><a class="button secondary" href="/docs/changelogs">${escapeHtml(t("docs.openGuide"))}</a></p>
  </section>
</div>

<section class="panel stack docs-source-box">
  <h2>${escapeHtml(t("docs.hubSourceTitle"))}</h2>
  <p>${escapeHtml(t("docs.hubSourceBody"))}</p>
  <p class="row">
    <a class="button secondary" href="${GITHUB_REPO_URL}" rel="noopener noreferrer">${escapeHtml(t("signIn.githubCta"))}</a>
    ${signedIn ? "" : `<a class="button secondary" href="/demo">${escapeHtml(t("signIn.demoCta"))}</a>`}
  </p>
</section>`;
}

/** @param {{signedIn?: boolean}} [opts] */
export function docsGettingStartedPage({ signedIn = false } = {}) {
  return `
${docsSubNav("getting-started")}
<h1>${escapeHtml(t("docs.gsTitle"))}</h1>
<p class="lede">${escapeHtml(t("docs.gsLede"))}</p>

<div class="stack">
  <section class="panel stack">
    <h2>${escapeHtml(t("docs.gsStep1Title"))}</h2>
    <p>${escapeHtml(t("docs.gsStep1Body"))}</p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.gsStep2Title"))}</h2>
    <p>${escapeHtml(t("docs.gsStep2Body"))}</p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.gsStep3Title"))}</h2>
    <p>${escapeHtml(t("docs.gsStep3Body"))}</p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.gsStep4Title"))}</h2>
    <p>${escapeHtml(t("docs.gsStep4Body"))}</p>
  </section>
</div>

<p class="row docs-actions">
  <a class="button" href="/docs/provisioning">${escapeHtml(t("docs.gsNextProvisioning"))}</a>
  ${signedIn ? "" : `<a class="button secondary" href="/sign-in">${escapeHtml(t("docs.qrSignInButton"))}</a>`}
</p>`;
}

/**
 * @param {{
 *   signedIn?: boolean,
 *   csrf?: string,
 *   families?: Array<{id: string, name: string}>,
 *   fdroidRepoUrl?: string,
 *   fdroidPackage?: string,
 *   fdroidApk?: any,
 *   fdroidNotice?: string,
 *   fdroidError?: string,
 *   form?: Record<string, any>,
 *   qrSvg?: string,
 *   payloadJson?: string,
 *   byteLength?: number,
 *   tokenExpiresAt?: string,
 *   error?: string,
 *   notice?: string,
 * }} [opts]
 */
export function docsProvisioningPage({
  signedIn = false,
  csrf = "",
  families = [],
  fdroidRepoUrl = DEFAULT_FDROID_REPO_URL,
  fdroidPackage = DEFAULT_FDROID_PACKAGE,
  fdroidApk = null,
  fdroidNotice = "",
  fdroidError = "",
  form = {},
  qrSvg = "",
  payloadJson = "",
  byteLength = 0,
  tokenExpiresAt = "",
  error = "",
  notice = "",
} = {}) {
  /** @param {any} v */
  function checked(v) { return v ? "checked" : ""; }
  /** @param {any} v */
  function val(v, fallback = "") { return escapeHtml(v != null && String(v) !== "" ? String(v) : fallback); }

  const qrGeneratorHtml = signedIn
    ? `
<section class="panel stack" id="qr-generator">
  <h2>${escapeHtml(t("docs.qrSectionTitle"))}</h2>
  <p class="lede">${escapeHtml(t("docs.qrSectionLede"))}</p>
  ${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
  ${notice ? `<div class="notice ok" role="status">${escapeHtml(notice)}</div>` : ""}

  <form class="stack" method="post" action="/docs/provisioning">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="action" value="fetch-fdroid">
    <h3>${escapeHtml(t("docs.qrFdroidHeading"))}</h3>
    <p class="meta">${escapeHtml(t("docs.qrFdroidHelp"))}</p>
    ${fdroidNotice ? `<div class="notice ok" role="status">${escapeHtml(fdroidNotice)}</div>` : ""}
    ${fdroidError ? `<div class="notice warn" role="alert">${escapeHtml(fdroidError)}</div>` : ""}
    <div class="docs-form-grid">
      <div>
        <label for="fdroid_repo_url">${escapeHtml(t("docs.qrFdroidRepoLabel"))}</label>
        <input id="fdroid_repo_url" name="fdroid_repo_url" type="url" value="${val(fdroidRepoUrl, DEFAULT_FDROID_REPO_URL)}" required>
      </div>
      <div>
        <label for="fdroid_package">${escapeHtml(t("docs.qrFdroidPkgLabel"))}</label>
        <input id="fdroid_package" name="fdroid_package" type="text" value="${val(fdroidPackage, DEFAULT_FDROID_PACKAGE)}" required>
      </div>
    </div>
    <p><button type="submit" class="secondary">${escapeHtml(t("docs.qrFdroidFetchBtn"))}</button></p>
  </form>

  <form class="stack" method="post" action="/docs/provisioning">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="action" value="generate-qr">
    <input type="hidden" name="fdroid_repo_url" value="${val(fdroidRepoUrl, DEFAULT_FDROID_REPO_URL)}">
    <input type="hidden" name="fdroid_package" value="${val(fdroidPackage, DEFAULT_FDROID_PACKAGE)}">

    <h3>${escapeHtml(t("docs.qrBuilderHeading"))}</h3>

    <fieldset class="stack">
      <legend>${escapeHtml(t("docs.qrApkGroup"))}</legend>
      <div class="docs-form-grid">
        <div>
          <label for="qr_component">${escapeHtml(t("docs.qrComponentLabel"))}</label>
          <input id="qr_component" name="component_name" type="text" value="${val(form.componentName, ADMIN_COMPONENT)}" required>
        </div>
        <div>
          <label for="qr_download_url">${escapeHtml(t("docs.qrDownloadUrlLabel"))}</label>
          <input id="qr_download_url" name="download_url" type="url" value="${val(form.downloadUrl, fdroidApk?.downloadUrl ?? "")}" required>
        </div>
        <div>
          <label for="qr_sig_checksum">${escapeHtml(t("docs.qrSigChecksumLabel"))}</label>
          <input id="qr_sig_checksum" name="signature_checksum" type="text" value="${val(form.signatureChecksum, fdroidApk?.signerChecksum ?? "")}">
        </div>
        <div>
          <label for="qr_pkg_checksum">${escapeHtml(t("docs.qrPkgChecksumLabel"))}</label>
          <input id="qr_pkg_checksum" name="package_checksum" type="text" value="${val(form.packageChecksum, fdroidApk?.packageChecksum ?? "")}">
        </div>
        <div>
          <label for="qr_min_version">${escapeHtml(t("docs.qrMinVersionLabel"))}</label>
          <input id="qr_min_version" name="min_version_code" type="number" min="1" value="${val(form.minVersionCode, fdroidApk?.versionCode ?? "")}">
        </div>
        <div>
          <label for="qr_cookie_header">${escapeHtml(t("docs.qrCookieHeaderLabel"))}</label>
          <input id="qr_cookie_header" name="download_cookie_header" type="text" value="${val(form.downloadCookieHeader)}">
        </div>
      </div>
    </fieldset>

    <fieldset class="stack">
      <legend>${escapeHtml(t("docs.qrFamilyGroup"))}</legend>
      <div class="docs-form-grid">
        ${families.length > 0
          ? `<div>
          <label for="qr_family_id">${escapeHtml(t("docs.qrFamilyLabel"))}</label>
          <select id="qr_family_id" name="family_id">
            ${families
              .map(
                (f) =>
                  `<option value="${escapeHtml(f.id)}" ${form.familyId === f.id ? "selected" : ""}>${escapeHtml(f.name)}</option>`,
              )
              .join("")}
          </select>
        </div>`
          : ""}
        <div>
          <label for="qr_nickname">${escapeHtml(t("docs.qrNicknameLabel"))}</label>
          <input id="qr_nickname" name="nickname" type="text" maxlength="60" value="${val(form.nickname)}">
        </div>
        <div>
          <label for="qr_portal_url">${escapeHtml(t("docs.qrPortalUrlLabel"))}</label>
          <input id="qr_portal_url" name="portal_url" type="url" value="${val(form.portalUrl)}">
        </div>
        <div>
          <label for="qr_supabase_url">${escapeHtml(t("docs.qrSupabaseUrlLabel"))}</label>
          <input id="qr_supabase_url" name="supabase_url" type="url" value="${val(form.supabaseUrl)}">
        </div>
        <div>
          <label for="qr_custom_token">${escapeHtml(t("docs.qrCustomTokenLabel"))}</label>
          <input id="qr_custom_token" name="token" type="text" value="${val(form.token)}">
        </div>
      </div>
      ${families.length > 0
        ? `<label class="checkbox-row" for="qr_mint_token">
        <input id="qr_mint_token" name="mint_token" type="checkbox" value="1" ${checked(form.mintToken)}>
        <span>${escapeHtml(t("docs.qrMintTokenLabel"))}</span>
      </label>`
        : ""}
      <div>
        <label for="qr_custom_extras">${escapeHtml(t("docs.qrCustomExtrasLabel"))}</label>
        <textarea id="qr_custom_extras" name="custom_extras_json" rows="2">${val(form.customExtrasJson)}</textarea>
      </div>
    </fieldset>

    <fieldset class="stack">
      <legend>${escapeHtml(t("docs.qrWizardGroup"))}</legend>
      <label class="checkbox-row" for="qr_leave_system_apps">
        <input id="qr_leave_system_apps" name="leave_all_system_apps_enabled" type="checkbox" value="1" ${checked(form.leaveAllSystemAppsEnabled)}>
        <span>${escapeHtml(t("docs.qrLeaveSystemApps"))}</span>
      </label>
      <label class="checkbox-row" for="qr_skip_encryption">
        <input id="qr_skip_encryption" name="skip_encryption" type="checkbox" value="1" ${checked(form.skipEncryption)}>
        <span>${escapeHtml(t("docs.qrSkipEncryption"))}</span>
      </label>
      <label class="checkbox-row" for="qr_skip_education">
        <input id="qr_skip_education" name="skip_education_screens" type="checkbox" value="1" ${checked(form.skipEducationScreens)}>
        <span>${escapeHtml(t("docs.qrSkipEducation"))}</span>
      </label>
      <label class="checkbox-row" for="qr_keep_screen_on">
        <input id="qr_keep_screen_on" name="keep_screen_on" type="checkbox" value="1" ${checked(form.keepScreenOn)}>
        <span>${escapeHtml(t("docs.qrKeepScreenOn"))}</span>
      </label>
      <label class="checkbox-row" for="qr_use_mobile_data">
        <input id="qr_use_mobile_data" name="use_mobile_data" type="checkbox" value="1" ${checked(form.useMobileData)}>
        <span>${escapeHtml(t("docs.qrUseMobileData"))}</span>
      </label>
      <label class="checkbox-row" for="qr_allow_offline">
        <input id="qr_allow_offline" name="allow_offline" type="checkbox" value="1" ${checked(form.allowOffline)}>
        <span>${escapeHtml(t("docs.qrAllowOffline"))}</span>
      </label>
      <div class="docs-form-grid">
        <div>
          <label for="qr_locale">${escapeHtml(t("docs.qrLocaleLabel"))}</label>
          <input id="qr_locale" name="locale" type="text" value="${val(form.locale)}">
        </div>
        <div>
          <label for="qr_timezone">${escapeHtml(t("docs.qrTimeZoneLabel"))}</label>
          <input id="qr_timezone" name="time_zone" type="text" value="${val(form.timeZone)}">
        </div>
        <div>
          <label for="qr_local_time">${escapeHtml(t("docs.qrLocalTimeLabel"))}</label>
          <input id="qr_local_time" name="local_time" type="number" min="1" value="${val(form.localTime)}">
        </div>
      </div>
    </fieldset>

    <fieldset class="stack">
      <legend>${escapeHtml(t("docs.qrWifiGroup"))}</legend>
      <div class="docs-form-grid">
        <div>
          <label for="qr_wifi_ssid">${escapeHtml(t("docs.qrWifiSsidLabel"))}</label>
          <input id="qr_wifi_ssid" name="wifi_ssid" type="text" value="${val(form.wifiSsid)}">
        </div>
        <div>
          <label for="qr_wifi_sec">${escapeHtml(t("docs.qrWifiSecLabel"))}</label>
          <select id="qr_wifi_sec" name="wifi_security_type">
            ${WIFI_SECURITY_TYPES.map(
              (sec) => `<option value="${sec}" ${form.wifiSecurityType === sec ? "selected" : ""}>${sec || "—"}</option>`,
            ).join("")}
          </select>
        </div>
        <div>
          <label for="qr_wifi_pass">${escapeHtml(t("docs.qrWifiPassLabel"))}</label>
          <input id="qr_wifi_pass" name="wifi_password" type="password" autocomplete="off" value="${val(form.wifiPassword)}">
        </div>
        <div>
          <label for="qr_wifi_pac">${escapeHtml(t("docs.qrWifiPacLabel"))}</label>
          <input id="qr_wifi_pac" name="wifi_pac_url" type="url" value="${val(form.wifiPacUrl)}">
        </div>
        <div>
          <label for="qr_wifi_proxy_host">${escapeHtml(t("docs.qrWifiProxyHostLabel"))}</label>
          <input id="qr_wifi_proxy_host" name="wifi_proxy_host" type="text" value="${val(form.wifiProxyHost)}">
        </div>
        <div>
          <label for="qr_wifi_proxy_port">${escapeHtml(t("docs.qrWifiProxyPortLabel"))}</label>
          <input id="qr_wifi_proxy_port" name="wifi_proxy_port" type="number" min="1" max="65535" value="${val(form.wifiProxyPort)}">
        </div>
        <div>
          <label for="qr_wifi_proxy_bypass">${escapeHtml(t("docs.qrWifiProxyBypassLabel"))}</label>
          <input id="qr_wifi_proxy_bypass" name="wifi_proxy_bypass" type="text" value="${val(form.wifiProxyBypass)}">
        </div>
      </div>
      <label class="checkbox-row" for="qr_wifi_hidden">
        <input id="qr_wifi_hidden" name="wifi_hidden" type="checkbox" value="1" ${checked(form.wifiHidden)}>
        <span>${escapeHtml(t("docs.qrWifiHidden"))}</span>
      </label>
    </fieldset>

    <p><button type="submit">${escapeHtml(t("docs.qrGenerateBtn"))}</button></p>
  </form>

  ${qrSvg
    ? `<div class="panel stack docs-qr-output">
    <h3>${escapeHtml(t("docs.qrResultTitle"))}</h3>
    <div class="pair-qr provision-qr">${qrSvg}</div>
    <p class="meta">${escapeHtml(t("docs.qrResultMeta", { bytes: String(byteLength) }))}</p>
    ${tokenExpiresAt ? `<p class="meta">${escapeHtml(t("docs.qrTokenExpiry", { expiresAt: tokenExpiresAt }))}</p>` : ""}
    <details>
      <summary>${escapeHtml(t("docs.qrPayloadDetails"))}</summary>
      <pre class="pre">${escapeHtml(payloadJson)}</pre>
    </details>
  </div>`
    : ""}
</section>`
    : `
<section class="panel stack" id="qr-generator">
  <h2>${escapeHtml(t("docs.qrSectionTitle"))}</h2>
  <p>${escapeHtml(t("docs.qrSignInPrompt"))}</p>
  <p><a class="button" href="/sign-in">${escapeHtml(t("docs.qrSignInButton"))}</a></p>
</section>`;

  return `
${docsSubNav("provisioning")}
<h1>${escapeHtml(t("docs.provTitle"))}</h1>
<p class="lede">${escapeHtml(t("docs.provLede"))}</p>

<div class="stack">
  <section class="panel stack">
    <h2>${escapeHtml(t("docs.provPrereqTitle"))}</h2>
    <p>${escapeHtml(t("docs.provPrereqBody"))}</p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.provQrStepTitle"))}</h2>
    <p>${escapeHtml(t("docs.provQrStepBody"))}</p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.provAdbTitle"))}</h2>
    <p>${escapeHtml(t("docs.provAdbBody"))}</p>
    <pre class="pre">adb shell dpm set-device-owner ${escapeHtml(ADMIN_COMPONENT)}</pre>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.provVerifyTitle"))}</h2>
    <p>${escapeHtml(t("docs.provVerifyBody"))}</p>
  </section>

  ${qrGeneratorHtml}
</div>`;
}

/** @param {{signedIn?: boolean}} [opts] */
export function docsPrivacyPage({ signedIn = false } = {}) {
  return `
${docsSubNav("privacy")}
<h1>${escapeHtml(t("docs.privTitle"))}</h1>
<p class="lede">${escapeHtml(t("docs.privLede"))}</p>

<div class="stack">
  <section class="panel stack">
    <h2>${escapeHtml(t("docs.privChildTitle"))}</h2>
    <p>${escapeHtml(t("docs.privChildBody"))}</p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.privTtlTitle"))}</h2>
    <p>${escapeHtml(t("docs.privTtlBody"))}</p>
  </section>

  <section class="panel stack">
    <h2>${escapeHtml(t("docs.privAuditTitle"))}</h2>
    <p>${escapeHtml(t("docs.privAuditBody"))}</p>
  </section>
</div>

<p class="row docs-actions">
  <a class="button secondary" href="/verify.html">${escapeHtml(t("docs.openGuide"))} (verify.html)</a>
  ${signedIn ? "" : `<a class="button secondary" href="${GITHUB_REPO_URL}" rel="noopener noreferrer">${escapeHtml(t("signIn.githubCta"))}</a>`}
</p>`;
}

/**
 * @param {{
 *   githubEntries?: Array<{tag: string, name: string, publishedAt: string, url: string, body: string}>,
 *   githubError?: string,
 *   fdroidRepoUrl?: string,
 *   fdroidEntries?: Array<{versionName: string, versionCode: number, addedAt: string, whatsNew: string, downloadUrl: string, sha256: string}>,
 *   fdroidError?: string,
 * }} [opts]
 */
export function docsChangelogsPage({
  githubEntries = [],
  githubError = "",
  fdroidRepoUrl = DEFAULT_FDROID_REPO_URL,
  fdroidEntries = [],
  fdroidError = "",
} = {}) {
  const ghHtml =
    githubEntries.length > 0
      ? githubEntries
          .map(
            (rel) => `<article class="panel stack">
        <h3><a href="${escapeHtml(rel.url)}" rel="noopener noreferrer">${escapeHtml(rel.name || rel.tag)}</a></h3>
        ${rel.publishedAt ? `<p class="meta">${escapeHtml(rel.publishedAt)}</p>` : ""}
        <pre class="pre">${escapeHtml(rel.body || t("docs.clNoNotes"))}</pre>
      </article>`,
          )
          .join("")
      : `<p class="meta">${escapeHtml(t("docs.clGithubEmpty"))}</p>`;

  const fdroidHtml =
    fdroidEntries.length > 0
      ? fdroidEntries
          .map(
            (rel) => `<article class="panel stack">
        <h3>${escapeHtml(rel.versionName ? `v${rel.versionName}` : String(rel.versionCode))}</h3>
        <p class="meta">${escapeHtml(t("docs.clVersionCode", { code: String(rel.versionCode) }))}${rel.addedAt ? ` · ${escapeHtml(rel.addedAt)}` : ""}</p>
        <pre class="pre">${escapeHtml(rel.whatsNew || t("docs.clNoNotes"))}</pre>
        <p class="meta"><a href="${escapeHtml(rel.downloadUrl)}" rel="noopener noreferrer">${escapeHtml(t("docs.clFdroidDownload"))}</a>${rel.sha256 ? ` · <code>${escapeHtml(rel.sha256.slice(0, 12))}</code>` : ""}</p>
      </article>`,
          )
          .join("")
      : `<p class="meta">${escapeHtml(t("docs.clFdroidEmpty"))}</p>`;

  return `
${docsSubNav("changelogs")}
<h1>${escapeHtml(t("docs.clTitle"))}</h1>
<p class="lede">${escapeHtml(t("docs.clLede"))}</p>

<div class="docs-grid">
  <section class="stack" id="github-changelogs">
    <h2>${escapeHtml(t("docs.clGithubTitle"))}</h2>
    <p class="meta">${escapeHtml(t("docs.clGithubLede"))}</p>
    <p><a class="button secondary" href="${GITHUB_REPO_URL}/releases" rel="noopener noreferrer">${escapeHtml(t("docs.clGithubViewAll"))}</a></p>
    ${githubError ? `<div class="notice warn" role="status">${escapeHtml(githubError)}</div>` : ""}
    ${ghHtml}
  </section>

  <section class="stack" id="fdroid-changelogs">
    <h2>${escapeHtml(t("docs.clFdroidTitle"))}</h2>
    <p class="meta">${escapeHtml(t("docs.clFdroidLede"))}</p>
    <form class="row" method="get" action="/docs/changelogs">
      <label class="sr-only" for="cl_fdroid_repo">${escapeHtml(t("docs.clFdroidRepoLabel"))}</label>
      <input id="cl_fdroid_repo" name="repo" type="url" value="${escapeHtml(fdroidRepoUrl)}" required>
      <button type="submit" class="secondary">${escapeHtml(t("docs.clFdroidLoadBtn"))}</button>
    </form>
    ${fdroidError ? `<div class="notice warn" role="status">${escapeHtml(fdroidError)}</div>` : ""}
    ${fdroidHtml}
  </section>
</div>`;
}
