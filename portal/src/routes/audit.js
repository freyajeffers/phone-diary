// @ts-check
// Proof & integrity: the page and the verification bundle it links to (W12-02F).
//
// Both routes are readable by every member of the family — owner, parent and viewer — and
// the bundle route is the same JSON `tools/verify-family-chain.mjs` checks offline. There
// is no write here and no CSRF token, because both are GETs.

import { familyDeletionStatus, verificationBundle } from "../lib/queries.js";
import { integrityPage } from "../views.js";
import { familyLayout, html } from "./page-frame.js";

/**
 * @param {any} c
 * @returns {Promise<Record<string, any>>}
 */
async function loadBundle(c) {
  const family = c.get("family");
  return verificationBundle(c.get("client"), family.id);
}

/** @param {any} c */
export async function getIntegrityPage(c) {
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const bundle = await loadBundle(c);
  // The cooling-off notice is role-blind here (W12-02G): a pending deletion is shown to
  // every member, without the owner's receipt code.
  const deletion = await familyDeletionStatus(c.get("client"), family.id).catch(() => null);

  return html(
    c,
    familyLayout(c, {
      title: `Proof & integrity · ${family.name}`,
      email: session.email,
      familyId: family.id,
      current: "integrity",
      body: integrityPage({ family, role: String(bundle.role ?? ""), bundle, deletion }),
    }),
  );
}

/**
 * The verification bundle as a download.
 *
 * Served as an attachment with `no-store`, so a browser keeps the file the verifier was
 * run against rather than a cached copy from before a new audit entry.
 *
 * @param {any} c
 */
export async function getVerificationBundle(c) {
  /** @type {any} */
  const family = c.get("family");
  const bundle = await loadBundle(c);
  return c.body(JSON.stringify(bundle, null, 2), 200, {
    "content-type": "application/json; charset=utf-8",
    "content-disposition": `attachment; filename="phone-diary-verify-${family.id}.json"`,
    "cache-control": "no-store",
  });
}
