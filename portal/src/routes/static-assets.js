// @ts-check
// The stylesheet, icons, manifest and the two vendored scripts.

import { PORTAL_AUTH_JS, PORTAL_COSIGN_JS, PORTAL_COUNTDOWN_JS, PORTAL_REFRESH_JS } from "../assets.js";
import { DANGER_CONFIRM_JS } from "../assets/danger-confirm.js";
import { SESSION_CONFIRM_JS } from "../assets/session-confirm.js";
import { SNAPSHOT_MODAL_JS } from "../assets/snapshot-modal.js";
import { PORTAL_CONTROLS_JS } from "../assets/portal-controls.js";
import { CSS } from "../views.js";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";

// Read once: the browser needs a client to run WebAuthn, and serving it from our
// own origin keeps a page about a child's activity free of third-party scripts.
export const SUPABASE_UMD = readFileSync(
  new URL("../../node_modules/@supabase/supabase-js/dist/umd/supabase.js", import.meta.url),
  "utf8",
);

// The zero-install standalone verifier (W12-02G) is the one shipped file in
// `tools/verify-standalone/verify.html`. Serving those exact bytes at `/verify-offline.html`
// gives parents a single self-contained file for offline disk use, while deriving the hosted
// `/verify.html`, `/assets/verify.css`, and `/assets/verify.js` directly from it keeps both
// surfaces in exact lockstep under the portal's uniform default `Content-Security-Policy`.
export const STANDALONE_VERIFIER = readFileSync(
  new URL("../../../tools/verify-standalone/verify.html", import.meta.url),
  "utf8",
);

const STANDALONE_CSP_META = /<meta http-equiv="Content-Security-Policy" content="[^"]+">\r?\n?/;
const OFFLINE_DROP_NOTE =
  '<p class="meta">Nothing leaves this page. Opening this file from a folder is enough.</p>';
const HOSTED_DROP_NOTE =
  '<p class="meta">Nothing leaves this page. Want a single file you can open from a local folder with no server? ' +
  '<a href="/verify-offline.html" download="verify.html">Download the offline verifier</a>.</p>';

/**
 * Find the exact slice between a literal opening and closing tag using string search
 * rather than an HTML-matching regular expression.
 *
 * @param {string} html
 * @param {string} openTag
 * @param {string} closeTag
 * @returns {{ start: number, end: number, content: string } | null}
 */
function findTagBlock(html, openTag, closeTag) {
  const start = html.indexOf(openTag);
  if (start === -1) return null;
  const contentStart = start + openTag.length;
  const closeStart = html.indexOf(closeTag, contentStart);
  if (closeStart === -1) return null;
  return {
    start,
    end: closeStart + closeTag.length,
    content: html.slice(contentStart, closeStart),
  };
}

/**
 * Derive the hosted verifier HTML, stylesheet, and script from the single-file offline
 * verifier so verification logic cannot drift between the two surfaces.
 *
 * @param {string} standaloneHtml
 * @returns {{ html: string, css: string, js: string }}
 */
export function buildHostedVerifier(standaloneHtml) {
  if (!STANDALONE_CSP_META.test(standaloneHtml)) {
    throw new Error("tools/verify-standalone/verify.html has no inline CSP meta tag");
  }

  let html = standaloneHtml.replace(STANDALONE_CSP_META, "");

  const styleBlock = findTagBlock(html, "<style>", "</style>");
  if (!styleBlock) throw new Error("tools/verify-standalone/verify.html has no inline <style> block");
  html =
    html.slice(0, styleBlock.start) +
    '<link rel="stylesheet" href="/assets/verify.css">' +
    html.slice(styleBlock.end);

  const scriptBlock = findTagBlock(html, "<script>", "</script>");
  if (!scriptBlock) throw new Error("tools/verify-standalone/verify.html has no inline <script> block");
  html =
    html.slice(0, scriptBlock.start) +
    '<script src="/assets/verify.js"></script>' +
    html.slice(scriptBlock.end);

  if (html.includes(OFFLINE_DROP_NOTE)) {
    html = html.replace(OFFLINE_DROP_NOTE, HOSTED_DROP_NOTE);
  }

  return {
    html,
    css: styleBlock.content,
    js: scriptBlock.content,
  };
}

const HOSTED_VERIFIER = buildHostedVerifier(STANDALONE_VERIFIER);
export const HOSTED_VERIFIER_HTML = HOSTED_VERIFIER.html;
export const VERIFY_CSS = HOSTED_VERIFIER.css;
export const VERIFY_JS = HOSTED_VERIFIER.js;

/** @param {string} name */
export const publicFile = (name) => readFileSync(new URL(`../../public/${name}`, import.meta.url));

export const FAVICON = publicFile("favicon.svg");

export const MANIFEST = publicFile("manifest.webmanifest");

export const STATIC_ICONS = new Map([
  ["/favicon.ico", { body: publicFile("favicon.ico"), type: "image/x-icon" }],
  ["/apple-touch-icon.png", { body: publicFile("apple-touch-icon.png"), type: "image/png" }],
  ["/icon-192.png", { body: publicFile("icon-192.png"), type: "image/png" }],
  ["/icon-512.png", { body: publicFile("icon-512.png"), type: "image/png" }],
  ["/icon-512-maskable.png", { body: publicFile("icon-512-maskable.png"), type: "image/png" }],
]);

/** @param {string | Uint8Array} content */
function computeEtag(content) {
  const hash = createHash("sha256").update(content).digest("base64url").slice(0, 22);
  return `"${hash}"`;
}

const CSS_ETAG = computeEtag(CSS);
const FAVICON_ETAG = computeEtag(FAVICON);
const MANIFEST_ETAG = computeEtag(MANIFEST);
const PORTAL_AUTH_JS_ETAG = computeEtag(PORTAL_AUTH_JS);
const PORTAL_COSIGN_JS_ETAG = computeEtag(PORTAL_COSIGN_JS);
const PORTAL_REFRESH_JS_ETAG = computeEtag(PORTAL_REFRESH_JS);
const PORTAL_COUNTDOWN_JS_ETAG = computeEtag(PORTAL_COUNTDOWN_JS);
const SNAPSHOT_MODAL_JS_ETAG = computeEtag(SNAPSHOT_MODAL_JS);
const PORTAL_CONTROLS_JS_ETAG = computeEtag(PORTAL_CONTROLS_JS);
const SUPABASE_UMD_ETAG = computeEtag(SUPABASE_UMD);

/** @param {string | undefined} header @param {string} etag */
function matchesEtag(header, etag) {
  if (!header) return false;
  return header
    .split(",")
    .map((part) => part.trim().replace(/^W\//, ""))
    .some((tag) => tag === "*" || tag === etag);
}

/**
 * @param {any} c
 * @param {string | Uint8Array} body
 * @param {{ contentType: string, cacheControl: string, etag: string }} meta
 */
function sendCachedAsset(c, body, { contentType, cacheControl, etag }) {
  c.header("Content-Type", contentType);
  c.header("Cache-Control", cacheControl);
  c.header("ETag", etag);
  if (matchesEtag(c.req.header("if-none-match"), etag)) {
    return c.body(null, 304);
  }
  return c.body(body);
}

// ---------------------------------------------------------------------------
// Static asset and health
// ---------------------------------------------------------------------------
export function getPortalCss(c) {
  // Not `immutable`: this URL has no content hash, so a year-long immutable cache means
  // a returning parent keeps the old stylesheet forever and every CSS change is dead on
  // arrival. Revalidating with a strong content-hash ETag costs one 304 and skips
  // re-sending the stylesheet bytes on every navigation.
  return sendCachedAsset(c, CSS, {
    contentType: "text/css; charset=utf-8",
    cacheControl: "no-cache",
    etag: CSS_ETAG,
  });
}

export function getFavicon(c) {
  return sendCachedAsset(c, FAVICON, {
    contentType: "image/svg+xml; charset=utf-8",
    cacheControl: "public, max-age=86400",
    etag: FAVICON_ETAG,
  });
}

export function getManifest(c) {
  return sendCachedAsset(c, MANIFEST, {
    contentType: "application/manifest+json; charset=utf-8",
    cacheControl: "public, max-age=3600",
    etag: MANIFEST_ETAG,
  });
}

// Vendored from our own dependencies: a page that shows a child's activity must
// not load a script from someone else's server.
// Same-origin auth glue for CSP-restricted pages (no inline scripts allowed).
export function getPortalAuthJs(c) {
  return sendCachedAsset(c, PORTAL_AUTH_JS, {
    contentType: "text/javascript; charset=utf-8",
    cacheControl: "no-cache",
    etag: PORTAL_AUTH_JS_ETAG,
  });
}

export function getPortalCosignJs(c) {
  return sendCachedAsset(c, PORTAL_COSIGN_JS, {
    contentType: "text/javascript; charset=utf-8",
    cacheControl: "no-cache",
    etag: PORTAL_COSIGN_JS_ETAG,
  });
}

export function getDeviceRefreshJs(c) {
  return sendCachedAsset(c, PORTAL_REFRESH_JS, {
    contentType: "text/javascript; charset=utf-8",
    cacheControl: "no-cache",
    etag: PORTAL_REFRESH_JS_ETAG,
  });
}

export function getDangerConfirmJs(c) {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(DANGER_CONFIRM_JS);
}

export function getSessionConfirmJs(c) {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(SESSION_CONFIRM_JS);
}

/** @param {any} c */
export function getRecoveryCountdownJs(c) {
  return sendCachedAsset(c, PORTAL_COUNTDOWN_JS, {
    contentType: "text/javascript; charset=utf-8",
    cacheControl: "no-cache",
    etag: PORTAL_COUNTDOWN_JS_ETAG,
  });
}

/** @param {any} c */
export function getSnapshotModalJs(c) {
  return sendCachedAsset(c, SNAPSHOT_MODAL_JS, {
    contentType: "text/javascript; charset=utf-8",
    cacheControl: "no-cache",
    etag: SNAPSHOT_MODAL_JS_ETAG,
  });
}

export function getPortalControlsJs(c) {
  return sendCachedAsset(c, PORTAL_CONTROLS_JS, {
    contentType: "text/javascript; charset=utf-8",
    cacheControl: "no-cache",
    etag: PORTAL_CONTROLS_JS_ETAG,
  });
}

export function getSupabaseJs(c) {
  return sendCachedAsset(c, SUPABASE_UMD, {
    contentType: "text/javascript; charset=utf-8",
    cacheControl: "public, max-age=3600",
    etag: SUPABASE_UMD_ETAG,
  });
}

/** The hosted browser verifier, loading same-origin `/assets/verify.css` and `/assets/verify.js` under the default CSP. */
export function getStandaloneVerifier(c) {
  c.header("content-type", "text/html; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(HOSTED_VERIFIER_HTML);
}

/** Stylesheet extracted from `tools/verify-standalone/verify.html` for the hosted verifier. */
export function getVerifyCss(c) {
  c.header("content-type", "text/css; charset=utf-8");
  c.header("cache-control", "no-cache");
  return c.body(VERIFY_CSS);
}

/** Script extracted from `tools/verify-standalone/verify.html` for the hosted verifier. */
export function getVerifyJs(c) {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(VERIFY_JS);
}

/** The single-file offline verifier, byte-identical to `tools/verify-standalone/verify.html`. */
export function getOfflineVerifier(c) {
  c.header("content-type", "text/html; charset=utf-8");
  c.header("content-disposition", 'attachment; filename="verify.html"');
  c.header("cache-control", "no-store");
  return c.body(STANDALONE_VERIFIER);
}
