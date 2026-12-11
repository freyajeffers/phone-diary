import { test } from "node:test";
import assert from "node:assert/strict";
import { config } from "../src/env.js";
import {
  normaliseSession,
  encodeSession,
  decodeSession,
  refreshSession,
  sessionUserAgent,
} from "../src/session.js";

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

// A parent who signs in with Google used to reach the portal with no email and no
// "Sign out" in the header, because the session was stored in Supabase's nested shape
// and read in the portal's flat one. It looked correct only after an hourly refresh.
test("the round trip flattens a nested session, and refuses one from before the seal", () => {
  const cookie = encodeSession({
    access_token: "a", refresh_token: "r", expires_at: 1,
    user: { email: "parent@example.com", id: "u-1" },
  });
  const back = decodeSession(cookie);
  assert.equal(back.email, "parent@example.com");
  assert.equal(back.user_id, "u-1");
  // The pre-seal format (base64url of the same JSON) is not a cookie this portal issues
  // any more; `session-aead.test.mjs` owns the enumerable cases.
  const legacy = Buffer.from(JSON.stringify({ access_token: "a", refresh_token: "r" }), "utf8").toString("base64url");
  assert.equal(decodeSession(legacy), null);
});

// ---------------------------------------------------------------------------
// Refresh outcomes. These three cases used to be two: a failed request and a refused
// token both came back as `null`, so an auth server that was merely down signed the
// parent out — and, because the rejection escaped `loadSession`, answered 500 on
// `/account/passkeys` instead of showing the page's own "temporarily unavailable" state.
// ---------------------------------------------------------------------------

/** @param {() => Promise<any>} fake */
async function withFetch(fake, run) {
  const original = globalThis.fetch;
  globalThis.fetch = fake;
  try {
    return await run();
  } finally {
    globalThis.fetch = original;
  }
}

test("a refresh that never reaches the server is not a refusal", async () => {
  const result = await withFetch(
    async () => {
      throw new TypeError("fetch failed");
    },
    () => refreshSession("r"),
  );
  assert.deepEqual(result, { status: "unreachable" });
});

test("a refused refresh token is a refusal, and says so", async () => {
  const result = await withFetch(async () => new Response("{}", { status: 400 }), () =>
    refreshSession("r"),
  );
  assert.deepEqual(result, { status: "refused" });
});

test("a broken auth server is unreachable, not a verdict on the session", async () => {
  for (const status of [429, 500, 502, 503]) {
    const result = await withFetch(async () => new Response("oops", { status }), () =>
      refreshSession("r"),
    );
    assert.deepEqual(result, { status: "unreachable" }, `status ${status}`);
  }
});

test("a 200 without a token is a broken server, not a sign-out", async () => {
  const result = await withFetch(
    async () => new Response(JSON.stringify({ user: { id: "u-1" } }), { status: 200 }),
    () => refreshSession("r"),
  );
  assert.deepEqual(result, { status: "unreachable" });
});

test("a successful refresh returns the flat session the rest of the portal reads", async () => {
  let seenUrl = "";
  let seenBody = "";
  const result = await withFetch(
    async (url, init) => {
      seenUrl = String(url);
      seenBody = String(init?.body ?? "");
      return new Response(
        JSON.stringify({
          access_token: "new-access",
          refresh_token: "new-refresh",
          expires_at: 1_900_000_000,
          user: { email: "parent@example.com", id: "u-1" },
        }),
        { status: 200 },
      );
    },
    () => refreshSession("old-refresh"),
  );
  assert.equal(seenUrl, `${config.supabaseUrl}/auth/v1/token?grant_type=refresh_token`);
  assert.deepEqual(JSON.parse(seenBody), { refresh_token: "old-refresh" });
  assert.equal(result.status, "refreshed");
  assert.deepEqual(result.session, {
    access_token: "new-access",
    refresh_token: "new-refresh",
    expires_at: 1_900_000_000,
    email: "parent@example.com",
    user_id: "u-1",
  });
});
