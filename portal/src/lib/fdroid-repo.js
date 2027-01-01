// @ts-check
// F-Droid repository metadata lookup for Device Owner QR provisioning.
//
// Fetches `index-v2.json` (with `index-v1.json` fallback) from a user-configured F-Droid
// repository (defaulting to `https://fdroid.freyajeffers.rocks/repo`), extracts the latest
// APK's download URL, version code/name, package SHA-256, and signing certificate SHA-256,
// and encodes digests as unpadded base64url as Android's setup wizard requires.

import { lookup as dnsLookup } from "node:dns/promises";
import { isIP } from "node:net";

export const DEFAULT_FDROID_REPO_URL = "https://fdroid.freyajeffers.rocks/repo";
export const DEFAULT_FDROID_PACKAGE = "com.jeffers.phonediary";

const HEX_SHA256 = /^[0-9a-f]{64}$/i;
const PACKAGE_NAME_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$/;
export const MAX_INDEX_BYTES = 10 * 1024 * 1024; // 10 MiB safety cap
const MAX_REDIRECTS = 3;

/**
 * Convert a 64-character hex SHA-256 digest to unpadded base64url (Android QR format).
 *
 * @param {string} hex
 * @returns {string}
 */
export function hexToBase64Url(hex) {
  if (typeof hex !== "string" || !HEX_SHA256.test(hex.trim())) return "";
  const buf = Buffer.from(hex.trim(), "hex");
  return buf.toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

/**
 * Return true if an IPv4 or IPv6 address literal is loopback, private, link-local,
 * CGNAT, multicast, or unspecified.
 *
 * @param {string} rawIp
 * @returns {boolean}
 */
export function isPrivateIp(rawIp) {
  const ip = String(rawIp || "").trim().toLowerCase().replace(/^\[|\]$/g, "");
  if (!ip) return true;

  // Handle IPv4-mapped IPv6 addresses (e.g. ::ffff:127.0.0.1 or ::ffff:7f00:1)
  if (ip.startsWith("::ffff:")) {
    const rest = ip.slice(7);
    if (rest.includes(".")) return isPrivateIp(rest);
    const hexParts = rest.split(":");
    if (hexParts.length === 2) {
      const hi = Number.parseInt(hexParts[0], 16);
      const lo = Number.parseInt(hexParts[1], 16);
      if (Number.isFinite(hi) && Number.isFinite(lo)) {
        return isPrivateIp(`${(hi >> 8) & 255}.${hi & 255}.${(lo >> 8) & 255}.${lo & 255}`);
      }
    }
    return true;
  }

  const ver = isIP(ip);
  if (ver === 4) {
    const parts = ip.split(".").map((n) => Number(n));
    if (parts.length !== 4 || parts.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) {
      return true;
    }
    const [a, b] = parts;
    if (a === 0 || a === 10 || a === 127) return true;
    if (a === 169 && b === 254) return true;
    if (a === 172 && b >= 16 && b <= 31) return true;
    if (a === 192 && b === 168) return true;
    if (a === 100 && b >= 64 && b <= 127) return true;
    if (a >= 224) return true; // multicast & reserved
    return false;
  }

  if (ver === 6) {
    if (ip === "::" || ip === "::1") return true;
    if (ip.startsWith("fc") || ip.startsWith("fd")) return true; // ULA
    if (ip.startsWith("fe8") || ip.startsWith("fe9") || ip.startsWith("fea") || ip.startsWith("feb")) {
      return true; // link-local
    }
    if (ip.startsWith("ff")) return true; // multicast
    return false;
  }

  return false;
}

/**
 * Reject private, loopback, link-local, or non-HTTPS URLs to prevent SSRF when parents
 * enter a custom F-Droid repository URL.
 *
 * @param {unknown} rawUrl
 * @param {{allowLoopback?: boolean}} [opts]
 * @returns {string|null} normalized repo base URL without trailing slash, or null
 */
export function validateFdroidRepoUrl(rawUrl, { allowLoopback = false } = {}) {
  if (typeof rawUrl !== "string") return null;
  const trimmed = rawUrl.trim();
  if (!trimmed || trimmed.length > 300 || /\s/.test(trimmed)) return null;
  let url;
  try {
    url = new URL(trimmed);
  } catch {
    return null;
  }
  if (url.username || url.password) return null;
  const host = url.hostname.toLowerCase();
  const bareHost = host.replace(/^\[|\]$/g, "");
  const isLoopback = bareHost === "localhost" || bareHost === "127.0.0.1" || bareHost === "::1";
  if (isLoopback) {
    if (!allowLoopback) return null;
    if (url.protocol !== "http:" && url.protocol !== "https:") return null;
  } else {
    if (url.protocol !== "https:") return null;
    if (
      (isIP(bareHost) !== 0 && isPrivateIp(bareHost)) ||
      bareHost.endsWith(".local") ||
      bareHost.endsWith(".internal")
    ) {
      return null;
    }
  }
  const cleanPath = url.pathname.replace(/\/+$/g, "");
  return `${url.origin}${cleanPath}`;
}

/**
 * Resolve DNS for a validated URL's hostname and confirm every returned address is public.
 *
 * @param {string} urlStr
 * @param {{allowLoopback?: boolean, lookupImpl?: ((hostname: string, opts: {all: true}) => Promise<Array<{address: string}>>) | null}} [opts]
 * @returns {Promise<boolean>}
 */
async function assertPublicHost(urlStr, { allowLoopback = false, lookupImpl = null } = {}) {
  let url;
  try {
    url = new URL(urlStr);
  } catch {
    return false;
  }
  const bareHost = url.hostname.toLowerCase().replace(/^\[|\]$/g, "");
  const isLoopback = bareHost === "localhost" || bareHost === "127.0.0.1" || bareHost === "::1";
  if (isLoopback) return allowLoopback;
  if (isIP(bareHost) !== 0) return !isPrivateIp(bareHost);
  if (!lookupImpl) return true;
  try {
    const records = await lookupImpl(bareHost, { all: true });
    if (!Array.isArray(records) || records.length === 0) return false;
    return records.every((rec) => typeof rec?.address === "string" && !isPrivateIp(rec.address));
  } catch {
    return false;
  }
}

/**
 * Fetch JSON from an F-Droid URL with manual redirect validation, DNS SSRF checks,
 * and streaming body size enforcement.
 *
 * @param {string} initialUrl
 * @param {{
 *   fetchImpl?: typeof fetch,
 *   lookupImpl?: ((hostname: string, opts: {all: true}) => Promise<Array<{address: string}>>) | null,
 *   timeoutMs?: number,
 *   allowLoopback?: boolean,
 *   maxBytes?: number,
 * }} [opts]
 * @returns {Promise<{ok: true, data: any} | {ok: false, status: number}>}
 */
export async function fetchFdroidJson(
  initialUrl,
  {
    fetchImpl = fetch,
    lookupImpl = undefined,
    timeoutMs = 6000,
    allowLoopback = false,
    maxBytes = MAX_INDEX_BYTES,
  } = {},
) {
  const effectiveLookup = lookupImpl !== undefined ? lookupImpl : fetchImpl === fetch ? dnsLookup : null;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    let currentUrl = initialUrl;
    for (let hop = 0; hop <= MAX_REDIRECTS; hop++) {
      if (!validateFdroidRepoUrl(currentUrl, { allowLoopback })) {
        return { ok: false, status: 403 };
      }
      if (!(await assertPublicHost(currentUrl, { allowLoopback, lookupImpl: effectiveLookup }))) {
        return { ok: false, status: 403 };
      }

      const res = await fetchImpl(currentUrl, {
        headers: { accept: "application/json" },
        redirect: "manual",
        signal: controller.signal,
      });

      if (res.status >= 300 && res.status < 400) {
        const location = res.headers?.get?.("location");
        await res.body?.cancel?.().catch(() => {});
        if (!location || hop === MAX_REDIRECTS) {
          return { ok: false, status: res.status };
        }
        try {
          currentUrl = new URL(location, currentUrl).toString();
        } catch {
          return { ok: false, status: 403 };
        }
        continue;
      }

      if (!res.ok) return { ok: false, status: res.status };

      const contentLengthHeader = res.headers?.get?.("content-length");
      if (contentLengthHeader) {
        const declared = Number(contentLengthHeader);
        if (Number.isFinite(declared) && declared > maxBytes) {
          await res.body?.cancel?.().catch(() => {});
          return { ok: false, status: 413 };
        }
      }

      if (res.body && typeof res.body.getReader === "function") {
        const reader = res.body.getReader();
        /** @type {Uint8Array[]} */
        const chunks = [];
        let totalBytes = 0;
        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          if (value) {
            totalBytes += value.byteLength;
            if (totalBytes > maxBytes) {
              await reader.cancel().catch(() => {});
              return { ok: false, status: 413 };
            }
            chunks.push(value);
          }
        }
        const text = Buffer.concat(chunks).toString("utf8");
        return { ok: true, data: JSON.parse(text) };
      }

      if (typeof res.text === "function") {
        const text = await res.text();
        if (Buffer.byteLength(text, "utf8") > maxBytes) {
          return { ok: false, status: 413 };
        }
        return { ok: true, data: JSON.parse(text) };
      }

      if (typeof res.json === "function") {
        return { ok: true, data: await res.json() };
      }

      return { ok: false, status: 0 };
    }
    return { ok: false, status: 0 };
  } catch {
    return { ok: false, status: 0 };
  } finally {
    clearTimeout(timer);
  }
}

/**
 * Validate an Android package name.
 *
 * @param {unknown} pkg
 * @returns {string|null}
 */
export function validatePackageName(pkg) {
  if (typeof pkg !== "string") return null;
  const trimmed = pkg.trim();
  return PACKAGE_NAME_RE.test(trimmed) ? trimmed : null;
}

/**
 * Resolve an APK file name from an F-Droid index against the repository base URL.
 *
 * @param {string} repoBaseUrl
 * @param {string} filePath
 * @returns {string}
 */
function resolveApkUrl(repoBaseUrl, filePath) {
  const cleanFile = String(filePath || "").replace(/^\/+/, "");
  return `${repoBaseUrl.replace(/\/+$/, "")}/${cleanFile}`;
}

/**
 * Parse an F-Droid `index-v2.json` object and extract the latest release for `packageName`.
 *
 * @param {any} indexJson
 * @param {string} repoBaseUrl
 * @param {string} [packageName]
 * @returns {{
 *   packageName: string,
 *   versionName: string,
 *   versionCode: number,
 *   downloadUrl: string,
 *   packageSha256Hex: string,
 *   packageChecksum: string,
 *   signerSha256Hex: string,
 *   signerChecksum: string,
 *   size: number|null,
 *   indexFormat: "v2"
 * } | null}
 */
export function parseFdroidIndexV2(indexJson, repoBaseUrl, packageName = DEFAULT_FDROID_PACKAGE) {
  const pkg = indexJson?.packages?.[packageName];
  const versions = pkg?.versions;
  if (!versions || typeof versions !== "object") return null;

  let best = null;
  for (const entry of Object.values(versions)) {
    const vc = Number(entry?.manifest?.versionCode);
    const fileName = entry?.file?.name;
    const fileSha = entry?.file?.sha256;
    if (!Number.isFinite(vc) || !fileName || !fileSha) continue;
    if (!best || vc > best.versionCode) {
      const signerList = entry?.manifest?.signer?.sha256;
      const signerHex = Array.isArray(signerList) && typeof signerList[0] === "string" ? signerList[0] : "";
      best = {
        packageName,
        versionName: String(entry?.manifest?.versionName ?? ""),
        versionCode: Math.trunc(vc),
        downloadUrl: resolveApkUrl(repoBaseUrl, fileName),
        packageSha256Hex: String(fileSha).toLowerCase(),
        packageChecksum: hexToBase64Url(String(fileSha)),
        signerSha256Hex: signerHex.toLowerCase(),
        signerChecksum: hexToBase64Url(signerHex),
        size: Number.isFinite(Number(entry?.file?.size)) ? Number(entry.file.size) : null,
        indexFormat: /** @type {const} */ ("v2"),
      };
    }
  }
  return best;
}

/**
 * Parse an F-Droid `index-v1.json` object and extract the latest release for `packageName`.
 *
 * @param {any} indexJson
 * @param {string} repoBaseUrl
 * @param {string} [packageName]
 * @returns {{
 *   packageName: string,
 *   versionName: string,
 *   versionCode: number,
 *   downloadUrl: string,
 *   packageSha256Hex: string,
 *   packageChecksum: string,
 *   signerSha256Hex: string,
 *   signerChecksum: string,
 *   size: number|null,
 *   indexFormat: "v1"
 * } | null}
 */
export function parseFdroidIndexV1(indexJson, repoBaseUrl, packageName = DEFAULT_FDROID_PACKAGE) {
  const entries = indexJson?.packages?.[packageName];
  if (!Array.isArray(entries) || entries.length === 0) return null;

  let best = null;
  for (const entry of entries) {
    const vc = Number(entry?.versionCode);
    const apkName = entry?.apkName;
    const hash = entry?.hash;
    if (!Number.isFinite(vc) || !apkName || !hash) continue;
    if (!best || vc > best.versionCode) {
      const signerHex = typeof entry?.signer === "string" ? entry.signer : "";
      best = {
        packageName,
        versionName: String(entry?.versionName ?? ""),
        versionCode: Math.trunc(vc),
        downloadUrl: resolveApkUrl(repoBaseUrl, apkName),
        packageSha256Hex: String(hash).toLowerCase(),
        packageChecksum: hexToBase64Url(String(hash)),
        signerSha256Hex: signerHex.toLowerCase(),
        signerChecksum: hexToBase64Url(signerHex),
        size: Number.isFinite(Number(entry?.size)) ? Number(entry.size) : null,
        indexFormat: /** @type {const} */ ("v1"),
      };
    }
  }
  return best;
}

/**
 * Fetch and parse the latest APK metadata for `packageName` from an F-Droid repository.
 *
 * @param {{
 *   repoUrl?: string,
 *   packageName?: string,
 *   fetchImpl?: typeof fetch,
 *   lookupImpl?: ((hostname: string, opts: {all: true}) => Promise<Array<{address: string}>>) | null,
 *   timeoutMs?: number,
 *   allowLoopback?: boolean,
 *   maxBytes?: number,
 * }} [options]
 * @returns {Promise<{ok: true, repoUrl: string, apk: NonNullable<ReturnType<typeof parseFdroidIndexV2> | ReturnType<typeof parseFdroidIndexV1>>} | {ok: false, error: string}>}
 */
export async function fetchLatestFdroidApk({
  repoUrl = DEFAULT_FDROID_REPO_URL,
  packageName = DEFAULT_FDROID_PACKAGE,
  fetchImpl = fetch,
  lookupImpl = undefined,
  timeoutMs = 6000,
  allowLoopback = false,
  maxBytes = MAX_INDEX_BYTES,
} = {}) {
  const cleanRepo = validateFdroidRepoUrl(repoUrl, { allowLoopback });
  if (!cleanRepo) {
    return { ok: false, error: "Invalid F-Droid repository URL. Use an HTTPS repository URL." };
  }
  const cleanPkg = validatePackageName(packageName);
  if (!cleanPkg) {
    return { ok: false, error: "Invalid Android package name." };
  }

  const fetchOpts = { fetchImpl, lookupImpl, timeoutMs, allowLoopback, maxBytes };

  const v2 = await fetchFdroidJson(`${cleanRepo}/index-v2.json`, fetchOpts);
  if (v2.ok) {
    const apk = parseFdroidIndexV2(v2.data, cleanRepo, cleanPkg);
    if (apk) return { ok: true, repoUrl: cleanRepo, apk };
    return { ok: false, error: `Package ${cleanPkg} was not found in index-v2.json.` };
  }
  if (v2.status === 413) {
    return { ok: false, error: "F-Droid repository index exceeded the maximum allowed size." };
  }
  if (v2.status === 403) {
    return { ok: false, error: "F-Droid repository URL resolved or redirected to a disallowed host." };
  }

  const v1 = await fetchFdroidJson(`${cleanRepo}/index-v1.json`, fetchOpts);
  if (v1.ok) {
    const apk = parseFdroidIndexV1(v1.data, cleanRepo, cleanPkg);
    if (apk) return { ok: true, repoUrl: cleanRepo, apk };
    return { ok: false, error: `Package ${cleanPkg} was not found in index-v1.json.` };
  }
  if (v1.status === 413) {
    return { ok: false, error: "F-Droid repository index exceeded the maximum allowed size." };
  }
  if (v1.status === 403) {
    return { ok: false, error: "F-Droid repository URL resolved or redirected to a disallowed host." };
  }

  return {
    ok: false,
    error: `Could not reach ${cleanRepo}/index-v2.json or index-v1.json.`,
  };
}
