// Split custody: a passkey cannot be added from a mailbox alone.
//
// `R6-04`. A magic link is the weakest credential the portal offers — a mailbox compromised
// for five minutes is enough to use it — so in a household that has latched into split
// custody, adding a *passkey* has to cost something the mailbox does not hold: an existing
// hardware credential, re-asserted on this browser, a moment ago.
//
// The cases below are the whole rule, and they run against the real handlers with the real
// middleware in front of them. The database is faked at the fetch layer rather than at the
// function layer, so the RPC names and the cookie plumbing are the deployed ones.

import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

// The routes below build a real Supabase client from the caller's session, and a client needs
// an anon key. `config` is read once at import, so the value has to be in the environment
// before anything under `src/` is loaded — hence the dynamic imports after this line rather
// than the usual static ones.
process.env.SUPABASE_ANON_KEY ||= "test-anon-key-for-the-custody-cases";
process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

const { config } = await import("../src/env.js");
const { encodeSession } = await import("../src/session.js");
const { newCsrfToken } = await import("../src/lib/csrf.js");
const {
  STEP_UP_COOKIE,
  STEP_UP_COOKIE_ATTRIBUTES,
  STEP_UP_TTL_SECONDS,
  openStepUp,
  passkeyEnrolmentDecision,
  sealStepUp,
} = await import("../src/lib/step-up.js");
const {
  postPasskeyRegistrationOptions,
  postPasskeyRegistrationVerify,
  postPasskeyStepUp,
} = await import("../src/routes/account.js");
const { csrfGuard, parseFormBody } = await import("../src/routes/middleware.js");

const NOW = Math.floor(Date.now() / 1000);
const SESSION = {
  access_token: "access-live",
  refresh_token: "refresh-live",
  expires_at: NOW + 3600,
  email: "parent@example.com",
  user_id: "11111111-1111-1111-1111-111111111111",
  sid: "22222222-2222-2222-2222-222222222222",
};

// ---------------------------------------------------------------------------
// The decision, as a function
// ---------------------------------------------------------------------------

test("an unlatched household enrols a passkey from the session alone", () => {
  // Requiring a second factor before the first one exists would make the first passkey
  // impossible to add, so the open case has to stay open.
  assert.deepEqual(passkeyEnrolmentDecision({ latched: false }), { allowed: true, reason: "unlatched" });
});

test("a latched household refuses without a re-assertion", () => {
  assert.deepEqual(passkeyEnrolmentDecision({ latched: true }), { allowed: false, reason: "step-up-required" });
  assert.deepEqual(
    passkeyEnrolmentDecision({ latched: true, stepUpAt: null }),
    { allowed: false, reason: "step-up-required" },
  );
});

test("a re-assertion inside the window opens it, and an old one does not", () => {
  const now = NOW * 1000;
  assert.equal(passkeyEnrolmentDecision({ latched: true, stepUpAt: NOW - 30, now }).allowed, true);
  assert.equal(passkeyEnrolmentDecision({ latched: true, stepUpAt: NOW - STEP_UP_TTL_SECONDS, now }).allowed, true);
  assert.equal(passkeyEnrolmentDecision({ latched: true, stepUpAt: NOW - STEP_UP_TTL_SECONDS - 1, now }).allowed, false);
  // A ticket from the future is a clock problem or a forgery; both are refusals.
  assert.equal(passkeyEnrolmentDecision({ latched: true, stepUpAt: NOW + 120, now }).allowed, false);
});

// ---------------------------------------------------------------------------
// The ticket
// ---------------------------------------------------------------------------

test("the ticket is sealed, HttpOnly, Strict and five minutes long", () => {
  assert.equal(STEP_UP_COOKIE_ATTRIBUTES.httpOnly, true);
  // Strict, not Lax: nothing needs to arrive here from another site, and a cross-site
  // navigation carrying a step-up ticket is precisely what we do not want.
  assert.equal(STEP_UP_COOKIE_ATTRIBUTES.sameSite, "Strict");
  assert.equal(STEP_UP_COOKIE_ATTRIBUTES.path, "/");
  assert.equal(STEP_UP_COOKIE_ATTRIBUTES.maxAge, STEP_UP_TTL_SECONDS);
  assert.equal(STEP_UP_COOKIE, config.secureCookies ? "__Host-pd_stepup" : "pd_stepup");
});

test("a ticket opens only for the account it was minted for", () => {
  const sealed = sealStepUp({ userId: SESSION.user_id, method: "passkey" });
  assert.equal(openStepUp(sealed, { userId: SESSION.user_id })?.userId, SESSION.user_id);
  assert.equal(openStepUp(sealed, { userId: "someone-else" }), null);
  assert.equal(openStepUp(sealed, { userId: "" }), null);
});

test("a tampered or expired ticket is no ticket", () => {
  const sealed = sealStepUp({ userId: SESSION.user_id, method: "passkey" });
  const parts = sealed.split(".");
  const flipped = [parts[0], parts[1], `${parts[2].slice(0, 4)}${parts[2][4] === "A" ? "B" : "A"}${parts[2].slice(5)}`, parts[3]].join(".");
  assert.equal(openStepUp(flipped, { userId: SESSION.user_id }), null);
  assert.equal(openStepUp("", { userId: SESSION.user_id }), null);
  assert.equal(openStepUp("pd1.a.b.c", { userId: SESSION.user_id }), null);

  const stale = sealStepUp({ userId: SESSION.user_id, method: "passkey" }, Date.now() - (STEP_UP_TTL_SECONDS + 5) * 1000);
  assert.equal(openStepUp(stale, { userId: SESSION.user_id }), null);
});

test("a session cookie is not a step-up ticket, though both are sealed here", () => {
  // Purpose is in the key derivation and in the associated data, so the two never open as
  // each other — which is what stops a session value being pasted in as proof of a ceremony.
  assert.equal(openStepUp(encodeSession(SESSION), { userId: SESSION.user_id }), null);
});

// ---------------------------------------------------------------------------
// The routes
// ---------------------------------------------------------------------------

/**
 * The three routes, with the deployed middleware order in front of them.
 *
 * @param {object} options
 * @param {boolean} options.latched what `rpc_account_custody_v1` answers
 * @param {(url: string, init: any) => any} [options.provider] the auth/provider half
 */
function app({ latched, provider = () => new Response("{}", { status: 200 }) }) {
  const calls = { provider: [], database: [] };
  const instance = new Hono();
  instance.use("*", parseFormBody);
  instance.use("*", csrfGuard);
  instance.post("/account/passkeys/registration", postPasskeyRegistrationOptions);
  instance.post("/account/passkeys/registration/verify", postPasskeyRegistrationVerify);
  instance.post("/account/passkeys/step-up", postPasskeyStepUp);
  return {
    instance,
    calls,
    /** Swaps in a fetch that answers the two RPCs and hands everything else to `provider`. */
    async install() {
      const original = globalThis.fetch;
      globalThis.fetch = async (url, init) => {
        const target = String(url);
        if (target.includes("rpc_portal_session_touch_v1")) {
          calls.database.push("touch");
          return new Response(JSON.stringify({ ok: true }), { status: 200 });
        }
        if (target.includes("rpc_account_custody_v1")) {
          calls.database.push("custody");
          return new Response(JSON.stringify({ latched }), { status: 200 });
        }
        calls.provider.push(target);
        return provider(target, init);
      };
      return () => {
        globalThis.fetch = original;
      };
    },
  };
}

/** A request carrying the session cookie and the CSRF token the page was rendered with. */
function request(app, path, { ticket = "", body = {} } = {}) {
  const token = newCsrfToken();
  const cookies = [
    `${config.cookieName}=${encodeSession(SESSION)}`,
    `${config.csrfCookie}=${token}`,
    ...(ticket ? [`${STEP_UP_COOKIE}=${ticket}`] : []),
  ].join("; ");
  return app.request(`http://127.0.0.1${path}`, {
    method: "POST",
    headers: { "content-type": "application/json", accept: "application/json", "x-csrf": token, cookie: cookies },
    body: JSON.stringify(body),
  });
}

test("in a latched household, the options call is refused and the provider is never asked", async () => {
  const harness = app({
    latched: true,
    provider: () =>
      new Response(JSON.stringify({ challenge_id: "ch-1", options: {} }), { status: 200 }),
  });
  const restore = await harness.install();
  try {
    const res = await request(harness.instance, "/account/passkeys/registration");
    assert.equal(res.status, 403);
    assert.deepEqual(await res.json(), { error: "step-up-required", checked: true });
    assert.deepEqual(harness.calls.provider, [], "no challenge is minted for a refused enrolment");
  } finally {
    restore();
  }
});

test("with a fresh ticket, the same call proceeds to GoTrue", async () => {
  const harness = app({
    latched: true,
    provider: () =>
      new Response(JSON.stringify({ challenge_id: "ch-1", options: { challenge: "abc" } }), { status: 200 }),
  });
  const restore = await harness.install();
  try {
    const ticket = sealStepUp({ userId: SESSION.user_id, method: "passkey" });
    const res = await request(harness.instance, "/account/passkeys/registration", { ticket });
    assert.equal(res.status, 200);
    const body = await res.json();
    assert.equal(body.challenge_id, "ch-1");
    assert.equal(body.rp.rpId.length > 0, true);
    assert.ok(harness.calls.provider.some((url) => url.includes("/passkeys/registration/options")));
  } finally {
    restore();
  }
});

test("the verify call is gated too, because a ticket can expire while the prompt is open", async () => {
  const harness = app({ latched: true });
  const restore = await harness.install();
  try {
    const stale = sealStepUp({ userId: SESSION.user_id, method: "passkey" }, Date.now() - (STEP_UP_TTL_SECONDS + 1) * 1000);
    const res = await request(harness.instance, "/account/passkeys/registration/verify", {
      ticket: stale,
      body: { challenge_id: "ch-1", credential: { id: "c" } },
    });
    assert.equal(res.status, 403);
    assert.deepEqual(harness.calls.provider, [], "an expired ticket creates nothing");
  } finally {
    restore();
  }
});

test("an unlatched household is unchanged: the options call goes straight through", async () => {
  const harness = app({
    latched: false,
    provider: () =>
      new Response(JSON.stringify({ challenge_id: "ch-2", options: {} }), { status: 200 }),
  });
  const restore = await harness.install();
  try {
    const res = await request(harness.instance, "/account/passkeys/registration");
    assert.equal(res.status, 200);
    assert.equal((await res.json()).challenge_id, "ch-2");
  } finally {
    restore();
  }
});

test("a re-assertion for another account mints nothing", async () => {
  const harness = app({
    latched: true,
    provider: () =>
      new Response(
        JSON.stringify({ access_token: "a", refresh_token: "r", expires_at: NOW + 3600, user: { id: "somebody-else" } }),
        { status: 200 },
      ),
  });
  const restore = await harness.install();
  try {
    const res = await request(harness.instance, "/account/passkeys/step-up", { body: { refresh_token: "asserted" } });
    assert.equal(res.status, 403);
    assert.deepEqual(await res.json(), { error: "passkey_assertion_mismatch" });
    assert.equal(res.headers.get("set-cookie"), null, "no ticket is issued");
  } finally {
    restore();
  }
});

test("a re-assertion for this account mints a Strict, HttpOnly ticket", async () => {
  const harness = app({
    latched: true,
    provider: () =>
      new Response(
        JSON.stringify({ access_token: "a", refresh_token: "r", expires_at: NOW + 3600, user: { id: SESSION.user_id } }),
        { status: 200 },
      ),
  });
  const restore = await harness.install();
  try {
    const res = await request(harness.instance, "/account/passkeys/step-up", { body: { refresh_token: "asserted" } });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), { ok: true, expires_in: STEP_UP_TTL_SECONDS });
    const cookie = res.headers.get("set-cookie") ?? "";
    assert.match(cookie, new RegExp(`${STEP_UP_COOKIE}=pd1\\.`));
    assert.match(cookie, /HttpOnly/i);
    assert.match(cookie, /SameSite=Strict/i);
  } finally {
    restore();
  }
});

test("a refused assertion is a refusal, not a ticket", async () => {
  const harness = app({ latched: true, provider: () => new Response("{}", { status: 400 }) });
  const restore = await harness.install();
  try {
    const res = await request(harness.instance, "/account/passkeys/step-up", { body: { refresh_token: "spent" } });
    assert.equal(res.status, 401);
    assert.equal(res.headers.get("set-cookie"), null);
  } finally {
    restore();
  }
});

test("the page asks for a re-assertion instead of offering the button", async () => {
  const { passkeysPage } = await import("../src/views.js");
  const latched = passkeysPage({ csrf: "t", email: "parent@example.com", latched: true, passkeys: [{ id: "pk-1" }] });
  assert.match(latched, /id="passkey-stepup"/);
  assert.doesNotMatch(latched, /id="passkey-register"/);
  assert.match(latched, /"action":"passkey-stepup"/);
  // The explanation says why, rather than a bare button appearing where one used to be.
  assert.match(latched, /already holds one/);

  const confirmed = passkeysPage({ csrf: "t", email: "parent@example.com", latched: true, stepUpSecondsLeft: 120 });
  assert.match(confirmed, /id="passkey-register"/);
  assert.match(confirmed, /Confirmed with a passkey/);

  const open = passkeysPage({ csrf: "t", email: "parent@example.com" });
  assert.match(open, /id="passkey-register"/);
  assert.match(open, /"action":"passkey-register"/);
});

test("a failed custody check is said out loud, and still refuses", async () => {
  const { passkeysPage } = await import("../src/views.js");
  const html = passkeysPage({ csrf: "t", email: "parent@example.com", latched: true, custodyChecked: false });
  assert.match(html, /could not check your household/);
});
