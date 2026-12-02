import { test } from "node:test";
import assert from "node:assert/strict";
import { normaliseSession, encodeSession, decodeSession, sessionUserAgent } from "../src/session.js";

test("session user-agent metadata is bounded and normalized", () => {
  assert.equal(sessionUserAgent("  Chromium/131\n"), "Chromium/131");
  assert.equal(sessionUserAgent("x".repeat(250)).length, 200);
  assert.equal(sessionUserAgent(null), "");
});

// A parent who signs in with Google used to reach the portal with no email and no
// "Sign out" in the header, because the session was stored in Supabase's nested shape
// and read in the portal's flat one. It looked correct only after an hourly refresh.
test("a nested supabase session is flattened", () => {
  const flat = normaliseSession({
    access_token: "a", refresh_token: "r", expires_at: 1,
    user: { email: "parent@example.com", id: "u-1" },
  });
  assert.equal(flat.email, "parent@example.com");
  assert.equal(flat.user_id, "u-1");
});

test("an already-flat session keeps its fields, and gains an empty sid", () => {
  const flat = normaliseSession({
    access_token: "a", refresh_token: "r", expires_at: 1,
    email: "parent@example.com", user_id: "u-1",
  });
  // `sid` is always present so callers can read it without a guard; empty means "this
  // cookie predates server-side sessions" and is upgraded on first use.
  assert.deepEqual(flat, {
    access_token: "a", refresh_token: "r", expires_at: 1,
    email: "parent@example.com", user_id: "u-1", sid: "",
  });
});

test("the session id survives the cookie round trip", () => {
  // The whole revocation story depends on this: if the id is dropped on decode, every
  // request reports an unknown session and sign-out has nothing to revoke.
  const cookie = encodeSession({
    access_token: "a", refresh_token: "r", expires_at: 1,
    email: "parent@example.com", user_id: "u-1", sid: "11111111-2222-3333-4444-555555555555",
  });
  const back = decodeSession(cookie);
  assert.equal(back.sid, "11111111-2222-3333-4444-555555555555");
  assert.equal(back.email, "parent@example.com");
});

test("a session with no user at all still has the fields", () => {
  const flat = normaliseSession({ access_token: "a", refresh_token: "r" });
  assert.equal(flat.email, "");
  assert.equal(flat.user_id, "");
});

test("the round trip keeps identity, including for old cookies", () => {
  const cookie = encodeSession({
    access_token: "a", refresh_token: "r", expires_at: 1,
    user: { email: "parent@example.com", id: "u-1" },
  });
  const back = decodeSession(cookie);
  assert.equal(back.email, "parent@example.com");
  assert.equal(back.user_id, "u-1");
});
