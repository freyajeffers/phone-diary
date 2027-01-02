// @ts-check
// The page frame: layout, navigation, sign-out.

import { escapeHtml } from "../lib/format.js";
import { USER_LOCALES } from "../i18n/locale.js";
import { currentDirection, currentLocale, t, tp } from "../i18n/index.js";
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
      <button type="submit" class="plain">${t("shell.signOut")}</button>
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
  return `<h1>${t("shell.signOutHeading")}</h1>
<p class="lede">${email ? escapeHtml(t("shell.signOutEmail", { email })) : t("shell.signOutThisBrowser")}</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
<form class="stack" method="post" action="/sign-out">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">${t("shell.signOut")}</button>
</form>
<p class="meta">${t("shell.signOutMeta", { sessions: `<a href="/account/sessions">${t("shell.sessionsLink")}</a>` })}</p>
<p class="meta"><a href="/">${t("shell.staySignedIn")}</a></p>`;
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
  const locale = currentLocale();
  const dir = currentDirection(locale);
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
         <a href="/f/${familyId}" ${current === "overview" ? 'aria-current="page"' : ""}>${t("shell.nav.home")}</a>
         <a href="/f/${familyId}/requests" ${current === "requests" ? 'aria-current="page"' : ""}>${t("shell.nav.requests")}${requestsBadge(pendingAsksCount)}</a>
         <a href="/f/${familyId}/household" ${current === "household" ? 'aria-current="page"' : ""}>${t("shell.nav.household")}</a>
         <a href="/f/${familyId}/reports" ${current === "reports" ? 'aria-current="page"' : ""}>${t("shell.nav.reports")}</a>
         <a href="/f/${familyId}/autonomy" ${current === "autonomy" ? 'aria-current="page"' : ""}>${t("shell.nav.autonomy")}</a>
         <a href="/f/${familyId}/audit" ${current === "integrity" || current === "audit" ? 'aria-current="page"' : ""}>${t("shell.nav.integrity")}</a>
         <a href="/account">${t("shell.nav.accountPage")}</a>
         <a href="/docs" ${current === "docs" ? 'aria-current="page"' : ""}>${t("shell.nav.docs")}</a>
       `
    : "";
  const accountLinks = email
    ? `
         <a href="/" ${current === "home" ? 'aria-current="page"' : ""}>${t("shell.nav.home")}</a>
         <a href="/account" ${current === "account" ? 'aria-current="page"' : ""}>${t("shell.nav.accountPage")}</a>
         <a href="/account/passkeys" ${current === "passkeys" ? 'aria-current="page"' : ""}>${t("shell.nav.passkeys")}</a>
         <a href="/account/sessions" ${current === "sessions" ? 'aria-current="page"' : ""}>${t("shell.nav.sessions")}</a>
         <a href="/docs" ${current === "docs" ? 'aria-current="page"' : ""}>${t("shell.nav.docs")}</a>
       `
    : "";
  const nav = familyId
    ? `<details class="nav-drawer">
  <summary>${t("shell.menu")}${requestsBadge(pendingAsksCount)}</summary>
  <nav aria-label="${t("shell.nav.family")}">${familyLinks}</nav>
</details>
     <nav class="bar-nav" aria-label="${t("shell.nav.family")}">${familyLinks}</nav>`
    : email
      ? `<details class="nav-drawer">
  <summary>${t("shell.menu")}</summary>
  <nav aria-label="${t("shell.nav.account")}">${accountLinks}</nav>
</details>
     <nav class="bar-nav" aria-label="${t("shell.nav.account")}">${accountLinks}</nav>`
      : "";

  // The language switch is a GET form on purpose: it stores a preference, not a fact.
  // The theme links beside it are GETs for the same reason, and a prefetcher that flips
  // the reader's language and back is harmless where one that ended a session was not.
  // Only real locales are offered; en-XA and ar-XB are verification probes, not choices.
  const languagePicker = `<details class="picker-menu language-picker">
      <summary aria-label="${t("shell.languageLabel")}: ${t(`shell.language.${locale}`)}">${t(`shell.language.${locale}`)}</summary>
      <div class="picker-list">
        ${USER_LOCALES.map(
          (code) =>
            `<a href="/language?set=${escapeHtml(code)}"${code === locale ? ' data-active="true"' : ""}>${t(`shell.language.${code}`)}</a>`,
        ).join("")}
      </div>
    </details>`;

  return `<!doctype html>
<html lang="${escapeHtml(locale)}" dir="${dir}">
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
<meta name="description" content="${escapeHtml(t("shell.description"))}">
<link rel="stylesheet" href="/assets/portal.css">
</head>
<body>
<a class="skip-link" href="#main-content">${t("shell.skip")}</a>
<header class="bar">
  <a class="brand-link" href="${email ? "/" : "/sign-in"}"><strong>${t("shell.brand")}</strong></a>
  ${nav}
  <span class="who">
    ${languagePicker}
    <!-- Words, not glyphs. The labels used to be ☀ ☾ ● A with title tooltips, which
         are invisible on a touch screen and unreadable at 12 px for the parent this is
         built for; the glyphs survive as decoration only. axe cannot measure the contrast
         of a symbol character — it reports these two as needing review rather than as
         violations — which is why Pa11y's "needs review" results are warnings in this
         repository's gate and not errors. -->
    <details class="picker-menu theme-picker">
      <summary aria-label="${t("shell.themeGroup")}">${t("shell.themeGroup")}</summary>
      <div class="picker-list">
        <a href="/theme?set=system">${t("shell.theme.auto")}</a>
        <a href="/theme?set=light">${t("shell.theme.light")}</a>
        <a href="/theme?set=dark">${t("shell.theme.dark")}</a>
        <a href="/theme?set=oled">${t("shell.theme.oled")}</a>
        <a href="/theme?set=hc-light">${t("shell.theme.hcLight")}</a>
        <a href="/theme?set=hc-dark">${t("shell.theme.hcDark")}</a>
      </div>
    </details>
    ${email ? `<span class="who-text">${escapeHtml(email)}</span> ${SIGN_OUT_SLOT}` : ""}
  </span>
</header>
<main id="main-content">${body}</main>
<footer>${t("shell.footer")} · <a href="/docs">${t("shell.nav.docs")}</a> · <a href="/docs/changelogs">${t("docs.navChangelogs")}</a> · <a href="https://github.com/freyajeffers/phone-diary" rel="noopener noreferrer">GitHub</a></footer>
${scripts}
</body>
</html>`;
}

/** @param {{id: string}} family @param {{id: string}} device @param {string} current */
export function deviceNavigation(family, device, current) {
  const base = `/f/${family.id}/devices/${device.id}`;
  const activityKeys = new Set(["activity", "diary", "stats", "calls", "sms", "files"]);
  const controlsKeys = new Set(["controls", "limits", "advanced", "calendar", "updates"]);
  const settingsKeys = new Set(["settings", "owner", "managed"]);

  const activeGroup = activityKeys.has(current)
    ? "activity"
    : controlsKeys.has(current)
      ? "controls"
      : settingsKeys.has(current)
        ? "settings"
        : current === "status" || current === "overview"
          ? "overview"
          : "";

  const tabs = [
    [t("shell.nav.overview"), base, "overview"],
    [t("shell.nav.activityDiary"), `${base}/diary`, "activity"],
    [t("shell.nav.controlsSafety"), `${base}/controls`, "controls"],
    [t("shell.nav.deviceDanger"), `${base}/settings`, "settings"],
  ];

  const primary = `<nav class="subnav device-tabs" aria-label="${escapeHtml(t("shell.nav.phone"))}">${tabs
    .map(([label, href, key]) => `<a href="${href}"${activeGroup === key ? ' aria-current="page"' : ""}>${escapeHtml(label)}</a>`)
    .join("")}</nav>`;

  let subLinks = null;
  let subLabel = "";
  if (activeGroup === "activity") {
    subLabel = t("shell.nav.activitySections");
    subLinks = [
      [t("shell.nav.diary"), `${base}/diary`, "diary"],
      [t("shell.nav.stats"), `${base}/stats`, "stats"],
      [t("shell.nav.calls"), `${base}/calls`, "calls"],
      [t("shell.nav.sms"), `${base}/sms`, "sms"],
      [t("shell.nav.files"), `${base}/files`, "files"],
    ];
  } else if (activeGroup === "controls") {
    subLabel = t("shell.nav.controlsSections");
    subLinks = [
      [t("shell.nav.quickControls"), `${base}/controls`, "controls"],
      [t("shell.nav.limits"), `${base}/policy`, "limits"],
      [t("shell.nav.advanced"), `${base}/policy/advanced`, "advanced"],
      [t("shell.nav.calendar"), `${base}/calendar`, "calendar"],
      [t("shell.nav.updates"), `${base}/updates`, "updates"],
    ];
  } else if (activeGroup === "settings") {
    subLabel = t("shell.nav.deviceSections");
    subLinks = [
      [t("shell.nav.phoneSettings"), `${base}/settings`, "settings"],
      [t("shell.nav.managedPhone"), `${base}/owner`, "owner"],
      [t("shell.nav.managedGuide"), `${base}/managed`, "managed"],
    ];
  }

  if (!subLinks) return primary;

  const secondary = `<nav class="subnav device-subnav" aria-label="${subLabel}">${subLinks
    .map(([label, href, key]) => `<a href="${href}"${current === key ? ' aria-current="page"' : ""}>${label}</a>`)
    .join(" · ")}</nav>`;

  return `${primary}\n${secondary}`;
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
    [t("shell.nav.thisPhone"), "#device-live-summary"],
    [t("shell.nav.limits"), "#limits"],
    [t("shell.nav.lastSeven"), "#stats"],
    [t("shell.nav.commands"), "#device-live-commands"],
  ];
  return `<nav class="subnav" aria-label="${t("shell.nav.demo")}">${links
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
    [t("shell.nav.accountPage"), "/account", "account"],
    [t("shell.nav.passkeys"), "/account/passkeys", "passkeys"],
    [t("shell.nav.sessions"), "/account/sessions", "sessions"],
  ];
  return `<nav class="subnav" aria-label="${t("shell.nav.accountSections")}">${links
    .map(([label, href, key]) => `<a href="${href}" ${current === key ? 'aria-current="page"' : ""}>${label}</a>`)
    .join(" · ")}</nav>`;
}
