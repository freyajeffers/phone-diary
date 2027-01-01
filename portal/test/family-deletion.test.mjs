// Deleting a family, and the receipt that proves it.
//
// The portal's part is small and load-bearing: the only control that erases everything is
// drawn for one role, closed by default, confirmed by the family's own name, and replaced
// by a receipt link once the deletion is in flight. Each of those is a sentence or an
// attribute, so each is asserted here rather than in a browser.

import assert from "node:assert/strict";
import test from "node:test";

import { DANGER_FALLBACK_WORDS, dangerConfirmationName } from "../src/lib/portal-controls.js";
import { bundle, route } from "./source-bundle.mjs";
import { deletionReceiptPage, familyDeletionPanel, overviewPage } from "../src/views.js";

const family = { id: "fam1", name: "Winslow household", deletion_state: "active" };
const csrf = "csrf-token";

/** The panel's text, tags stripped, so an assertion is about what a parent reads. */
const textOf = (page) => page.replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim();

const receipt = {
  receipt: {
    v: 1,
    kind: "family_deletion_receipt",
    family_fingerprint: "a".repeat(64),
    requested_at: "2026-12-08T10:00:00Z",
    completed_at: "2026-12-08T10:04:11Z",
    counts: { devices: 2, device_events: 41, archived_device_events: 3, audit_log: 9 },
    audit: { entries: 9, head: "b".repeat(64), broken: 0 },
    key_id: "host-hmac-sha256-v1",
  },
  signature: "c".repeat(64),
  payload_sha256: "d".repeat(64),
  key_id: "host-hmac-sha256-v1",
  schema_version: 1,
  valid: true,
  reason: null,
};

test("a parent is not offered the control that ends the family", () => {
  assert.equal(familyDeletionPanel({ family, csrf, isOwner: false }), "");
});

test("an owner is offered a form that asks for the family's name, not a word", () => {
  const panel = familyDeletionPanel({ family, csrf, isOwner: true });
  assert.match(panel, new RegExp(`action="/f/${family.id}/delete"`));
  assert.match(panel, /name="csrf" value="csrf-token"/);
  assert.match(panel, /name="confirm"/);
  assert.ok(
    panel.includes(`Type <strong>${family.name}</strong> to confirm`),
    "the confirmation names this family, so a parent with two households cannot confuse them",
  );
  assert.match(panel, /<details class="danger-action"/, "the form starts closed, not one click from the page");
});

test("the panel says what it does not delete", () => {
  const text = textOf(familyDeletionPanel({ family, csrf, isOwner: true }));
  assert.match(text, /diary, the phones, the limits, the consents, the invitations and the audit log/);
  // The phone keeps its own encrypted copy; a parent must not read this as a remote wipe.
  assert.match(text, /phone keeps what it already has/);
});

test("a nameless family falls back to a word rather than an empty confirmation", () => {
  const panel = familyDeletionPanel({ family: { ...family, name: "" }, csrf, isOwner: true });
  assert.ok(panel.includes(`Type <strong>${DANGER_FALLBACK_WORDS.family}</strong> to confirm`));
  assert.equal(dangerConfirmationName("", DANGER_FALLBACK_WORDS.family), "DELETE");
});

test("a family name cannot break out of the confirmation label", () => {
  const panel = familyDeletionPanel({
    family: { ...family, name: "<script>alert(1)</script>" },
    csrf,
    isOwner: true,
  });
  assert.ok(!panel.includes("<script>"), "the name is escaped in the label");
  assert.match(panel, /&lt;script&gt;/);
});

test("a pending deletion is a notice: its deadline, its receipt address, and the way back", () => {
  const code = "e".repeat(64);
  const executeAfter = new Date(Date.now() + 72 * 3600 * 1000).toISOString();
  const panel = familyDeletionPanel({
    family: { ...family, deletion_state: "pending_deletion" },
    csrf,
    isOwner: true,
    deletionState: "pending_deletion",
    receiptCode: code,
    status: { receipt_code: code, execute_after: executeAfter, approvals: 1, required_approvals: 2 },
  });
  assert.match(panel, new RegExp(`/deletion-receipt/${code}`));
  assert.ok(!panel.includes('name="confirm"'), "no second confirmation form once the first was accepted");
  assert.match(textOf(panel), /erased/, "it says when the records go");
  assert.match(textOf(panel), /1 of 2 parents have agreed/);
  assert.match(textOf(panel), /Cancel this deletion/, "the owner can take it back until it runs");
});

test("the second parent is offered the signature the notice is waiting for, and only then", () => {
  const pending = {
    family: { ...family, deletion_state: "pending_deletion" },
    csrf,
    isOwner: false,
    isParent: true,
    deletionState: "pending_deletion",
    status: { approvals: 1, required_approvals: 2 },
  };
  assert.match(familyDeletionPanel(pending), /I agree to this deletion/);
  assert.match(familyDeletionPanel(pending), /action="\/f\/[^"]+\/delete\/approve"/);
  assert.ok(
    !familyDeletionPanel({ ...pending, status: { approvals: 2, required_approvals: 2 } }).includes(
      "I agree to this deletion",
    ),
    "no button once both parents have agreed",
  );
  assert.ok(
    !familyDeletionPanel({ ...pending, isOwner: true }).includes("I agree to this deletion"),
    "the owner's approval is the request itself",
  );
});

test("a scheduled deletion without a receipt yet says where it will appear", () => {
  const panel = familyDeletionPanel({
    family,
    csrf,
    isOwner: true,
    deletionState: "pending_deletion",
  });
  assert.match(textOf(panel), /when the notice expires/);
  assert.ok(!textOf(panel).includes("Keep it"), "no receipt address to keep yet");
});

test("the overview draws the panel for an owner, and never for a parent", () => {
  const base = {
    devices: [],
    usage: {},
    family,
    email: "parent@example.com",
    csrf,
    home: null,
    homeStatus: { devices: [] },
    newestFix: null,
  };
  assert.match(overviewPage({ ...base, isOwner: true }), /id="delete-family"/);
  assert.ok(!overviewPage({ ...base, isOwner: false }).includes('id="delete-family"'));
});

test("the receipt reads as a document, not as json", () => {
  const page = deletionReceiptPage({ receipt, code: "e".repeat(64) });
  const text = textOf(page);
  assert.match(page, /<h1>Deletion receipt<\/h1>/);
  assert.match(text, /Diary entries 41/);
  assert.match(text, /Older diary entries 3/);
  assert.match(text, /Family members|Audit entries 9/);
  assert.match(text, /This receipt verifies/);
  assert.ok(page.includes(`<code>${"b".repeat(64)}</code>`), "the chain head is printed in full");
  assert.ok(page.includes(`<code>${"c".repeat(64)}</code>`), "the signature is printed in full");
  assert.match(page, /Download this receipt as JSON/);
  // Nothing personal reaches the page: the receipt has no family id, and the page must
  // not invent one from the address.
  assert.ok(!page.includes(family.id));
});

test("a receipt that does not verify says so instead of looking official", () => {
  const page = deletionReceiptPage({
    receipt: { ...receipt, valid: false, reason: "signature-mismatch" },
  });
  assert.match(textOf(page), /does not verify: the receipt signature does not match/);
  assert.ok(!textOf(page).includes("This receipt verifies."));

  const unknownReasonPage = deletionReceiptPage({
    receipt: { ...receipt, valid: false, reason: "pg_hmac_internal_error_42501" },
  });
  assert.match(textOf(unknownReasonPage), /does not verify: the verification check failed/);
  assert.equal(unknownReasonPage.includes("pg_hmac_internal_error_42501"), false);
});

test("the delete route reads the role, the typed name and the RPC's own answer", () => {
  const handler = route("/f/:familyId/delete", "post");
  assert.match(handler, /familyRole\(/, "the role is read before anything is offered");
  assert.match(handler, /"owner"/);
  assert.match(handler, /typedConfirmationMatches\(/);
  assert.match(handler, /requestFamilyDeletion\(/);
  // A stale token is answered by the central guard, which sends the parent back to the
  // overview with `?error=session` (routes/middleware.js). What this route must not do is
  // keep a second copy of the comparison, which is how one of them drifts from the other.
  assert.doesNotMatch(handler, /formValue\(c, "csrf"\)/);
  assert.match(handler, /flashPath\(/, "a refusal is a sentence on the overview, not a 400 page");

  // The RPC name lives with the other queries, so the handler names a function rather
  // than a string; the string has to exist somewhere or the call would 404.
  assert.match(bundle(), /rpc_request_family_deletion_v1/);
});

test("the delete route never renders a page from the POST", () => {
  const handler = route("/f/:familyId/delete", "post");
  assert.ok(!/html\(/.test(handler), "a POST that renders invites a reload to delete twice");
  assert.ok(
    handler.split("c.redirect(").length - 1 >= 3,
    "every outcome redirects: success, refusal and failure",
  );
});

test("the receipt route is public, and only for a 64-hex code", () => {
  const handler = route("/deletion-receipt/:code", "get");
  assert.match(handler, /anonClient\(/, "the family is gone; there is no session to read as");
  assert.match(handler, /RECEIPT_CODE\.test\(code\)/, "the address shape is checked before a query");
  // The shape itself is a module constant, so it is asserted where it lives.
  assert.match(bundle(), /const RECEIPT_CODE = \/\^\[0-9a-f\]\{64\}\$\//);
  assert.match(handler, /=== "json"/, "the artifact itself is downloadable");
  assert.match(handler, /noindex: true/, "a bearer-token page must not be indexed");
});
