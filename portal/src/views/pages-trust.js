// @ts-check
// Static privacy and security pages generated from docs/trust-docs.md.

import { currentLocale, t } from "../i18n/index.js";
import { TRUST_DOCS } from "../lib/trust-docs-generated.js";

/**
 * Resolve the generated document for the active locale (`es` or `en` fallback).
 * @param {"privacy" | "security"} kind
 */
function resolveTrustDoc(kind) {
  const locale = currentLocale() === "es" ? "es" : "en";
  return TRUST_DOCS[kind][locale];
}

/**
 * Sub-navigation linking Privacy and Security together.
 * @param {"privacy" | "security"} current
 */
function trustSubNav(current) {
  const links = [
    [t("shell.nav.privacy"), "/privacy", "privacy"],
    [t("shell.nav.security"), "/security", "security"],
  ];
  return `<nav class="subnav" aria-label="${t("shell.nav.trust")}">${links
    .map(([label, href, key]) => `<a href="${href}" ${current === key ? 'aria-current="page"' : ""}>${label}</a>`)
    .join(" · ")}</nav>`;
}

/** @param {"privacy" | "security"} kind */
export function trustPageTitle(kind) {
  return resolveTrustDoc(kind).title;
}

export function privacyPage() {
  return `${trustSubNav("privacy")}\n<article class="trust-doc">\n${resolveTrustDoc("privacy").html}\n</article>`;
}

export function securityPage() {
  return `${trustSubNav("security")}\n<article class="trust-doc">\n${resolveTrustDoc("security").html}\n</article>`;
}
