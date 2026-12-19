// @ts-check
// Asking for a family to be deleted, and reading the receipt afterwards.

import {
  DANGER_FALLBACK_WORDS,
  dangerConfirmationName,
  typedConfirmationMatches,
} from "../lib/portal-controls.js";
import { deletionReceipt, familyRole, requestFamilyDeletion, cancelFamilyDeletion, approveFamilyDeletion } from "../lib/queries.js";
import { FLASH_KEYS, flashPath } from "../lib/ux-helpers.js";
import { anonClient } from "../session.js";
import { deletionReceiptPage, errorPage, layout, notFoundPage } from "../views.js";
import { formValue } from "./form-values.js";
import { html } from "./page-frame.js";

/** A receipt address: 32 random bytes, lower-case hex, and nothing else. */
const RECEIPT_CODE = /^[0-9a-f]{64}$/;

/** The query key a deletion places beside the other notices. */
export const DELETION_NOTICE = FLASH_KEYS.deletionRequested;

/**
 * The one destructible control that erases the portal's copy of a family.
 *
 * Three checks, in the order a person would meet them: the form's token, the person's
 * role, and the typed name. The role and the name are checked again by the RPC — this
 * copy exists so a refusal comes back as a sentence on the page the form lives on,
 * instead of a 400 from the database that says nothing a parent can act on.
 *
 * The redirect, not a rendered page: this form is shared by the overview, and a POST that
 * renders invites a reload to delete twice.
 */
export async function postFamilyDelete(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const back = `/f/${family.id}`;

  // A parent may run the household; only the owner may end it. The membership read is
  // the same one the page uses to decide whether to draw the form at all.
  if ((await familyRole(client, family.id, session.user_id)) !== "owner") {
    return c.redirect(flashPath(back, { error: "delete-forbidden" }), 303);
  }

  const typed = formValue(c, "confirm");
  const expected = dangerConfirmationName(family.name, DANGER_FALLBACK_WORDS.family);
  if (!typedConfirmationMatches(typed, expected)) {
    return c.redirect(flashPath(back, { error: "confirm-family" }), 303);
  }

  const { error } = await requestFamilyDeletion(client, family.id, typed);
  if (error) {
    // A latched (split-custody) household refuses a destructive request until the other
    // parent's key has co-signed it. The co-sign page is the one step that changes the
    // answer; the code map below would otherwise call this "delete-forbidden" and tell an
    // owner they are not the owner.
    if (String(error.message ?? "") === "PARENT_COSIGNATURE_REQUIRED") {
      return c.redirect(
        `/f/${family.id}/custody/cosign?action=delete_family&return=${encodeURIComponent(back)}`,
        303,
      );
    }
    const code = String(error.code ?? "");
    // A host with no receipt key refuses the request before marking anything, and that is
    // an operator problem: the sentence says so rather than "try again", which would be
    // advice that cannot work.
    const key =
      code === "PT400" ? "confirm-family"
        : code === "PT403" ? "delete-forbidden"
          : code === "PT500" ? "delete-no-key"
            : "delete-failed";
    return c.redirect(flashPath(back, { error: key }), 303);
  }

  return c.redirect(flashPath(back, { notice: DELETION_NOTICE }), 303);
}

/**
 * Taking a deletion back.
 *
 * The owner asked for it, so the owner can unmake it — until it runs. The RPC decides which
 * of those two moments it is; this handler only turns the answer into a sentence.
 *
 * @param {any} c
 */
export async function postFamilyDeleteCancel(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const back = `/f/${family.id}`;

  if ((await familyRole(client, family.id, session.user_id)) !== "owner") {
    return c.redirect(flashPath(back, { error: "delete-forbidden" }), 303);
  }

  const { error } = await cancelFamilyDeletion(client, family.id);
  if (error) {
    const message = String(error.message ?? "");
    const key =
      message === "CONFLICT_STATE" ? "delete-too-late"
        : String(error.code ?? "") === "PT404" ? "delete-not-pending"
          : "delete-failed";
    return c.redirect(flashPath(back, { error: key }), 303);
  }

  return c.redirect(flashPath(back, { notice: FLASH_KEYS.deletionCancelled }), 303);
}

/**
 * The other parent agreeing to a deletion the owner asked for.
 *
 * A household with two parents needs both of them; the server decides that, and refuses the
 * request when the household has only one parent at all. The page draws the button only when
 * there is something to agree to, so a refusal here is a race rather than the usual path.
 *
 * @param {any} c
 */
export async function postFamilyDeleteApprove(c) {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const back = `/f/${family.id}`;

  const { error } = await approveFamilyDeletion(client, family.id);
  if (error) {
    const message = String(error.message ?? "");
    // Split custody is a different answer from "you are not allowed": the approval is not
    // refused for good, it is waiting for the hardware half. The parent is sent to the
    // co-sign step and comes back to approve, which is the only order the trigger accepts.
    if (message === "PARENT_COSIGNATURE_REQUIRED") {
      return c.redirect(
        `/f/${family.id}/custody/cosign?action=delete_family&return=${encodeURIComponent(back)}`,
        303,
      );
    }
    const key =
      message === "ALREADY_APPROVED" ? "approve-already"
        : message === "FORBIDDEN" || String(error.code ?? "") === "PT403" ? "approve-forbidden"
          : message === "NOT_FOUND" || String(error.code ?? "") === "PT404" ? "delete-not-pending"
            : "approve-failed";
    return c.redirect(flashPath(back, { error: key }), 303);
  }

  return c.redirect(flashPath(back, { notice: FLASH_KEYS.deletionApproved }), 303);
}

/**
 * A finished deletion's receipt, by the code the owner was given.
 *
 * No session: by the time a receipt exists, the family it describes has no members left
 * to authenticate as. The code is 32 random bytes handed to one person, which is the same
 * shape of credential as a restore code and is treated the same way — unguessable, not
 * enumerable, and useless for anything but reading this one document.
 *
 * `?format=json` is the artifact itself; the HTML is the reading of it.
 */
export async function getDeletionReceipt(c) {
  const code = String(c.req.param("code") ?? "").toLowerCase();
  if (!RECEIPT_CODE.test(code)) {
    return html(c, layout({ title: "Not found", body: notFoundPage(), noindex: true }), 404);
  }

  let receipt;
  try {
    receipt = await deletionReceipt(anonClient(), code);
  } catch (error) {
    // @ts-expect-error — the Supabase client's error carries the SQLSTATE.
    const sqlState = String(error?.code ?? "");
    if (sqlState === "PT404") {
      return html(c, layout({ title: "Not found", body: notFoundPage(), noindex: true }), 404);
    }
    // A missing host key is not this reader's fault and not a 404: the receipt may exist
    // and simply cannot be checked. Saying so is better than a page that looks forged.
    return html(
      c,
      layout({
        title: "Receipt unavailable",
        noindex: true,
        body: errorPage({
          heading: "This receipt cannot be checked",
          message:
            "The server has no receipt key configured, so it cannot verify what it stored. Ask whoever runs this portal to set it, then reload this page.",
          actionHref: "/",
          actionLabel: "Portal home",
        }),
      }),
      503,
    );
  }

  if (c.req.query("format") === "json") {
    // The reading is the same document; the file is named for the code so two receipts
    // cannot overwrite each other in a downloads folder.
    c.header(
      "content-disposition",
      `attachment; filename="phone-diary-deletion-${code.slice(0, 12)}.json"`,
    );
    return c.json(receipt);
  }

  return html(
    c,
    layout({ title: "Deletion receipt", body: deletionReceiptPage({ receipt, code }), noindex: true }),
  );
}
