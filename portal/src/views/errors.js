// @ts-check
// Error, not-found and server-error pages.

import { escapeHtml } from "../lib/format.js";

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
 *   actionHref?: string,
 *   actionLabel?: string,
 *   retryHref?: string,
 *   retryLabel?: string,
 *   links?: { href: string, label: string }[],
 * }} opts
 */
export function errorPage({
  message = "Something went wrong.",
  heading = "Not found",
  actionHref = "/",
  actionLabel = "Return to home",
  retryHref = "",
  retryLabel = "Try again",
  links = [],
}) {
  const retry = retryHref
    ? `<a class="button secondary" href="${escapeHtml(retryHref)}">${escapeHtml(retryLabel)}</a> `
    : "";
  // A single link is a dead end wearing the costume of an answer. The parent who
  // arrives here arrived from somewhere specific — a bookmark for a phone that is no
  // longer paired, a page that broke mid-render — and the useful sentence is the next
  // thing that will work for her, not "start over".
  const recovery = links
    .filter((link) => link?.href && link?.label)
    .map(
      (link) =>
        `<a class="button secondary" href="${escapeHtml(link.href)}">${escapeHtml(link.label)}</a>`,
    )
    .join(" ");
  return `<h1>${escapeHtml(heading)}</h1><div class="notice bad" role="alert">${escapeHtml(message)}</div>
<p>${retry}<a class="button" href="${escapeHtml(actionHref)}">${escapeHtml(actionLabel)}</a></p>${
    recovery ? `\n<p class="row">${recovery}</p>` : ""
  }`;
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
 * @param {{ signedIn?: boolean }} [opts]
 */
export function notFoundPage({ signedIn = false } = {}) {
  return errorPage({
    heading: "Page not found",
    message:
      "That page is not here. It may be a link to a phone or family that was removed, or the address may have been mistyped.",
    actionHref: signedIn ? "/" : "/sign-in",
    actionLabel: signedIn ? "Go to your families" : "Sign in",
    links: signedIn
      ? [{ href: "/account", label: "Your account" }]
      : [{ href: "/", label: "Portal home" }],
  });
}

/**
 * A fault, said in a way someone can act on: a reference to quote, the page to reload
 * if reloading can help, and the two pages that still work.
 *
 * @param {{ requestId?: string, retryHref?: string, signedIn?: boolean }} [opts]
 */
export function serverErrorPage({ requestId = "", retryHref = "", signedIn = false } = {}) {
  return errorPage({
    heading: "Something went wrong",
    message: requestId
      ? `The portal hit an unexpected error. Reference ${requestId}.`
      : "The portal hit an unexpected error.",
    retryHref,
    retryLabel: "Reload this page",
    actionHref: signedIn ? "/" : "/sign-in",
    actionLabel: signedIn ? "Go to your families" : "Sign in again",
    links: signedIn
      ? [
          { href: "/account", label: "Your account" },
          { href: "/sign-in", label: "Sign in again" },
        ]
      : [{ href: "/", label: "Portal home" }],
  });
}
