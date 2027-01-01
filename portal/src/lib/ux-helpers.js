// @ts-check
/**
 * Where a POST sends the parent back to, and which flash it carries when it gets there.
 *
 * The controls that answer a request or save a capture are not on one page. A time
 * request is answered from Requests and from the phone's own page; every answer used to
 * land on the family overview, where the request is no longer listed and nothing says
 * whether the answer was recorded. The fix is one path in and one path out: the form says
 * where it came from (`return_to`), the route checks that the path is on this origin *and*
 * is a page that can carry this answer, and the redirect carries a single flash key.
 *
 * The words live in `views.js` (`noticeSentence`, `formErrorSentence`): this module only
 * decides which page and which key, so a sentence exists in exactly one place and a key
 * nobody wrote a sentence for renders nothing rather than an empty box.
 *
 * Pure: a path in, a path out. No request, no clock, no HTML.
 */

import { sameOriginRefererPath, sameSitePath } from "./portal-controls.js";

/** The query key a confirmation arrives under. */
export const NOTICE_QUERY_KEY = "notice";

/** The query key a refusal arrives under. */
export const ERROR_QUERY_KEY = "error";

/**
 * The flashes a command, an answer or a capture can carry. A key is part of a URL, so it
 * is lowercase and hyphenated; the sentence it selects is in `views.js`.
 *
 * @type {Readonly<Record<string, string>>}
 */
export const FLASH_KEYS = Object.freeze({
  commandSent: "command-sent",
  timeRequestApproved: "time-request-approved",
  timeRequestDenied: "time-request-denied",
  captureSaved: "capture-saved",
  captureReconciled: "capture-reconciled",
  captureReconcileFailed: "capture-reconcile-failed",
  captureFailed: "capture-failed",
  bundleImported: "bundle-imported",
  deletionRequested: "deletion-requested",
  // A deletion is a notice now, so it can also be taken back or agreed to by the other
  // parent. Both are POSTs that redirect, and the sentence is the only record of it.
  deletionCancelled: "deletion-cancelled",
  deletionApproved: "deletion-approved",
  // Acknowledging an alert is a POST that redirects back to the queue, where the row has
  // already changed shape, so the sentence is the only record of what just happened.
  alertAcknowledged: "alert-acknowledged",
  // Release 0.3 has four writes that redirect to the page they were drawn on: the family
  // pause, its ending, a capture request and a recorded rung. Each has its own success
  // sentence and its own refusals, because "it did not work" beside a pause button is how
  // a parent presses it twice.
  pauseStarted: "pause-started",
  pauseFallbackStarted: "pause-fallback-started",
  pauseFallbackPartial: "pause-fallback-partial",
  pauseFallbackEmpty: "pause-fallback-empty",
  pauseEnded: "pause-ended",
  mediaRequested: "media-requested",
  trustRecorded: "trust-recorded",
  pauseExisting: "pause-existing",
  mediaPending: "media-pending",
  mediaUnavailable: "media-unavailable",
  graduationUnavailable: "graduation-unavailable",
  releaseGated: "release-gated",
  releaseGraduated: "release-graduated",
  releaseConflict: "release-conflict",
  releaseForbidden: "release-forbidden",
  releaseInvalid: "release-invalid",
  releaseFailed: "release-failed",
});

/** A flash key that is safe in a URL and in a lookup table. */
const FLASH_KEY_SHAPE = /^[a-z0-9-]{1,32}$/;

/** One path segment, as a route writes it. */
const PATH_SEGMENT_SHAPE = /^[A-Za-z0-9-]{1,64}$/;

/**
 * The page a POST should return to.
 *
 * `return_to` is an ordinary form field, which means anyone who can post a form can put a
 * URL in it — including one that leaves this portal. So it is judged by the same parser
 * the browser uses (`sameSitePath`), and only a path on this origin survives. The
 * `Referer` is the fallback for a form that does not carry the field: it is not trusted
 * either, so its origin must be this portal's before its path is used. Anything else
 * falls back to the page the control lives on.
 *
 * @param {{returnTo?: string, referer?: string, fallback?: string, baseUrl?: string}} [input]
 * @returns {string} a path on this origin; `/` when nothing usable was supplied
 */
export function returnToTarget({ returnTo = "", referer = "", fallback = "/", baseUrl = "" } = {}) {
  const explicit = sameSitePath(returnTo);
  if (explicit) return explicit;

  const fromReferer = sameOriginRefererPath(referer, baseUrl);
  if (fromReferer) return fromReferer;

  return sameSitePath(fallback) || "/";
}

/**
 * Where answering a child's time request returns to.
 *
 * Three pages can answer one — Requests, which lists every ask, the asking phone's own
 * page, and the family overview, which leads with the asks too — and all three say what
 * happened afterwards. A validated path that is some other page of this portal is still
 * the wrong destination: it would take a confirmation the parent needs to read somewhere
 * it is not shown. When the path is not one of the three, the answer lands on Requests,
 * which is the page that can always explain it.
 *
 * @param {{returnTo?: string, referer?: string, familyId?: string, baseUrl?: string}} [input]
 * @returns {string}
 */
export function timeRequestReturnTarget({ returnTo = "", referer = "", familyId = "", baseUrl = "" } = {}) {
  const family = String(familyId ?? "");
  if (!PATH_SEGMENT_SHAPE.test(family)) return "/";

  const requests = `/f/${family}/requests`;
  const candidate = returnToTarget({ returnTo, referer, fallback: requests, baseUrl });
  return isAnswerPage(candidate, family) ? candidate : requests;
}

/**
 * `path` with exactly one flash on it.
 *
 * A redirect carries one thing that happened. Both keys at once is how a success message
 * survives the failure that replaced it: `?notice=command-sent&error=session` renders an
 * alert next to a stale confirmation, and the parent reads whichever one she looks at
 * first. So the old keys are removed before the new one is set, and `error` wins when a
 * caller passes both — a failure is the part that must not be missed.
 *
 * The rest of the query is kept: a page that filters its list should still filter it
 * after the answer comes back.
 *
 * @param {string} path a path on this origin, usually a route's own `back`
 * @param {{notice?: string, error?: string, query?: Record<string, string>}} [flash]
 * @returns {string} the redirect target; `/` when `path` is not one of ours
 */
export function flashPath(path, { notice = "", error = "", query } = {}) {
  const target = sameSitePath(path);
  if (!target) return "/";

  const failure = flashKey(error);
  const confirmation = flashKey(notice);
  const chosen = failure ? [ERROR_QUERY_KEY, failure] : confirmation ? [NOTICE_QUERY_KEY, confirmation] : null;

  const hashAt = target.indexOf("#");
  const address = hashAt === -1 ? target : target.slice(0, hashAt);
  const hash = hashAt === -1 ? "" : target.slice(hashAt);

  const url = new URL(address, "https://portal.invalid");
  url.searchParams.delete(NOTICE_QUERY_KEY);
  url.searchParams.delete(ERROR_QUERY_KEY);
  if (chosen) url.searchParams.set(chosen[0], chosen[1]);
  // A redirect can also carry facts for the page it lands on — counts, a revision — that
  // are not themselves a sentence. They go in as ordinary query params and are parsed
  // strictly by the page, so an arbitrary `?applied=` from outside is harmless.
  for (const [key, value] of Object.entries(query ?? {})) {
    if (value === undefined || value === null || value === "") continue;
    url.searchParams.set(key, String(value));
  }

  return `${url.pathname}${url.search}${hash}`;
}

/**
 * `true` when `path` is one of the pages that can answer a time request for `family`.
 *
 * The overview is named exactly, not by prefix: `/f/<family>/reports` is a real page and
 * still cannot show an answer, so it must keep falling back to Requests.
 *
 * @param {string} path
 * @param {string} family
 */
function isAnswerPage(path, family) {
  const address = path.split(/[?#]/, 1)[0];
  if (address === `/f/${family}/requests`) return true;
  if (address === `/f/${family}`) return true;

  const device = address.match(/^\/f\/([^/]+)\/devices\/([^/]+)$/);
  return Boolean(device) && device?.[1] === family;
}

/**
 * A flash key as it should appear in a URL, or `""`.
 *
 * @param {unknown} value
 * @returns {string}
 */
function flashKey(value) {
  const key = String(value ?? "").trim();
  return FLASH_KEY_SHAPE.test(key) ? key : "";
}
