// @ts-check
// The payload a zero-touch QR carries, and the rules that decide whether it may be drawn.
//
// The Android side is the authority on what it accepts (`contracts/zerotouch-bundle.json`
// is read by both), so this module's job is only to compose that exact document and to
// refuse — loudly, on the server — anything the phone would refuse silently in a wizard.
//
// The token is 32 random bytes as 43 url-safe characters; the portal never sees it again
// after the response that renders it, so there is no path that re-reads one.

import { qrSvg } from "./qr-svg.js";

/** The keys, in the order they are written. Same strings as `ZeroTouchKeys` in Kotlin. */
export const PROVISION_KEYS = Object.freeze({
  extras: "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE",
  portal_url: "portal_url",
  supabase_url: "supabase_url",
  token: "token",
  nickname: "nickname",
  profile: "profile",
});

/** The default profile: a fully managed (device owner) handset. */
export const FULLY_MANAGED = "fully_managed";

/** Only fully managed provisioning is implemented; managed-profile QR handling is reserved. */
export const PROFILES = Object.freeze([FULLY_MANAGED]);

/** `rpc_redeem_provisioning_token_v1` accepts fifteen minutes; the form does not offer more. */
export const PROVISION_TTL_SECONDS = 900;

const TOKEN_LENGTH = 43;
const NICKNAME_MAX = 60;
const URL_MAX = 200;
/** `PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM`: base64url SHA-256 of the signer. */
const SIGNER_CHECKSUM = /^[A-Za-z0-9_-]{20,60}$/;

/**
 * 256 bits, url-safe and unpadded: what `rpc_create_provisioning_token_v1` returns.
 *
 * @param {unknown} value
 */
export function isProvisioningToken(value) {
  return typeof value === "string" && new RegExp(`^[A-Za-z0-9_-]{${TOKEN_LENGTH}}$`).test(value);
}

/**
 * A URL a QR may name: HTTPS, or HTTP on this machine.
 *
 * A provisioning token over cleartext is a token handed to the network. Loopback is
 * allowed because the local stack and the portal's own test harness live there, and a
 * square a developer scans on the bench never leaves the handset; everything else must be
 * TLS. The phone applies the same rule, so a QR this function accepts is one the wizard
 * will accept too.
 *
 * @param {unknown} value
 */
export function provisioningUrl(value) {
  if (typeof value !== "string") return false;
  if (value.length === 0 || value.length > URL_MAX || /\s/.test(value)) return false;
  let url;
  try {
    url = new URL(value);
  } catch {
    return false;
  }
  if (!url.hostname) return false;
  if (url.protocol === "https:") return true;
  return url.protocol === "http:" && ["127.0.0.1", "localhost", "[::1]"].includes(url.hostname);
}

/**
 * A nickname the server will accept: 1-60 characters, no control characters.
 *
 * @param {unknown} value
 * @returns {string|null}
 */
export function provisioningNickname(value) {
  if (typeof value !== "string") return null;
  const trimmed = value.trim();
  // eslint-disable-next-line no-control-regex
  if (trimmed.length < 1 || trimmed.length > NICKNAME_MAX || /[\u0000-\u001f\u007f]/.test(trimmed)) {
    return null;
  }
  return trimmed;
}

/**
 * The keys of the *outside* document — the Android Enterprise provisioning payload.
 *
 * The bundle above is not the QR. A square has to be a provisioning document the setup
 * wizard understands: which component becomes the Device Owner, where to download it, and
 * which signing certificate to check. Only then does the platform hand the DPC a Bundle
 * made of our five keys, under [PROVISION_KEYS.extras]. A square holding the five keys on
 * their own is a square no setup wizard will act on.
 */
export const PROVISIONING_KEYS = Object.freeze({
  component: "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME",
  download: "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION",
  checksum: "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM",
  leaveSystemApps: "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED",
});

/** The component `tools/verify-dpc-manifest.sh` refuses a release without. */
export const ADMIN_COMPONENT = "com.jeffers.phonediary/.admin.PhoneDiaryAdmin";

/**
 * The document that *is* the QR.
 *
 * `downloadUrl` and `signerChecksum` come from the release pipeline — the same two values
 * `tools/generate_device_owner_qr.py` computes from the signed APK — and the bundle is
 * nested under its own key because Android flattens that object into a PersistableBundle
 * before the DPC sees it. Returns null when any input is unusable, so the page can say why
 * rather than draw a square the wizard will ignore.
 *
 * The two boolean extras are written only when they are true: both default to false in the
 * platform's own `ProvisioningParams`, and each costs ~60 bytes of symbol — enough to push a
 * real document from version 18 to version 19, which is ~9% more modules for a phone camera
 * to resolve. A key that means the default is a key that buys nothing and makes the square
 * harder to scan.
 *
 * @param {{portalUrl: string, supabaseUrl: string, token: string, nickname: string,
 *   profile?: string, downloadUrl: string, signerChecksum: string,
 *   leaveAllSystemAppsEnabled?: boolean}} opts
 * @returns {string|null}
 */
export function zeroTouchPayload({
  portalUrl,
  supabaseUrl,
  token,
  nickname,
  profile = FULLY_MANAGED,
  downloadUrl,
  signerChecksum,
  leaveAllSystemAppsEnabled = false,
}) {
  const bundle = provisioningBundle({ portalUrl, supabaseUrl, token, nickname, profile });
  if (!bundle) return null;
  if (!dpcConfigured({ downloadUrl, signerChecksum })) return null;
  return JSON.stringify({
    [PROVISIONING_KEYS.component]: ADMIN_COMPONENT,
    [PROVISIONING_KEYS.download]: downloadUrl,
    [PROVISIONING_KEYS.checksum]: signerChecksum,
    ...(leaveAllSystemAppsEnabled ? { [PROVISIONING_KEYS.leaveSystemApps]: true } : {}),
    [PROVISION_KEYS.extras]: JSON.parse(bundle),
  });
}

/**
 * The document the QR encodes, as the phone parses it.
 *
 * Returns null when a field cannot be put in a square at all: the caller renders the
 * reason instead of a QR, because a symbol that scans into "that token is not valid" is
 * indistinguishable from a server fault on the phone.
 *
 * @param {{portalUrl: string, supabaseUrl: string, token: string, nickname: string,
 *   profile?: string}} opts
 * @returns {string|null}
 */
export function provisioningBundle({ portalUrl, supabaseUrl, token, nickname, profile = FULLY_MANAGED }) {
  const name = provisioningNickname(nickname);
  if (!isProvisioningToken(token) || !name) return null;
  if (!provisioningUrl(portalUrl) || !provisioningUrl(supabaseUrl)) return null;
  if (!PROFILES.includes(profile)) return null;
  return JSON.stringify({
    [PROVISION_KEYS.portal_url]: portalUrl,
    [PROVISION_KEYS.supabase_url]: supabaseUrl,
    [PROVISION_KEYS.token]: token,
    [PROVISION_KEYS.nickname]: name,
    [PROVISION_KEYS.profile]: profile,
  });
}

/**
 * Whether this deployment can draw a square at all.
 *
 * The two values only the release pipeline has: where a factory-reset phone downloads this
 * app, and the digest of the certificate that signed it. Checked with the same rules
 * [zeroTouchPayload] applies, so "configured" and "drawable" cannot disagree — the page
 * asks this before it issues a token, because a token nobody can scan is a redeemable
 * credential left in the database until it expires.
 *
 * @param {{downloadUrl?: string, signerChecksum?: string}} opts
 */
export function dpcConfigured({ downloadUrl, signerChecksum }) {
  return provisioningUrl(downloadUrl) && SIGNER_CHECKSUM.test(signerChecksum ?? "");
}

/**
 * The square, or "" when the payload cannot be one.
 *
 * A provisioning bundle is ~200-270 bytes: versions 10-12 of the encoder, which is why
 * `qr-svg.js` grew past the four it once had.
 *
 * @param {string|null} payload
 * @param {{label?: string}} [options]
 * @returns {string}
 */
export function provisioningQrSvg(payload, options = {}) {
  if (!payload) return "";
  try {
    return qrSvg(payload, {
      label:
        options.label ??
        "Zero-touch setup QR code: scan it during the new phone's setup wizard so it pairs itself.",
    });
  } catch (error) {
    // RangeError is "too long for this encoder"; anything else is a bug worth seeing.
    if (error instanceof RangeError) return "";
    throw error;
  }
}

/**
 * Complete catalog of Android `DevicePolicyManager.EXTRA_PROVISIONING_*` keys supported
 * by the exhaustive Zero-Touch / Device Owner QR generator on `/docs/provisioning`.
 */
export const EXHAUSTIVE_PROVISIONING_KEYS = Object.freeze({
  component: "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME",
  download: "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION",
  signatureChecksum: "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM",
  packageChecksum: "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM",
  minVersionCode: "android.app.extra.PROVISIONING_DEVICE_ADMIN_MINIMUM_VERSION_CODE",
  downloadCookieHeader: "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_COOKIE_HEADER",
  leaveAllSystemAppsEnabled: "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED",
  skipEncryption: "android.app.extra.PROVISIONING_SKIP_ENCRYPTION",
  skipEducationScreens: "android.app.extra.PROVISIONING_SKIP_EDUCATION_SCREENS",
  keepScreenOn: "android.app.extra.PROVISIONING_KEEP_SCREEN_ON",
  useMobileData: "android.app.extra.PROVISIONING_USE_MOBILE_DATA",
  allowOffline: "android.app.extra.PROVISIONING_ALLOW_OFFLINE",
  locale: "android.app.extra.PROVISIONING_LOCALE",
  timeZone: "android.app.extra.PROVISIONING_TIME_ZONE",
  localTime: "android.app.extra.PROVISIONING_LOCAL_TIME",
  wifiSsid: "android.app.extra.PROVISIONING_WIFI_SSID",
  wifiSecurityType: "android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE",
  wifiPassword: "android.app.extra.PROVISIONING_WIFI_PASSWORD",
  wifiHidden: "android.app.extra.PROVISIONING_WIFI_HIDDEN",
  wifiPacUrl: "android.app.extra.PROVISIONING_WIFI_PAC_URL",
  wifiProxyHost: "android.app.extra.PROVISIONING_WIFI_PROXY_HOST",
  wifiProxyPort: "android.app.extra.PROVISIONING_WIFI_PROXY_PORT",
  wifiProxyBypass: "android.app.extra.PROVISIONING_WIFI_PROXY_BYPASS",
  adminExtras: "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE",
});

export const WIFI_SECURITY_TYPES = Object.freeze(["", "NONE", "WPA", "WEP", "EAP"]);
const COMPONENT_RE = /^[a-zA-Z0-9_.]+\/[a-zA-Z0-9_.$]+$/;
const LOCALE_RE = /^[a-z]{2,3}(_[A-Z]{2})?$/;
const TIMEZONE_RE = /^[A-Za-z0-9_+\-/]{2,64}$/;

/**
 * Build a complete Android Device Owner provisioning JSON payload with all optional
 * `EXTRA_PROVISIONING_*` fields and Phone Diary `admin_extras_bundle` settings.
 * Default / empty keys are omitted to keep the QR symbol compact and scannable.
 *
 * @param {Record<string, any>} opts
 * @returns {{ok: true, payload: string, object: Record<string, any>, byteLength: number} | {ok: false, error: string}}
 */
export function buildExhaustiveZeroTouchPayload(opts = {}) {
  const component = String(opts.componentName || ADMIN_COMPONENT).trim();
  if (!COMPONENT_RE.test(component)) {
    return { ok: false, error: "Invalid device admin component name (expected package/.ClassName)." };
  }
  const downloadUrl = String(opts.downloadUrl || "").trim();
  if (!provisioningUrl(downloadUrl)) {
    return { ok: false, error: "APK download URL must be a valid HTTPS URL." };
  }
  const signatureChecksum = String(opts.signatureChecksum || "").trim();
  const packageChecksum = String(opts.packageChecksum || "").trim();
  if (!signatureChecksum && !packageChecksum) {
    return { ok: false, error: "Provide at least a signature checksum or package checksum (base64url SHA-256)." };
  }
  if (signatureChecksum && !SIGNER_CHECKSUM.test(signatureChecksum)) {
    return { ok: false, error: "Signature checksum must be an unpadded base64url SHA-256 digest." };
  }
  if (packageChecksum && !SIGNER_CHECKSUM.test(packageChecksum)) {
    return { ok: false, error: "Package checksum must be an unpadded base64url SHA-256 digest." };
  }

  /** @type {Record<string, any>} */
  const doc = {
    [EXHAUSTIVE_PROVISIONING_KEYS.component]: component,
    [EXHAUSTIVE_PROVISIONING_KEYS.download]: downloadUrl,
  };
  if (signatureChecksum) {
    doc[EXHAUSTIVE_PROVISIONING_KEYS.signatureChecksum] = signatureChecksum;
  }
  if (packageChecksum) {
    doc[EXHAUSTIVE_PROVISIONING_KEYS.packageChecksum] = packageChecksum;
  }

  const minVersionRaw = String(opts.minVersionCode ?? "").trim();
  if (minVersionRaw) {
    const minVc = Number(minVersionRaw);
    if (!Number.isInteger(minVc) || minVc < 1) {
      return { ok: false, error: "Minimum version code must be a positive integer." };
    }
    doc[EXHAUSTIVE_PROVISIONING_KEYS.minVersionCode] = minVc;
  }

  const cookieHeader = String(opts.downloadCookieHeader ?? "").trim();
  if (cookieHeader) {
    doc[EXHAUSTIVE_PROVISIONING_KEYS.downloadCookieHeader] = cookieHeader;
  }

  if (opts.leaveAllSystemAppsEnabled) doc[EXHAUSTIVE_PROVISIONING_KEYS.leaveAllSystemAppsEnabled] = true;
  if (opts.skipEncryption) doc[EXHAUSTIVE_PROVISIONING_KEYS.skipEncryption] = true;
  if (opts.skipEducationScreens) doc[EXHAUSTIVE_PROVISIONING_KEYS.skipEducationScreens] = true;
  if (opts.keepScreenOn) doc[EXHAUSTIVE_PROVISIONING_KEYS.keepScreenOn] = true;
  if (opts.useMobileData) doc[EXHAUSTIVE_PROVISIONING_KEYS.useMobileData] = true;
  if (opts.allowOffline) doc[EXHAUSTIVE_PROVISIONING_KEYS.allowOffline] = true;

  const locale = String(opts.locale ?? "").trim();
  if (locale) {
    if (!LOCALE_RE.test(locale)) {
      return { ok: false, error: "Locale must look like en_US or es_ES." };
    }
    doc[EXHAUSTIVE_PROVISIONING_KEYS.locale] = locale;
  }

  const timeZone = String(opts.timeZone ?? "").trim();
  if (timeZone) {
    if (!TIMEZONE_RE.test(timeZone)) {
      return { ok: false, error: "Time zone must be a valid IANA name such as America/Los_Angeles." };
    }
    doc[EXHAUSTIVE_PROVISIONING_KEYS.timeZone] = timeZone;
  }

  const localTimeRaw = String(opts.localTime ?? "").trim();
  if (localTimeRaw) {
    const ms = Number(localTimeRaw);
    if (!Number.isInteger(ms) || ms <= 0) {
      return { ok: false, error: "Local time must be a positive Unix epoch millisecond integer." };
    }
    doc[EXHAUSTIVE_PROVISIONING_KEYS.localTime] = ms;
  }

  const wifiSsid = String(opts.wifiSsid ?? "");
  if (wifiSsid.length > 0) {
    doc[EXHAUSTIVE_PROVISIONING_KEYS.wifiSsid] = wifiSsid;
    const sec = String(opts.wifiSecurityType ?? "").trim().toUpperCase();
    if (sec && !WIFI_SECURITY_TYPES.includes(sec)) {
      return { ok: false, error: "Unsupported Wi-Fi security type." };
    }
    if (sec) doc[EXHAUSTIVE_PROVISIONING_KEYS.wifiSecurityType] = sec;
    const wifiPassword = String(opts.wifiPassword ?? "");
    if (wifiPassword) doc[EXHAUSTIVE_PROVISIONING_KEYS.wifiPassword] = wifiPassword;
    if (opts.wifiHidden) doc[EXHAUSTIVE_PROVISIONING_KEYS.wifiHidden] = true;
    const pacUrl = String(opts.wifiPacUrl ?? "").trim();
    if (pacUrl) {
      if (!provisioningUrl(pacUrl)) {
        return { ok: false, error: "Wi-Fi PAC URL must be a valid HTTPS URL." };
      }
      doc[EXHAUSTIVE_PROVISIONING_KEYS.wifiPacUrl] = pacUrl;
    }
    const proxyHost = String(opts.wifiProxyHost ?? "").trim();
    if (proxyHost) {
      doc[EXHAUSTIVE_PROVISIONING_KEYS.wifiProxyHost] = proxyHost;
      const portRaw = String(opts.wifiProxyPort ?? "").trim();
      if (portRaw) {
        const port = Number(portRaw);
        if (!Number.isInteger(port) || port < 1 || port > 65535) {
          return { ok: false, error: "Wi-Fi proxy port must be between 1 and 65535." };
        }
        doc[EXHAUSTIVE_PROVISIONING_KEYS.wifiProxyPort] = port;
      }
      const bypass = String(opts.wifiProxyBypass ?? "").trim();
      if (bypass) doc[EXHAUSTIVE_PROVISIONING_KEYS.wifiProxyBypass] = bypass;
    }
  }

  /** @type {Record<string, any>} */
  const extras = {};
  const customExtrasRaw = String(opts.customExtrasJson ?? "").trim();
  if (customExtrasRaw) {
    let parsed;
    try {
      parsed = JSON.parse(customExtrasRaw);
    } catch {
      return { ok: false, error: "Custom extras must be valid JSON." };
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return { ok: false, error: "Custom extras must be a JSON object." };
    }
    for (const [k, v] of Object.entries(parsed)) {
      if (typeof v === "string" || typeof v === "number" || typeof v === "boolean") {
        extras[k] = v;
      }
    }
  }

  const portalUrl = String(opts.portalUrl ?? "").trim();
  const supabaseUrl = String(opts.supabaseUrl ?? "").trim();
  const token = String(opts.token ?? "").trim();
  const nickname = String(opts.nickname ?? "").trim();
  const profile = String(opts.profile || FULLY_MANAGED).trim();

  if (portalUrl) {
    if (!provisioningUrl(portalUrl)) return { ok: false, error: "Portal URL must be a valid HTTPS URL." };
    extras[PROVISION_KEYS.portal_url] = portalUrl;
  }
  if (supabaseUrl) {
    if (!provisioningUrl(supabaseUrl)) return { ok: false, error: "Supabase URL must be a valid HTTPS URL." };
    extras[PROVISION_KEYS.supabase_url] = supabaseUrl;
  }
  if (token) {
    if (!isProvisioningToken(token)) {
      return { ok: false, error: "Provisioning token must be 43 url-safe characters." };
    }
    if (!portalUrl || !supabaseUrl || !nickname) {
      return {
        ok: false,
        error: "Portal URL, Supabase URL, and device nickname are all required when embedding a provisioning token.",
      };
    }
    extras[PROVISION_KEYS.token] = token;
  }
  if (nickname) {
    const cleanNick = provisioningNickname(nickname);
    if (!cleanNick) return { ok: false, error: "Device nickname must be 1 to 60 printable characters." };
    extras[PROVISION_KEYS.nickname] = cleanNick;
  }
  if (Object.keys(extras).length > 0) {
    if (!PROFILES.includes(profile)) {
      return { ok: false, error: "Unsupported Phone Diary provisioning profile." };
    }
    extras[PROVISION_KEYS.profile] = profile;
    doc[EXHAUSTIVE_PROVISIONING_KEYS.adminExtras] = extras;
  }

  const payload = JSON.stringify(doc);
  const byteLength = Buffer.byteLength(payload, "utf8");
  return { ok: true, payload, object: doc, byteLength };
}
