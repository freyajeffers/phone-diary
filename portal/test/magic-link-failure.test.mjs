import assert from "node:assert/strict";
import { test } from "node:test";

import { magicLinkFailure } from "../src/lib/magic-link.js";

// GoTrue answers 429 (or `over_email_send_rate_limit`) when its mailer cannot send. The
// parent must be told, and pointed at the route that needs no mail — not told to wait,
// because waiting does not create an SMTP server.
test("a rate limit becomes a sentence that names Google", () => {
  for (const raw of ["email rate limit exceeded", "429", "over_email_send_rate_limit"]) {
    const failure = magicLinkFailure(raw);
    assert.ok(failure, `no failure mapped for ${raw}`);
    assert.match(failure.message, /Google/);
    assert.match(failure.message, /mail service/);
    assert.doesNotMatch(failure.message, /^Could not send the link/);
  }
});

test("a rejected address is not reported as a mail failure", () => {
  const failure = magicLinkFailure("Unable to validate email address: invalid format");
  assert.match(failure.message, /typo/);
  assert.doesNotMatch(failure.message, /mail service/);
});

test("anything else is surfaced rather than swallowed", () => {
  const failure = magicLinkFailure("connection refused");
  assert.match(failure.message, /Could not send the link/);
});
