import assert from "node:assert/strict";
import test from "node:test";

import { redactVerificationCodes } from "../src/lib/verification-code.js";

const REDACTED = "[REDACTED_VERIFICATION_CODE]";

test("masks a forward verification-code shape while preserving its context", () => {
  assert.equal(
    redactVerificationCodes("Your verification code is 483920"),
    `Your verification code is ${REDACTED}`,
  );
  assert.equal(
    redactVerificationCodes("Use code: 123456 to continue"),
    `Use code: ${REDACTED} to continue`,
  );
});

test("masks a reverse verification-code shape while preserving its context", () => {
  assert.equal(
    redactVerificationCodes("Your 884422 is your code"),
    `Your ${REDACTED} is your code`,
  );
  assert.equal(
    redactVerificationCodes("123456 is your verification code"),
    `${REDACTED} is your verification code`,
  );
});

test("masks a bare 2FA context", () => {
  assert.equal(redactVerificationCodes("2FA: 884422"), `2FA: ${REDACTED}`);
});

test("does not redact a nearby number without verification-code grammar", () => {
  const text = "The code for order 123456 is ready; keep it for support.";
  assert.equal(redactVerificationCodes(text), text);
});

test("leaves the source string unchanged", () => {
  const text = "Your verification code is 483920";
  assert.equal(redactVerificationCodes(text), `Your verification code is ${REDACTED}`);
  assert.equal(text, "Your verification code is 483920");
});
