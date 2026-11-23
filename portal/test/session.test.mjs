import { test } from "node:test";
import assert from "node:assert/strict";
import { normaliseSession, encodeSession, decodeSession } from "../src/session.js";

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

test("an already-flat session is left alone", () => {
  const flat = normaliseSession({
    access_token: "a", refresh_token: "r", expires_at: 1,
    email: "parent@example.com", user_id: "u-1",
  });
  assert.deepEqual(flat, {
    access_token: "a", refresh_token: "r", expires_at: 1,
    email: "parent@example.com", user_id: "u-1",
  });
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
