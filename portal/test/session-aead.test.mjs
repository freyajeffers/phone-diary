// The session cookie is an AEAD envelope now, not base64 of JSON.
//
// These cases are the ones that used to be true only by convention: that a cookie could
// not be edited, that a field could not be removed, that a payload from another cookie
// (or another deployment) could not be moved here. Each of them is answered by the GCM tag
// rather than by a parser being careful, and each failure has to end as "sign in again"
// rather than as a half-valid session.

import assert from "node:assert/strict";
import { randomBytes } from "node:crypto";
import test from "node:test";

import { config } from "../src/env.js";
import {
  decodeSession,
  encodeSession,
  normaliseSession,
  sessionAad,
} from "../src/session.js";
import { looksSealed, openPayload, sealPayload } from "../src/lib/session-seal.js";

const SESSION = {
  access_token: "access-token-value",
  refresh_token: "refresh-token-value",
  expires_at: 1_900_000_000,
  email: "parent@example.com",
  user_id: "11111111-1111-1111-1111-111111111111",
  sid: "22222222-2222-2222-2222-222222222222",
};

test("the cookie is a sealed envelope, not readable text", () => {
  const value = encodeSession(SESSION);
  assert.ok(looksSealed(value), "value should carry the seal version prefix");
  // The tokens must not appear anywhere in the value — and neither must the account id.
  for (const secret of [SESSION.access_token, SESSION.refresh_token, SESSION.email, SESSION.sid]) {
    assert.ok(!value.includes(secret), `${secret} leaked into the cookie`);
  }
  // Nor may it decode to JSON: the previous format was base64url of exactly that.
  const decoded = Buffer.from(value, "base64url").toString("utf8");
  assert.equal(decoded.includes("access_token"), false);
});

test("a sealed cookie round-trips every field, including the session row id", () => {
  assert.deepEqual(decodeSession(encodeSession(SESSION)), normaliseSession(SESSION));
});

test("a single flipped byte is refused", () => {
  const value = encodeSession(SESSION);
  const parts = value.split(".");
  // Flip a character in the ciphertext rather than the tag, so the case proves the tag is
  // checked over the body and not only over itself.
  const body = parts[2];
  const flipped = `${body.slice(0, 4)}${body[4] === "A" ? "B" : "A"}${body.slice(5)}`;
  assert.equal(decodeSession([parts[0], parts[1], flipped, parts[3]].join(".")), null);
});

test("a rewritten auth tag is refused", () => {
  const value = encodeSession(SESSION);
  const parts = value.split(".");
  const tag = `${parts[3].slice(0, 2)}${parts[3][2] === "A" ? "B" : "A"}${parts[3].slice(3)}`;
  assert.equal(decodeSession([parts[0], parts[1], parts[2], tag].join(".")), null);
});

test("a payload sealed for another cookie is not this cookie", () => {
  const elsewhere = sealPayload(SESSION, config.sessionKey, "session|__Host-pd_stepup");
  assert.equal(decodeSession(elsewhere), null, "the AAD binds the payload to its cookie");
  // And the honest one still works, so the case above is about the binding rather than a
  // broken key.
  assert.ok(decodeSession(encodeSession(SESSION)));
});

test("a payload sealed with another key is refused", () => {
  const other = sealPayload(SESSION, randomBytes(32), sessionAad());
  assert.equal(decodeSession(other), null);
});

test("the old unsigned format is refused rather than honoured for a while", () => {
  const legacy = Buffer.from(JSON.stringify(SESSION), "utf8").toString("base64url");
  assert.equal(
    decodeSession(legacy),
    null,
    "an unsealed cookie let its holder choose which session row it named",
  );
});

test("truncated, empty and foreign values are refused", () => {
  const value = encodeSession(SESSION);
  const parts = value.split(".");
  for (const candidate of [
    "",
    ".",
    value.slice(0, value.length - 8),
    [parts[0], parts[1], parts[2]].join("."),
    [parts[0], parts[1], parts[2], parts[3], "extra"].join("."),
    [parts[0], "", parts[2], parts[3]].join("."),
    [parts[0], parts[1], "", parts[3]].join("."),
    // Version drift: a payload from a later format must be refused, not misread.
    ["pd2", parts[1], parts[2], parts[3]].join("."),
    // Characters that are not base64url at all.
    [parts[0], "!!!!", parts[2], parts[3]].join("."),
  ]) {
    assert.equal(decodeSession(candidate), null, `refused: ${JSON.stringify(candidate)}`);
  }
});

test("a sealed payload that authenticates but is not an object is not a session", () => {
  // GCM proves the bytes came from this key; it does not promise they are the shape a
  // caller needs. A scalar payload opens as "not an object" and must not become a session.
  const scalar = sealPayload("not-a-session", config.sessionKey, sessionAad());
  assert.equal(decodeSession(scalar), null);
  assert.equal(openPayload(scalar, config.sessionKey, sessionAad()), null);
  // A sealed object without an access token is equally unusable.
  const empty = sealPayload({ sid: "x" }, config.sessionKey, sessionAad());
  assert.equal(decodeSession(empty), null);
});

test("each sealing is distinct, so the cookie is not a deterministic function of the session", () => {
  // A predictable value would let an observer recognise "the same session" across
  // requests, and would make a captured cookie replayable into a chosen one.
  assert.notEqual(encodeSession(SESSION), encodeSession(SESSION));
});
