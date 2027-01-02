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
const { decodeJwtPayload, encodeSession, refreshSession } = await import("../src/session.js");
const { newCsrfToken } = await import("../src/lib/csrf.js");
const {
  STEP_UP_CHALLENGE_COOKIE,
  STEP_UP_COOKIE,
  STEP_UP_COOKIE_ATTRIBUTES,
  STEP_UP_TTL_SECONDS,
  hasFreshWebAuthnAmr,
  openStepUp,
  passkeyEnrolmentDecision,
  sealStepUp,
  sealStepUpChallenge,
} = await import("../src/lib/step-up.js");
const {
  postPasskeyRegistrationOptions,
  postPasskeyRegistrationVerify,
  postPasskeyStepUp,
  postPasskeyStepUpOptions,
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

/** Builds an unsigned test JWT carrying the given payload claims. */
function fakeJwt(payload) {
  const header = Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })).toString("base64url");
  const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
  return `${header}.${body}.sig`;
}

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
function app({
  latched,
  recoveryAuthorized = false,
  consumeResult = { consumed: true, authorization_id: "auth-1" },
  provider = () => new Response("{}", { status: 200 }),
}) {
  const calls = { provider: [], database: [] };
  let recoveryLive = recoveryAuthorized;
  const instance = new Hono();
  instance.use("*", parseFormBody);
  instance.use("*", csrfGuard);
  instance.post("/account/passkeys/registration", postPasskeyRegistrationOptions);
  instance.post("/account/passkeys/registration/verify", postPasskeyRegistrationVerify);
  instance.post("/account/passkeys/step-up/options", postPasskeyStepUpOptions);
  instance.post("/account/passkeys/step-up", postPasskeyStepUp);
  return {
    instance,
    calls,
    /** Swaps in a fetch that answers the RPCs and hands everything else to `provider`. */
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
          return new Response(
            JSON.stringify({ latched, passkey_recovery_authorized: recoveryLive }),
            { status: 200 },
          );
        }
        if (target.includes("rpc_consume_passkey_recovery_v1")) {
          calls.database.push("consume_recovery");
          if (!recoveryLive) {
            return new Response(JSON.stringify({ consumed: false, authorization_id: null }), { status: 200 });
          }
          recoveryLive = false;
          return new Response(JSON.stringify(consumeResult), { status: 200 });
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
function request(app, path, { ticket = "", challengeCookie = "", body = {} } = {}) {
  const token = newCsrfToken();
  const cookies = [
    `${config.cookieName}=${encodeSession(SESSION)}`,
    `${config.csrfCookie}=${token}`,
    ...(ticket ? [`${STEP_UP_COOKIE}=${ticket}`] : []),
    ...(challengeCookie ? [`${STEP_UP_CHALLENGE_COOKIE}=${challengeCookie}`] : []),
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

test("hasFreshWebAuthnAmr enforces fresh webauthn claims and fails closed on non-passkey or stale amr", () => {
  const nowMs = NOW * 1000;
  assert.equal(hasFreshWebAuthnAmr({ amr: [{ method: "webauthn", timestamp: NOW - 5 }] }, nowMs), true);
  // Small future clock skew (within 10s) is tolerated; excessive future skew is refused.
  assert.equal(hasFreshWebAuthnAmr({ amr: [{ method: "webauthn", timestamp: NOW + 5 }] }, nowMs), true);
  assert.equal(hasFreshWebAuthnAmr({ amr: [{ method: "webauthn", timestamp: NOW + 30 }] }, nowMs), false);
  // Stale webauthn assertion (> 60s old) is refused.
  assert.equal(hasFreshWebAuthnAmr({ amr: [{ method: "webauthn", timestamp: NOW - 61 }] }, nowMs), false);
  // Non-passkey methods are refused.
  for (const method of ["otp", "magiclink", "oauth", "password"]) {
    assert.equal(hasFreshWebAuthnAmr({ amr: [{ method, timestamp: NOW }] }, nowMs), false);
  }
  // Missing or malformed amr fails closed.
  assert.equal(hasFreshWebAuthnAmr(null, nowMs), false);
  assert.equal(hasFreshWebAuthnAmr({}, nowMs), false);
  assert.equal(hasFreshWebAuthnAmr({ amr: [] }, nowMs), false);
  assert.equal(hasFreshWebAuthnAmr({ amr: [{ method: "webauthn" }] }, nowMs), false);
});

test("refreshSession decodes and exposes amr and aal claims from GoTrue access_token", async () => {
  const jwt = fakeJwt({ sub: SESSION.user_id, aal: "aal1", amr: [{ method: "otp", timestamp: NOW }] });
  assert.deepEqual(decodeJwtPayload(jwt)?.amr, [{ method: "otp", timestamp: NOW }]);
  const original = globalThis.fetch;
  globalThis.fetch = async () =>
    new Response(
      JSON.stringify({
        access_token: jwt,
        refresh_token: "rt-2",
        expires_at: NOW + 3600,
        user: { id: SESSION.user_id, email: SESSION.email },
      }),
      { status: 200 },
    );
  try {
    const refreshed = await refreshSession("rt-magic-link-second");
    assert.equal(refreshed.status, "refreshed");
    assert.equal(refreshed.session.aal, "aal1");
    assert.deepEqual(refreshed.session.amr, [{ method: "otp", timestamp: NOW }]);
  } finally {
    globalThis.fetch = original;
  }
});

test("a non-passkey refresh_token submitted to /account/passkeys/step-up is rejected with 403 and sets no pd_stepup", async () => {
  const harness = app({
    latched: true,
    provider: () =>
      new Response(
        JSON.stringify({
          access_token: fakeJwt({ sub: SESSION.user_id, aal: "aal1", amr: [{ method: "otp", timestamp: NOW }] }),
          refresh_token: "r",
          expires_at: NOW + 3600,
          user: { id: SESSION.user_id },
        }),
        { status: 200 },
      ),
  });
  const restore = await harness.install();
  try {
    const res = await request(harness.instance, "/account/passkeys/step-up", {
      body: { refresh_token: "rt-magic-link-second" },
    });
    assert.equal(res.status, 403);
    assert.deepEqual(await res.json(), { error: "passkey_assertion_required" });
    assert.equal(res.headers.get("set-cookie"), null, "no pd_stepup cookie is minted");
    assert.deepEqual(harness.calls.provider, [], "GoTrue token endpoint is never called");
  } finally {
    restore();
  }
});

test("a step-up assertion without a matching sealed challenge cookie is rejected with 403", async () => {
  const harness = app({ latched: true });
  const restore = await harness.install();
  try {
    const res = await request(harness.instance, "/account/passkeys/step-up", {
      body: { challenge_id: "ch-auth-1", credential: { id: "cred-1" } },
    });
    assert.equal(res.status, 403);
    assert.deepEqual(await res.json(), { error: "step_up_challenge_invalid" });
    assert.doesNotMatch(res.headers.get("set-cookie") ?? "", new RegExp(`${STEP_UP_COOKIE}=pd1\\.`));
  } finally {
    restore();
  }
});

test("a re-assertion for another account mints nothing", async () => {
  const freshJwt = fakeJwt({ sub: "somebody-else", amr: [{ method: "webauthn", timestamp: Math.floor(Date.now() / 1000) }] });
  const harness = app({
    latched: true,
    provider: () =>
      new Response(
        JSON.stringify({ access_token: freshJwt, user: { id: "somebody-else" } }),
        { status: 200 },
      ),
  });
  const restore = await harness.install();
  try {
    const challengeCookie = sealStepUpChallenge({ userId: SESSION.user_id, challengeId: "ch-auth-1" });
    const res = await request(harness.instance, "/account/passkeys/step-up", {
      challengeCookie,
      body: { challenge_id: "ch-auth-1", credential: { id: "cred-1" } },
    });
    assert.equal(res.status, 403);
    assert.deepEqual(await res.json(), { error: "passkey_assertion_mismatch" });
    assert.doesNotMatch(res.headers.get("set-cookie") ?? "", new RegExp(`${STEP_UP_COOKIE}=pd1\\.`));
  } finally {
    restore();
  }
});

test("a stale or non-webauthn assertion from GoTrue is rejected with 403 and mints nothing", async () => {
  for (const amr of [
    [{ method: "webauthn", timestamp: Math.floor(Date.now() / 1000) - 120 }],
    [{ method: "otp", timestamp: Math.floor(Date.now() / 1000) }],
  ]) {
    const jwt = fakeJwt({ sub: SESSION.user_id, amr });
    const harness = app({
      latched: true,
      provider: () =>
        new Response(JSON.stringify({ access_token: jwt, user: { id: SESSION.user_id } }), { status: 200 }),
    });
    const restore = await harness.install();
    try {
      const challengeCookie = sealStepUpChallenge({ userId: SESSION.user_id, challengeId: "ch-auth-stale" });
      const res = await request(harness.instance, "/account/passkeys/step-up", {
        challengeCookie,
        body: { challenge_id: "ch-auth-stale", credential: { id: "cred-1" } },
      });
      assert.equal(res.status, 403);
      assert.deepEqual(await res.json(), { error: "passkey_assertion_not_fresh" });
      assert.doesNotMatch(res.headers.get("set-cookie") ?? "", new RegExp(`${STEP_UP_COOKIE}=pd1\\.`));
    } finally {
      restore();
    }
  }
});

test("a fresh server-proxied WebAuthn assertion for this account mints a Strict, HttpOnly ticket", async () => {
  const freshJwt = fakeJwt({
    sub: SESSION.user_id,
    aal: "aal1",
    amr: [{ method: "webauthn", timestamp: Math.floor(Date.now() / 1000) }],
  });
  const harness = app({
    latched: true,
    provider: (url) => {
      if (url.includes("/passkeys/authentication/options")) {
        return new Response(
          JSON.stringify({ challenge_id: "ch-stepup-1", options: { challenge: "abc" } }),
          { status: 200 },
        );
      }
      if (url.includes("/passkeys/authentication/verify")) {
        return new Response(
          JSON.stringify({ access_token: freshJwt, user: { id: SESSION.user_id } }),
          { status: 200 },
        );
      }
      return new Response("{}", { status: 404 });
    },
  });
  const restore = await harness.install();
  try {
    const optRes = await request(harness.instance, "/account/passkeys/step-up/options");
    assert.equal(optRes.status, 200);
    const optBody = await optRes.json();
    assert.equal(optBody.challenge_id, "ch-stepup-1");
    const challengeSetCookie = optRes.headers.get("set-cookie") ?? "";
    const match = challengeSetCookie.match(new RegExp(`${STEP_UP_CHALLENGE_COOKIE}=([^;]+)`));
    assert.ok(match, "options route seals a challenge cookie bound to the user");

    const res = await request(harness.instance, "/account/passkeys/step-up", {
      challengeCookie: match[1],
      body: { challenge_id: "ch-stepup-1", credential: { id: "cred-1", type: "public-key", response: {} } },
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), { ok: true, expires_in: STEP_UP_TTL_SECONDS });
    const cookies = res.headers.getSetCookie ? res.headers.getSetCookie().join("\n") : (res.headers.get("set-cookie") ?? "");
    assert.match(cookies, new RegExp(`${STEP_UP_COOKIE}=pd1\\.`));
    assert.match(cookies, /HttpOnly/i);
    assert.match(cookies, /SameSite=Strict/i);
  } finally {
    restore();
  }
});

test("a refused assertion is a refusal, not a ticket", async () => {
  const harness = app({ latched: true, provider: () => new Response("{}", { status: 400 }) });
  const restore = await harness.install();
  try {
    const challengeCookie = sealStepUpChallenge({ userId: SESSION.user_id, challengeId: "ch-auth-bad" });
    const res = await request(harness.instance, "/account/passkeys/step-up", {
      challengeCookie,
      body: { challenge_id: "ch-auth-bad", credential: { id: "cred-1" } },
    });
    assert.equal(res.status, 401);
    assert.doesNotMatch(res.headers.get("set-cookie") ?? "", new RegExp(`${STEP_UP_COOKIE}=pd1\\.`));
  } finally {
    restore();
  }
});

test("a latched account with an approved co-signed enrol_passkey completes one registration and rejects replay", async () => {
  const harness = app({
    latched: true,
    recoveryAuthorized: true,
    provider: (url) => {
      if (url.includes("/passkeys/registration/options")) {
        return new Response(JSON.stringify({ challenge_id: "ch-rec-1", options: { challenge: "xyz" } }), { status: 200 });
      }
      if (url.includes("/passkeys/registration/verify")) {
        return new Response(JSON.stringify({ id: "pk-recovered" }), { status: 200 });
      }
      return new Response("{}", { status: 404 });
    },
  });
  const restore = await harness.install();
  try {
    // Calling /options does NOT consume the recovery authorization.
    const optRes = await request(harness.instance, "/account/passkeys/registration");
    assert.equal(optRes.status, 200);
    assert.equal((await optRes.json()).challenge_id, "ch-rec-1");
    assert.equal(harness.calls.database.includes("consume_recovery"), false, "/options must not burn the approval");

    // Calling /verify consumes it atomically upon success.
    const verRes = await request(harness.instance, "/account/passkeys/registration/verify", {
      body: { challenge_id: "ch-rec-1", credential: { id: "cred-rec" } },
    });
    assert.equal(verRes.status, 200);
    assert.deepEqual(await verRes.json(), { ok: true });
    assert.equal(harness.calls.database.filter((c) => c === "consume_recovery").length, 1);

    // Replay is rejected with 403.
    const replayRes = await request(harness.instance, "/account/passkeys/registration/verify", {
      body: { challenge_id: "ch-rec-1", credential: { id: "cred-rec-2" } },
    });
    assert.equal(replayRes.status, 403);
    assert.equal((await replayRes.json()).error, "step-up-required");
  } finally {
    restore();
  }
});

test("a failed WebAuthn verify does not consume the co-signed enrol_passkey authorization", async () => {
  const harness = app({
    latched: true,
    recoveryAuthorized: true,
    provider: () => new Response("{}", { status: 400 }),
  });
  const restore = await harness.install();
  try {
    const res = await request(harness.instance, "/account/passkeys/registration/verify", {
      body: { challenge_id: "ch-rec-fail", credential: { id: "cred-bad" } },
    });
    assert.equal(res.status, 502);
    assert.equal(harness.calls.database.includes("consume_recovery"), false, "failed verify must not burn recovery");
  } finally {
    restore();
  }
});

test("the page asks for a re-assertion when passkeys exist, or shows recovery guidance when latched with 0 passkeys", async () => {
  const { passkeysPage, custodyPage } = await import("../src/views.js");
  const latched = passkeysPage({ csrf: "t", email: "parent@example.com", latched: true, passkeys: [{ id: "pk-1" }] });
  assert.match(latched, /id="passkey-stepup"/);
  assert.doesNotMatch(latched, /id="passkey-register"/);
  assert.match(latched, /"action":"passkey-stepup"/);
  // The explanation says why, rather than a bare button appearing where one used to be.
  assert.match(latched, /already holds one/);

  // Latched with 0 passkeys: no dead #passkey-stepup button; shows recovery guidance instead.
  const lockedZero = passkeysPage({ csrf: "t", email: "parent@example.com", latched: true, passkeys: [] });
  assert.doesNotMatch(lockedZero, /id="passkey-stepup"/);
  assert.doesNotMatch(lockedZero, /id="passkey-register"/);
  assert.match(lockedZero, /enrol_passkey/);

  // Latched with approved co-signed recovery: unlocks #passkey-register.
  const recovered = passkeysPage({
    csrf: "t",
    email: "parent@example.com",
    latched: true,
    passkeys: [],
    recoveryAuthorized: true,
  });
  assert.match(recovered, /id="passkey-register"/);
  assert.doesNotMatch(recovered, /id="passkey-stepup"/);
  assert.match(recovered, /Co-signed passkey recovery is approved/);

  const confirmed = passkeysPage({ csrf: "t", email: "parent@example.com", latched: true, stepUpSecondsLeft: 120 });
  assert.match(confirmed, /id="passkey-register"/);
  assert.match(confirmed, /Confirmed with a passkey/);

  const open = passkeysPage({ csrf: "t", email: "parent@example.com" });
  assert.match(open, /id="passkey-register"/);
  assert.match(open, /"action":"passkey-register"/);

  // Custody page warns in unlatched households before latching / when passkeyCount === 0.
  const preLatch = custodyPage({
    family: { id: "fam1", name: "Winslow household" },
    csrf: "t",
    listing: { keys: [{ status: "active", user_id: "u1" }] },
    standing: { active: 1, holders: 1, latched: false, ready: false, missingKeys: 1, missingHolders: 1, myKeys: [] },
    rpId: "portal.example.org",
    passkeyCount: 0,
  });
  assert.match(preLatch, /Enrol a passkey before latching split custody/);
  assert.match(preLatch, /one-way split-custody latch/);
  assert.match(preLatch, /href="\/account\/passkeys"/);
});

test("a failed custody check is said out loud, and still refuses", async () => {
  const { passkeysPage } = await import("../src/views.js");
  const html = passkeysPage({ csrf: "t", email: "parent@example.com", latched: true, custodyChecked: false });
  assert.match(html, /could not check your household/);
});
