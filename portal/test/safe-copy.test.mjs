// @ts-check
// Unit tests for centralized user-safe error copy in portal/src/lib/safe-copy.js.

import assert from "node:assert/strict";
import test from "node:test";

import {
  DELETION_RECEIPT_UNKNOWN_REASON,
  FORBIDDEN_UI_TOKENS,
  GENERIC_SAFE_ERROR,
  RELEASE_DEFAULT_ERROR,
  custodyRpcErrorSummary,
  deletionReceiptReasonCopy,
  releaseErrorMessage,
  safeErrorMessage,
} from "../src/lib/safe-copy.js";
import { FLASH_KEYS } from "../src/lib/ux-helpers.js";
import { deletionReceiptPage } from "../src/views.js";

test("safeErrorMessage returns a non-empty allowlisted fallback", () => {
  assert.equal(safeErrorMessage(), GENERIC_SAFE_ERROR);
  assert.equal(safeErrorMessage(""), GENERIC_SAFE_ERROR);
  assert.equal(safeErrorMessage("   "), GENERIC_SAFE_ERROR);
  assert.equal(safeErrorMessage(/** @type {any} */ (null)), GENERIC_SAFE_ERROR);
  assert.equal(safeErrorMessage("Try again shortly."), "Try again shortly.");
});

test("custodyRpcErrorSummary maps known RPC errors and never echoes raw backend text", () => {
  const secretLeak = "DETAIL: Key (family_id)=(1111) violates constraint pg_internal_fk";

  const deleteConflict = custodyRpcErrorSummary(
    { code: "PT409", message: "CONFLICT_STATE", details: secretLeak },
    "delete_family",
  );
  assert.match(deleteConflict, /Request the household deletion first/i);
  assert.equal(deleteConflict.includes(secretLeak), false);

  const resetConflict = custodyRpcErrorSummary(
    { code: "PT409", message: "CONFLICT_STATE", details: secretLeak },
    "reset_device",
  );
  assert.match(resetConflict, /not ready to co-sign yet/i);
  assert.equal(resetConflict.includes(secretLeak), false);

  const notFound = custodyRpcErrorSummary(
    { code: "PT404", message: "NOT_FOUND", details: secretLeak },
    "reset_device",
  );
  assert.match(notFound, /not found in this household/i);
  assert.equal(notFound.includes(secretLeak), false);

  const forbidden = custodyRpcErrorSummary(
    { code: "PT403", message: "FORBIDDEN", details: secretLeak },
    "delete_family",
  );
  assert.match(forbidden, /Only an owner or a parent/i);
  assert.equal(forbidden.includes(secretLeak), false);

  const invalid = custodyRpcErrorSummary(
    { code: "PT400", message: "VALIDATION_FAILED", details: secretLeak },
    "delete_family",
  );
  assert.match(invalid, /not valid/i);
  assert.equal(invalid.includes(secretLeak), false);

  const unknown = custodyRpcErrorSummary(
    { code: "42P01", message: "relation \"deletion_jobs\" does not exist", details: secretLeak },
    "delete_family",
  );
  assert.match(unknown, /cannot be co-signed right now/i);
  assert.equal(unknown.includes("deletion_jobs"), false);
  assert.equal(unknown.includes(secretLeak), false);
  assert.equal(unknown.includes("42P01"), false);
});

test("deletionReceiptReasonCopy maps known reasons and sanitizes unknown backend strings", () => {
  assert.equal(deletionReceiptReasonCopy(null), "");
  assert.equal(deletionReceiptReasonCopy(undefined), "");
  assert.equal(deletionReceiptReasonCopy(""), "");
  assert.equal(deletionReceiptReasonCopy("   "), "");

  assert.equal(
    deletionReceiptReasonCopy("payload-changed"),
    "the receipt content does not match its recorded digest",
  );
  assert.equal(
    deletionReceiptReasonCopy("signature-mismatch"),
    "the receipt signature does not match",
  );
  assert.equal(
    deletionReceiptReasonCopy("fingerprint-mismatch"),
    "the receipt does not match the recorded household fingerprint",
  );
  assert.equal(
    deletionReceiptReasonCopy("  SIGNATURE-MISMATCH "),
    "the receipt signature does not match",
  );

  const rawBackendError = "PGRST116: relation public.deletion_receipts failed hmac verification";
  assert.equal(deletionReceiptReasonCopy(rawBackendError), DELETION_RECEIPT_UNKNOWN_REASON);

  const rendered = deletionReceiptPage({
    receipt: {
      valid: false,
      reason: rawBackendError,
      receipt: { counts: {}, audit: {} },
    },
  });
  assert.equal(rendered.includes("PGRST116"), false);
  assert.equal(rendered.includes("deletion_receipts"), false);
  assert.match(rendered, /the verification check failed/);
});

test("releaseErrorMessage maps allowlisted flash keys and falls back safely", () => {
  assert.match(releaseErrorMessage("session"), /form expired/i);
  assert.match(releaseErrorMessage(FLASH_KEYS.releaseGated), /Release 0\.3 is switched off/i);
  assert.match(releaseErrorMessage(FLASH_KEYS.pauseExisting), /pause is already running/i);
  assert.equal(releaseErrorMessage("raw_sql_error_42501"), RELEASE_DEFAULT_ERROR);
  assert.equal(releaseErrorMessage(null), RELEASE_DEFAULT_ERROR);
});

test("FORBIDDEN_UI_TOKENS exports the shared hygiene rule set", () => {
  assert.ok(Array.isArray(FORBIDDEN_UI_TOKENS) && FORBIDDEN_UI_TOKENS.length >= 6);
  for (const rule of FORBIDDEN_UI_TOKENS) {
    assert.equal(typeof rule.id, "string");
    assert.ok(rule.pattern instanceof RegExp);
  }
});
