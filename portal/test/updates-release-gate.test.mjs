// @ts-check
// The parent-pinned release gate on the portal side (KB-W12-02D).
//
// The phone refuses to install a build a latched household has not pinned, and the pin
// lives inside the signed policy. This suite covers the portal half: reading the repository
// candidate, composing the pin the phone will read, refusing anything that cannot be a
// pin, and carrying the approval through the 2-of-2 co-sign step in a latched household.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import path from "node:path";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";
process.env.SUPABASE_URL = process.env.SUPABASE_URL || "http://127.0.0.1:54321";
process.env.SUPABASE_ANON_KEY = process.env.SUPABASE_ANON_KEY || "test-anon-key";
process.env.FUNCTIONS_URL = process.env.FUNCTIONS_URL || "http://127.0.0.1:9000/functions/v1";

const { Hono } = await import("hono");
const { config } = await import("../src/env.js");
const { getDeviceUpdates, postDeviceUpdates } = await import("../src/routes/updates.js");
const {
  PIN_DEFAULT_DAYS,
  PIN_MAX_DAYS,
  RELEASE_GATE_MODE,
  REPOSITORY_URL,
  SELF_UPDATE_PACKAGE,
  TRUSTED_SELF_SIGNER_SHA256,
  canCarryPin,
  gateForCandidate,
  gateMatchesCandidate,
  indexCandidate,
  pinExpiry,
  pinProblemSentence,
  pinProblems,
  readReleaseGate,
  repositoryProblemSentence,
  updateEnabled,
  withReleaseGate,
} = await import("../src/lib/updates.js");
const { fetchRepositoryIndex, trustedRepositoryBase } = await import("../src/lib/repository-index.js");
const { updatesPage } = await import("../src/views.js");

const ROOT = path.resolve(import.meta.dirname, "../..");
const FAMILY = "family-1";
const DEVICE = "device-1";
const CSRF = "csrf-value";
const APK_SHA = "ab".repeat(32);
const TROJAN_SHA = "ef".repeat(32);
const OTHER_SIGNER = "00".repeat(32);
const NOW_MILLIS = Date.parse("2026-12-14T18:00:00Z");

const candidate = {
  versionCode: 2026121301,
  versionName: "0.29.0",
  sha256: APK_SHA,
  signerDigests: [TRUSTED_SELF_SIGNER_SHA256],
  size: 41852911,
  fileName: "com.jeffers.phonediary_2026121301.apk",
};

function indexJson(overrides = {}) {
  return {
    packages: {
      [SELF_UPDATE_PACKAGE]: {
        versions: {
          "2026121201": {
            manifest: {
              versionCode: 2026121201,
              versionName: "0.28.0",
              signer: { sha256: [TRUSTED_SELF_SIGNER_SHA256] },
            },
            file: { name: "older.apk", sha256: "cd".repeat(32), size: 100 },
          },
          ...overrides,
        },
      },
      "com.jeffers.pantrycraft": {
        versions: {
          "2026121201": {
            manifest: {
              versionCode: 2026121201,
              versionName: "1.0.0",
              signer: { sha256: [OTHER_SIGNER] },
            },
            file: { name: "pantry.apk", sha256: "11".repeat(32), size: 10 },
          },
        },
      },
    },
  };
}

const currentIndex = indexJson({
  "2026121301": {
    manifest: {
      versionCode: 2026121301,
      versionName: "0.29.0",
      signer: { sha256: [TRUSTED_SELF_SIGNER_SHA256] },
    },
    file: { name: candidate.fileName, sha256: APK_SHA, size: candidate.size },
  },
});

const basePolicyBody = {
  rules: { apps: [], collection: { required: ["usage"] } },
  device_owner: { auto_update: { enabled: true, curated_pkgs: [] } },
};

function formReader(values) {
  return (/** @type {string} */ name) => values[name] ?? "";
}

// ---------------------------------------------------------------------------
// The constants the phone and the portal have to agree about
// ---------------------------------------------------------------------------

test("the portal's trusted self-update signer is the one the Android build compiles in", () => {
  // The pin lives once, in SigningAllowlist.kt; FdroidIndexVerifier delegates to it
  // rather than repeating the digest. Read the allowlist, and require the verifier to
  // keep delegating so this test still guards the phone's actual trust decision.
  const allowlist = readFileSync(
    path.join(
      ROOT,
      "android/app/src/main/java/com/jeffers/phonediary/update/SigningAllowlist.kt",
    ),
    "utf8",
  );
  const match = allowlist.match(/OWN_PACKAGE\s+to\s+"([0-9a-f]{64})"/);
  assert.ok(match, "SigningAllowlist.kt must name the self-update signer");
  assert.equal(
    allowlist.match(/const val OWN_PACKAGE = "([^"]+)"/)?.[1],
    SELF_UPDATE_PACKAGE,
  );
  assert.equal(match[1], TRUSTED_SELF_SIGNER_SHA256);
  const kotlin = readFileSync(
    path.join(ROOT, "android/app/src/main/java/com/jeffers/phonediary/update/FdroidIndexVerifier.kt"),
    "utf8",
  );
  assert.ok(
    kotlin.includes("SigningAllowlist.trustedSigner(packageName)"),
    "FdroidIndexVerifier must take its trusted signer from SigningAllowlist",
  );
  assert.ok(kotlin.includes(REPOSITORY_URL), "the repository URL must be the one the phone accepts");
});

// ---------------------------------------------------------------------------
// Reading the policy and the candidate
// ---------------------------------------------------------------------------

test("a pin is read from either accepted device_owner location and ignored elsewhere", () => {
  const gate = gateForCandidate({ ...candidate, expiresAt: "2026-12-21T16:00:00Z", gitTag: "v0.29.0" });
  assert.equal(readReleaseGate({ device_owner: { auto_update: { release_gate: gate } } })?.mode, RELEASE_GATE_MODE);
  assert.equal(readReleaseGate({ rules: { device_owner: { auto_update: { release_gate: gate } } } })?.mode, RELEASE_GATE_MODE);
  assert.equal(readReleaseGate({ device_owner: { auto_update: true } }), null);
  assert.equal(readReleaseGate({}), null);
});

test("canCarryPin and updateEnabled read the automatic-update shape honestly", () => {
  assert.equal(canCarryPin(basePolicyBody), true);
  assert.equal(canCarryPin({ device_owner: { auto_update: true } }), false);
  assert.equal(updateEnabled({ device_owner: { auto_update: true } }), true);
  assert.equal(updateEnabled({ device_owner: { auto_update: { enabled: false } } }), false);
  assert.equal(updateEnabled({ device_owner: { auto_update: { enabled: true } } }), true);
});

test("indexCandidate picks the newest complete build and ignores malformed ones", () => {
  assert.deepEqual(indexCandidate(currentIndex, SELF_UPDATE_PACKAGE), candidate);
  const withBroken = indexJson({
    "2026121401": {
      manifest: { versionCode: 2026121401, versionName: "0.30.0", signer: { sha256: [TRUSTED_SELF_SIGNER_SHA256] } },
      file: { name: "broken.apk", sha256: "not-a-digest", size: 10 },
    },
    "2026121301": currentIndex.packages[SELF_UPDATE_PACKAGE].versions["2026121301"],
  });
  assert.equal(indexCandidate(withBroken, SELF_UPDATE_PACKAGE)?.versionCode, 2026121301);
  assert.equal(indexCandidate(indexJson(), "com.example.missing"), null);
  assert.equal(indexCandidate(null, SELF_UPDATE_PACKAGE), null);
});

test("gateForCandidate composes the exact gate the schema and phone expect", () => {
  const expiresAt = "2026-12-21T16:00:00Z";
  const gate = gateForCandidate({ ...candidate, expiresAt, gitTag: "v0.29.0", rekorLogIndex: 148291044 });
  assert.deepEqual(gate, {
    mode: "parent_pinned",
    allowed_apk_sha256: APK_SHA,
    allowed_version_code: 2026121301,
    allowed_signer_sha256: TRUSTED_SELF_SIGNER_SHA256,
    expires_at: expiresAt,
    git_tag: "v0.29.0",
    rekor_log_index: 148291044,
  });
  assert.deepEqual(pinProblems(gate, NOW_MILLIS), []);
  assert.equal(gateMatchesCandidate(gate, candidate), true);
  assert.equal(gateMatchesCandidate(gate, { ...candidate, sha256: TROJAN_SHA }), false);

  const withoutTag = gateForCandidate({ ...candidate, expiresAt, gitTag: "0.29.0" });
  assert.equal("git_tag" in withoutTag, false);
  assert.equal("rekor_log_index" in withoutTag, false);
});

test("withReleaseGate changes only the gate and never edits the body it was given", () => {
  const gate = gateForCandidate({ ...candidate, expiresAt: "2026-12-21T16:00:00Z" });
  const next = withReleaseGate(basePolicyBody, gate);
  assert.equal("release_gate" in basePolicyBody.device_owner.auto_update, false);
  assert.deepEqual(next.device_owner.auto_update.release_gate, gate);
  assert.equal(next.device_owner.auto_update.enabled, true);
  assert.throws(
    () => withReleaseGate({ device_owner: { auto_update: true } }, gate),
    /auto_update is not an object/,
  );
  assert.throws(() => withReleaseGate({ rules: {} }, gate), /managed-device block/);
});

test("pinProblems refuses every shape the phone or validator would refuse", () => {
  const valid = gateForCandidate({ ...candidate, expiresAt: "2026-12-21T16:00:00Z" });
  assert.ok(pinProblems({ ...valid, mode: "server_pinned" }, NOW_MILLIS).includes("unknown_mode"));
  assert.ok(pinProblems({ ...valid, allowed_apk_sha256: "AB".repeat(32) }, NOW_MILLIS).includes("invalid_allowed_apk_sha256"));
  assert.ok(pinProblems({ ...valid, allowed_signer_sha256: "short" }, NOW_MILLIS).includes("invalid_allowed_signer_sha256"));
  assert.ok(pinProblems({ ...valid, allowed_version_code: 0 }, NOW_MILLIS).includes("invalid_allowed_version_code"));
  assert.ok(pinProblems({ ...valid, allowed_version_code: "2026121301" }, NOW_MILLIS).includes("invalid_allowed_version_code"));
  assert.ok(pinProblems({ ...valid, expires_at: "2026-12-21 16:00:00" }, NOW_MILLIS).includes("invalid_expires_at"));
  assert.ok(pinProblems(valid, Date.parse("2027-01-01T00:00:00Z")).includes("expired"));
  assert.ok(pinProblems({ ...valid, git_tag: "0.29.0" }, NOW_MILLIS).includes("invalid_git_tag"));
  assert.ok(pinProblems({ ...valid, rekor_log_index: -1 }, NOW_MILLIS).includes("invalid_rekor_log_index"));
  assert.ok(pinProblems({ ...valid, note: "trust me" }, NOW_MILLIS).includes("unknown_property"));
  assert.deepEqual(pinProblems("parent_pinned", NOW_MILLIS), ["not_object"]);
});

test("pinExpiry is second-precision UTC, defaults to seven days and refuses more than thirty", () => {
  assert.equal(pinExpiry(NOW_MILLIS), "2026-12-21T18:00:00Z");
  assert.equal(PIN_DEFAULT_DAYS, 7);
  assert.equal(PIN_MAX_DAYS, 30);
  assert.equal(pinExpiry(NOW_MILLIS, 999), pinExpiry(NOW_MILLIS, PIN_MAX_DAYS));
  assert.equal(pinExpiry(NOW_MILLIS, 0), pinExpiry(NOW_MILLIS, 1));
});

test("every refusal code has a sentence a parent can act on", () => {
  assert.match(pinProblemSentence(["expired"]), /expired/i);
  assert.match(pinProblemSentence(["unknown_property"]), /field/i);
  assert.match(pinProblemSentence([]), /could not be validated/i);
  assert.match(repositoryProblemSentence("untrusted_repository"), /not the one this phone trusts/i);
  assert.match(repositoryProblemSentence("timeout"), /did not answer/i);
  assert.match(repositoryProblemSentence("other"), /could not be read/i);
});

// ---------------------------------------------------------------------------
// Reading the repository index
// ---------------------------------------------------------------------------

test("only the repository the phone accepts is fetched", () => {
  assert.equal(trustedRepositoryBase("https://fdroid.freyajeffers.rocks/repo"), REPOSITORY_URL);
  assert.equal(trustedRepositoryBase(`${REPOSITORY_URL}?x=1`), null);
  assert.equal(trustedRepositoryBase("http://fdroid.freyajeffers.rocks/repo/"), null);
  assert.equal(trustedRepositoryBase("https://example.test/repo/"), null);
});

test("fetchRepositoryIndex bounds what it reads and reports a calm reason", async () => {
  let called = "";
  const ok = await fetchRepositoryIndex({
    fetchImpl: async (/** @type {string} */ url) => {
      called = url;
      return new Response(JSON.stringify(currentIndex), { status: 200 });
    },
  });
  assert.equal(ok.ok, true);
  assert.equal(called, `${REPOSITORY_URL}index-v2.json`);

  const untrusted = await fetchRepositoryIndex({
    repositoryBase: "https://example.test/repo/",
    fetchImpl: async () => {
      throw new Error("must not be called");
    },
  });
  assert.deepEqual(untrusted, { ok: false, reason: "untrusted_repository" });

  const unreadable = await fetchRepositoryIndex({
    fetchImpl: async () => new Response("nope", { status: 500 }),
  });
  assert.deepEqual(unreadable, { ok: false, reason: "unreachable" });

  const notJson = await fetchRepositoryIndex({
    fetchImpl: async () => new Response("<html>", { status: 200 }),
  });
  assert.deepEqual(notJson, { ok: false, reason: "not_json" });

  const huge = await fetchRepositoryIndex({
    maxBytes: 4,
    fetchImpl: async () => new Response("{\"packages\":{}}", { status: 200 }),
  });
  assert.deepEqual(huge, { ok: false, reason: "too_large" });

  const timeout = await fetchRepositoryIndex({
    fetchImpl: async () => {
      const error = new Error("timed out");
      error.name = "TimeoutError";
      throw error;
    },
  });
  assert.deepEqual(timeout, { ok: false, reason: "timeout" });
});

// ---------------------------------------------------------------------------
// The page
// ---------------------------------------------------------------------------

test("the page shows the candidate and the approval form, or explains why there is none", () => {
  const form = updatesPage({
    family: { id: FAMILY, name: "Winslow household" },
    device: { id: DEVICE, nickname: "Phone" },
    email: "parent@example.test",
    csrf: CSRF,
    gate: null,
    candidate,
    repository: { ok: true },
    policyBody: basePolicyBody,
    latched: true,
    canApprove: true,
    policyRevision: 4,
  });
  assert.match(form, /0\.29\.0/);
  assert.match(form, new RegExp(APK_SHA));
  assert.match(form, /Approve &amp; Pin Update/);
  assert.match(form, new RegExp(`action="/f/${FAMILY}/devices/${DEVICE}/updates"`));
  assert.match(form, /name="expected_revision" value="4"/);
  assert.match(form, /other parent's key/);

  const pinned = updatesPage({
    family: { id: FAMILY, name: "Winslow household" },
    device: { id: DEVICE, nickname: "Phone" },
    email: "parent@example.test",
    csrf: CSRF,
    gate: gateForCandidate({ ...candidate, expiresAt: "2026-12-21T16:00:00Z" }),
    candidate,
    repository: { ok: true },
    policyBody: basePolicyBody,
    latched: false,
    canApprove: true,
    policyRevision: 5,
  });
  assert.match(pinned, /This is the build the policy currently pins/);
  assert.match(pinned, /Dec 21, 2026, 4:00 PM UTC/);
  assert.match(pinned, /<time datetime="2026-12-21T16:00:00\.000Z"/);
  assert.match(pinned, /<details>[\s\S]*?<summary>Technical details<\/summary>[\s\S]*?APK SHA-256[\s\S]*?Signer SHA-256[\s\S]*?<\/details>/);

  const off = updatesPage({
    family: { id: FAMILY, name: "Winslow household" },
    device: { id: DEVICE, nickname: "Phone" },
    email: "parent@example.test",
    csrf: CSRF,
    gate: null,
    candidate,
    repository: { ok: true },
    policyBody: { device_owner: { auto_update: { enabled: false } } },
    canApprove: true,
  });
  assert.match(off, /Automatic updates are switched off/);
  assert.doesNotMatch(off, /Approve &amp; Pin Update/);

  const noForm = updatesPage({
    family: { id: FAMILY, name: "Winslow household" },
    device: { id: DEVICE, nickname: "Phone" },
    email: "parent@example.test",
    csrf: CSRF,
    gate: null,
    candidate,
    repository: { ok: true },
    policyBody: basePolicyBody,
    canApprove: false,
  });
  assert.match(noForm, /Only an owner or a parent/);
  assert.doesNotMatch(noForm, /Approve &amp; Pin Update/);
});

// ---------------------------------------------------------------------------
// The routes
// ---------------------------------------------------------------------------

function fakeClient({ latched = false, body = basePolicyBody, revision = 3, role = "owner" } = {}) {
  /** @type {Array<{name: string, args: any}>} */
  const rpcCalls = [];
  const client = {
    rpcCalls,
    from(table) {
      const chain = {
        select: () => chain,
        eq: () => chain,
        order: () => chain,
        limit: () => chain,
        maybeSingle: async () => ({
          data: table === "devices"
            ? { id: DEVICE, family_id: FAMILY, nickname: "Phone" }
            : table === "policy_revisions"
              ? { revision, body, published_at: "2026-12-14T17:00:00Z", signing_key_id: "local-dev-1" }
              : null,
          error: null,
        }),
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (name === "rpc_list_parent_keys_v1") {
        return {
          data: {
            keys: latched
              ? [{ parent_key_id: "a".repeat(64), scheme: "ed25519", status: "active", mine: true, user_id: "u1" }]
              : [],
            split_custody_latched: latched,
          },
          error: null,
        };
      }
      if (name === "rpc_policy_canonical_v1") {
        const canonical = JSON.stringify(args.p_body);
        return {
          data: { canonical, sha256: "d".repeat(64), challenge_b64url: "A".repeat(43) },
          error: null,
        };
      }
      return { data: {}, error: null };
    },
  };
  return { client, role };
}

function appFor({ client, role = "owner" }) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Winslow household", role });
    c.set("session", { email: "parent@example.test", access_token: "session-token" });
    const contentType = c.req.header("content-type") ?? "";
    if (contentType.includes("application/x-www-form-urlencoded")) {
      c.set("formBody", new URLSearchParams(await c.req.text()));
    }
    await next();
  });
  app.get(`/f/:familyId/devices/:deviceId/updates`, getDeviceUpdates);
  app.post(`/f/:familyId/devices/:deviceId/updates`, postDeviceUpdates);
  return app;
}

function withFetch(handler) {
  const previous = globalThis.fetch;
  globalThis.fetch = handler;
  return () => {
    globalThis.fetch = previous;
  };
}

const signedV2 = (expectedRevision = 3) => ({
  signature: "sig",
  key_id: "local-dev-1",
  sha256: "envelope-digest",
  body_sha256: "0".repeat(64),
  envelope_version: 2,
  expected_revision: expectedRevision,
  signed_payload: Buffer.from("PD_POLICY_V1\u0000{}").toString("base64"),
});

test("GET shows the repository candidate and the approval form", async () => {
  const restore = withFetch(async (url) => {
    assert.ok(String(url).endsWith("index-v2.json"));
    return new Response(JSON.stringify(currentIndex), { status: 200 });
  });
  try {
    const { client, role } = fakeClient();
    const response = await appFor({ client, role }).request(`/f/${FAMILY}/devices/${DEVICE}/updates`);
    assert.equal(response.status, 200);
    const page = await response.text();
    assert.match(page, /Update approval/);
    assert.match(page, /0\.29\.0/);
    assert.match(page, new RegExp(APK_SHA));
    assert.match(page, /Approve &amp; Pin Update/);
    assert.match(page, /name="expected_revision" value="3"/);
    assert.match(page, new RegExp(`/f/${FAMILY}/devices/${DEVICE}/updates`));
  } finally {
    restore();
  }
});

test("GET with an unreadable repository renders the calm reason and no form", async () => {
  const restore = withFetch(async () => new Response("down", { status: 503 }));
  try {
    const { client } = fakeClient();
    const response = await appFor({ client }).request(`/f/${FAMILY}/devices/${DEVICE}/updates`);
    assert.equal(response.status, 200);
    const page = await response.text();
    assert.match(page, /could not be read right now/);
    assert.doesNotMatch(page, /Approve &amp; Pin Update/);
  } finally {
    restore();
  }
});

test("POST builds the pin from the candidate and publishes it as a signed policy revision", async () => {
  const signRequests = [];
  const restore = withFetch(async (url, init) => {
    if (String(url).endsWith("index-v2.json")) {
      return new Response(JSON.stringify(currentIndex), { status: 200 });
    }
    assert.ok(String(url).endsWith("/sign-policy"));
    signRequests.push(JSON.parse(String(init?.body ?? "{}")));
    return new Response(JSON.stringify(signedV2(3)), { status: 200 });
  });
  try {
    const { client, role } = fakeClient({ latched: false });
    const response = await appFor({ client, role }).request(`/f/${FAMILY}/devices/${DEVICE}/updates`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", Cookie: `${config.csrfCookie}=${CSRF}` },
      body: new URLSearchParams({ csrf: CSRF, expected_revision: "3", days: "7" }).toString(),
    });
    assert.equal(response.status, 303);
    assert.equal(response.headers.get("location"), `/f/${FAMILY}/devices/${DEVICE}/updates?ok=published`);
    assert.equal(signRequests.length, 1);
    const gate = signRequests[0].body.device_owner.auto_update.release_gate;
    assert.equal(gate.mode, "parent_pinned");
    assert.equal(gate.allowed_apk_sha256, APK_SHA);
    assert.equal(gate.allowed_version_code, 2026121301);
    assert.equal(gate.allowed_signer_sha256, TRUSTED_SELF_SIGNER_SHA256);
    assert.equal(gate.git_tag, "v0.29.0");
    const expires = Date.parse(gate.expires_at);
    assert.ok(expires > Date.now() + 6 * 24 * 60 * 60 * 1000);
    assert.ok(expires < Date.now() + 8 * 24 * 60 * 60 * 1000);
    const publish = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
    assert.ok(publish, "publishing a pin must go through the signed policy RPC");
    assert.equal(publish.args.p_body.device_owner.auto_update.release_gate.allowed_apk_sha256, APK_SHA);
    assert.equal(publish.args.p_expected_revision, 3);
    assert.equal(client.rpcCalls.some((call) => call.name === "rpc_publish_policy_v3"), false);
  } finally {
    restore();
  }
});

test("POST refuses a candidate signed by a key this build does not trust", async () => {
  const wrongSigner = indexJson({
    "2026121301": {
      manifest: { versionCode: 2026121301, versionName: "0.29.0", signer: { sha256: [OTHER_SIGNER] } },
      file: { name: candidate.fileName, sha256: APK_SHA, size: candidate.size },
    },
  });
  let signed = false;
  const restore = withFetch(async (url) => {
    if (String(url).endsWith("index-v2.json")) return new Response(JSON.stringify(wrongSigner), { status: 200 });
    signed = true;
    return new Response(JSON.stringify(signedV2(3)), { status: 200 });
  });
  try {
    const { client } = fakeClient();
    const response = await appFor({ client }).request(`/f/${FAMILY}/devices/${DEVICE}/updates`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({ csrf: CSRF, expected_revision: "3", days: "7" }).toString(),
    });
    assert.equal(response.status, 400);
    assert.equal(signed, false);
    assert.match(await response.text(), /not signed by the key this build trusts/);
    assert.equal(client.rpcCalls.some((call) => call.name.startsWith("rpc_publish_policy")), false);
  } finally {
    restore();
  }
});

test("a latched household gets the co-sign step, and the co-signed POST publishes with the second signature", async () => {
  const restore = withFetch(async (url) => {
    if (String(url).endsWith("index-v2.json")) return new Response(JSON.stringify(currentIndex), { status: 200 });
    return new Response(JSON.stringify(signedV2(3)), { status: 200 });
  });
  try {
    const { client, role } = fakeClient({ latched: true });
    const app = appFor({ client, role });
    const first = await app.request(`/f/${FAMILY}/devices/${DEVICE}/updates`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({ csrf: CSRF, expected_revision: "3", days: "7" }).toString(),
    });
    assert.equal(first.status, 200);
    const coSign = await first.text();
    assert.match(coSign, /Co-sign this update approval/);
    assert.match(coSign, /name="pd_action" value="publish_policy"/);
    assert.match(coSign, /name="pd_body"/);
    assert.equal(client.rpcCalls.some((call) => call.name === "rpc_policy_canonical_v1"), true);
    assert.equal(client.rpcCalls.some((call) => call.name.startsWith("rpc_publish_policy")), false);

    const carried = client.rpcCalls.find((call) => call.name === "rpc_policy_canonical_v1");
    const bodyText = carried.args.p_body;
    const second = await app.request(`/f/${FAMILY}/devices/${DEVICE}/updates`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        csrf: CSRF,
        expected_revision: "3",
        pd_body: JSON.stringify(bodyText),
        cosign_key_id: "a".repeat(64),
        cosign_scheme: "ed25519",
        cosign_signature: "c2lnbmF0dXJl",
      }).toString(),
    });
    assert.equal(second.status, 303);
    const publish = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v3");
    assert.ok(publish, "a co-signed publish must use the co-signed entry point");
    assert.equal(publish.args.p_parent_cosignature.parent_key_id, "a".repeat(64));
    assert.equal(publish.args.p_body.device_owner.auto_update.release_gate.allowed_apk_sha256, APK_SHA);
  } finally {
    restore();
  }
});

test("POST refuses a stale approval form and a viewer", async () => {
  let signed = false;
  const restore = withFetch(async (/** @type {unknown} */ url) => {
    if (String(url).endsWith("/sign-policy")) signed = true;
    return new Response(JSON.stringify(currentIndex), { status: 200 });
  });
  try {
    const stale = await appFor({ client: fakeClient({ revision: 4 }).client }).request(
      `/f/${FAMILY}/devices/${DEVICE}/updates`,
      {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({ csrf: CSRF, expected_revision: "3", days: "7" }).toString(),
      },
    );
    assert.equal(stale.status, 409);
    assert.match(await stale.text(), /Somebody else published/);
    assert.equal(signed, false);

    const viewer = await appFor({ client: fakeClient().client, role: "viewer" }).request(
      `/f/${FAMILY}/devices/${DEVICE}/updates`,
      {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({ csrf: CSRF, expected_revision: "3", days: "7" }).toString(),
      },
    );
    assert.equal(viewer.status, 403);
  } finally {
    restore();
  }
});

test("a form carrying the exact same pin is reported unchanged rather than republished", async () => {
  // Relative to now: a fixed expiry here passed only until that instant, after which the
  // route refused the pin as expired (400) instead of reporting it unchanged (303).
  const gate = gateForCandidate({ ...candidate, expiresAt: pinExpiry(Date.now()) });
  const alreadyPinned = withReleaseGate(basePolicyBody, gate);
  let signed = false;
  const restore = withFetch(async (url) => {
    if (String(url).endsWith("index-v2.json")) return new Response(JSON.stringify(currentIndex), { status: 200 });
    signed = true;
    return new Response(JSON.stringify(signedV2(3)), { status: 200 });
  });
  try {
    const { client } = fakeClient({ body: alreadyPinned, latched: false });
    const response = await appFor({ client }).request(`/f/${FAMILY}/devices/${DEVICE}/updates`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        csrf: CSRF,
        expected_revision: "3",
        pd_body: JSON.stringify(alreadyPinned),
      }).toString(),
    });
    assert.equal(response.status, 303);
    assert.equal(response.headers.get("location"), `/f/${FAMILY}/devices/${DEVICE}/updates?ok=unchanged`);
    assert.equal(signed, false);
  } finally {
    restore();
  }
});
