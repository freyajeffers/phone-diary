// @ts-check
// Error, not-found, bad-request, payload-too-large, refusal, and server-error pages.

import { escapeHtml } from "../lib/format.js";
import { t, tp } from "../i18n/index.js";

/**
 * Formats a byte cap in human-readable units (B, KiB, MiB) for error guidance.
 *
 * @param {number|undefined|null} bytes
 * @returns {string}
 */
export function formatByteLimit(bytes) {
  if (typeof bytes !== "number" || !Number.isFinite(bytes) || bytes <= 0) return "";
  const mib = 1024 * 1024;
  const kib = 1024;
  if (bytes >= mib) {
    const value = bytes / mib;
    return `${Number.isInteger(value) ? value : Number(value.toFixed(1))} MiB`;
  }
  if (bytes >= kib) {
    const value = bytes / kib;
    return `${Number.isInteger(value) ? value : Number(value.toFixed(1))} KiB`;
  }
  return `${Math.round(bytes)} B`;
}

/**
 * Computes the primary action and secondary recovery links from safe request state.
 *
 * @param {{
 *   signedIn?: boolean,
 *   familyHref?: string,
 *   deviceHref?: string,
 *   preferSignIn?: boolean,
 *   signInLabel?: string,
 *   includeSignInLink?: boolean,
 * }} opts
 * @returns {{ actionHref: string, actionLabel: string, links: { href: string, label: string }[] }}
 */
function contextualRecovery({
  signedIn = false,
  familyHref = "",
  deviceHref = "",
  preferSignIn = false,
  signInLabel = t("pageError.signIn"),
  includeSignInLink = false,
}) {
  if (preferSignIn || !signedIn) {
    /** @type {{ href: string, label: string }[]} */
    const links = [];
    if (familyHref) links.push({ href: familyHref, label: t("pageError.goToFamily") });
    links.push({ href: "/", label: t("pageError.portalHome") });
    return {
      actionHref: "/sign-in",
      actionLabel: signInLabel,
      links,
    };
  }

  /** @type {{ href: string, label: string }[]} */
  const links = [];
  let actionHref = "/";
  let actionLabel = t("pageError.goToFamilies");

  if (deviceHref && familyHref) {
    actionHref = deviceHref;
    actionLabel = t("pageError.backToPhone");
    links.push({ href: familyHref, label: t("pageError.goToFamily") });
    links.push({ href: "/account", label: t("pageError.account") });
  } else if (familyHref) {
    actionHref = familyHref;
    actionLabel = t("pageError.goToFamily");
    links.push({ href: "/account", label: t("pageError.account") });
  } else {
    links.push({ href: "/account", label: t("pageError.account") });
  }

  if (includeSignInLink) {
    links.push({ href: "/sign-in", label: t("pageError.signInAgain") });
  }

  return { actionHref, actionLabel, links };
}

/**
 * The heading is a parameter because a 500 that says "Not found" sends whoever
 * is debugging it looking at routing. A fault and a missing thing are different
 * answers and should not share a page.
 *
 * `links` are the recovery paths: pages that still work for this person, offered
 * next to the one link that answers "where do I go now". They are deliberately
 * secondary styling, so the page has one recommendation rather than a menu.
 *
 * @param {{
 *   message?: string,
 *   heading?: string,
 *   statusLabel?: string,
 *   requestId?: string,
 *   actionHref?: string,
 *   actionLabel?: string,
 *   retryHref?: string,
 *   retryLabel?: string,
 *   links?: { href: string, label: string }[],
 * }} opts
 */
export function errorPage({
  message = t("pageError.generic"),
  heading = t("pageError.notFoundHeading"),
  statusLabel = "",
  requestId = "",
  actionHref = "/",
  actionLabel = t("pageError.returnHome"),
  retryHref = "",
  retryLabel = t("pageError.tryAgain"),
  links = [],
}) {
  const status = statusLabel ? `<p class="error-status">${escapeHtml(statusLabel)}</p>\n` : "";
  const refLine = requestId
    ? `\n<p class="error-ref">${t("pageError.requestReference", {
        requestId: `<code class="code">${escapeHtml(requestId)}</code>`,
      })}</p>`
    : "";
  const retry = retryHref
    ? `<a class="button secondary" href="${escapeHtml(retryHref)}">${escapeHtml(retryLabel)}</a> `
    : "";
  // A single link is a dead end wearing the costume of an answer. The parent who
  // arrives here arrived from somewhere specific — a bookmark for a phone that is no
  // longer paired, a page that broke mid-render — and the useful sentence is the next
  // thing that will work for her, not "start over".
  const validLinks = links.filter((link) => link?.href && link?.label);
  const recovery = validLinks
    .map(
      (link) =>
        `<a class="button secondary" href="${escapeHtml(link.href)}">${escapeHtml(link.label)}</a>`,
    )
    .join(" ");
  const actionsClass = validLinks.length > 0 ? "error-actions row" : "error-actions";
  return `${status}<h1>${escapeHtml(heading)}</h1>
<div class="notice bad error-card" role="alert"><p>${escapeHtml(message)}</p>${refLine}</div>
<section class="error-recovery" aria-labelledby="error-next-steps">
<h2 id="error-next-steps">${escapeHtml(t("pageError.nextSteps"))}</h2>
<p class="${actionsClass}">${retry}<a class="button" href="${escapeHtml(actionHref)}">${escapeHtml(actionLabel)}</a>${
    recovery ? ` ${recovery}` : ""
  }</p>
</section>`;
}

/**
 * The two dead ends, and what is left to try from them.
 *
 * Both used to end with one "Return to home", which answers nothing for a parent whose
 * bookmark outlived a phone or whose page failed halfway: she needs "that link is out
 * of date, here is your account" or "sign in again", not "start over". `signedIn` only
 * decides which of those sentences is true, and it comes from decoding the session
 * cookie — a 404 must not become a database query, so the route does not load a session
 * to render it.
 *
 * @param {{ signedIn?: boolean, familyHref?: string, requestId?: string }} [opts]
 */
export function notFoundPage({ signedIn = false, familyHref = "", requestId = "" } = {}) {
  const nav = contextualRecovery({
    signedIn,
    familyHref,
    signInLabel: t("pageError.signIn"),
  });
  return errorPage({
    statusLabel: t("pageError.status404"),
    heading: t("pageError.notFoundTitle"),
    message: t("pageError.notFoundMessage"),
    requestId,
    actionHref: nav.actionHref,
    actionLabel: nav.actionLabel,
    links: nav.links,
  });
}

/**
 * A 400: an unreadable offline bundle or malformed request.
 *
 * @param {{
 *   reason?: "invalid_bundle" | "bad_request",
 *   requestId?: string,
 *   signedIn?: boolean,
 *   familyHref?: string,
 *   deviceHref?: string,
 * }} [opts]
 */
export function badRequestPage({
  reason = "bad_request",
  requestId = "",
  signedIn = false,
  familyHref = "",
  deviceHref = "",
} = {}) {
  const nav = contextualRecovery({
    signedIn,
    familyHref,
    deviceHref,
    signInLabel: t("pageError.signIn"),
  });
  return errorPage({
    statusLabel: t("pageError.status400"),
    heading: t("pageError.badRequestTitle"),
    message:
      reason === "invalid_bundle"
        ? t("pageError.invalidBundleMessage")
        : t("pageError.badRequestMessage"),
    requestId,
    actionHref: nav.actionHref,
    actionLabel: nav.actionLabel,
    links: nav.links,
  });
}

/**
 * A 413: an oversized offline bundle or form submission.
 *
 * @param {{
 *   limitBytes?: number,
 *   requestId?: string,
 *   signedIn?: boolean,
 *   familyHref?: string,
 *   deviceHref?: string,
 * }} [opts]
 */
export function payloadTooLargePage({
  limitBytes = 0,
  requestId = "",
  signedIn = false,
  familyHref = "",
  deviceHref = "",
} = {}) {
  const limit = formatByteLimit(limitBytes);
  const nav = contextualRecovery({
    signedIn,
    familyHref,
    deviceHref,
    signInLabel: t("pageError.signIn"),
  });
  return errorPage({
    statusLabel: t("pageError.status413"),
    heading: t("pageError.tooLargeTitle"),
    message: limit
      ? t("pageError.tooLargeMessageLimit", { limit })
      : t("pageError.tooLargeMessage"),
    requestId,
    actionHref: nav.actionHref,
    actionLabel: nav.actionLabel,
    links: nav.links,
  });
}

/**
 * A 403 middleware refusal (cross-site origin or uncheckable CSRF submission).
 *
 * @param {{
 *   reason?: "origin" | "token",
 *   requestId?: string,
 *   signedIn?: boolean,
 *   familyHref?: string,
 * }} [opts]
 */
export function forbiddenPage({
  reason = "token",
  requestId = "",
  signedIn = false,
  familyHref = "",
} = {}) {
  const nav = contextualRecovery({
    signedIn,
    familyHref,
    signInLabel: t("pageError.signIn"),
  });
  return errorPage({
    statusLabel: t("pageError.status403"),
    heading: t("pageError.forbiddenTitle"),
    message:
      reason === "origin"
        ? t("pageError.csrfOriginMessage")
        : t("pageError.csrfTokenMessage"),
    requestId,
    actionHref: nav.actionHref,
    actionLabel: nav.actionLabel,
    links: nav.links,
  });
}

/**
 * A 429 rate-limit refusal on auth and bearer-code routes.
 *
 * @param {{ retryAfterSeconds?: number, requestId?: string }} [opts]
 */
export function rateLimitedPage({ retryAfterSeconds = 60, requestId = "" } = {}) {
  const minutes = Math.max(1, Math.ceil(Number(retryAfterSeconds || 60) / 60));
  return errorPage({
    statusLabel: t("pageError.status429"),
    heading: t("pageError.rateLimitedTitle"),
    message: tp("pageError.rateLimitedMessage", minutes),
    requestId,
    actionHref: "/sign-in",
    actionLabel: t("pageError.backToSignIn"),
    links: [{ href: "/", label: t("pageError.portalHome") }],
  });
}

/**
 * A 403: the household is open to this account, but the phone's records are not.
 *
 * This is the answer for a viewer, and the sentence has to name the reason rather than
 * say "forbidden" — the parent who hits it needs to know that the fix is on the other
 * side of the household (a parent can see this), not that the link is wrong. `reason`
 * picks which record was refused, so the sentence stays true when the same viewer reaches
 * the diary and then the export.
 *
 * @param {{reason?: string, backHref?: string, backLabel?: string}} [opts]
 */
// The sentence per record, as catalog keys rather than one template string: a key
// chosen at run time would be invisible to the catalog gate, which looks for the key
// literally in the source. Every record a parent might be refused here has a row.
/** @type {Record<string, string>} */
const ACCESS_DENIED_KEYS = Object.freeze({
  family: "accessDenied.family",
  overview: "accessDenied.overview",
  diary: "accessDenied.diary",
  calls: "accessDenied.calls",
  stats: "accessDenied.stats",
  export: "accessDenied.export",
  sms: "accessDenied.sms",
  files: "accessDenied.files",
  restore: "accessDenied.restore",
});

export function accessDeniedPage({
  reason = "family",
  backHref = "/",
  backLabel = t("pageError.returnHome"),
} = {}) {
  const key = ACCESS_DENIED_KEYS[reason] ?? ACCESS_DENIED_KEYS.family;
  return errorPage({
    statusLabel: t("pageError.status403"),
    heading: t("accessDenied.heading"),
    message: t(key),
    actionHref: backHref,
    actionLabel: backLabel,
    links: [{ href: "/", label: t("pageError.portalHome") }],
  });
}

/**
 * A fault, said in a way someone can act on: a reference to quote, the page to reload
 * if reloading can help, and the two pages that still work.
 *
 * @param {{
 *   requestId?: string,
 *   retryHref?: string,
 *   signedIn?: boolean,
 *   familyHref?: string,
 *   tokenFailure?: boolean,
 * }} [opts]
 */
export function serverErrorPage({
  requestId = "",
  retryHref = "",
  signedIn = false,
  familyHref = "",
  tokenFailure = false,
} = {}) {
  const nav = contextualRecovery({
    signedIn,
    familyHref,
    preferSignIn: tokenFailure,
    signInLabel: t("pageError.signInAgain"),
    includeSignInLink: true,
  });
  return errorPage({
    statusLabel: t("pageError.status500"),
    heading: t("pageError.serverHeading"),
    message: requestId
      ? t("pageError.serverMessageRef", { requestId })
      : t("pageError.serverMessage"),
    requestId,
    retryHref,
    retryLabel: t("pageError.reload"),
    actionHref: nav.actionHref,
    actionLabel: nav.actionLabel,
    links: nav.links,
  });
}
