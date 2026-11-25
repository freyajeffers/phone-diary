import assert from "node:assert/strict";
import { test } from "node:test";

import { magicLinkFailure } from "../src/lib/magic-link.js";

test("a rate limit is temporary, says why, and names the route that works", () => {
  const { status, message } = magicLinkFailure("email rate limit exceeded");
  assert.equal(status, 429);
  assert.match(message, /Continue with Google/);
  assert.match(message, /not set up yet|hourly limit/);
});

test("a malformed address is the parent's typo, not a bad gateway", () => {
  const { status, message } = magicLinkFailure('Email address "parent.test@example.com" is invalid');
  assert.equal(status, 400, "502 told the parent the whole site was down");
  assert.match(message, /typo/);
});

test("anything else stays a provider failure", () => {
  const { status } = magicLinkFailure("smtp connection refused");
  assert.equal(status, 502);
});
