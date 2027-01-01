// @ts-check
// The page frame every renderer goes through.

import { pendingAsksCount } from "../lib/queries.js";
import { SIGN_OUT_SLOT, layout, signOutForm } from "../views.js";
import { ensureCsrf } from "./session-cookie.js";

/** @param {any} c */
export function html(c, body, status = 200) {
  const chosen = c.get("theme");
  const theme = THEMES.has(chosen) ? chosen : "system";
  // Painted here rather than passed to every layout() call: there are two dozen of
  // them, and one that forgot would be a page that ignores the setting.
  const themed =
    theme === "system"
      ? body
      : body.replace(
          /<html\b([^>]*)>/,
          (/** @type {string} */ _whole, /** @type {string} */ attrs) => `<html${attrs} class="theme-${theme}">`,
        );
  // Expose the active theme link in .theme-group programmatically and visually, including
  // the default `system` theme, while clearing any pre-existing marker on other links.
  const painted = themed.replace(
    /<a href="\/theme\?set=([a-z-]+)" class="theme"(?:\s+aria-current="true")?>/g,
    (/** @type {string} */ _whole, /** @type {string} */ name) =>
      `<a href="/theme?set=${name}" class="theme"${name === theme ? ' aria-current="true"' : ""}>`,
  );
  // Same reason, for the sign-out form: layout() cannot mint a token, and every one of
  // those layout() calls would have to pass one. A replacement function, not a string,
  // so a token containing "$" can never be read as a substitution pattern.
  const signed =
    painted.includes(SIGN_OUT_SLOT)
      ? painted.replace(SIGN_OUT_SLOT, () => signOutForm(ensureCsrf(c)))
      : painted;
  return c.html(signed, status);
}

/**
 * The frame for a page inside a family: `layout()`, plus the number of asks waiting.
 *
 * The count is read from the request rather than passed by each of the twenty-odd
 * family routes. It belongs to the frame — the same badge appears on every one of them —
 * and the `/f/*` guard has already asked the database once for the whole family, so a
 * route that passed its own would be a route that could disagree with the page beside it.
 * A route that used `layout()` directly would be a page where a waiting child is
 * invisible, which is the defect this badge exists to fix; the header test enforces that
 * no family route does.
 *
 * @param {any} c
 * @param {any} opts
 */
export function familyLayout(c, opts) {
  return layout({ ...opts, pendingAsksCount: c.get("pendingAsksCount") ?? 0 });
}

// The themes a `pd_theme` cookie may name. `hc-light` and `hc-dark` are the two the
// stylesheet declares beside the three that were here first; a value outside this set
// falls back to `system`, so a stale or hand-edited cookie can never paint a class the
// stylesheet does not define.
export const THEMES = new Set(["system", "light", "dark", "oled", "hc-light", "hc-dark"]);
