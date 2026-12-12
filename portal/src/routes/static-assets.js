// @ts-check
// The stylesheet, icons, manifest and the two vendored scripts.

import { PORTAL_AUTH_JS, PORTAL_COSIGN_JS, PORTAL_REFRESH_JS } from "../assets.js";
import { CSS } from "../views.js";
import { readFileSync } from "node:fs";

// Read once: the browser needs a client to run WebAuthn, and serving it from our
// own origin keeps a page about a child's activity free of third-party scripts.
export const SUPABASE_UMD = readFileSync(
  new URL("../../node_modules/@supabase/supabase-js/dist/umd/supabase.js", import.meta.url),
  "utf8",
);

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

// ---------------------------------------------------------------------------
// Static asset and health
// ---------------------------------------------------------------------------
export function getPortalCss(c) {
  c.header("Content-Type", "text/css; charset=utf-8");
  // Not `immutable`: this URL has no content hash, so a year-long immutable cache means
  // a returning parent keeps the old stylesheet forever and every CSS change is dead on
  // arrival. Revalidating costs one 304 and is the only correct answer without
  // fingerprinting the filename.
  c.header("Cache-Control", "no-cache");
  return c.body(CSS);
}

export function getFavicon(c) {
  c.header("Content-Type", "image/svg+xml; charset=utf-8");
  c.header("Cache-Control", "public, max-age=86400");
  return c.body(FAVICON);
}

export function getManifest(c) {
  c.header("Content-Type", "application/manifest+json; charset=utf-8");
  c.header("Cache-Control", "public, max-age=3600");
  return c.body(MANIFEST);
}

// Vendored from our own dependencies: a page that shows a child's activity must
// not load a script from someone else's server.
// Same-origin auth glue for CSP-restricted pages (no inline scripts allowed).
export function getPortalAuthJs(c) {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(PORTAL_AUTH_JS);
}

export function getPortalCosignJs(c) {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(PORTAL_COSIGN_JS);
}

export function getDeviceRefreshJs(c) {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(PORTAL_REFRESH_JS);
}

export function getSupabaseJs(c) {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "public, max-age=3600");
  return c.body(SUPABASE_UMD);
}
