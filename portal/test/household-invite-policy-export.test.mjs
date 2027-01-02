// @ts-check
import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";
import { Window } from "happy-dom";

import { PORTAL_INVITE_COPY_JS, PORTAL_POLICY_IMPORT_JS } from "../src/assets.js";
import { INVITE_CREATED_COOKIE, encodeInviteCreated } from "../src/lib/portal-controls.js";
import { postInvite } from "../src/routes/family-actions.js";
import { getHousehold } from "../src/routes/household.js";
import { getPolicyAdvanced, getPolicyExport, postPolicy } from "../src/routes/policy.js";
import { getInviteCopyJs, getPolicyImportJs } from "../src/routes/static-assets.js";
import {
  advancedPolicyPage,
  householdPage,
  overviewPage,
  policyPage,
} from "../src/views.js";

const family = { id: "fam1", name: "Winslow household" };
const device = {
  id: "dev1",
  family_id: "fam1",
  nickname: "Robin's phone",
  model: "Pixel 8",
  enrollment_state: "active",
  policy_state: "active",
};
const samplePolicyBody = {
  rules: {
    apps: [{ package: "com.example.chat", daily_budget_seconds: 1800 }],
    exceptions: [{ kind: "emergency_calling" }],
    collection: { required: ["usage"] },
    capture: { usage_seconds: 300 },
  },
  bedtime: { start: "21:00", end: "07:00" },
};

test("householdPage shows invite form with parent/viewer roles and optional email for owner/parent, hides it for viewer, and overviewPage omits it", () => {
  const ownerHtml = householdPage({
    family,
    role: "owner",
    members: [{ user_id: "u1", display_name: "Ada Owner", role: "owner", status: "active", is_self: true }],
    children: [],
    devices: [],
    csrf: "csrf-1",
  });
  assert.match(ownerHtml, /<form method="post" action="\/f\/fam1\/invite"/);
  assert.match(ownerHtml, /<select id="invite-role" name="role">[\s\S]*?<option value="parent" selected>Parent<\/option>[\s\S]*?<option value="viewer">Viewer<\/option>/);
  assert.match(ownerHtml, /<input id="invite-email" name="email" type="email"/);
  assert.match(ownerHtml, /That is you\. Leaving is on the <a href="\/account">account page<\/a>\./);
  assert.doesNotMatch(ownerHtml, /href="\/sign-out">account page/);

  const parentHtml = householdPage({
    family,
    role: "parent",
    members: [{ user_id: "u2", display_name: "Pat Parent", role: "parent", status: "active", is_self: true }],
    children: [],
    devices: [],
    csrf: "csrf-1",
  });
  assert.match(parentHtml, /<form method="post" action="\/f\/fam1\/invite"/);

  const viewerHtml = householdPage({
    family,
    role: "viewer",
    members: [{ user_id: "u3", display_name: "Vic Viewer", role: "viewer", status: "active", is_self: true }],
    children: [],
    devices: [],
    csrf: "csrf-1",
  });
  assert.doesNotMatch(viewerHtml, /action="\/f\/fam1\/invite"/);

  const overviewHtml = overviewPage({
    devices: [device],
    usage: {},
    family,
    email: "owner@example.com",
    csrf: "csrf-1",
  });
  assert.doesNotMatch(overviewHtml, /id="invite"/);
  assert.doesNotMatch(overviewHtml, /action="\/f\/fam1\/invite"/);
});

test("postInvite passes role and optional email to rpc_create_invite_v1, scopes cookie to /household, and redirects there", async () => {
  /** @type {Array<{fn: string, args: any}>} */
  const calls = [];
  const token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd";
  const expiresAt = "2027-01-08T00:00:00Z";

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("family", family);
    c.set("client", {
      rpc: async (fn, args) => {
        calls.push({ fn, args });
        return { data: { token, expires_at: expiresAt }, error: null };
      },
    });
    const body = await c.req.parseBody();
    const form = new URLSearchParams();
    for (const [k, v] of Object.entries(body)) form.append(k, String(v));
    c.set("formBody", form);
    await next();
  });
  app.post("/f/:familyId/invite", postInvite);

  const res = await app.request("http://127.0.0.1/f/fam1/invite", {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: "role=viewer&email=grandparent%40example.com",
  });

  assert.equal(res.status, 303);
  assert.equal(res.headers.get("location"), "/f/fam1/household");
  assert.equal(calls.length, 1);
  assert.equal(calls[0].fn, "rpc_create_invite_v1");
  assert.deepEqual(calls[0].args, {
    p_family: "fam1",
    p_role: "viewer",
    p_email: "grandparent@example.com",
  });
  const setCookie = res.headers.get("set-cookie") ?? "";
  assert.match(setCookie, new RegExp(`${INVITE_CREATED_COOKIE}=`));
  assert.match(setCookie, /Path=\/f\/fam1\/household/);
  assert.match(setCookie, /HttpOnly/i);

  // Invalid role is rejected before calling the RPC.
  const bad = await app.request("http://127.0.0.1/f/fam1/invite", {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: "role=owner",
  });
  assert.equal(bad.status, 303);
  assert.equal(bad.headers.get("location"), "/f/fam1/household?notice=invite-failed");
  assert.equal(calls.length, 1);
});

test("getHousehold renders one-time invite link with Copy button and /assets/invite-copy.js, then clears the cookie", async () => {
  const token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd";
  const expiresAt = "2027-01-08T00:00:00Z";
  const cookiePayload = encodeURIComponent(encodeInviteCreated({ token, expiresAt }));

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("family", family);
    c.set("session", { email: "owner@example.com", user_id: "u1" });
    c.set("client", {
      rpc: async (fn) => {
        if (fn === "rpc_household_overview_v1") {
          return {
            data: {
              role: "owner",
              members: [{ user_id: "u1", display_name: "Ada Owner", role: "owner", status: "active", is_self: true }],
              children: [],
            },
            error: null,
          };
        }
        return { data: null, error: null };
      },
      from: () => ({
        select: () => ({
          eq: () => ({
            neq: () => ({
              order: async () => ({ data: [], error: null }),
            }),
            order: async () => ({ data: [], error: null }),
          }),
        }),
      }),
    });
    await next();
  });
  app.get("/f/:familyId/household", getHousehold);

  const withInvite = await app.request("http://127.0.0.1/f/fam1/household", {
    headers: { cookie: `${INVITE_CREATED_COOKIE}=${cookiePayload}` },
  });
  assert.equal(withInvite.status, 200);
  const htmlWithInvite = await withInvite.text();
  assert.match(htmlWithInvite, new RegExp(`<code class="invite">[^<]+/join/${token}</code>`));
  assert.match(htmlWithInvite, /data-copy-invite/);
  assert.match(htmlWithInvite, /<script src="\/assets\/invite-copy\.js" defer><\/script>/);
  assert.match(withInvite.headers.get("set-cookie") ?? "", new RegExp(`${INVITE_CREATED_COOKIE}=;.*Path=/f/fam1/household`));

  const withoutInvite = await app.request("http://127.0.0.1/f/fam1/household");
  assert.equal(withoutInvite.status, 200);
  const htmlWithoutInvite = await withoutInvite.text();
  assert.doesNotMatch(htmlWithoutInvite, /\/assets\/invite-copy\.js/);
});

test("GET /f/:familyId/devices/:deviceId/policy/export downloads latest revision body as JSON attachment and returns 404 for foreign devices", async () => {
  const devicesById = new Map([
    ["dev1", device],
    ["dev-other", { ...device, id: "dev-other", family_id: "fam-other" }],
  ]);

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("family", family);
    c.set("client", {
      from: (table) => ({
        select: () => ({
          eq: (_col, val) => {
            if (table === "devices") {
              return {
                maybeSingle: async () => ({ data: devicesById.get(val) ?? null, error: null }),
              };
            }
            if (table === "policy_revisions") {
              return {
                order: () => ({
                  limit: () => ({
                    maybeSingle: async () => ({
                      data: { revision: 4, body: samplePolicyBody },
                      error: null,
                    }),
                  }),
                }),
              };
            }
            return { maybeSingle: async () => ({ data: null, error: null }) };
          },
        }),
      }),
    });
    await next();
  });
  app.get("/f/:familyId/devices/:deviceId/policy/export", getPolicyExport);

  const ok = await app.request("http://127.0.0.1/f/fam1/devices/dev1/policy/export");
  assert.equal(ok.status, 200);
  assert.equal(ok.headers.get("content-type"), "application/json; charset=utf-8");
  assert.match(
    ok.headers.get("content-disposition") ?? "",
    /^attachment; filename="phone-diary-policy-robin-s-phone-r4\.json"$/,
  );
  assert.deepEqual(JSON.parse(await ok.text()), samplePolicyBody);

  const foreign = await app.request("http://127.0.0.1/f/fam1/devices/dev-other/policy/export");
  assert.equal(foreign.status, 404);

  const missing = await app.request("http://127.0.0.1/f/fam1/devices/nonexistent/policy/export");
  assert.equal(missing.status, 404);
});

test("policyPage and advancedPolicyPage render Export policy JSON links and advancedPolicyPage includes file import control and script", async () => {
  const simpleHtml = policyPage({
    device,
    policy: { current_revision: 4 },
    revision: { revision: 4, body: samplePolicyBody },
    family,
    email: "owner@example.com",
    csrf: "csrf-1",
  });
  assert.match(simpleHtml, /<a href="\/f\/fam1\/devices\/dev1\/policy\/export" download>Export policy JSON<\/a>/);

  const advancedHtml = advancedPolicyPage({
    device,
    policy: { current_revision: 4 },
    revision: { revision: 4, body: samplePolicyBody },
    family,
    email: "owner@example.com",
    csrf: "csrf-1",
  });
  assert.match(advancedHtml, /<a href="\/f\/fam1\/devices\/dev1\/policy\/export" download>Export policy JSON<\/a>/);
  assert.match(advancedHtml, /<input type="file" id="policy-import-file" accept="\.json,application\/json" data-policy-import-file>/);
  assert.match(advancedHtml, /<textarea name="raw_body"/);

  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("family", family);
    c.set("session", { email: "owner@example.com", user_id: "u1" });
    c.set("client", {
      from: (table) => ({
        select: () => ({
          eq: () => {
            if (table === "devices") {
              return { maybeSingle: async () => ({ data: device, error: null }) };
            }
            if (table === "policies") {
              return { maybeSingle: async () => ({ data: { current_revision: 4 }, error: null }) };
            }
            if (table === "policy_revisions") {
              return {
                order: () => ({
                  limit: () => ({
                    maybeSingle: async () => ({ data: { revision: 4, body: samplePolicyBody }, error: null }),
                  }),
                }),
              };
            }
            if (table === "policy_acknowledgements") {
              return {
                order: () => ({
                  limit: () => ({ maybeSingle: async () => ({ data: null, error: null }) }),
                }),
              };
            }
            return { maybeSingle: async () => ({ data: null, error: null }) };
          },
        }),
      }),
    });
    await next();
  });
  app.get("/f/:familyId/devices/:deviceId/policy/advanced", getPolicyAdvanced);

  const res = await app.request("http://127.0.0.1/f/fam1/devices/dev1/policy/advanced");
  assert.equal(res.status, 200);
  const body = await res.text();
  assert.match(body, /<script src="\/assets\/policy-import\.js" defer><\/script>/);
});

test("static asset handlers serve invite-copy.js and policy-import.js with ETag", async () => {
  const app = new Hono();
  app.get("/assets/invite-copy.js", getInviteCopyJs);
  app.get("/assets/policy-import.js", getPolicyImportJs);

  for (const path of ["/assets/invite-copy.js", "/assets/policy-import.js"]) {
    const res = await app.request(`http://127.0.0.1${path}`);
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("content-type"), "text/javascript; charset=utf-8");
    const etag = res.headers.get("etag");
    assert.ok(etag);
    const cached = await app.request(`http://127.0.0.1${path}`, {
      headers: { "if-none-match": etag },
    });
    assert.equal(cached.status, 304);
  }
});

test("PORTAL_INVITE_COPY_JS copies the invite link via navigator.clipboard and announces status", async () => {
  const win = new Window();
  win.document.body.innerHTML = householdPage({
    family,
    role: "owner",
    members: [],
    children: [],
    devices: [],
    csrf: "csrf-1",
    inviteLink: "https://portal.example.test/join/tok1234567890abcdef",
    inviteExpiresAt: "2027-01-08T00:00:00Z",
  });

  let copied = "";
  Object.defineProperty(win.navigator, "clipboard", {
    value: {
      writeText: async (text) => {
        copied = text;
      },
    },
    configurable: true,
  });

  win.eval(PORTAL_INVITE_COPY_JS);
  const button = /** @type {any} */ (win.document.querySelector("[data-copy-invite]"));
  assert.ok(button);
  button.click();
  await new Promise((r) => setTimeout(r, 10));

  assert.equal(copied, "https://portal.example.test/join/tok1234567890abcdef");
  const status = /** @type {any} */ (win.document.querySelector("[data-copy-status]"));
  assert.equal(status.hidden, false);
  assert.match(status.textContent, /copied/i);
  await win.happyDOM.close();
});

test("PORTAL_POLICY_IMPORT_JS populates raw_body from a JSON file or paste and flips mode to raw", async () => {
  const win = new Window();
  win.document.body.innerHTML = advancedPolicyPage({
    device,
    policy: { current_revision: 4 },
    revision: { revision: 4, body: samplePolicyBody },
    family,
    email: "owner@example.com",
    csrf: "csrf-1",
  });

  win.eval(PORTAL_POLICY_IMPORT_JS);

  const textarea = /** @type {any} */ (win.document.querySelector('textarea[name="raw_body"]'));
  const modeInput = /** @type {any} */ (win.document.querySelector('input[name="mode"]'));
  const fileInput = /** @type {any} */ (win.document.querySelector("[data-policy-import-file]"));
  const status = /** @type {any} */ (win.document.querySelector("[data-policy-import-status]"));

  assert.equal(modeInput.value, "editor");

  // 1. Pasting into raw_body switches mode to raw; clearing switches back to editor.
  textarea.value = JSON.stringify(samplePolicyBody);
  textarea.dispatchEvent(new win.Event("input", { bubbles: true }));
  assert.equal(modeInput.value, "raw");

  textarea.value = "   ";
  textarea.dispatchEvent(new win.Event("input", { bubbles: true }));
  assert.equal(modeInput.value, "editor");

  // 2. Selecting a JSON file populates raw_body, sets mode=raw, opens <details>, and reports status.
  const imported = {
    rules: {
      apps: [{ package: "com.example.games", daily_budget_seconds: 900 }],
      exceptions: [{ kind: "emergency_calling" }],
    },
  };
  Object.defineProperty(fileInput, "files", {
    value: [{ name: "device-a-policy.json", text: async () => JSON.stringify(imported) }],
    configurable: true,
  });
  fileInput.dispatchEvent(new win.Event("change", { bubbles: true }));
  await new Promise((r) => setTimeout(r, 10));

  assert.deepEqual(JSON.parse(textarea.value), imported);
  assert.equal(modeInput.value, "raw");
  assert.equal(status.hidden, false);
  assert.match(status.textContent, /device-a-policy\.json/);

  // 3. Invalid JSON file reports an error cleanly.
  Object.defineProperty(fileInput, "files", {
    value: [{ name: "broken.json", text: async () => "{not-json" }],
    configurable: true,
  });
  fileInput.dispatchEvent(new win.Event("change", { bubbles: true }));
  await new Promise((r) => setTimeout(r, 10));
  assert.match(status.textContent, /not valid JSON/i);

  await win.happyDOM.close();
});

test("postPolicy publishes raw_body with mode=raw through linting and signing", async () => {
  const originalFetch = globalThis.fetch;
  /** @type {Array<{rpc: string, args: any}>} */
  const rpcCalls = [];
  const importedBody = {
    rules: {
      apps: [{ package: "com.example.games", daily_budget_seconds: 900 }],
      exceptions: [{ kind: "emergency_calling" }],
      collection: { required: ["usage"] },
    },
    bedtime: { start: "21:00", end: "07:00" },
  };
  const canonicalJson = JSON.stringify(importedBody);
  const { createHash } = await import("node:crypto");
  const digest = createHash("sha256").update(canonicalJson).digest("hex");

  globalThis.fetch = async () =>
    new Response(
      JSON.stringify({
        envelope_version: 2,
        canonical: canonicalJson,
        sha256: digest,
        signature: "c2lnbmF0dXJl",
        key_id: "test-key-1",
        expected_revision: 4,
        signed_payload: canonicalJson,
      }),
      { status: 200, headers: { "content-type": "application/json" } },
    );

  try {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("family", family);
      c.set("session", { email: "owner@example.com", user_id: "u1", access_token: "tok" });
      c.set("client", {
        from: (table) => ({
          select: () => ({
            eq: () => {
              if (table === "devices") {
                return { maybeSingle: async () => ({ data: device, error: null }) };
              }
              if (table === "policies") {
                return { maybeSingle: async () => ({ data: { current_revision: 4 }, error: null }) };
              }
              if (table === "policy_revisions") {
                return {
                  order: () => ({
                    limit: () => ({
                      maybeSingle: async () => ({ data: { revision: 4, body: samplePolicyBody }, error: null }),
                    }),
                  }),
                };
              }
              return { maybeSingle: async () => ({ data: null, error: null }) };
            },
          }),
        }),
        rpc: async (fn, args) => {
          rpcCalls.push({ rpc: fn, args });
          if (fn === "rpc_list_parent_keys_v1") {
            return { data: { split_custody: false, keys: [] }, error: null };
          }
          if (fn === "rpc_policy_canonical_v1") {
            return { data: { canonical: canonicalJson, sha256: digest }, error: null };
          }
          if (fn === "rpc_publish_policy_v2" || fn === "rpc_publish_policy_v1") {
            return { data: { revision: 5, sha256: digest }, error: null };
          }
          return { data: null, error: null };
        },
      });
      const parsedBody = await c.req.parseBody();
      const form = new URLSearchParams();
      for (const [k, v] of Object.entries(parsedBody)) form.append(k, String(v));
      c.set("formBody", form);
      await next();
    });
    app.post("/f/:familyId/devices/:deviceId/policy", postPolicy);

    const form = new URLSearchParams({
      mode: "raw",
      section: "advanced",
      expected_revision: "4",
      raw_body: JSON.stringify(importedBody),
    });

    const res = await app.request("http://127.0.0.1/f/fam1/devices/dev1/policy", {
      method: "POST",
      headers: { "content-type": "application/x-www-form-urlencoded" },
      body: form.toString(),
    });

    assert.equal(res.status, 303);
    assert.equal(res.headers.get("location"), "/f/fam1/devices/dev1/policy/advanced?ok=published");
    assert.ok(
      rpcCalls.some((c) => c.rpc === "rpc_publish_policy_v2" || c.rpc === "rpc_publish_policy_v1"),
      "raw imported policy must be published through the policy publish RPC",
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});
