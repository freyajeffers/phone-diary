// @ts-check
import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

import { getDeviceFiles } from "../src/routes/files.js";
import { deviceNavigation, layout, workflowRail } from "../src/views/frame.js";
import { deviceOwnerPage, devicePage, filesPage, managedPhonePage, updatesPage } from "../src/views.js";

const family = { id: "11111111-1111-1111-1111-111111111111", name: "Household" };
const device = {
  id: "22222222-2222-2222-2222-222222222222",
  family_id: family.id,
  nickname: "Freya phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: "2026-12-06T17:55:00Z",
  timezone: "America/Los_Angeles",
};

const baseDeviceProps = (overrides = {}) => ({
  device,
  policy: { id: "p1", current_revision: 2, status: "active" },
  revision: {
    revision: 2,
    body: { rules: { apps: [{ package: "com.android.chrome", daily_budget_seconds: 1800 }] } },
    published_at: "2026-12-06T17:00:00Z",
    signing_key_id: "local-dev-1",
  },
  usageRows: [],
  commands: [],
  family,
  email: "parent@example.com",
  csrf: "csrf-token",
  capabilities: [],
  required: [],
  ...overrides,
});

/** @param {string} html @param {string} id */
function detailsTag(html, id) {
  const match = html.match(new RegExp(`<details[^>]*id="${id}"[^>]*>`));
  assert.ok(match, `expected <details id="${id}"> to render`);
  return match[0];
}

/** @param {string} html @param {string} id */
function detailsSummary(html, id) {
  const match = html.match(new RegExp(`<details[^>]*id="${id}"[^>]*>\\s*<summary[^>]*>([\\s\\S]*?)</summary>`));
  assert.ok(match, `expected <summary> inside <details id="${id}">`);
  return match[1];
}

test("family layout renders the secondary workflow rail with Autonomy and Proof & integrity", () => {
  const overview = layout({ title: "Family", familyId: family.id, current: "overview", body: "<h1>Family</h1>" });
  assert.match(overview, /<nav class="workflow-rail" aria-label="More workflows">/);
  assert.match(overview, new RegExp(`href="/f/${family.id}/autonomy"`));
  assert.match(overview, new RegExp(`href="/f/${family.id}/audit"`));
  assert.doesNotMatch(overview, /href="[^"]*\/updates"/);

  const autonomy = layout({ title: "Autonomy", familyId: family.id, current: "autonomy", body: "<h1>Autonomy</h1>" });
  assert.match(autonomy, new RegExp(`href="/f/${family.id}/autonomy" aria-current="page"`));

  const audit = layout({ title: "Integrity", familyId: family.id, current: "integrity", body: "<h1>Integrity</h1>" });
  assert.match(audit, new RegExp(`href="/f/${family.id}/audit" aria-current="page"`));
});

test("device navigation renders the device workflow rail without duplicating the family rail", () => {
  const nav = deviceNavigation(family, device, "updates");
  const base = `/f/${family.id}/devices/${device.id}`;
  assert.match(nav, /<nav class="workflow-rail" aria-label="More workflows">/);
  assert.match(nav, new RegExp(`href="/f/${family.id}/autonomy"`));
  assert.match(nav, new RegExp(`href="/f/${family.id}/audit"`));
  assert.match(nav, new RegExp(`href="${base}/updates" aria-current="page"`));
  assert.match(nav, new RegExp(`href="${base}/files"`));
  assert.match(nav, new RegExp(`href="${base}/owner"`));
  assert.match(nav, new RegExp(`href="${base}/managed"`));

  const wrapped = layout({ title: "Updates", familyId: family.id, current: "updates", body: nav });
  assert.equal((wrapped.match(/class="workflow-rail"/g) ?? []).length, 1);

  assert.match(workflowRail({ familyId: family.id, deviceId: device.id, current: "owner" }), /\/owner" aria-current="page"/);
  assert.match(workflowRail({ familyId: family.id, deviceId: device.id, current: "managed" }), /\/managed" aria-current="page"/);
  assert.match(workflowRail({ familyId: family.id, deviceId: device.id, current: "files" }), /\/files" aria-current="page"/);
});

test("secondary device views mark their own workflow rail link as current", () => {
  const updatesHtml = updatesPage({
    family,
    device,
    email: "parent@example.com",
    csrf: "csrf",
    gate: null,
    candidate: null,
    repository: { ok: false, reason: "unreachable" },
    policyBody: {},
    latched: false,
    canApprove: true,
    policyRevision: 1,
  });
  assert.match(updatesHtml, /\/updates" aria-current="page"/);

  const ownerHtml = deviceOwnerPage({ device, family, email: "parent@example.com", isOwner: false });
  assert.match(ownerHtml, /\/owner" aria-current="page"/);

  const managedHtml = managedPhonePage({ device, family, email: "parent@example.com" });
  assert.match(managedHtml, /\/managed" aria-current="page"/);

  const filesHtml = filesPage({ device, family, results: [], query: { path: null, limit: 50, offset: 0, page: 1 }, hasMore: false });
  assert.match(filesHtml, /\/files" aria-current="page"/);
});

test("device page keeps summary and Check in now expanded while collapsing all 7 disclosure cards by default", () => {
  const html = devicePage(baseDeviceProps());

  // Expanded by default before the first disclosure card
  const firstCard = html.indexOf('id="device-quick-controls"');
  assert.ok(firstCard > 0);
  const aboveFold = html.slice(0, firstCard);
  assert.match(aboveFold, /id="device-live-summary"/);
  assert.match(aboveFold, /<h2>Today<\/h2>/);
  assert.match(aboveFold, /id="manual-sync-heading">Check in now<\/h2>/);

  const cardIds = [
    "device-quick-controls",
    "device-location-requests",
    "device-recent-commands",
    "device-phone-details",
    "device-recovery-codes",
    "device-sneakernet",
    "device-danger-zone",
  ];
  for (const id of cardIds) {
    assert.doesNotMatch(detailsTag(html, id), /\bopen\b/, `${id} should be collapsed by default`);
  }

  // Inline summary hints / counts
  assert.match(detailsSummary(html, "device-quick-controls"), /Pause, bonus time, lost mode/);
  assert.match(detailsSummary(html, "device-location-requests"), /No pending requests/);
  assert.match(detailsSummary(html, "device-recent-commands"), /No recent commands/);
  assert.match(detailsSummary(html, "device-phone-details"), /Pixel 7a/);
  assert.match(detailsSummary(html, "device-recovery-codes"), /Restore, recovery/);
  assert.match(detailsSummary(html, "device-sneakernet"), /Policy &amp; events/);
  assert.match(detailsSummary(html, "device-danger-zone"), /Unenroll or remove/);

  // Live commands refresh target stays intact inside the recent commands card
  assert.match(html, /<section id="device-live-commands" data-refresh-target="device-live-commands">/);
});

test("device disclosure cards show counts and auto-open for pending requests, codes, and POST errors", () => {
  const withRequests = devicePage(
    baseDeviceProps({
      timeRequests: [{ id: "tr1", package_name: "com.android.chrome", requested_minutes: 15, created_at: "2026-12-06T17:50:00Z" }],
      commands: [
        { id: "c1", kind: "pause", state: "applied", issued_at: "2026-12-06T17:00:00Z", applied_at: "2026-12-06T17:01:00Z" },
        { id: "c2", kind: "resume", state: "queued", issued_at: "2026-12-06T17:10:00Z", applied_at: null },
      ],
    }),
  );
  assert.match(detailsTag(withRequests, "device-location-requests"), /\bopen\b/);
  assert.match(detailsSummary(withRequests, "device-location-requests"), /1 pending/);
  assert.match(detailsSummary(withRequests, "device-recent-commands"), /2 recent/);

  const withRestore = devicePage(
    baseDeviceProps({ restoreCode: { code: "ABCDEFGHJK", expiresAt: "2099-01-02T03:04:05.000Z" } }),
  );
  assert.match(detailsTag(withRestore, "device-recovery-codes"), /\bopen\b/);
  assert.match(detailsTag(withRestore, "device-restore"), /\bopen\b/);
  assert.match(detailsSummary(withRestore, "device-recovery-codes"), /Code active/);

  const withBreakglassErr = devicePage(
    baseDeviceProps({
      breakglass: { configured: true, active: false },
      breakglassError: "No code could be issued.",
      errorCode: "breakglass-failed",
    }),
  );
  assert.match(detailsTag(withBreakglassErr, "device-recovery-codes"), /\bopen\b/);

  const withCommandError = devicePage(baseDeviceProps({ errorCode: "lost-needs-managed" }));
  assert.match(detailsTag(withCommandError, "device-quick-controls"), /\bopen\b/);

  const withCommandSent = devicePage(baseDeviceProps({ notice: "command-sent" }));
  assert.match(detailsTag(withCommandSent, "device-quick-controls"), /\bopen\b/);
  assert.match(detailsTag(withCommandSent, "device-recent-commands"), /\bopen\b/);

  const withCaptureErr = devicePage(baseDeviceProps({ errorCode: "capture-failed" }));
  assert.match(detailsTag(withCaptureErr, "device-phone-details"), /\bopen\b/);

  const withBundleErr = devicePage(baseDeviceProps({ errorCode: "bundle-invalid" }));
  assert.match(detailsTag(withBundleErr, "device-sneakernet"), /\bopen\b/);

  const withDangerErr = devicePage(baseDeviceProps({ errorCode: "confirm-name" }));
  assert.match(detailsTag(withDangerErr, "device-danger-zone"), /\bopen\b/);

  const revoked = devicePage(baseDeviceProps({ device: { ...device, enrollment_state: "revoked" } }));
  assert.doesNotMatch(revoked, /id="device-danger-zone"/);
});

test("GET /files serves HTML File Explorer for text/html Accept and preserves JSON for API callers", async () => {
  const rows = [
    {
      file_name: "notes.pdf",
      relative_path: "Documents/notes.pdf",
      size_bytes: 2048,
      mime_type: "application/pdf",
      sha256: "b".repeat(64),
      modified_at: "2026-12-19T18:00:00+00:00",
      is_directory: false,
    },
    {
      file_name: "second.pdf",
      relative_path: "Documents/second.pdf",
      size_bytes: 4096,
      mime_type: "application/pdf",
      sha256: "c".repeat(64),
      modified_at: "2026-12-19T18:05:00+00:00",
      is_directory: false,
    },
  ];
  const client = {
    from() {
      const chain = {
        select: () => chain,
        eq: () => chain,
        order: () => chain,
        limit: () => chain,
        maybeSingle: async () => ({ data: device, error: null }),
      };
      return chain;
    },
    async rpc() {
      return { data: { results: rows }, error: null };
    },
  };
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", family);
    c.set("session", { email: "parent@example.com", user_id: "u-1" });
    await next();
  });
  app.get("/f/:familyId/devices/:deviceId/files", getDeviceFiles);

  const htmlRes = await app.request(`/f/${family.id}/devices/${device.id}/files?path=Documents/&limit=1`, {
    headers: { Accept: "text/html,application/xhtml+xml" },
  });
  assert.equal(htmlRes.status, 200);
  assert.match(htmlRes.headers.get("content-type") ?? "", /text\/html/);
  const body = await htmlRes.text();
  assert.match(body, /<table class="files-table"/);
  assert.match(body, /notes\.pdf/);
  assert.match(body, /name="path" value="Documents\/"/);
  assert.match(body, /rel="next"/);
  assert.match(body, /\/files" aria-current="page"/);

  const jsonRes = await app.request(`/f/${family.id}/devices/${device.id}/files?path=Documents/&limit=1&format=json`, {
    headers: { Accept: "text/html" },
  });
  assert.equal(jsonRes.status, 200);
  assert.match(jsonRes.headers.get("content-type") ?? "", /application\/json/);
  const json = await jsonRes.json();
  assert.equal(json.count, 1);
  assert.equal(json.has_more, true);
});
