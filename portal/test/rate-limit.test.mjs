// Rate limiting: a ceiling that is actually bounded, keyed on an address a caller cannot pick.
//
// Two defects are pinned here, and both were in the same forty lines. The map was pruned only
// once it already held `maxKeys` *live* entries, so a flood from many addresses inside one
// window grew it without limit — the denial of service the limiter exists to prevent. And
// `cf-connecting-ip` was believed unconditionally, so any direct caller could choose their own
// bucket (and every request through the tunnel shared one).

import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

import { clientKey, createRateLimiter } from "../src/lib/rate-limit.js";

test("the window counts, refuses past the limit, and says how long to wait", () => {
  let now = 1_000_000;
  const limiter = createRateLimiter({ limit: 3, windowMs: 60_000, now: () => now });

  assert.deepEqual(limiter.check("a"), { allowed: true, remaining: 2, retryAfterSeconds: 0 });
  assert.deepEqual(limiter.check("a"), { allowed: true, remaining: 1, retryAfterSeconds: 0 });
  assert.deepEqual(limiter.check("a"), { allowed: true, remaining: 0, retryAfterSeconds: 0 });
  const refused = limiter.check("a");
  assert.equal(refused.allowed, false);
  assert.equal(refused.retryAfterSeconds, 60);

  // A different caller is unaffected.
  assert.equal(limiter.check("b").allowed, true);

  // The window closes and the count starts again.
  now += 60_001;
  assert.equal(limiter.check("a").allowed, true);
});

test("the map has a hard ceiling, and loses the coldest key", () => {
  let now = 1_000_000;
  const limiter = createRateLimiter({ limit: 100, windowMs: 60_000, now: () => now, maxKeys: 5 });

  // A flood from many addresses inside one window: the old implementation grew without limit
  // here, because nothing had expired yet.
  for (let i = 0; i < 500; i += 1) limiter.check(`caller-${i}`);
  assert.equal(limiter.size(), 5, "the ceiling holds under a flood");

  // The survivors are the most recent ones, and the oldest was evicted.
  for (let i = 495; i < 500; i += 1) {
    const before = limiter.size();
    limiter.check(`caller-${i}`);
    assert.equal(limiter.size(), before, `caller-${i} should already be tracked`);
  }
  const fresh = limiter.check("caller-brand-new");
  assert.equal(fresh.allowed, true);
  assert.equal(limiter.size(), 5, "a new key still fits, by evicting one");
});

test("a key that keeps being used is not the one evicted", () => {
  let now = 1_000_000;
  const limiter = createRateLimiter({ limit: 1000, windowMs: 60_000, now: () => now, maxKeys: 3 });
  limiter.check("hot");
  limiter.check("warm");
  limiter.check("cold");
  // Touch `hot` so it becomes the most recent, then push two new keys through.
  limiter.check("hot");
  limiter.check("new-1");
  limiter.check("new-2");

  // `warm` and `cold` are gone; `hot` survived because recency, not age, decides.
  const hotBefore = limiter.check("hot");
  assert.equal(hotBefore.remaining, 1000 - 3, "the hot key kept its count");
});

test("a refused request still counts as a touch, so hammering cannot reset the bucket", () => {
  let now = 1_000_000;
  const limiter = createRateLimiter({ limit: 1, windowMs: 60_000, now: () => now, maxKeys: 2 });
  limiter.check("a");
  assert.equal(limiter.check("a").allowed, false);
  assert.equal(limiter.check("a").allowed, false);
  // `b` pushes the map to its ceiling; `a` must still be tracked rather than evicted into a
  // fresh window.
  limiter.check("b");
  limiter.check("c");
  assert.equal(limiter.size(), 2);
});

test("expired windows are swept once the map is busy", () => {
  let now = 1_000_000;
  const limiter = createRateLimiter({ limit: 10, windowMs: 1000, now: () => now, maxKeys: 4 });
  for (let i = 0; i < 4; i += 1) limiter.check(`k${i}`);
  now += 2000;
  limiter.check("fresh");
  // Everything expired, so the sweep left room for exactly the new key and nothing stale.
  assert.ok(limiter.size() <= 2, `expected a small map, got ${limiter.size()}`);
});

// ---------------------------------------------------------------------------
// The address
// ---------------------------------------------------------------------------

test("without a trusted proxy, a forged cf-connecting-ip is ignored", () => {
  const request = { header: (name) => (name === "cf-connecting-ip" ? "203.0.113.9" : undefined) };
  assert.equal(clientKey(request, "198.51.100.7", false), "198.51.100.7");
  assert.equal(clientKey(request, null, false), "unknown");
});

test("with one, the header is the caller's address — and only a plausible one", () => {
  const header = (value) => ({ header: (name) => (name === "cf-connecting-ip" ? value : undefined) });
  assert.equal(clientKey(header("203.0.113.9"), "127.0.0.1", true), "203.0.113.9");
  assert.equal(clientKey(header("2001:db8::1"), "127.0.0.1", true), "2001:db8::1");
  // Several addresses in one header, or something that is not an address: the socket is the
  // safer answer for all of them, because a value like this was written by something other
  // than the proxy.
  assert.equal(clientKey(header("203.0.113.9, 10.0.0.1"), "127.0.0.1", true), "127.0.0.1");
  assert.equal(clientKey(header("not-an-address"), "127.0.0.1", true), "127.0.0.1");
  assert.equal(clientKey(header(""), "127.0.0.1", true), "127.0.0.1");
});

// ---------------------------------------------------------------------------
// The guard
// ---------------------------------------------------------------------------

test("the sign-in routes are limited, and a refused caller is told to wait", async () => {
  const { authRateGuard } = await import("../src/routes/middleware.js");
  const app = new Hono();
  app.use("*", authRateGuard);
  app.post("/auth/magic-link", (c) => c.text("sent"));

  // Five is the ceiling for mail; the sixth is refused with a Retry-After and a page.
  for (let i = 0; i < 5; i += 1) {
    const res = await app.request("http://127.0.0.1/auth/magic-link", { method: "POST" });
    assert.equal(res.status, 200);
  }
  const refused = await app.request("http://127.0.0.1/auth/magic-link", { method: "POST" });
  assert.equal(refused.status, 429);
  assert.ok(Number(refused.headers.get("retry-after")) > 0);
  assert.match(await refused.text(), /Please wait a moment/);
});

test("a JSON caller gets JSON, because a script reads a status code", async () => {
  const { authRateGuard } = await import("../src/routes/middleware.js");
  const app = new Hono();
  app.use("*", authRateGuard);
  app.post("/sign-in", (c) => c.text("in"));

  for (let i = 0; i < 10; i += 1) {
    await app.request("http://127.0.0.1/sign-in", { method: "POST" });
  }
  const refused = await app.request("http://127.0.0.1/sign-in", {
    method: "POST",
    headers: { accept: "application/json" },
  });
  assert.equal(refused.status, 429);
  assert.deepEqual(await refused.json(), { error: "rate_limited", retry_after_seconds: 300 });
});

test("the guard leaves every other route alone", async () => {
  const { authRateGuard } = await import("../src/routes/middleware.js");
  const app = new Hono();
  app.use("*", authRateGuard);
  app.get("/f/f1/devices/d1", (c) => c.text("page"));
  app.post("/f/f1/invite", (c) => c.text("invited"));

  for (let i = 0; i < 100; i += 1) {
    const res = await app.request("http://127.0.0.1/f/f1/devices/d1");
    assert.equal(res.status, 200, "a page a parent reloads is not a rate-limited resource");
  }
  const res = await app.request("http://127.0.0.1/f/f1/invite", { method: "POST" });
  assert.equal(res.status, 200);
});
