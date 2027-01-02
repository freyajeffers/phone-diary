// @ts-check
// The page frame every renderer goes through.

import { pendingAsksCount } from "../lib/queries.js";
import { sameSitePath } from "../lib/portal-controls.js";
import { t } from "../i18n/index.js";
import { SIGN_OUT_SLOT, errorPage, layout, signOutForm } from "../views.js";
import { ensureCsrf } from "./session-cookie.js";

/** @param {any} c */
export function html(c, body, status = 200) {
  const theme = c.get("theme") ?? "system";
  // Painted here rather than passed to every layout() call: there are two dozen of
  // them, and one that forgot would be a page that ignores the setting.
  const painted =
    theme === "system"
      ? body
      : body.replace(
          /<html\b([^>]*)>/,
          (/** @type {string} */ _whole, /** @type {string} */ attrs) => `<html${attrs} class="theme-${theme}">`,
        );
  // Same reason, for the sign-out form: layout() cannot mint a token, and every one of
  // those layout() calls would have to pass one. A replacement function, not a string,
  // so a token containing "$" can never be read as a substitution pattern.
  const signed =
    painted.includes(SIGN_OUT_SLOT)
      ? painted.replace(SIGN_OUT_SLOT, () => signOutForm(ensureCsrf(c)))
      : painted;
  // Attach the current GET path as a validated `back` parameter on the header Preferences
  // link so visitors and parents return directly to the page they came from.
  const reqUrl = (() => {
    try {
      const parsed = new URL(c.req.url);
      return sameSitePath(`${parsed.pathname}${parsed.search}`);
    } catch {
      return "";
    }
  })();
  const reqPath = reqUrl.split(/[?#]/, 1)[0];
  const withPrefsBack =
    c.req.method === "GET" &&
    reqUrl &&
    reqPath !== "/preferences" &&
    reqPath !== "/theme" &&
    reqPath !== "/language" &&
    reqPath !== "/sign-out"
      ? signed.replace(
          'href="/preferences"',
          () => `href="/preferences?back=${encodeURIComponent(reqUrl)}"`,
        )
      : signed;
  return c.html(withPrefsBack, status);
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

/**
 * Localized 404 response for a device identifier that does not belong to the
 * signed-in family, preserving the family navigation bar and locale.
 *
 * @param {any} c
 * @param {{ family?: { id?: string }, session?: { email?: string }, current?: string }} opts
 */
export function deviceNotFound(c, { family, session, current } = {}) {
  return html(
    c,
    familyLayout(c, {
      title: t("pageError.notFoundHeading"),
      email: session?.email,
      familyId: family?.id,
      ...(current ? { current } : {}),
      body: errorPage({ message: t("pageError.deviceNotInFamily") }),
    }),
    404,
  );
}
