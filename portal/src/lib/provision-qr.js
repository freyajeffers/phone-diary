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

/**
 * The profiles a square may name. Both are in `provisioning_tokens.profile` and both are
 * parsed by the phone; the portal only *issues* fully managed ones today, but a bundle for
 * the other is a valid bundle and refusing to draw it would be a rule the phone does not
 * have.
 */
export const PROFILES = Object.freeze([FULLY_MANAGED, "managed_profile"]);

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
