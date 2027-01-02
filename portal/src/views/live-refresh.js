// @ts-check
// The one place that decides whether a page offers live updates.
//
// PORTAL_REFRESH_JS is a progressive enhancement, not a dependency. The device page is
// complete and usable with scripts off: every fact, every table and every form on it is
// server-rendered, and the refresh only replaces regions that are already there with a
// newer copy of themselves. The script runs only on a page that has opted in by carrying
// a `[data-refresh-url]` marker, and that marker and the script tag are produced from the
// same URL here so they cannot disagree — a page with the script but no marker would
// download a script that returns on its first line, and a marker with no script would sit
// there promising updates that never arrive.
//
// `portal/test/zero-js-contract.test.mjs` pins that pairing at the source level, and the
// browser gate in `portal/test/nojs/` renders every page with scripts off and again with
// them on, comparing what a parent can actually read.

/** Where the enhancement lives. It is the only script the device page loads. */
export const LIVE_REFRESH_SCRIPT_URL = "/assets/device-refresh.js";

/**
 * The fragment URL the marker carries and the script fetches.
 *
 * @param {string} familyId
 * @param {string} deviceId
 */
export function liveRefreshUrl(familyId, deviceId) {
  return `/f/${familyId}/devices/${deviceId}/live`;
}

/**
 * The script tag for a page that opted in, or nothing at all for one that did not.
 *
 * @param {string} url the page's refresh URL; empty when the page is not enhanced
 */
export function liveRefreshScript(url) {
  return url ? `<script src="${LIVE_REFRESH_SCRIPT_URL}" defer></script>` : "";
}

/** The countdown enhancement, which only exists on a page showing a code. */
export const COUNTDOWN_SCRIPT_URL = "/assets/recovery-countdown.js";

/**
 * The script tag for a page showing a code with an expiry, or nothing.
 *
 * Same pairing rule as `liveRefreshScript`: the tag is emitted only when the page
 * actually carries the `[data-expires-at]` element the script looks for, so a page can
 * never download a script that returns on its first line.
 *
 * @param {unknown} code the decoded recovery code, or null
 */
export function countdownScript(code) {
  return code ? `<script src="${COUNTDOWN_SCRIPT_URL}" defer></script>` : "";
}

/** The clipboard copy enhancement, loaded only when a page shows a copyable link. */
export const COPY_SCRIPT_URL = "/assets/portal-copy.js";

/**
 * The script tag for a page showing a copyable one-time link, or nothing.
 *
 * @param {unknown} hasCopyable
 */
export function copyLinkScript(hasCopyable) {
  return hasCopyable ? `<script src="${COPY_SCRIPT_URL}" defer></script>` : "";
}
