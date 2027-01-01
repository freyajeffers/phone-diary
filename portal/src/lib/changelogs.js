// @ts-check
// GitHub and F-Droid changelog fetchers & parsers for the Portal `/docs/changelogs` page.
// Uses a short in-memory TTL cache (5 minutes) so public page loads stay fast and avoid
// hitting upstream API rate limits.

import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import {
  DEFAULT_FDROID_PACKAGE,
  DEFAULT_FDROID_REPO_URL,
  fetchFdroidJson,
  validateFdroidRepoUrl,
  validatePackageName,
} from "./fdroid-repo.js";

export const DEFAULT_GITHUB_REPO = "freyajeffers/phone-diary";
export const GITHUB_RELEASES_URL = `https://github.com/${DEFAULT_GITHUB_REPO}/releases`;
const CACHE_TTL_MS = 5 * 60 * 1000;
const MAX_ENTRIES = 15;
export const MAX_CACHE_ENTRIES = 24;
export const MAX_CACHE_BYTES = 1024 * 1024; // 1 MiB total cache budget

/** @type {Map<string, {at: number, bytes: number, value: any}>} */
const cache = new Map();
let cacheBytes = 0;

/** @param {number} now */
function evictExpired(now) {
  for (const [k, entry] of cache) {
    if (now - entry.at > CACHE_TTL_MS) {
      cacheBytes -= entry.bytes;
      cache.delete(k);
    }
  }
  if (cacheBytes < 0) cacheBytes = 0;
}

/** @param {string} key */
function getCached(key) {
  const now = Date.now();
  const hit = cache.get(key);
  if (!hit) return null;
  if (now - hit.at > CACHE_TTL_MS) {
    cacheBytes -= hit.bytes;
    cache.delete(key);
    if (cacheBytes < 0) cacheBytes = 0;
    return null;
  }
  // Refresh LRU order
  cache.delete(key);
  cache.set(key, hit);
  return hit.value;
}

/** @param {string} key @param {any} value */
function setCached(key, value) {
  const now = Date.now();
  evictExpired(now);
  const existing = cache.get(key);
  if (existing) {
    cacheBytes -= existing.bytes;
    cache.delete(key);
  }
  let bytes = 0;
  try {
    bytes = Buffer.byteLength(JSON.stringify(value), "utf8");
  } catch {
    return;
  }
  if (bytes > MAX_CACHE_BYTES) return;
  while (cache.size >= MAX_CACHE_ENTRIES || (cacheBytes + bytes > MAX_CACHE_BYTES && cache.size > 0)) {
    const oldestKey = cache.keys().next().value;
    if (oldestKey === undefined) break;
    const oldest = cache.get(oldestKey);
    cache.delete(oldestKey);
    if (oldest) cacheBytes -= oldest.bytes;
  }
  if (cacheBytes < 0) cacheBytes = 0;
  cache.set(key, { at: now, bytes, value });
  cacheBytes += bytes;
}

/** Clear in-memory cache (for tests). */
export function clearChangelogCache() {
  cache.clear();
  cacheBytes = 0;
}

/** Return current cache entry count (for tests). */
export function changelogCacheSize() {
  evictExpired(Date.now());
  return cache.size;
}

/**
 * Pick the best localized string from an F-Droid `index-v2.json` `whatsNew` map.
 *
 * @param {any} whatsNew
 * @param {string} [locale]
 * @returns {string}
 */
export function pickLocalizedWhatsNew(whatsNew, locale = "en-US") {
  if (!whatsNew) return "";
  if (typeof whatsNew === "string") return whatsNew.trim();
  if (typeof whatsNew !== "object" || Array.isArray(whatsNew)) return "";
  const candidates = [locale, locale.split("-")[0], "en-US", "en", ...Object.keys(whatsNew)];
  for (const key of candidates) {
    if (key && typeof whatsNew[key] === "string" && whatsNew[key].trim()) {
      return whatsNew[key].trim();
    }
  }
  return "";
}

/**
 * Parse all version changelogs for `packageName` from an F-Droid `index-v2.json` payload.
 *
 * @param {any} indexJson
 * @param {string} repoBaseUrl
 * @param {string} [packageName]
 * @param {{limit?: number, locale?: string}} [opts]
 * @returns {Array<{
 *   versionName: string,
 *   versionCode: number,
 *   addedAt: string,
 *   whatsNew: string,
 *   downloadUrl: string,
 *   sha256: string,
 * }>}
 */
export function parseFdroidChangelogsV2(
  indexJson,
  repoBaseUrl,
  packageName = DEFAULT_FDROID_PACKAGE,
  { limit = MAX_ENTRIES, locale = "en-US" } = {},
) {
  const versions = indexJson?.packages?.[packageName]?.versions;
  if (!versions || typeof versions !== "object") return [];
  const base = repoBaseUrl.replace(/\/+$/, "");

  /** @type {Array<{versionName: string, versionCode: number, addedAt: string, whatsNew: string, downloadUrl: string, sha256: string}>} */
  const items = [];
  for (const entry of Object.values(versions)) {
    const vc = Number(entry?.manifest?.versionCode);
    const fileName = entry?.file?.name;
    if (!Number.isFinite(vc) || !fileName) continue;
    const addedMs = Number(entry?.added);
    const addedAt = Number.isFinite(addedMs) && addedMs > 0 ? new Date(addedMs).toISOString().slice(0, 10) : "";
    items.push({
      versionName: String(entry?.manifest?.versionName ?? ""),
      versionCode: Math.trunc(vc),
      addedAt,
      whatsNew: pickLocalizedWhatsNew(entry?.whatsNew, locale),
      downloadUrl: `${base}/${String(fileName).replace(/^\/+/, "")}`,
      sha256: String(entry?.file?.sha256 ?? "").toLowerCase(),
    });
  }

  items.sort((a, b) => b.versionCode - a.versionCode);
  return items.slice(0, limit);
}

/**
 * Parse Keep-a-Changelog style `CHANGELOG.md` headings (`## [x.y.z] - YYYY-MM-DD` or `## vX.Y.Z`)
 * as a local fallback when the GitHub Releases API is unreachable or private.
 *
 * @param {string} markdown
 * @param {number} [limit]
 * @returns {Array<{tag: string, name: string, publishedAt: string, url: string, body: string}>}
 */
export function parseLocalChangelogMarkdown(markdown, limit = MAX_ENTRIES) {
  if (typeof markdown !== "string" || !markdown.trim()) return [];
  const lines = markdown.split(/\r?\n/);
  /** @type {Array<{tag: string, name: string, publishedAt: string, url: string, bodyLines: string[]}>} */
  const sections = [];
  let current = null;

  for (const line of lines) {
    const m = /^##\s+\[?([^\]\s]+)\]?(?:\s*[-–—]\s*([0-9]{4}-[0-9]{2}-[0-9]{2}))?/.exec(line);
    if (m) {
      if (current) sections.push(current);
      if (sections.length >= limit) break;
      const rawTag = m[1];
      const tag = rawTag.startsWith("v") || rawTag.toLowerCase() === "unreleased" ? rawTag : `v${rawTag}`;
      current = {
        tag,
        name: rawTag,
        publishedAt: m[2] ?? "",
        url: rawTag.toLowerCase() === "unreleased" ? GITHUB_RELEASES_URL : `${GITHUB_RELEASES_URL}/tag/${encodeURIComponent(tag)}`,
        bodyLines: [],
      };
      continue;
    }
    if (current && current.bodyLines.length < 40) {
      current.bodyLines.push(line);
    }
  }
  if (current && sections.length < limit) sections.push(current);

  return sections.map((s) => ({
    tag: s.tag,
    name: s.name,
    publishedAt: s.publishedAt,
    url: s.url,
    body: s.bodyLines.join("\n").trim(),
  }));
}

/**
 * Fetch GitHub Releases for `repo`, falling back to local `CHANGELOG.md` if unavailable.
 *
 * @param {{
 *   repo?: string,
 *   fetchImpl?: typeof fetch,
 *   token?: string,
 *   limit?: number,
 *   timeoutMs?: number,
 *   changelogPath?: string,
 * }} [opts]
 * @returns {Promise<{source: "github-api"|"local-changelog"|"none", entries: Array<{tag: string, name: string, publishedAt: string, url: string, body: string}>, error: string}>}
 */
export async function fetchGithubChangelogs({
  repo = DEFAULT_GITHUB_REPO,
  fetchImpl = fetch,
  token = process.env.GITHUB_TOKEN || "",
  limit = MAX_ENTRIES,
  timeoutMs = 5000,
  changelogPath = resolve(process.cwd(), "..", "CHANGELOG.md"),
} = {}) {
  const cacheKey = `gh:${repo}:${limit}`;
  const cached = getCached(cacheKey);
  if (cached) return cached;

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    /** @type {Record<string, string>} */
    const headers = {
      accept: "application/vnd.github+json",
      "user-agent": "phone-diary-portal",
    };
    if (token) headers.authorization = `Bearer ${token}`;

    const res = await fetchImpl(`https://api.github.com/repos/${repo}/releases?per_page=${limit}`, {
      headers,
      signal: controller.signal,
    });
    if (res.ok) {
      const json = await res.json();
      if (Array.isArray(json) && json.length > 0) {
        const entries = json.slice(0, limit).map((/** @type {any} */ rel) => ({
          tag: String(rel.tag_name ?? ""),
          name: String(rel.name || rel.tag_name || ""),
          publishedAt: typeof rel.published_at === "string" ? rel.published_at.slice(0, 10) : "",
          url: typeof rel.html_url === "string" ? rel.html_url : GITHUB_RELEASES_URL,
          body: String(rel.body ?? "").trim(),
        }));
        const out = { source: /** @type {const} */ ("github-api"), entries, error: "" };
        setCached(cacheKey, out);
        return out;
      }
    }
  } catch {
    // Fall through to local CHANGELOG.md fallback.
  } finally {
    clearTimeout(timer);
  }

  try {
    const md = readFileSync(changelogPath, "utf8");
    const entries = parseLocalChangelogMarkdown(md, limit);
    if (entries.length > 0) {
      const out = { source: /** @type {const} */ ("local-changelog"), entries, error: "" };
      setCached(cacheKey, out);
      return out;
    }
  } catch {
    // No local CHANGELOG.md available in this runtime.
  }

  return {
    source: "none",
    entries: [],
    error: "GitHub releases could not be loaded right now.",
  };
}

/**
 * Fetch F-Droid release changelogs from `index-v2.json`.
 *
 * @param {{
 *   repoUrl?: string,
 *   packageName?: string,
 *   fetchImpl?: typeof fetch,
 *   limit?: number,
 *   locale?: string,
 *   timeoutMs?: number,
 *   allowLoopback?: boolean,
 * }} [opts]
 * @returns {Promise<{ok: true, repoUrl: string, entries: ReturnType<typeof parseFdroidChangelogsV2>} | {ok: false, repoUrl: string, entries: [], error: string}>}
 */
export async function fetchFdroidChangelogs({
  repoUrl = DEFAULT_FDROID_REPO_URL,
  packageName = DEFAULT_FDROID_PACKAGE,
  fetchImpl = fetch,
  limit = MAX_ENTRIES,
  locale = "en-US",
  timeoutMs = 5000,
  allowLoopback = false,
} = {}) {
  const cleanRepo = validateFdroidRepoUrl(repoUrl, { allowLoopback });
  const cleanPkg = validatePackageName(packageName);
  if (!cleanRepo || !cleanPkg) {
    return {
      ok: false,
      repoUrl: DEFAULT_FDROID_REPO_URL,
      entries: [],
      error: "Invalid F-Droid repository URL or package name.",
    };
  }

  const cacheKey = `fdroid:${cleanRepo}:${cleanPkg}:${locale}:${limit}`;
  const cached = getCached(cacheKey);
  if (cached) return cached;

  const res = await fetchFdroidJson(`${cleanRepo}/index-v2.json`, {
    fetchImpl,
    timeoutMs,
    allowLoopback,
  });
  if (!res.ok) {
    const error =
      res.status === 413
        ? "F-Droid repository index exceeded the maximum allowed size."
        : res.status === 403
          ? "F-Droid repository URL resolved or redirected to a disallowed host."
          : res.status > 0
            ? `F-Droid index returned HTTP ${res.status}.`
            : "F-Droid repository index could not be reached right now.";
    return { ok: false, repoUrl: cleanRepo, entries: [], error };
  }
  const entries = parseFdroidChangelogsV2(res.data, cleanRepo, cleanPkg, { limit, locale });
  const out = { ok: /** @type {const} */ (true), repoUrl: cleanRepo, entries };
  setCached(cacheKey, out);
  return out;
}
