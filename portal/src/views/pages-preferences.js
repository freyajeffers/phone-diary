// @ts-check
// Dedicated display preferences page: language and colour theme, zero JavaScript.

import { USER_LOCALES } from "../i18n/locale.js";
import { currentLocale, t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { sameSitePath } from "../lib/portal-controls.js";

/**
 * The six colour themes offered on `/preferences`, in display order.
 * @type {ReadonlyArray<{id: string, labelKey: string}>}
 */
export const THEME_OPTIONS = Object.freeze([
  { id: "light", labelKey: "shell.theme.light" },
  { id: "dark", labelKey: "shell.theme.dark" },
  { id: "oled", labelKey: "shell.theme.oled" },
  { id: "system", labelKey: "shell.theme.auto" },
  { id: "hc-light", labelKey: "shell.theme.hcLight" },
  { id: "hc-dark", labelKey: "shell.theme.hcDark" },
]);

/**
 * Renders the `/preferences` page body: language selector with submit button,
 * all 6 colour theme links with active-state indication, and a safe return link.
 *
 * @param {{theme?: string, back?: string}} [opts]
 */
export function preferencesPage({ theme = "system", back = "/" } = {}) {
  const locale = currentLocale();
  const safeBack = sameSitePath(back) || "/";
  const selfUrl =
    safeBack !== "/" ? `/preferences?back=${encodeURIComponent(safeBack)}` : "/preferences";

  const languageOptions = USER_LOCALES.map(
    (code) =>
      `<option value="${escapeHtml(code)}"${code === locale ? " selected" : ""}>${escapeHtml(t(`shell.language.${code}`))}</option>`,
  ).join("");

  const themeLinks = THEME_OPTIONS.map(({ id, labelKey }) => {
    const active = id === theme;
    const href = `/theme?set=${encodeURIComponent(id)}&back=${encodeURIComponent(selfUrl)}`;
    return `<a class="prefs-theme-option" href="${escapeHtml(href)}"${active ? ' aria-current="true" data-active="true"' : ""}>
      <span class="prefs-theme-label">${escapeHtml(t(labelKey))}</span>
      ${active ? `<span class="prefs-theme-active">${escapeHtml(t("preferences.active"))}</span>` : ""}
    </a>`;
  }).join("\n");

  return `<p class="back-link"><a href="${escapeHtml(safeBack)}">&larr; ${escapeHtml(t("preferences.back"))}</a></p>
<h1>${escapeHtml(t("preferences.title"))}</h1>
<p class="lede">${escapeHtml(t("preferences.lede"))}</p>

<section class="panel prefs-section" aria-labelledby="prefs-language-heading">
  <h2 id="prefs-language-heading">${escapeHtml(t("shell.languageGroup"))}</h2>
  <p class="meta">${escapeHtml(t("preferences.languageHelp"))}</p>
  <form class="prefs-language-form" method="get" action="/language">
    <input type="hidden" name="back" value="${escapeHtml(selfUrl)}">
    <label for="pref-language">${escapeHtml(t("shell.languageLabel"))}</label>
    <div class="row">
      <select id="pref-language" name="set">${languageOptions}</select>
      <button type="submit">${escapeHtml(t("shell.languageChange"))}</button>
    </div>
  </form>
</section>

<section class="panel prefs-section" aria-labelledby="prefs-theme-heading">
  <h2 id="prefs-theme-heading">${escapeHtml(t("shell.themeGroup"))}</h2>
  <p class="meta">${escapeHtml(t("preferences.themeHelp"))}</p>
  <div class="prefs-themes" role="group" aria-labelledby="prefs-theme-heading">
    ${themeLinks}
  </div>
</section>`;
}
