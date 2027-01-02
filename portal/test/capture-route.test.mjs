import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { config } = await import("../src/env.js");
const { postDeviceCapture, postCaptureReconcile } = await import("../src/routes/device-data.js");
const { sha256Hex } = await import("../src/lib/policy-signing.js");
const { capturePolicyEdit } = await import("../src/lib/capture-policy.js");
const { deviceSettingsPage } = await import("../src/views.js");
const { captureFromSignedRevision } = await import("../src/lib/capture-policy.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
const CSRF = "csrf-value";

// The signing function emits v2 only (Wave S0-2B): the revision it binds is the one the
// publish must be made against, and the signed bytes travel with the signature. The
// canonical body and its digest are the fields the portal now checks (R9-PT-08), so the
// stand-in is computed from the body it is asked to sign -- a constant would make the
// route's comparison pass without proving it compared anything.
const canonicalOf = (/** @type {any} */ body) => JSON.stringify(body);
const signedV2 = (/** @type {any} */ body, expectedRevision = 2) => {
  const canonical = canonicalOf(body);
  return {
    signature: "sig",
    key_id: "key-1",
    sha256: sha256Hex(`PD_POLICY_V1\u0000${canonical}`),
    body_sha256: sha256Hex(canonical),
    canonical,
    envelope_version: 2,
    expected_revision: expectedRevision,
    signed_payload: Buffer.from(`PD_POLICY_V1\u0000${canonical}`).toString("base64"),
  };
};

function fakeClient({
  revision = null,
  applyError = null,
  publishError = null,
  applyResult = { applied: 1, added: 1, removed: 0, policy_revision: 3 },
} = {}) {
  const rpcCalls = [];
  // Every query builder is recorded so a test can assert the portal did not touch the
  // projection table directly: it is a projection of the signed policy, not a place the
  // portal writes rows.
  const queries = [];
  const client = {
    rpcCalls,
    queries,
    from(table) {
      const query = { table, op: "select", row: null, filters: {} };
      queries.push(query);
      const chain = {
        select: () => chain,
        eq: (column, value) => {
          query.filters[column] = value;
          return chain;
        },
        gte: () => chain,
        order: () => chain,
        limit: () => chain,
        insert: (row) => {
          query.op = "insert";
          query.row = row;
          return chain;
        },
        update: (row) => {
          query.op = "update";
          query.row = row;
          return chain;
        },
        upsert: (row) => {
          query.op = "upsert";
          query.row = row;
          return chain;
        },
        delete: () => {
          query.op = "delete";
          return chain;
        },
        // PostgREST's builder is a thenable: a query without `maybeSingle` is awaited
        // directly, and the policy route does exactly that for the usage list.
        then: (resolve) => Promise.resolve({ data: [], error: null }).then(resolve),
        maybeSingle: async () => ({
          data: table === "devices"
            ? { id: DEVICE, family_id: FAMILY, nickname: "Phone" }
            : table === "policies"
              ? { current_revision: revision?.revision ?? 0 }
              : revision,
          error: null,
        }),
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      // The canonical form the route compares the signed answer against (R9-PT-08).
      if (name === "rpc_policy_canonical_v1") {
        const canonical = canonicalOf(args?.p_body);
        return { data: { canonical, sha256: sha256Hex(canonical) }, error: null };
      }
      if (name === "rpc_apply_capture_blocks_v1") {
        if (applyError) return { data: null, error: applyError };
        // The RPC returns the row counts it wrote and the revision it projected from.
        return { data: applyResult, error: null };
      }
      if (name === "rpc_publish_policy_v2") {
        if (publishError) return { data: null, error: publishError };
        return { data: {}, error: null };
      }
      return { data: {}, error: null };
    },
  };
  return client;
}

function appFor(client) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Family" });
    c.set("session", { email: "parent@example.test", access_token: "session-token" });
    c.set("formBody", new URLSearchParams(await c.req.text()));
    await next();
  });
  app.post("/f/:familyId/devices/:deviceId/capture", postDeviceCapture);
  app.post("/f/:familyId/devices/:deviceId/capture/apply", postCaptureReconcile);
  return app;
}

async function postForm(app, fields, path = "/capture") {
  return app.request(`/f/${FAMILY}/devices/${DEVICE}${path}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
      Cookie: `${config.csrfCookie}=${CSRF}`,
    },
    body: new URLSearchParams(fields).toString(),
  });
}

/**
 * The signed policy is the authority and `app_capture_blocks` is only its projection. The
 * portal reaches the projection through `rpc_apply_capture_blocks_v1`, never with its own
 * query builder: a direct insert/delete would bypass the policy and hit the projection
 * trigger's refusal once a signed revision disagrees.
 *
 * @param {any} client
 */
function assertNoProjectionWrites(client) {
  assert.equal(
    client.queries.filter((query) => query.table === "app_capture_blocks").length,
    0,
    "the portal must not read or write app_capture_blocks directly",
  );
  assert.equal(
    client.rpcCalls.filter(
      (call) => call.name === "rpc_block_app_v1" || call.name === "rpc_unblock_app_v1",
    ).length,
    0,
    "the policy path must not call the legacy direct-write RPCs",
  );
}

test("a signed-policy block publishes and applies instead of writing the projection row", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    const client = fakeClient({
      revision: {
        revision: 2,
        body: { rules: { capture: { blocked_apps: [] } } },
      },
    });
    const response = await postForm(appFor(client), {
      csrf: CSRF, action: "block", package: "com.example.game", expected_revision: "2",
    });
    assert.equal(response.status, 303);
    // The redirect carries the reconcile counts, not a generic "saved": a parent should
    // see that the projection was pushed, not just that a form was accepted.
    assert.equal(
      response.headers.get("location"),
      `/f/${FAMILY}/devices/${DEVICE}/settings?notice=capture-reconciled&reconciled=1&revision=3&applied=1&added=1&removed=0`,
    );
    assert.deepEqual(client.rpcCalls.map((call) => call.name), [
      "rpc_list_parent_keys_v1",
      // The canonical form of the body is read back before signing so the signed
      // answer can be checked against it (R9-PT-08).
      "rpc_policy_canonical_v1",
      "rpc_publish_policy_v2",
      "rpc_apply_capture_blocks_v1",
    ]);
    const publishes = client.rpcCalls.filter((call) => call.name === "rpc_publish_policy_v2");
    assert.equal(publishes.length, 1);
    assert.deepEqual(publishes[0].args.p_body.rules.capture.blocked_apps, ["com.example.game"]);
    // The revision the envelope named is the one it is published against.
    assert.equal(publishes[0].args.p_expected_revision, 2);
    assert.equal(publishes[0].args.p_envelope_version, 2);
    // No projection row and no legacy RPC: the block lives in the signed policy only.
    assertNoProjectionWrites(client);
  } finally {
    globalThis.fetch = previousFetch;
  }
});

test("a signed-policy unblock publishes the policy without the package and applies the projection", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    const client = fakeClient({
      revision: { revision: 2, body: { rules: { capture: { blocked_apps: ["com.example.game"] } } } },
      applyResult: { applied: 1, added: 0, removed: 1, policy_revision: 3 },
    });
    const response = await postForm(appFor(client), {
      csrf: CSRF, action: "unblock", package: "com.example.game", expected_revision: "2",
    });
    assert.equal(response.status, 303);
    // The redirect carries the reconcile counts: removing one app is not a block.
    assert.equal(
      response.headers.get("location"),
      `/f/${FAMILY}/devices/${DEVICE}/settings?notice=capture-reconciled&reconciled=1&revision=3&applied=1&added=0&removed=1`,
    );
    assert.deepEqual(client.rpcCalls.map((call) => call.name), [
      "rpc_list_parent_keys_v1",
      "rpc_policy_canonical_v1",
      "rpc_publish_policy_v2",
      "rpc_apply_capture_blocks_v1",
    ]);
    const publishes = client.rpcCalls.filter((call) => call.name === "rpc_publish_policy_v2");
    assert.equal(publishes.length, 1);
    assert.deepEqual(publishes[0].args.p_body.rules.capture.blocked_apps, []);
    assert.equal(publishes[0].args.p_expected_revision, 2);
    assert.equal(publishes[0].args.p_envelope_version, 2);
    assertNoProjectionWrites(client);
  } finally {
    globalThis.fetch = previousFetch;
  }
});

test("without a signed policy the legacy direct projection write remains available", async () => {
  const client = fakeClient();
  const response = await postForm(appFor(client), {
    csrf: CSRF, action: "block", package: "com.example.game",
  });
  assert.equal(response.status, 303);
  assert.deepEqual(client.rpcCalls.map((call) => call.name), ["rpc_block_app_v1"]);
});

test("without a signed policy the legacy direct unblock remains available", async () => {
  const client = fakeClient();
  const response = await postForm(appFor(client), {
    csrf: CSRF, action: "unblock", package: "com.example.game",
  });
  assert.equal(response.status, 303);
  assert.deepEqual(client.rpcCalls.map((call) => call.name), ["rpc_unblock_app_v1"]);
});

test("an already-applied block still reconciles the projection", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    const client = fakeClient({
      revision: {
        revision: 2,
        body: { rules: { capture: { blocked_apps: ["com.example.game"] } } },
      },
    });
    const response = await postForm(appFor(client), {
      csrf: CSRF, action: "block", package: "com.example.game", expected_revision: "2",
    });
    assert.equal(response.status, 303);
    assert.deepEqual(client.rpcCalls.map((call) => call.name), [
      "rpc_list_parent_keys_v1",
      "rpc_apply_capture_blocks_v1",
    ]);
  } finally {
    globalThis.fetch = previousFetch;
  }
});

test("a failed projection reconcile after a publish warns without claiming the publish failed", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    const client = fakeClient({
      revision: { revision: 2, body: { rules: { capture: { blocked_apps: [] } } } },
      applyError: { code: "PT503", message: "the projection is unavailable" },
    });
    const response = await postForm(appFor(client), {
      csrf: CSRF, action: "block", package: "com.example.game", expected_revision: "2",
    });
    assert.equal(response.status, 303);
    const location = response.headers.get("location");
    assert.match(location, /notice=capture-reconcile-failed/);
    assert.match(location, /reconcile-failed=1/);
    // The publish landed; the failure is the projection, so the page must not say the
    // capture setting did not save or that nothing changed.
    assert.doesNotMatch(location, /capture-failed|capture-saved/);
    assert.equal(client.rpcCalls.filter((call) => call.name === "rpc_publish_policy_v2").length, 1);
    assert.equal(client.rpcCalls.filter((call) => call.name === "rpc_apply_capture_blocks_v1").length, 1);
  } finally {
    globalThis.fetch = previousFetch;
  }
});

test("the reconcile retry re-runs the projection and reports its counts", async () => {
  const client = fakeClient({
    revision: { revision: 3, body: { rules: { capture: { blocked_apps: ["com.example.game"] } } } },
  });
  const response = await postForm(appFor(client), { csrf: CSRF }, "/capture/apply");
  assert.equal(response.status, 303);
  assert.equal(
    response.headers.get("location"),
    `/f/${FAMILY}/devices/${DEVICE}/settings?notice=capture-reconciled&reconciled=1&revision=3&applied=1&added=1&removed=0`,
  );
  assert.deepEqual(client.rpcCalls.map((call) => call.name), ["rpc_apply_capture_blocks_v1"]);
});

test("the reconcile retry surfaces an apply failure as its own warning", async () => {
  const client = fakeClient({ applyError: { code: "PT503", message: "the projection is unavailable" } });
  const response = await postForm(appFor(client), { csrf: CSRF }, "/capture/apply");
  assert.equal(response.status, 303);
  const location = response.headers.get("location");
  assert.match(location, /notice=capture-reconcile-failed/);
  assert.match(location, /reconcile-failed=1/);
  assert.doesNotMatch(location, /capture-failed|capture-saved/);
  assert.deepEqual(client.rpcCalls.map((call) => call.name), ["rpc_apply_capture_blocks_v1"]);
});

test("a refused publish still flashes the capture failure", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    const client = fakeClient({
      revision: { revision: 2, body: { rules: { capture: { blocked_apps: [] } } } },
      publishError: { code: "PT422", message: "invalid policy" },
    });
    const response = await postForm(appFor(client), {
      csrf: CSRF, action: "block", package: "com.example.game", expected_revision: "2",
    });
    assert.equal(response.status, 303);
    assert.match(response.headers.get("location"), /error=capture-failed/);
    // Nothing was published, so nothing should have been reconciled.
    assert.equal(client.rpcCalls.filter((call) => call.name === "rpc_apply_capture_blocks_v1").length, 0);
    assert.equal(client.rpcCalls.filter((call) => call.name === "rpc_publish_policy_v2").length, 1);
    assertNoProjectionWrites(client);
  } finally {
    globalThis.fetch = previousFetch;
  }
});

function policyFake({ revisions, current, latest, publish }) {
  const rpcCalls = [];
  const state = { current, latest, publishes: 0 };
  const client = {
    rpcCalls,
    from(table) {
      const chain = {
        filters: {},
        select: () => chain,
        eq: (column, value) => {
          chain.filters[column] = value;
          return chain;
        },
        gte: () => chain,
        order: () => chain,
        limit: () => chain,
        then: (resolve) => Promise.resolve({ data: [], error: null }).then(resolve),
        maybeSingle: async () => {
          if (table === "devices") {
            return { data: { id: DEVICE, family_id: FAMILY, nickname: "Phone" }, error: null };
          }
          if (table === "policies") {
            return { data: { current_revision: state.current }, error: null };
          }
          if (table === "policy_revisions") {
            if (chain.filters.revision !== undefined) {
              const body = revisions[Number(chain.filters.revision)];
              return { data: body ? { revision: Number(chain.filters.revision), body } : null, error: null };
            }
            return { data: state.latest, error: null };
          }
          return { data: null, error: null };
        },
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (name === "rpc_policy_canonical_v1") {
        const canonical = canonicalOf(args?.p_body);
        return { data: { canonical, sha256: sha256Hex(canonical) }, error: null };
      }
      if (name === "rpc_publish_policy_v2") {
        state.publishes += 1;
        return publish(args, state);
      }
      if (name === "rpc_apply_capture_blocks_v1") {
        return { data: { applied: 1, added: 1, removed: 0, policy_revision: state.current + 1 }, error: null };
      }
      return { data: {}, error: null };
    },
  };
  return client;
}

test("a stale capture click that collides shows the merge page and publishes nothing", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    const base = { rules: { capture: { screen_text_seconds: 30, blocked_apps: [] } } };
    const theirs = {
      rules: { capture: { screen_text_seconds: 30, blocked_apps: ["com.example.other"] } },
    };
    const client = policyFake({
      revisions: { 2: base, 3: theirs },
      current: 2,
      latest: { revision: 2, body: base },
      publish: (_args, state) => {
        state.current = 3;
        state.latest = { revision: 3, body: theirs };
        return {
          data: null,
          error: { code: "PT412", message: "STALE_REVISION", details: "3" },
        };
      },
    });

    const response = await postForm(appFor(client), {
      csrf: CSRF,
      action: "block",
      package: "com.example.game",
      expected_revision: "2",
    });

    assert.equal(response.status, 409);
    // The merge page offers the one field both edits touched, and posts back to the
    // capture route with the action and package it came from.
    const html = await response.text();
    assert.match(html, /name="merge_0"/);
    assert.match(html, new RegExp(`action="/f/${FAMILY}/devices/${DEVICE}/capture"`));
    assert.match(html, /name="action" value="block"/);
    assert.match(html, /name="package" value="com.example.game"/);
    assert.match(html, /name="expected_revision" value="2"/);
    const publishes = client.rpcCalls.filter((call) => call.name === "rpc_publish_policy_v2");
    assert.equal(publishes.length, 1);
    assert.equal(client.rpcCalls.some((call) => call.name === "rpc_apply_capture_blocks_v1"), false);
  } finally {
    globalThis.fetch = previousFetch;
  }
});
test("resolving a stale capture merge publishes the merged policy and reconciles", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    const base = { rules: { capture: { screen_text_seconds: 30, blocked_apps: [] } } };
    const theirs = {
      rules: { capture: { screen_text_seconds: 30, blocked_apps: ["com.example.other"] } },
    };
    const client = policyFake({
      revisions: { 2: base, 3: theirs },
      current: 3,
      latest: { revision: 3, body: theirs },
      publish: () => ({ data: { revision: 4, sha256: "sha-4" }, error: null }),
    });

    // What the merge page would carry: the parent's base plus the click, and "keep mine"
    // on the blocked_apps conflict.
    const response = await postForm(appFor(client), {
      csrf: CSRF,
      mode: "merge",
      section: "",
      merge_base: "2",
      merge_theirs: "3",
      merge_mine: JSON.stringify(capturePolicyEdit(base, "block", "com.example.game")),
      merge_0: "mine",
      action: "block",
      package: "com.example.game",
      expected_revision: "2",
    });

    assert.equal(response.status, 303);
    assert.match(response.headers.get("location"), /notice=capture-saved/);
    const publishes = client.rpcCalls.filter((call) => call.name === "rpc_publish_policy_v2");
    assert.equal(publishes.length, 1);
    assert.equal(publishes[0].args.p_expected_revision, 3);
    assert.deepEqual(publishes[0].args.p_body.rules.capture.blocked_apps, ["com.example.game"]);
    assert.equal(client.rpcCalls.filter((call) => call.name === "rpc_apply_capture_blocks_v1").length, 1);
  } finally {
    globalThis.fetch = previousFetch;
  }
});
test("a stale capture click that does not collide publishes the merged body", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    // The co-parent's edit is a field the click does not touch. Publishing the stale
    // body would drop it; the merge has to carry it into the new revision.
    const base = { rules: { capture: { screen_text_seconds: 30, blocked_apps: [] } } };
    const theirs = { rules: { capture: { screen_text_seconds: 60, blocked_apps: [] } } };
    let attempt = 0;
    const client = policyFake({
      revisions: { 2: base, 3: theirs },
      current: 2,
      latest: { revision: 2, body: base },
      publish: (_args, state) => {
        attempt += 1;
        if (attempt === 1) {
          state.current = 3;
          state.latest = { revision: 3, body: theirs };
          return {
            data: null,
            error: { code: "PT412", message: "STALE_REVISION", details: "3" },
          };
        }
        return { data: { revision: 4, sha256: "sha-4" }, error: null };
      },
    });

    const response = await postForm(appFor(client), {
      csrf: CSRF,
      action: "block",
      package: "com.example.game",
      expected_revision: "2",
    });

    assert.equal(response.status, 303);
    const publishes = client.rpcCalls.filter((call) => call.name === "rpc_publish_policy_v2");
    assert.equal(publishes.length, 2);
    // The first attempt publishes against the revision the request named; the retry
    // publishes against the revision that landed meanwhile.
    assert.equal(publishes[0].args.p_expected_revision, 2);
    assert.equal(publishes[1].args.p_expected_revision, 3);
    assert.equal(publishes[1].args.p_body.rules.capture.screen_text_seconds, 60);
    assert.deepEqual(publishes[1].args.p_body.rules.capture.blocked_apps, ["com.example.game"]);
    assert.equal(client.rpcCalls.filter((call) => call.name === "rpc_apply_capture_blocks_v1").length, 1);
  } finally {
    globalThis.fetch = previousFetch;
  }
});
test("a second stale publish flashes capture-failed instead of reporting success", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) =>
      new Response(JSON.stringify(signedV2(JSON.parse(String(init?.body ?? "{}")).body)), { status: 200 });
  try {
    const base = { rules: { capture: { screen_text_seconds: 30, blocked_apps: [] } } };
    const theirs = { rules: { capture: { screen_text_seconds: 60, blocked_apps: [] } } };
    const later = { rules: { capture: { screen_text_seconds: 90, blocked_apps: [] } } };
    let attempt = 0;
    const client = policyFake({
      revisions: { 2: base, 3: theirs, 4: later },
      current: 2,
      latest: { revision: 2, body: base },
      publish: (_args, state) => {
        attempt += 1;
        // The first attempt loses to revision 3, the retry loses again to revision 4.
        state.current = attempt === 1 ? 3 : 4;
        state.latest = { revision: state.current, body: attempt === 1 ? theirs : later };
        return {
          data: null,
          error: { code: "PT412", message: "STALE_REVISION", details: String(state.current) },
        };
      },
    });

    const response = await postForm(appFor(client), {
      csrf: CSRF,
      action: "block",
      package: "com.example.game",
      expected_revision: "2",
    });

    assert.equal(response.status, 303);
    assert.match(response.headers.get("location"), /error=capture-failed/);
    assert.equal(client.rpcCalls.filter((call) => call.name === "rpc_publish_policy_v2").length, 2);
    assert.equal(client.rpcCalls.some((call) => call.name === "rpc_apply_capture_blocks_v1"), false);
  } finally {
    globalThis.fetch = previousFetch;
  }
});

// The device page is where the two states are visible to a parent: a phone with no signed
// policy shows the projection and offers the direct-write form (no expected revision, so
// the route falls back to rpc_block_app_v1); a phone with a signed policy shows the signed
// list and carries the revision so the route publishes instead of writing the projection.
function renderDevicePage({ revision = null, capture }) {
  // The route does this transformation before rendering (device.js); the page itself
  // only ever sees the resolved capture, so the test applies the same rule.
  const rendered = captureFromSignedRevision(revision, capture);
  return deviceSettingsPage({
    device: {
      id: DEVICE,
      nickname: "Test phone",
      model: "Pixel 7a",
      policy_state: "active",
      last_seen_at: new Date().toISOString(),
    },
    policy: { id: "policy-1", current_revision: revision?.revision ?? 0, status: "published" },
    revision,
    usageRows: [],
    commands: [],
    family: { id: FAMILY, name: "Family" },
    email: "parent@example.test",
    csrf: CSRF,
    capture: rendered,
    installedApps: [],
    capabilities: [],
    required: [],
  });
}

const projectionCapture = {
  retention_days: 7,
  blocked: ["com.example.game"],
  policy_revision: null,
  policy_sha256: null,
  policy_source: "projection",
};

test("the device page renders the projection for a no-policy device and the block form stays direct-write", async () => {
  const html = renderDevicePage({ capture: projectionCapture });
  // The projection is what the phone has before its first signed publish, and the page
  // says so rather than dressing it up as a policy.
  assert.match(html, /com\.example\.game/);
  assert.match(html, /direct write \(not from policy\)/);
  assert.match(html, /This list is the server projection until this phone has a signed policy\./);
  // No expected revision means the route cannot publish; it takes the direct RPC path.
  assert.doesNotMatch(html, /name="expected_revision"/);
  assert.match(html, new RegExp(`action="/f/${FAMILY}/devices/${DEVICE}/capture"`));

  // The same state through the route: the direct RPC is still the write path.
  const client = fakeClient();
  const response = await postForm(appFor(client), {
    csrf: CSRF, action: "block", package: "com.example.game",
  });
  assert.equal(response.status, 303);
  assert.deepEqual(client.rpcCalls.map((call) => call.name), ["rpc_block_app_v1"]);
});

test("the device page renders the signed list for a device with a policy, not the stale projection", () => {
  const signedRevision = {
    revision: 2,
    body: {
      rules: {
        capture: { blocked_apps: ["com.example.game", "com.example.video"] },
      },
    },
    body_sha256: "a".repeat(64),
    signing_key_id: "fixture-key",
    published_at: new Date().toISOString(),
  };
  // The projection still lists an older app; the signed policy must win the render.
  const html = renderDevicePage({
    revision: signedRevision,
    capture: {
      retention_days: 7,
      blocked: ["com.example.old"],
      policy_revision: null,
      policy_sha256: null,
      policy_source: "projection",
    },
  });

  assert.match(html, /com\.example\.video/);
  assert.match(html, /from policy rev 2/);
  assert.match(html, /These blocks come from signed policy revision 2/);
  assert.doesNotMatch(html, /com\.example\.old/);
  assert.match(html, /name="expected_revision" value="2"/);
});
