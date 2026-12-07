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
