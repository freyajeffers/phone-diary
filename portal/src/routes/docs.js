// @ts-check
// Public user guides and documentation routes (no authentication required),
// plus the authenticated exhaustive Zero-Touch / Device Owner QR generator on `/docs/provisioning`.

import { config } from "../env.js";
import { t } from "../i18n/index.js";
import { fetchFdroidChangelogs, fetchGithubChangelogs } from "../lib/changelogs.js";
import {
  DEFAULT_FDROID_PACKAGE,
  DEFAULT_FDROID_REPO_URL,
  fetchLatestFdroidApk,
} from "../lib/fdroid-repo.js";
import {
  ADMIN_COMPONENT,
  PROVISION_TTL_SECONDS,
  buildExhaustiveZeroTouchPayload,
  provisioningNickname,
  provisioningQrSvg,
} from "../lib/provision-qr.js";
import { validatePublicUrl } from "../lib/public-url.js";
import { getFamily, listFamilies } from "../lib/queries.js";
import { clientFor } from "../session.js";
import {
  docsChangelogsPage,
  docsGettingStartedPage,
  docsIndexPage,
  docsPrivacyPage,
  docsProvisioningPage,
  layout,
} from "../views.js";
import { formValue } from "./form-values.js";
import { html } from "./page-frame.js";
import { ensureCsrf, loadSession, signInRedirect } from "./session-cookie.js";

/** @param {any} c */
function portalOrigin(c) {
  if (
    config.publicUrl &&
    validatePublicUrl(config.publicUrl, {
      allowedHosts: config.publicAllowedHosts,
      allowedSchemes: config.publiclyServed ? ["https"] : ["http", "https"],
    })
  ) {
    return config.publicUrl;
  }
  try {
    const origin = new URL(c.req.url).origin;
    return validatePublicUrl(origin, {
      allowedHosts: config.allowedHosts,
      allowedSchemes: ["http", "https"],
    })
      ? origin
      : "";
  } catch {
    return "";
  }
}

/** @param {any} c */
async function optionalSession(c) {
  try {
    return await loadSession(c);
  } catch {
    return null;
  }
}

/** @param {any} c */
export async function getDocsIndex(c) {
  const session = await optionalSession(c);
  return html(
    c,
    layout({
      title: t("docs.hubTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsIndexPage({ signedIn: Boolean(session) }),
    }),
  );
}

/** @param {any} c */
export async function getDocsGettingStarted(c) {
  const session = await optionalSession(c);
  return html(
    c,
    layout({
      title: t("docs.gsTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsGettingStartedPage({ signedIn: Boolean(session) }),
    }),
  );
}

/** @param {any} c */
export async function getDocsPrivacy(c) {
  const session = await optionalSession(c);
  return html(
    c,
    layout({
      title: t("docs.privTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsPrivacyPage({ signedIn: Boolean(session) }),
    }),
  );
}

/** @param {any} c */
function defaultQrForm(c, families) {
  return {
    componentName: ADMIN_COMPONENT,
    downloadUrl: config.dpcDownloadUrl || "",
    signatureChecksum: config.dpcSignerChecksum || "",
    packageChecksum: "",
    minVersionCode: "",
    downloadCookieHeader: "",
    familyId: families[0]?.id ?? "",
    nickname: "",
    portalUrl: portalOrigin(c),
    supabaseUrl: config.supabaseUrl || "",
    token: "",
    mintToken: families.length > 0,
    customExtrasJson: "",
    leaveAllSystemAppsEnabled: Boolean(config.dpcLeaveSystemApps),
    skipEncryption: false,
    skipEducationScreens: false,
    keepScreenOn: false,
    useMobileData: false,
    allowOffline: false,
    locale: "",
    timeZone: "",
    localTime: "",
    wifiSsid: "",
    wifiSecurityType: "",
    wifiPassword: "",
    wifiHidden: false,
    wifiPacUrl: "",
    wifiProxyHost: "",
    wifiProxyPort: "",
    wifiProxyBypass: "",
  };
}

/** @param {any} c */
export async function getDocsProvisioning(c) {
  const session = await optionalSession(c);
  let families = [];
  if (session) {
    try {
      const client = clientFor(session);
      families = (await listFamilies(client)) ?? [];
    } catch {
      families = [];
    }
  }
  return html(
    c,
    layout({
      title: t("docs.provTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsProvisioningPage({
        signedIn: Boolean(session),
        csrf: session ? ensureCsrf(c) : "",
        families,
        fdroidRepoUrl: DEFAULT_FDROID_REPO_URL,
        fdroidPackage: DEFAULT_FDROID_PACKAGE,
        form: session ? defaultQrForm(c, families) : {},
      }),
    }),
  );
}

/**
 * Applies fetched F-Droid APK metadata onto a QR form while preserving any
 * server-configured DPC signer pin (`config.dpcSignerChecksum`). Rejects
 * imported metadata whose signer checksum is missing or disagrees with the pin.
 *
 * @param {Record<string, any>} baseForm
 * @param {{ downloadUrl: string, signerChecksum?: string, packageChecksum: string, versionCode: number }} apk
 * @param {string} [pinnedSigner]
 * @returns {{ ok: true, form: Record<string, any> } | { ok: false, error: string }}
 */
export function applyFdroidImportToForm(baseForm, apk, pinnedSigner = "") {
  const pin = String(pinnedSigner ?? "").trim();
  const imported = String(apk?.signerChecksum ?? "").trim();
  if (pin && imported !== pin) {
    return {
      ok: false,
      error: "Imported F-Droid APK signer checksum does not match this server's configured DPC signer pin.",
    };
  }
  return {
    ok: true,
    form: {
      ...baseForm,
      downloadUrl: apk.downloadUrl,
      signatureChecksum: pin || imported || baseForm.signatureChecksum,
      packageChecksum: apk.packageChecksum,
      minVersionCode: String(apk.versionCode),
    },
  };
}

/** @param {any} c */
export async function postDocsProvisioning(c) {
  const session = await optionalSession(c);
  if (!session) {
    return signInRedirect(c);
  }
  const client = clientFor(session);
  let families = [];
  try {
    families = (await listFamilies(client)) ?? [];
  } catch {
    families = [];
  }

  const csrf = ensureCsrf(c);
  const action = formValue(c, "action");
  const fdroidRepoUrl = formValue(c, "fdroid_repo_url") || DEFAULT_FDROID_REPO_URL;
  const fdroidPackage = formValue(c, "fdroid_package") || DEFAULT_FDROID_PACKAGE;

  if (action === "fetch-fdroid") {
    const result = await fetchLatestFdroidApk({
      repoUrl: fdroidRepoUrl,
      packageName: fdroidPackage,
    });
    const baseForm = defaultQrForm(c, families);
    if (result.ok) {
      const applied = applyFdroidImportToForm(baseForm, result.apk, config.dpcSignerChecksum);
      if (!applied.ok) {
        return html(
          c,
          layout({
            title: t("docs.provTitle"),
            email: session.email,
            current: "docs",
            body: docsProvisioningPage({
              signedIn: true,
              csrf,
              families,
              fdroidRepoUrl: result.repoUrl,
              fdroidPackage: result.apk.packageName,
              fdroidError: applied.error,
              form: baseForm,
            }),
          }),
        );
      }
      return html(
        c,
        layout({
          title: t("docs.provTitle"),
          email: session.email,
          current: "docs",
          body: docsProvisioningPage({
            signedIn: true,
            csrf,
            families,
            fdroidRepoUrl: result.repoUrl,
            fdroidPackage: result.apk.packageName,
            fdroidApk: result.apk,
            fdroidNotice: t("docs.qrFdroidFound", {
              pkg: result.apk.packageName,
              versionName: result.apk.versionName || "unknown",
              versionCode: String(result.apk.versionCode),
              repo: result.repoUrl,
            }),
            form: applied.form,
          }),
        }),
      );
    }
    return html(
      c,
      layout({
        title: t("docs.provTitle"),
        email: session.email,
        current: "docs",
        body: docsProvisioningPage({
          signedIn: true,
          csrf,
          families,
          fdroidRepoUrl,
          fdroidPackage,
          fdroidError: result.error,
          form: baseForm,
        }),
      }),
    );
  }

  const boolField = (/** @type {string} */ name) => formValue(c, name) === "1";
  const form = {
    componentName: formValue(c, "component_name") || ADMIN_COMPONENT,
    downloadUrl: formValue(c, "download_url"),
    signatureChecksum: formValue(c, "signature_checksum"),
    packageChecksum: formValue(c, "package_checksum"),
    minVersionCode: formValue(c, "min_version_code"),
    downloadCookieHeader: formValue(c, "download_cookie_header"),
    familyId: formValue(c, "family_id") || families[0]?.id || "",
    nickname: formValue(c, "nickname"),
    portalUrl: formValue(c, "portal_url"),
    supabaseUrl: formValue(c, "supabase_url"),
    token: formValue(c, "token"),
    mintToken: boolField("mint_token"),
    customExtrasJson: formValue(c, "custom_extras_json"),
    leaveAllSystemAppsEnabled: boolField("leave_all_system_apps_enabled"),
    skipEncryption: boolField("skip_encryption"),
    skipEducationScreens: boolField("skip_education_screens"),
    keepScreenOn: boolField("keep_screen_on"),
    useMobileData: boolField("use_mobile_data"),
    allowOffline: boolField("allow_offline"),
    locale: formValue(c, "locale"),
    timeZone: formValue(c, "time_zone"),
    localTime: formValue(c, "local_time"),
    wifiSsid: formValue(c, "wifi_ssid"),
    wifiSecurityType: formValue(c, "wifi_security_type"),
    wifiPassword: formValue(c, "wifi_password"),
    wifiHidden: boolField("wifi_hidden"),
    wifiPacUrl: formValue(c, "wifi_pac_url"),
    wifiProxyHost: formValue(c, "wifi_proxy_host"),
    wifiProxyPort: formValue(c, "wifi_proxy_port"),
    wifiProxyBypass: formValue(c, "wifi_proxy_bypass"),
  };

  let tokenExpiresAt = "";
  let effectiveToken = form.token;

  if (form.mintToken && form.familyId) {
    const allowedFamily = families.find((f) => f.id === form.familyId);
    const cleanNick = provisioningNickname(form.nickname);
    if (!allowedFamily) {
      return html(
        c,
        layout({
          title: t("docs.provTitle"),
          email: session.email,
          current: "docs",
          body: docsProvisioningPage({
            signedIn: true,
            csrf,
            families,
            fdroidRepoUrl,
            fdroidPackage,
            form,
            error: "Select one of your families before minting a live pairing token.",
          }),
        }),
      );
    }
    let familyState = null;
    try {
      familyState = await getFamily(client, allowedFamily.id);
    } catch {
      familyState = null;
    }
    if (!familyState || (familyState.deletion_state && familyState.deletion_state !== "active")) {
      return html(
        c,
        layout({
          title: t("docs.provTitle"),
          email: session.email,
          current: "docs",
          body: docsProvisioningPage({
            signedIn: true,
            csrf,
            families,
            fdroidRepoUrl,
            fdroidPackage,
            form,
            error: "This family is pending deletion and cannot pair new devices.",
          }),
        }),
      );
    }
    if (!cleanNick) {
      return html(
        c,
        layout({
          title: t("docs.provTitle"),
          email: session.email,
          current: "docs",
          body: docsProvisioningPage({
            signedIn: true,
            csrf,
            families,
            fdroidRepoUrl,
            fdroidPackage,
            form,
            error: "Enter a phone nickname (1 to 60 characters) to mint a live pairing token.",
          }),
        }),
      );
    }
    const dryRun = buildExhaustiveZeroTouchPayload({
      ...form,
      nickname: cleanNick,
      token: "A".repeat(43),
    });
    if (!dryRun.ok) {
      return html(
        c,
        layout({
          title: t("docs.provTitle"),
          email: session.email,
          current: "docs",
          body: docsProvisioningPage({
            signedIn: true,
            csrf,
            families,
            fdroidRepoUrl,
            fdroidPackage,
            form,
            error: dryRun.error,
          }),
        }),
      );
    }
    if (!provisioningQrSvg(dryRun.payload)) {
      return html(
        c,
        layout({
          title: t("docs.provTitle"),
          email: session.email,
          current: "docs",
          body: docsProvisioningPage({
            signedIn: true,
            csrf,
            families,
            fdroidRepoUrl,
            fdroidPackage,
            form,
            error: "Payload exceeds QR code capacity (max ~1,373 bytes). Trim optional extras and try again.",
          }),
        }),
      );
    }
    const { data, error: rpcError } = await client.rpc("rpc_create_provisioning_token_v1", {
      p_family: allowedFamily.id,
      p_nickname: cleanNick,
      p_ttl_seconds: PROVISION_TTL_SECONDS,
      p_replaces_device: null,
    });
    if (rpcError || !data?.token) {
      return html(
        c,
        layout({
          title: t("docs.provTitle"),
          email: session.email,
          current: "docs",
          body: docsProvisioningPage({
            signedIn: true,
            csrf,
            families,
            fdroidRepoUrl,
            fdroidPackage,
            form,
            error: "Could not mint a provisioning token right now. Try again.",
          }),
        }),
      );
    }
    effectiveToken = data.token;
    tokenExpiresAt = String(data.expires_at ?? "");
  }

  const built = buildExhaustiveZeroTouchPayload({
    ...form,
    token: effectiveToken,
  });
  if (!built.ok) {
    return html(
      c,
      layout({
        title: t("docs.provTitle"),
        email: session.email,
        current: "docs",
        body: docsProvisioningPage({
          signedIn: true,
          csrf,
          families,
          fdroidRepoUrl,
          fdroidPackage,
          form,
          error: built.error,
        }),
      }),
    );
  }

  const qrSvg = provisioningQrSvg(built.payload);
  if (!qrSvg) {
    return html(
      c,
      layout({
        title: t("docs.provTitle"),
        email: session.email,
        current: "docs",
        body: docsProvisioningPage({
          signedIn: true,
          csrf,
          families,
          fdroidRepoUrl,
          fdroidPackage,
          form,
          error: "Payload exceeds QR code capacity (max ~1,373 bytes). Trim optional extras and try again.",
        }),
      }),
    );
  }

  return html(
    c,
    layout({
      title: t("docs.provTitle"),
      email: session.email,
      current: "docs",
      body: docsProvisioningPage({
        signedIn: true,
        csrf,
        families,
        fdroidRepoUrl,
        fdroidPackage,
        form,
        qrSvg,
        payloadJson: JSON.stringify(built.object, null, 2),
        byteLength: built.byteLength,
        tokenExpiresAt,
      }),
    }),
  );
}

/** @param {any} c */
export async function getDocsChangelogs(c) {
  const session = await optionalSession(c);
  const requestedRepo = String(c.req.query("repo") || DEFAULT_FDROID_REPO_URL);
  const [gh, fdroid] = await Promise.all([
    fetchGithubChangelogs(),
    fetchFdroidChangelogs({ repoUrl: requestedRepo }),
  ]);
  return html(
    c,
    layout({
      title: t("docs.clTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsChangelogsPage({
        githubEntries: gh.entries,
        githubError: gh.error,
        fdroidRepoUrl: fdroid.repoUrl,
        fdroidEntries: fdroid.entries,
        fdroidError: fdroid.ok ? "" : fdroid.error,
      }),
    }),
  );
}
