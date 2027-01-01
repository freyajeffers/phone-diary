// @ts-check
// Household co-parent invite management and in-portal policy copy tests.

import assert from "node:assert/strict";
import test from "node:test";

import { PORTAL_COPY_JS } from "../src/assets.js";
import { formErrorTarget } from "../src/lib/csrf.js";
import { copiedPolicySummary, prepareCopiedPolicy } from "../src/lib/policy-copy.js";
import {
  INVITE_CREATED_COOKIE,
  inviteAcceptedTarget,
  inviteCreatedPath,
} from "../src/lib/portal-controls.js";
import { postInvite } from "../src/routes/family-actions.js";
import { postInviteRevoke } from "../src/routes/household.js";
import { postPolicyCopyFrom } from "../src/routes/policy.js";
import {
  COPY_SCRIPT_URL,
  copyLinkScript,
  householdPage,
  invitePanel,
  overviewPage,
  pendingInvitesSection,
  policyPage,
} from "../src/views.js";

const FAMILY_ID = "11111111-1111-4111-8111-111111111111";
const OTHER_FAMILY_ID = "22222222-2222-4222-8222-222222222222";
const DEVICE_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const DEVICE_B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const DEVICE_OTHER = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
const INVITE_ID = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";

const family = { id: FAMILY_ID, name: "Winslow household" };
const csrf = "csrf-token-123";

/**
 * Minimal Hono-like context for direct route handler tests.
 * @param {{params?: Record<string, string>, form?: Record<string, string>, client: any, family?: any, session?: any}} opts
 */
function makeContext({ params = {}, form = {}, client, family: fam = family, session = { email: "ada@example.com", user_id: "u1" } }) {
  const formData = new FormData();
  for (const [k, v] of Object.entries(form)) formData.set(k, v);
  const store = new Map([
    ["client", client],
    ["family", fam],
    ["session", session],
    ["formBody", formData],
    ["theme", "system"],
    ["pendingAsksCount", 0],
    ["csrf", csrf],
  ]);
  /** @type {Array<{name: string, value: string, opts: any}>} */
  const cookies = [];
  /** @type {Record<string, string>} */
  const headers = {};
  return {
    cookies,
    headers,
    get(key) {
      return store.get(key);
    },
    set(key, value) {
      store.set(key, value);
    },
    header(name, value) {
      headers[name.toLowerCase()] = value;
    },
    req: {
      param(name) {
        return params[name];
      },
      query() {
        return undefined;
      },
      header() {
        return undefined;
      },
      raw: new Request("https://portal.example/f/" + fam.id),
    },
    redirect(location, status = 302) {
      return { kind: "redirect", location, status, headers };
    },
    html(body, status = 200) {
      return { kind: "html", body, status, headers };
    },
  };
}

// ---------------------------------------------------------------------------
// 1. Invite cookie path & CSRF target
// ---------------------------------------------------------------------------

test("inviteCreatedPath scopes to /household while inviteAcceptedTarget stays on overview", () => {
  assert.equal(inviteCreatedPath(FAMILY_ID), `/f/${FAMILY_ID}/household`);
  assert.equal(inviteAcceptedTarget(FAMILY_ID), `/f/${FAMILY_ID}?notice=joined`);
  assert.equal(inviteCreatedPath("../escape"), "");
  assert.equal(inviteAcceptedTarget("../escape"), "/");
});

test("CSRF targets route invite and policy copy-from back to their owning pages", () => {
  assert.deepEqual(formErrorTarget({ path: `/f/${FAMILY_ID}/invite` }), {
    path: `/f/${FAMILY_ID}/household`,
    code: "session",
  });
  assert.deepEqual(formErrorTarget({ path: `/f/${FAMILY_ID}/household/invites/${INVITE_ID}/revoke` }), {
    path: `/f/${FAMILY_ID}/household`,
    code: "session",
  });
  assert.deepEqual(formErrorTarget({ path: `/f/${FAMILY_ID}/devices/${DEVICE_A}/policy/copy-from` }), {
    path: `/f/${FAMILY_ID}/devices/${DEVICE_A}/policy`,
    code: "session",
  });
});

// ---------------------------------------------------------------------------
// 2. Invite panel, CSP-compliant Copy button, and Pending Invites table
// ---------------------------------------------------------------------------

test("invitePanel offers parent/viewer role selection and optional email", () => {
  const html = invitePanel({ csrf, familyId: FAMILY_ID });
  assert.match(html, /<select id="invite-role" name="role">/);
  assert.match(html, /<option value="parent" selected>/);
  assert.match(html, /<option value="viewer">/);
  assert.match(html, /<input id="invite-email" name="email" type="email"/);
  assert.doesNotMatch(html, /<script/i);
  assert.doesNotMatch(html, /\sonclick=/i);
});

test("invitePanel with link renders plain-text code and CSP-compliant Copy button", () => {
  const expiresAt = new Date(Date.now() + 86400 * 1000).toISOString();
  const html = invitePanel({
    csrf,
    familyId: FAMILY_ID,
    link: "https://portal.example/join/secret-token-value-1234567890",
    expiresAt,
  });
  assert.match(html, /<code class="invite">https:\/\/portal\.example\/join\/secret-token-value-1234567890<\/code>/);
  assert.match(html, /data-copy-target="invite-link-code"/);
  assert.match(html, /data-copy-feedback="invite-copy-status"/);
  assert.match(html, /id="invite-copy-status"[^>]*data-enhance-only hidden/);
  assert.doesNotMatch(html, /<script/i);
  assert.doesNotMatch(html, /\sonclick=/i);

  assert.equal(COPY_SCRIPT_URL, "/assets/portal-copy.js");
  assert.match(copyLinkScript("https://portal.example/join/tok"), /<script src="\/assets\/portal-copy\.js" defer><\/script>/);
  assert.equal(copyLinkScript(""), "");
  assert.match(PORTAL_COPY_JS, /navigator\.clipboard/);
  assert.match(PORTAL_COPY_JS, /data-copy-target/);
});

test("pendingInvitesSection shows only active pending invites with Revoke forms", () => {
  const future = new Date(Date.now() + 3 * 86400 * 1000).toISOString();
  const past = new Date(Date.now() - 3600 * 1000).toISOString();
  const html = pendingInvitesSection({
    familyId: FAMILY_ID,
    csrf,
    invites: [
      { id: INVITE_ID, role: "parent", email: "coparent@example.com", expires_at: future, revoked_at: null, accepted_at: null },
      { id: "22222222-2222-4222-8222-222222222222", role: "viewer", email: null, expires_at: future, revoked_at: null, accepted_at: null },
      { id: "33333333-3333-4333-8333-333333333333", role: "parent", email: "revoked@example.com", expires_at: future, revoked_at: past, accepted_at: null },
      { id: "44444444-4444-4444-8444-444444444444", role: "parent", email: "expired@example.com", expires_at: past, revoked_at: null, accepted_at: null },
    ],
  });
  assert.match(html, /coparent@example\.com/);
  assert.match(html, /Any signed-in account/);
  assert.match(html, new RegExp(`action="/f/${FAMILY_ID}/household/invites/${INVITE_ID}/revoke"`));
  assert.doesNotMatch(html, /revoked@example\.com/);
  assert.doesNotMatch(html, /expired@example\.com/);
});

// ---------------------------------------------------------------------------
// 3. Household page & Overview page
// ---------------------------------------------------------------------------

test("householdPage shows invites for owner/parent, hides for viewer, and links self row to /account", () => {
  const members = [
    { user_id: "u1", display_name: "Ada Owner", role: "owner", status: "active", is_self: true },
    { user_id: "u2", display_name: "Pat Parent", role: "parent", status: "active", is_self: false },
  ];
  const devices = [
    { id: DEVICE_A, nickname: "Robin's phone" },
    { id: DEVICE_B, nickname: "Robin's tablet" },
  ];
  const children = [
    {
      profile_id: "c1",
      name: "Robin",
      timezone: "America/Los_Angeles",
      offline_grace_margin_seconds: 600,
      budget_seconds: 1800,
      used_seconds: 600,
      overshoot_seconds: 0,
      split_brain: false,
      apps: [],
      devices: [{ id: DEVICE_A, nickname: "Robin's phone", last_seen_at: "2026-12-06T18:00:00Z", stale: false }],
    },
  ];

  const ownerHtml = householdPage({ family, role: "owner", members, children, devices, csrf, invites: [] });
  assert.match(ownerHtml, /<a href="\/account">account page<\/a>/);
  assert.doesNotMatch(ownerHtml, /<a href="\/sign-out">account page<\/a>/);
  assert.match(ownerHtml, /id="invite"/);
  assert.match(ownerHtml, /id="pending-invites"/);
  assert.match(ownerHtml, new RegExp(`action="/f/${FAMILY_ID}/devices/${DEVICE_A}/policy/copy-from"`));

  const parentHtml = householdPage({ family, role: "parent", members, children, devices, csrf, invites: [] });
  assert.match(parentHtml, /id="invite"/);
  assert.match(parentHtml, /id="pending-invites"/);

  const viewerHtml = householdPage({ family, role: "viewer", members, children, devices, csrf, invites: [] });
  assert.doesNotMatch(viewerHtml, /id="invite"/);
  assert.doesNotMatch(viewerHtml, /id="pending-invites"/);
  assert.doesNotMatch(viewerHtml, /policy\/copy-from/);

  const ovHtml = overviewPage({ devices, usage: {}, family, email: "ada@example.com", csrf });
  assert.doesNotMatch(ovHtml, /id="invite"/);
});

// ---------------------------------------------------------------------------
// 4. Policy copy helper & Policy page preview
// ---------------------------------------------------------------------------

test("prepareCopiedPolicy strips device-specific identifiers while preserving rules", () => {
  const source = {
    device_id: DEVICE_B,
    revision: 7,
    signing_key_id: "key-1",
    body_sha256: "abc",
    rules: {
      apps: [{ package: "com.example.game", daily_budget_seconds: 1800 }],
      capture: { usage_seconds: 900 },
      collection: { required: ["usage"] },
    },
    device_owner: {
      device_id: DEVICE_B,
      serial: "SN-1234",
      bedtime: { start: "21:00", end: "07:00" },
    },
  };

  const copied = prepareCopiedPolicy(source);
  assert.equal("device_id" in copied, false);
  assert.equal("revision" in copied, false);
  assert.equal("signing_key_id" in copied, false);
  assert.equal("body_sha256" in copied, false);
  assert.equal("device_id" in copied.device_owner, false);
  assert.equal("serial" in copied.device_owner, false);
  assert.deepEqual(copied.rules.apps, [{ package: "com.example.game", daily_budget_seconds: 1800 }]);
  assert.deepEqual(copied.device_owner.bedtime, { start: "21:00", end: "07:00" });
  assert.ok(copied.rules.exceptions.some((e) => e.kind === "emergency_calling"));

  const summary = copiedPolicySummary(copied);
  assert.equal(summary.appCount, 1);
  assert.equal(summary.hasBedtime, true);
  assert.equal(summary.requiredCategories, 1);
});

test("policyPage renders copy selector and preview-before-publish confirmation form", () => {
  const device = { id: DEVICE_A, family_id: FAMILY_ID, nickname: "Robin's phone" };
  const sourceDevice = { id: DEVICE_B, family_id: FAMILY_ID, nickname: "Robin's tablet" };
  const copiedBody = prepareCopiedPolicy({
    rules: {
      apps: [{ package: "com.example.game", daily_budget_seconds: 1800 }],
    },
  });

  const html = policyPage({
    device,
    policy: { current_revision: 3 },
    revision: { revision: 3, body: { rules: { apps: [] } } },
    family,
    email: "ada@example.com",
    csrf,
    familyDevices: [device, sourceDevice],
    draftBody: copiedBody,
    copyPreview: { sourceDevice, body: copiedBody },
  });

  assert.match(html, new RegExp(`action="/f/${FAMILY_ID}/devices/${DEVICE_A}/policy/copy-from"`));
  assert.match(html, /id="copy-policy-preview"/);
  assert.match(html, /Robin&#39;s tablet/);
  assert.match(html, /name="pd_body"/);
  assert.match(html, /name="expected_revision" value="3"/);
  assert.match(html, /Confirm and publish copied policy/);
});

// ---------------------------------------------------------------------------
// 5. Route handlers: postInvite, postInviteRevoke, postPolicyCopyFrom
// ---------------------------------------------------------------------------

test("postInvite passes role and lowercased email to rpc_create_invite_v1 and redirects to /household", async () => {
  /** @type {any[]} */
  const calls = [];
  const client = {
    async rpc(name, args) {
      calls.push({ name, args });
      return {
        data: {
          token: "A".repeat(43),
          expires_at: "2027-01-08T00:00:00Z",
        },
        error: null,
      };
    },
  };
  const c = makeContext({
    client,
    form: { role: "viewer", email: "  Grandparent@Example.com " },
  });
  const res = await postInvite(c);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].name, "rpc_create_invite_v1");
  assert.deepEqual(calls[0].args, {
    p_family: FAMILY_ID,
    p_role: "viewer",
    p_email: "grandparent@example.com",
  });
  assert.equal(res.kind, "redirect");
  assert.equal(res.status, 303);
  assert.equal(res.location, `/f/${FAMILY_ID}/household`);
  assert.match(String(c.headers["set-cookie"] ?? ""), new RegExp(`${INVITE_CREATED_COOKIE}=`));
  assert.match(String(c.headers["set-cookie"] ?? ""), new RegExp(`Path=/f/${FAMILY_ID}/household`));
});

test("postInviteRevoke invokes rpc_revoke_invite_v1 and rejects malformed invite IDs", async () => {
  /** @type {any[]} */
  const calls = [];
  const client = {
    async rpc(name, args) {
      calls.push({ name, args });
      return { data: { invite_id: INVITE_ID, changed: true }, error: null };
    },
  };

  const badCtx = makeContext({ client, params: { inviteId: "not-a-uuid" } });
  const badRes = await postInviteRevoke(badCtx);
  assert.equal(badRes.location, `/f/${FAMILY_ID}/household?error=invite-revoke-failed`);
  assert.equal(calls.length, 0);

  const okCtx = makeContext({ client, params: { inviteId: INVITE_ID } });
  const okRes = await postInviteRevoke(okCtx);
  assert.equal(okRes.status, 303);
  assert.equal(okRes.location, `/f/${FAMILY_ID}/household?notice=invite-revoked`);
  assert.deepEqual(calls[0], {
    name: "rpc_revoke_invite_v1",
    args: { p_family: FAMILY_ID, p_invite: INVITE_ID },
  });
});

test("postPolicyCopyFrom returns 404 when source device is outside the current family and publishes nothing", async () => {
  let rpcCalled = false;
  const devices = new Map([
    [DEVICE_A, { id: DEVICE_A, family_id: FAMILY_ID, nickname: "Robin's phone" }],
    [DEVICE_OTHER, { id: DEVICE_OTHER, family_id: OTHER_FAMILY_ID, nickname: "Other family's phone" }],
  ]);

  const client = {
    rpc() {
      rpcCalled = true;
      return Promise.resolve({ data: null, error: null });
    },
    from(table) {
      return {
        select() {
          return this;
        },
        eq(col, val) {
          this._eq = [col, val];
          return this;
        },
        maybeSingle() {
          if (table === "devices") {
            return Promise.resolve({ data: devices.get(this._eq[1]) ?? null, error: null });
          }
          return Promise.resolve({ data: null, error: null });
        },
      };
    },
  };

  const c = makeContext({
    client,
    params: { deviceId: DEVICE_A },
    form: { source_device_id: DEVICE_OTHER },
  });
  const res = await postPolicyCopyFrom(c);
  assert.equal(res.kind, "html");
  assert.equal(res.status, 404);
  assert.equal(rpcCalled, false, "must publish nothing when source device is outside the family");
});

test("postPolicyCopyFrom renders preview with linter output for a same-family source device", async () => {
  const devices = new Map([
    [DEVICE_A, { id: DEVICE_A, family_id: FAMILY_ID, nickname: "Robin's phone" }],
    [DEVICE_B, { id: DEVICE_B, family_id: FAMILY_ID, nickname: "Robin's tablet" }],
  ]);
  const revisions = new Map([
    [DEVICE_A, { revision: 2, body: { rules: { apps: [] } } }],
    [
      DEVICE_B,
      {
        revision: 5,
        body: {
          device_id: DEVICE_B,
          rules: {
            apps: [{ package: "com.example.video", daily_budget_seconds: 1800 }],
          },
        },
      },
    ],
  ]);

  const client = {
    from(table) {
      const q = {
        _filters: /** @type {Record<string, any>} */ ({}),
        select() { return this; },
        eq(col, val) { this._filters[col] = val; return this; },
        neq() { return this; },
        gte() { return this; },
        order() { return this; },
        limit() { return this; },
        maybeSingle() {
          if (table === "devices") return Promise.resolve({ data: devices.get(this._filters.id) ?? null, error: null });
          if (table === "policy_revisions") return Promise.resolve({ data: revisions.get(this._filters.device_id) ?? null, error: null });
          if (table === "policies") return Promise.resolve({ data: { current_revision: 2 }, error: null });
          return Promise.resolve({ data: null, error: null });
        },
        then(resolve) {
          if (table === "devices") {
            return resolve({ data: [...devices.values()], error: null });
          }
          return resolve({ data: [], error: null });
        },
      };
      return q;
    },
    rpc() {
      return Promise.resolve({ data: [], error: null });
    },
  };

  const c = makeContext({
    client,
    params: { deviceId: DEVICE_A },
    form: { source_device_id: DEVICE_B },
  });
  const res = await postPolicyCopyFrom(c);
  assert.equal(res.kind, "html");
  assert.equal(res.status, 200);
  assert.match(res.body, /id="copy-policy-preview"/);
  assert.match(res.body, /Robin&#39;s tablet/);
  assert.match(res.body, /com\.example\.video/);
  assert.match(res.body, /name="pd_body"/);
  assert.doesNotMatch(res.body, new RegExp(`&quot;device_id&quot;:&quot;${DEVICE_B}&quot;`));
});
