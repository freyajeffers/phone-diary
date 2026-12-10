import assert from "node:assert/strict";
import test from "node:test";

import {
  createRevocationCache,
  fetchRevocationList,
  maxAgeFromCacheControl,
  normaliseSerial,
  parseRevocationList,
} from "../src/lib/attest-crl.js";

/** A response shape just close enough to `fetch`'s. */
function response(body, { status = 200, headers = {} } = {}) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(headers),
    text: async () => (typeof body === "string" ? body : JSON.stringify(body)),
  };
}

const LIST = {
  entries: {
    "2c8cdddfd5e03bfc": { status: "REVOKED", reason: "KEY_COMPROMISE" },
    "c8966fcb2fbb0d7a": { status: "SUSPENDED", reason: "SOFTWARE_FLAW" },
    "00ab": { status: "REVOKED" },
  },
};

test("a serial number is normalised to lowercase hex without leading zeros", () => {
  assert.equal(normaliseSerial("00AB"), "ab");
  assert.equal(normaliseSerial("0"), "0");
  assert.equal(normaliseSerial("000"), "0");
  assert.equal(normaliseSerial("2C8CDDDFD5E03BFC"), "2c8cdddfd5e03bfc");
  assert.equal(normaliseSerial("not hex"), null);
  assert.equal(normaliseSerial("-1"), null);
});

test("the published document is read into revoked and suspended serials", () => {
  const parsed = parseRevocationList(LIST);
  assert.equal(parsed.ok, true);
  assert.deepEqual([...parsed.entries].sort(), ["2c8cdddfd5e03bfc", "ab", "c8966fcb2fbb0d7a"]);
});

test("a document this module does not understand is refused, not half-read", () => {
  assert.deepEqual(parseRevocationList(null), { ok: false, reason: "not_an_object" });
  assert.deepEqual(parseRevocationList({}), { ok: false, reason: "entries_missing" });
  assert.deepEqual(parseRevocationList({ entries: [] }), { ok: false, reason: "entries_missing" });
  assert.deepEqual(parseRevocationList({ entries: { zz: { status: "REVOKED" } } }), {
    ok: false,
    reason: "serial_malformed",
  });
  assert.deepEqual(parseRevocationList({ entries: { ab: "REVOKED" } }), {
    ok: false,
    reason: "entry_malformed",
  });
  assert.deepEqual(parseRevocationList({ entries: { ab: { status: "MAYBE" } } }), {
    ok: false,
    reason: "status_unknown",
  });
  const many = {};
  for (let i = 1; i <= 200_001; i++) many[i.toString(16)] = { status: "REVOKED" };
  assert.deepEqual(parseRevocationList({ entries: many }), {
    ok: false,
    reason: "entries_too_many",
  });
});

test("the cache lifetime comes from cache-control, clamped to an hour..a week", () => {
  assert.equal(maxAgeFromCacheControl("public, max-age=86400"), 86_400_000);
  assert.equal(maxAgeFromCacheControl("max-age=1"), 3_600_000);
  assert.equal(maxAgeFromCacheControl("max-age=99999999"), 7 * 24 * 3_600_000);
  assert.equal(maxAgeFromCacheControl(null), 24 * 3_600_000);
  assert.equal(maxAgeFromCacheControl("no-store"), 24 * 3_600_000);
});

test("a good fetch returns the entries, the fetch time and the lifetime", async () => {
  const snapshot = await fetchRevocationList({
    now: 1_000,
    fetchImpl: async () =>
      response(LIST, { headers: { "cache-control": "public, max-age=3600" } }),
  });
  assert.equal(snapshot.ok, true);
  assert.equal(snapshot.fetchedAt, 1_000);
  assert.equal(snapshot.maxAgeMs, 3_600_000);
  assert.equal(snapshot.entries.has("ab"), true);
});

test("every failure mode of the fetch is a refusal with a reason", async () => {
  const cases = [
    [{ status: 503 }, "http_503"],
    [{ body: "<html>not json</html>" }, "not_json"],
    [{ body: { entries: {} }, headers: { "content-length": String(9 * 1024 * 1024) } }, "too_large"],
    [{ body: { entries: { zz: { status: "REVOKED" } } } }, "serial_malformed"],
  ];
  for (const [options, reason] of cases) {
    const snapshot = await fetchRevocationList({
      fetchImpl: async () => response(options.body ?? "", options),
    });
    assert.equal(snapshot.ok, false, `expected ${reason}`);
    assert.equal(snapshot.reason, reason);
  }

  const unreachable = await fetchRevocationList({
    fetchImpl: async () => {
      throw new Error("ECONNREFUSED");
    },
  });
  assert.deepEqual(unreachable, { ok: false, reason: "unreachable" });
});

test("a fetch that hangs is abandoned rather than holding the request open", async () => {
  const snapshot = await fetchRevocationList({
    timeoutMs: 5,
    fetchImpl: (_url, init) =>
      new Promise((_resolve, reject) => {
        init.signal.addEventListener("abort", () => {
          const error = new Error("aborted");
          error.name = "AbortError";
          reject(error);
        });
      }),
  });
  assert.deepEqual(snapshot, { ok: false, reason: "timeout" });
});

test("the cache fetches once per lifetime, and keeps serving a fresh copy", async () => {
  let clock = 1_000_000;
  let calls = 0;
  const cache = createRevocationCache({
    now: () => clock,
    fetchImpl: async () => {
      calls += 1;
      return response(LIST, { headers: { "cache-control": "max-age=3600" } });
    },
  });

  const first = await cache.get();
  assert.equal(first.ok, true);
  await cache.get();
  await cache.get();
  assert.equal(calls, 1);

  clock += 3_600_001;
  await cache.get();
  assert.equal(calls, 2);
});

test("a failed refresh falls back to the last good copy only while it is fresh", async () => {
  let clock = 1_000_000;
  let healthy = true;
  const cache = createRevocationCache({
    now: () => clock,
    // One-hour lifetime keeps the arithmetic small; the real list says 24h.
    fetchImpl: async () =>
      healthy
        ? response(LIST, { headers: { "cache-control": "max-age=3600" } })
        : response("", { status: 500 }),
  });

  assert.equal((await cache.get()).ok, true);

  // Still inside the lifetime: the copy is reused, so nothing is fetched and nothing fails.
  clock += 1000;
  assert.equal((await cache.get()).ok, true);

  // Past the lifetime, the refresh fails: there is no usable snapshot, so the answer is
  // a refusal — "not revoked" is not something an unreachable list can say.
  clock += 3_600_001;
  healthy = false;
  const stale = await cache.get();
  assert.equal(stale.ok, false);
  assert.equal(stale.reason, "http_500");
});

test("concurrent callers share one in-flight fetch", async () => {
  let calls = 0;
  let release;
  const gate = new Promise((resolve) => {
    release = resolve;
  });
  const cache = createRevocationCache({
    fetchImpl: async () => {
      calls += 1;
      await gate;
      return response(LIST);
    },
  });

  const a = cache.get();
  const b = cache.get();
  release();
  const [first, second] = await Promise.all([a, b]);
  assert.equal(calls, 1);
  assert.equal(first.ok, true);
  assert.equal(second.ok, true);
});
