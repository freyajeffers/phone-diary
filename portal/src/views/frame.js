// @ts-check
// The page frame: layout, navigation, sign-out.

import { escapeHtml } from "../lib/format.js";
import { requestsBadge } from "./badges.js";

/**
 * Where the header's sign-out form goes.
 *
 * Signing out is a POST now: a GET can be fired by a browser prefetcher, a link
 * scanner, or any page that can include an `<img src>`, and any of those ending a
 * parent's session is a bug. layout() cannot mint the per-browser double-submit token
 * itself, and it is called fifty times — so it leaves this slot and index.js's html(),
 * the one function every page passes through, fills it in. One that forgot to pass a
 * token would be a header with no way out.
 */
export const SIGN_OUT_SLOT = "<!--pd-sign-out-->";

/** @param {string} csrf */
export function signOutForm(csrf) {
  return `<form class="sign-out" method="post" action="/sign-out">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <button type="submit" class="plain">Sign out</button>
    </form>`;
}

/**
 * What `GET /sign-out` renders: a confirmation, never an action.
 *
 * The route used to end the session on a GET. A prefetcher, a bookmark sync, or a
 * stale link therefore signed a parent out with no click. Someone arriving from an old
 * link now gets one button that does what the link used to do.
 *
 * @param {{csrf: string, email?: string, error?: string}} opts
 */
export function signOutPage({ csrf, email = "", error = "" }) {
  return `<h1>Sign out of Phone Diary?</h1>
<p class="lede">${email ? `This ends the sign-in for ${escapeHtml(email)} in this browser only.` : "This ends the sign-in for this browser only."}</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
<form class="stack" method="post" action="/sign-out">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">Sign out</button>
</form>
<p class="meta">The phone keeps recording, and any other browser stays signed in. To end
all of them, open <a href="/account/sessions">Sessions</a>.</p>
<p class="meta"><a href="/">Stay signed in</a></p>`;
}

/**
 * @param {{title: string, body: string, email?: string, familyId?: string, current?: string,
 *   scripts?: string, noindex?: boolean, pendingAsksCount?: number}} opts
 */
export function layout({
  title,
  body,
  email = "",
  familyId = "",
  current = "",
  scripts = "",
  noindex = false,
  pendingAsksCount = 0,
}) {
  // A single-link Account nav is still a nav: the page it points at says so while it is
  // open, which is the same state the family nav and every subnav carry.
  const onAccount = current === "account" || current === "passkeys" || current === "sessions";
  // The four destinations, written once. The bar shows them above 900px and the drawer
  // shows them below it — the same list, rendered twice, because a link that existed in
  // one and not the other would be a page a parent cannot reach from the phone she is
  // holding. The drawer is a <details> for the same reason the sign-out control is a
  // form: the CSP allows no script, so a menu that needed one would be a menu that is
  // missing.
  const familyLinks = familyId
    ? `
         <a href="/f/${familyId}" ${current === "overview" ? 'aria-current="page"' : ""}>Home</a>
         <a href="/f/${familyId}/requests" ${current === "requests" ? 'aria-current="page"' : ""}>Requests${requestsBadge(pendingAsksCount)}</a>
         <a href="/f/${familyId}/household" ${current === "household" ? 'aria-current="page"' : ""}>Household</a>
         <a href="/f/${familyId}/reports" ${current === "reports" ? 'aria-current="page"' : ""}>Reports</a>
         <a href="/account">Account</a>
       `
    : "";
  const nav = familyId
    ? `<details class="nav-drawer">
  <summary>Menu${requestsBadge(pendingAsksCount)}</summary>
  <nav aria-label="Family navigation">${familyLinks}</nav>
</details>
     <nav class="bar-nav" aria-label="Family navigation">${familyLinks}</nav>`
    : email
      ? `<nav aria-label="Account navigation"><a href="/account" ${onAccount ? 'aria-current="page"' : ""}>Account</a></nav>`
      : "";

  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="referrer" content="same-origin">
<title>${escapeHtml(title)} · Phone Diary</title>
${noindex
    // /demo shows a fictional family so a parent can judge the product before installing
    // anything. Invented names and numbers in a search result would be the opposite of
    // that: a real-looking page about a child who does not exist.
    ? `<meta name="robots" content="noindex">
`
    : ""}<link rel="icon" href="/favicon.svg" type="image/svg+xml">
<link rel="icon" href="/favicon.ico" sizes="any">
<link rel="apple-touch-icon" href="/apple-touch-icon.png">
<link rel="manifest" href="/manifest.webmanifest">
<meta name="theme-color" content="#fbfaf8" media="(prefers-color-scheme: light)">
<meta name="theme-color" content="#16171a" media="(prefers-color-scheme: dark)">
<meta name="mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="default">
<meta name="apple-mobile-web-app-title" content="Phone Diary">
<meta name="description" content="Phone Diary: see what is recorded on the child’s phone, and set limits.">
<link rel="stylesheet" href="/assets/portal.css">
</head>
<body>
<a class="skip-link" href="#main-content">Skip to main content</a>
<header class="bar">
  <strong>Phone Diary</strong>
  ${nav}
  <span class="who">
    <!-- Words, not glyphs. The labels used to be ☀ ☾ ● A with title tooltips, which
         are invisible on a touch screen and unreadable at 12 px for the parent this is
         built for; the glyphs survive as decoration only. axe cannot measure the contrast
         of a symbol character — it reports these two as needing review rather than as
         violations — which is why Pa11y's "needs review" results are warnings in this
         repository's gate and not errors. -->
    <span class="theme-group" role="group" aria-label="Colour theme">
      <a href="/theme?set=light" class="theme"><span aria-hidden="true">☀</span> Light</a>
      <a href="/theme?set=dark" class="theme"><span aria-hidden="true">☾</span> Dark</a>
      <a href="/theme?set=oled" class="theme"><span aria-hidden="true">●</span> Black</a>
      <a href="/theme?set=system" class="theme"><span aria-hidden="true">A</span> Auto</a>
      <!-- The two high-contrast modes are written out rather than hidden behind a menu:
           the parent who needs them is the one least able to go looking, and a theme
           nobody can find is a theme that does not exist. -->
      <a href="/theme?set=hc-light" class="theme">Contrast light</a>
      <a href="/theme?set=hc-dark" class="theme">Contrast dark</a>
    </span>
    ${email ? `<span class="who-text">${escapeHtml(email)}</span> ${SIGN_OUT_SLOT}` : ""}
  </span>
</header>
<main id="main-content">${body}</main>
<footer>Transparent, permission-scoped monitoring. The child can see what is recorded.</footer>
${scripts}
</body>
</html>`;
}

/** @param {{id: string}} family @param {{id: string}} device @param {string} current */
export function deviceNavigation(family, device, current) {
  const base = `/f/${family.id}/devices/${device.id}`;
  const links = [
    ["Home", `/f/${family.id}`, ""],
    ["Device status", base, "status"],
    ["Limits", `${base}/policy`, "limits"],
    ["Stats", `${base}/stats`, "stats"],
    ["Advanced collection", `${base}/policy/advanced`, "advanced"],
    ["School calendar", `${base}/calendar`, "calendar"],
    ["Diary", `${base}/diary`, "diary"],
  ];
  return `<nav class="subnav" aria-label="Phone navigation">${links
    .map(([label, href, key]) => `<a href="${href}" ${current === key ? 'aria-current="page"' : ""}>${label}</a>`)
    .join(" · ")}</nav>`;
}

/**
 * The demo's own navigation: the sections this one page actually renders.
 *
 * `/demo` was built with the real subnav — Home, Device status, Limits, Stats, Advanced
 * collection, Diary — pointed at `/f/demo-family/...`, and those are session-guarded
 * routes: every one of them answered a visitor with a redirect to sign-in. The demo exists
 * for someone who has not installed anything yet, so a page whose controls all lead to a
 * login is the wrong first impression. These anchors point at what is on the page, in the
 * order it is on the page, and there is nothing here that does not resolve.
 */
export function demoNavigation() {
  const links = [
    ["This phone", "#device-live-summary"],
    ["Limits", "#limits"],
    ["Last 7 days", "#stats"],
    ["Recent commands", "#device-live-commands"],
  ];
  return `<nav class="subnav" aria-label="Demo sections">${links
    .map(([label, href]) => `<a href="${href}">${label}</a>`)
    .join(" · ")}</nav>`;
}

/**
 * The one navigation the three account pages share.
 *
 * They are one place — who you are, how you get in, and where you are signed in — reached
 * from three links in the header, and each page used to end at its own edge: a parent who
 * signed in on a laptop and wanted to end that session had to go back to the header to
 * find the way. The same three links in the same order on all three pages make the group
 * navigable, and `aria-current="page"` is the only thing that changes between them — the
 * control tells a screen reader which page this is, rather than relying on a visual
 * highlight that a high-contrast theme or a screen reader user never sees.
 *
 * Exported so a test can hold all three pages to one navigation instead of pinning three
 * copies of the same markup.
 *
 * @param {string} [current] the page being rendered: "account", "passkeys" or "sessions"
 */
export function accountSubNav(current = "") {
  const links = [
    ["Account", "/account", "account"],
    ["Passkeys", "/account/passkeys", "passkeys"],
    ["Sessions", "/account/sessions", "sessions"],
  ];
  return `<nav class="subnav" aria-label="Account navigation">${links
    .map(([label, href, key]) => `<a href="${href}" ${current === key ? 'aria-current="page"' : ""}>${label}</a>`)
    .join(" · ")}</nav>`;
}
