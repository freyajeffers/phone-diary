// @ts-check
// What a refusal looks like to the parent who gets it.
//
// A Class D read is refused by the database with a SQLSTATE and the word FORBIDDEN, and
// the portal used to let that word become the answer: a 500 on the diary, a 503 on the
// call log, a raw error=FORBIDDEN in a redirect URL. None of those is a sentence a
// parent can act on, and the 500/503 also read as "the portal is broken" when the truth
// is "this account is a viewer". This module is the one place that translates the
// database's refusal into the portal's own answer.
//
// The distinction that matters is 403 versus 404:
//   403 — the account can see this household (it passed the family guard) but not this
//         phone's records, because it is a viewer. Say so plainly; there is a way to
//         ask for more access.
//   404 — the phone is not in this family, or the record is gone. Do not confirm
//         existence to somebody who should not know it.
// A failure that is neither (the audit chain is down, the RPC is not serving) stays a 503
// or a 500 exactly as it was: a refusal is not a fault, and a fault must not be hidden
// behind a permission sentence.

import { t } from "../i18n/index.js";
import { accessDeniedPage } from "../views/errors.js";
import { familyLayout, html } from "../routes/page-frame.js";

/**
 * Classify the error a PostgREST/Supabase client carries from a refused RPC.
 *
 * The database raises `PT403`/`FORBIDDEN` for a role refusal and `PT404`/`NOT_FOUND` for
 * a non-member or a missing device, and PostgREST sometimes surfaces the message alone
 * without the code. Matching both keeps the answer right when a proxy or a newer client
 * drops one of the two.
 *
 * @param {any} error
 * @returns {"forbidden" | "not_found" | null}
 */
export function denialKind(error) {
  const code = String(error?.code ?? "");
  const message = String(error?.message ?? "");
  if (code === "PT403" || message.includes("FORBIDDEN")) return "forbidden";
  if (code === "PT404" || message.includes("NOT_FOUND")) return "not_found";
  return null;
}

/** @param {any} error */
export function isForbidden(error) {
  return denialKind(error) === "forbidden";
}

/** @param {any} error */
export function isNotFound(error) {
  return denialKind(error) === "not_found";
}

/**
 * The stable code a refused restore-code POST redirects back with.
 *
 * The route must not put the database's message in the URL: a redirect is stored in the
 * browser's history and in any Referer that follows it, and a live refusal is not a
 * sentence. The code is looked up in the catalog on the phone's page, so the parent gets
 * the same sentence she would get from any other refused form.
 *
 * @param {any} error
 */
export function restoreErrorCode(error) {
  if (isForbidden(error)) return "restore-forbidden";
  if (isNotFound(error)) return "restore-not-found";
  return "restore-failed";
}

/**
 * The 403 page for a viewer who reached a page she may not open.
 *
 * @param {any} c the Hono context (session and family are on it)
 * @param {{reason: string, family: any, device: any, current?: string, backHref?: string}} opts
 */
export function denialPage(c, { reason, family, device, current = "diary", backHref } = {}) {
  const session = c.get("session");
  return html(
    c,
    familyLayout(c, {
      title: t("accessDenied.heading"),
      email: session?.email ?? "",
      familyId: family.id,
      current,
      body: accessDeniedPage({
        reason,
        backHref: backHref ?? `/f/${family.id}/devices/${device.id}`,
        backLabel: t("accessDenied.backToPhone"),
      }),
    }),
    403,
  );
}

/**
 * The 403 answer for a route whose body is a file, not a page.
 *
 * @param {any} c
 * @param {string} reason
 */
export function denialJson(c, reason) {
  return c.json({ error: "forbidden", message: t(`accessDenied.${reason}`) }, 403);
}