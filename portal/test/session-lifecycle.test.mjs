// The request-time session lifecycle: what is asked, in what order, and what a parent sees
// when the answer is no.
//
// This runs the real `loadSession` inside a real Hono context, with the two backend calls
// replaced by fakes. The ordering is not decoration: refreshing before asking let a session
// that somebody had already revoked mint itself a fresh pair of tokens, and a test that
// asserted on the source text would go on passing through a refactor that reordered it.

import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

import { config } from "../src/env.js";
import { encodeSession } from "../src/session.js";
import { loadSession } from "../src/routes/session-cookie.js";

const NOW = Math.floor(Date.now() / 1000);
const LIVE = {
  access_token: "access-live",
  refresh_token: "refresh-live",
  expires_at: NOW + 3600,
  email: "parent@example.com",
  user_id: "11111111-1111-1111-1111-111111111111",
  sid: "22222222-2222-2222-2222-222222222222",
};
const STALE = { ...LIVE, access_token: "access-stale", refresh_token: "refresh-stale", expires_at: NOW - 60 };

/**
 * Runs one request through `loadSession` and reports what it decided.
 *
 * @param {object} session the cookie's contents
 * @param {{touch?: Function, refresh?: Function}} deps
 */
async function run(session, deps = {}) {
  const app = new Hono();
  app.get("/probe", async (c) => {
    const loaded = await loadSession(c, deps);
    return c.json({
      sid: loaded?.sid ?? null,
      access: loaded?.access_token ?? null,
      email: loaded?.email ?? null,
    });
  });
  const cookie = session ? `${config.cookieName}=${encodeSession(session)}` : "";
  const res = await app.request("http://127.0.0.1/probe", {
    headers: cookie ? { cookie } : {},
  });
  const setCookie = res.headers.get("set-cookie") ?? "";
  return { body: await res.json(), setCookie };
}

test("a live session is asked about, and answered without a new cookie", async () => {
  const calls = [];
  const { body, setCookie } = await run(LIVE, {
    touch: async () => {
      calls.push("touch");
      return { ok: true };
    },
    refresh: async () => {
      calls.push("refresh");
      return { status: "refused" };
    },
  });
  assert.deepEqual(calls, ["touch"], "a fresh token still gets its row checked");
  assert.equal(body.sid, LIVE.sid);
  assert.equal(setCookie, "", "nothing changed, so the browser is given nothing new");
});

test("a revoked row ends the session without minting a token first", async () => {
  const calls = [];
  const { body, setCookie } = await run(STALE, {
    touch: async () => {
      calls.push("touch");
      return { ok: false, reason: "revoked" };
    },
    refresh: async () => {
      calls.push("refresh");
      return { status: "refreshed", session: { ...LIVE, access_token: "should-never-exist" } };
    },
  });
  assert.deepEqual(calls, ["touch"], "the row is asked about before the refresh token is spent");
  assert.equal(body.sid, null, "and the parent is signed out");
  assert.match(setCookie, new RegExp(`${config.cookieName}=;`), "the cookie is dropped");
  assert.match(setCookie, /pd_signed_out=revoked/, "with a reason the sign-in page can read");
});

test("an expired token is refreshed, and the session row id survives the rotation", async () => {
  let touches = 0;
  const { body, setCookie } = await run(STALE, {
    // The first ask cannot be answered with an aged-out token — a real PostgREST refuses it
    // before the function runs — so it reports the transport-shaped failure the module
    // treats as "not a verdict".
    touch: async () => {
      touches += 1;
      return touches === 1 ? { ok: true, degraded: true } : { ok: true };
    },
    refresh: async (token) => {
      assert.equal(token, STALE.refresh_token);
      return {
        status: "refreshed",
        session: { access_token: "access-new", refresh_token: "refresh-new", expires_at: NOW + 3600,
          email: LIVE.email, user_id: LIVE.user_id },
      };
    },
  });
  assert.equal(touches, 2, "the row is asked about again once there is a token that works");
  assert.equal(body.sid, LIVE.sid, "the cookie still names the same revocable row");
  assert.equal(body.access, "access-new");
  assert.match(setCookie, new RegExp(`${config.cookieName}=pd1\\.`), "the rotated tokens are sealed back");
  assert.match(setCookie, /HttpOnly/i);
  assert.match(setCookie, /SameSite=Lax/i);
});

test("a rotated cookie still decodes, and still carries the row id", async () => {
  const { setCookie } = await run(STALE, {
    touch: async () => ({ ok: true, degraded: true }),
    refresh: async () => ({
      status: "refreshed",
      session: { access_token: "access-new", refresh_token: "refresh-new", expires_at: NOW + 3600,
        email: LIVE.email, user_id: LIVE.user_id },
    }),
  });
  const raw = /pd_session_[a-f0-9]+=(pd1\.[^;]+)/.exec(setCookie)?.[1]
    ?? new RegExp(`${config.cookieName.replace("-", "\\-")}=([^;]+)`).exec(setCookie)?.[1];
  assert.ok(raw, "a new cookie was set");
  // Round trip through the same reader the next request uses.
  const app = new Hono();
  app.get("/probe", async (c) => {
    const loaded = await loadSession(c, {
      touch: async () => ({ ok: true }),
      refresh: async () => ({ status: "refused" }),
    });
    return c.json({ sid: loaded?.sid ?? null });
  });
  const res = await app.request("http://127.0.0.1/probe", {
    headers: { cookie: `${config.cookieName}=${raw}` },
  });
  assert.equal((await res.json()).sid, LIVE.sid);
});

test("a refusal to refresh ends the session rather than keeping a dead cookie", async () => {
  const { body, setCookie } = await run(STALE, {
    touch: async () => ({ ok: true, degraded: true }),
    refresh: async () => ({ status: "refused" }),
  });
  assert.equal(body.sid, null);
  assert.match(setCookie, /pd_signed_out=expired/);
});

test("an auth server that did not answer leaves the session alone", async () => {
  // A blip is not a verdict: the cookie stays, the request proceeds with the token it has,
  // and the next request tries again. Signing out here is the bug this module exists for.
  const { body } = await run(STALE, {
    touch: async () => ({ ok: true, degraded: true }),
    refresh: async () => ({ status: "unreachable" }),
  });
  assert.equal(body.sid, LIVE.sid);
  assert.equal(body.access, STALE.access_token);
});

test("a cookie with no row id is refused, not upgraded into a new one", async () => {
  // The old auto-upgrade minted a `portal_sessions` row for any cookie that arrived without
  // one, which is exactly what made stripping the field worth doing.
  let touched = false;
  const { body, setCookie } = await run({ ...LIVE, sid: "" }, {
    touch: async () => {
      touched = true;
      return { ok: true };
    },
    refresh: async () => ({ status: "refreshed", session: LIVE }),
  });
  assert.equal(touched, false, "no row id means there is nothing to ask about");
  assert.equal(body.sid, null);
  assert.match(setCookie, /pd_signed_out=unknown/);
});

test("a tampered cookie is treated as no session at all", async () => {
  const app = new Hono();
  app.get("/probe", async (c) => {
    const loaded = await loadSession(c, {});
    return c.json({ sid: loaded?.sid ?? null });
  });
  const parts = encodeSession(LIVE).split(".");
  const tampered = [parts[0], parts[1], `${parts[2].slice(0, -2)}zz`, parts[3]].join(".");
  const res = await app.request("http://127.0.0.1/probe", {
    headers: { cookie: `${config.cookieName}=${tampered}` },
  });
  assert.equal((await res.json()).sid, null);
});

test("no cookie at all asks the backend nothing", async () => {
  const calls = [];
  const { body } = await run(null, {
    touch: async () => {
      calls.push("touch");
      return { ok: true };
    },
  });
  assert.equal(body.sid, null);
  assert.deepEqual(calls, []);
});
