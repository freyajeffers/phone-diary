import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { runWithLocale } = await import("../src/i18n/index.js");
const { PORTAL_REFRESH_JS } = await import("../src/assets.js");
const { getDeviceScreenSnapshot, getDeviceScreenSnapshotImage } = await import("../src/routes/device-data.js");

const FAMILY = "11111111-1111-4111-8111-111111111111";
const DEVICE = "22222222-2222-4222-8222-222222222222";
const EVENT = "33333333-3333-4333-8333-333333333333";
const ZONE = "America/Los_Angeles";
const OBSERVED = "2026-12-15T18:20:00.000Z";
const EXPIRES = "2026-12-15T19:20:00.000Z";

const device = {
  id: DEVICE,
  family_id: FAMILY,
  nickname: "Test phone",
  timezone: ZONE,
};

const snapshot = {
  event_id: EVENT,
  observed_at: OBSERVED,
  expires_at: EXPIRES,
  screen_text: "Verbatim <screen> & text",
  snapshot: {
    pd_xml: '<screen w="320" h="640"><text x="10" y="20" w="120" h="30" text="Hello" /></screen>',
    screen_text: "Verbatim <screen> & text",
  },
};

function clientFor({ payload = snapshot, deviceRow = device, deviceError = null, rpcError = null } = {}) {
  const calls = [];
  return {
    calls,
    from(table) {
      const chain = {
        select() { return chain; },
        eq() { return chain; },
        neq() { return chain; },
        order() { return chain; },
        limit() { return chain; },
        async maybeSingle() {
          return table === "devices"
            ? { data: deviceRow, error: deviceError }
            : { data: null, error: null };
        },
      };
      return chain;
    },
    async rpc(name, params) {
      calls.push({ name, params });
      return { data: payload, error: rpcError };
    },
  };
}

function appFor(client, { locale = "en" } = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Family" });
    c.set("session", { email: "parent@example.test" });
    c.set("theme", "system");
    c.set("pendingAsksCount", 0);
    c.set("locale", locale);
    await next();
  });
  app.get("/f/:familyId/devices/:deviceId/diary/:eventId/snapshot", (c) =>
    runWithLocale(locale, () => getDeviceScreenSnapshot(c)),
  );
  app.get("/f/:familyId/devices/:deviceId/diary/:eventId/snapshot/image", (c) =>
    runWithLocale(locale, () => getDeviceScreenSnapshotImage(c)),
  );
  return app;
}

async function getSnapshot(client, options = {}) {
  const { locale = "en", fragment = false, mode = null, ...rest } = options;
  const params = new URLSearchParams();
  if (fragment) params.set("fragment", "1");
  if (mode) params.set("mode", mode);
  const query = params.toString() ? `?${params.toString()}` : "";
  return appFor(client, { locale, ...rest }).request(
    `http://127.0.0.1/f/${FAMILY}/devices/${DEVICE}/diary/${EVENT}/snapshot${query}`,
  );
}

test("valid audited snapshot is a complete zero-JS localized SSR page", async () => {
  const client = clientFor();
  const response = await getSnapshot(client);
  const body = await response.text();

  assert.equal(response.status, 200);
  assert.equal(response.headers.get("content-type"), "text/html; charset=UTF-8");
  assert.match(body, /<title>Screen snapshot · Test phone · Phone Diary<\/title>/);
  assert.match(body, /<h1>Screen snapshot · Test phone<\/h1>/);
  assert.match(body, /America\/Los_Angeles/);
  assert.match(body, /datetime="2026-12-15T18:20:00\.000Z"/);
  assert.match(body, /datetime="2026-12-15T19:20:00\.000Z"/);
  assert.match(body, /10:20 AM/);
  assert.match(body, /11:20 AM/);
  assert.match(body, /<svg[^>]*width="320" height="640" viewBox="0 0 320 640"/);
  assert.doesNotMatch(body, /\sstyle\s*=|<style\b|\son[a-z]+\s*=/i);
  assert.match(body, /mode=schematic/);
  assert.match(body, /mode=bounds/);
  assert.match(body, /<blockquote class="screen-text">Verbatim &lt;screen&gt; &amp; text<\/blockquote>/);
  assert.match(body, /&quot;pd_xml&quot;|&quot;screen_text&quot;/);
  assert.match(body, new RegExp(`href="/f/${FAMILY}/devices/${DEVICE}/diary"`));
  assert.doesNotMatch(body, /<script\b/i);
  assert.doesNotMatch(body, /data-refresh-target/);
  assert.deepEqual(client.calls, [
    { name: "rpc_read_screen_snapshot_v1", params: { p_device: DEVICE, p_event: EVENT } },
  ]);
});

test("the fragment endpoint returns content only: SVG, switches and details, no shell", async () => {
  const response = await getSnapshot(clientFor(), { fragment: true });
  const body = await response.text();

  assert.equal(response.status, 200);
  assert.equal(response.headers.get("content-type"), "text/html; charset=UTF-8");
  assert.match(body, /^<article class="screen-snapshot">/);
  assert.match(body, /<svg[^>]*width="320" height="640" viewBox="0 0 320 640"/);
  assert.match(body, /mode=schematic/);
  assert.match(body, /mode=bounds/);
  assert.match(body, /<details open>/);
  assert.match(body, /&quot;pd_xml&quot;|&quot;screen_text&quot;/);
  assert.match(body, /<blockquote class="screen-text">Verbatim &lt;screen&gt; &amp; text<\/blockquote>/);
  // Content, not a document: no shell, no dialog, no back link for the overlay to drop.
  assert.doesNotMatch(body, /<!doctype html>/i);
  assert.doesNotMatch(body, /<html\b/i);
  assert.doesNotMatch(body, /<head\b/i);
  assert.doesNotMatch(body, /<body\b/i);
  assert.doesNotMatch(body, /<dialog\b/i);
  assert.doesNotMatch(body, /class="back-link"/);
  // CSP hygiene inherited by the injected content: no inline styles or handlers.
  assert.doesNotMatch(body, /\sstyle\s*=/i);
  assert.doesNotMatch(body, /\son[a-z]+\s*=/i);
});

test("the fragment honors mode=bounds and still returns content only", async () => {
  const response = await getSnapshot(clientFor(), { fragment: true, mode: "bounds" });
  const body = await response.text();

  assert.equal(response.status, 200);
  assert.match(body, /screen-preview-bounds/);
  assert.doesNotMatch(body, /screen-preview-schematic/);
  assert.doesNotMatch(body, /<html\b/i);
  assert.match(body, /data-snapshot-open data-snapshot-url="[^"]*\?fragment=1&amp;mode=bounds"/);
});

test("the fragment and the full page render the same preview and recorded text", async () => {
  const page = await (await getSnapshot(clientFor())).text();
  const fragment = await (await getSnapshot(clientFor(), { fragment: true })).text();

  const pageSvg = page.match(/<svg[\s\S]*?<\/svg>/)?.[0] ?? "";
  const fragmentSvg = fragment.match(/<svg[\s\S]*?<\/svg>/)?.[0] ?? "";
  assert.ok(pageSvg.length > 0, "the page renders an SVG");
  assert.equal(pageSvg, fragmentSvg, "the fragment carries the page's SVG");
  assert.ok(page.includes("Verbatim &lt;screen&gt; &amp; text"));
  assert.ok(fragment.includes("Verbatim &lt;screen&gt; &amp; text"));
  assert.ok(page.includes("&quot;pd_xml&quot;"));
  assert.ok(fragment.includes("&quot;pd_xml&quot;"));
});

test("the full page is the zero-JS path: no script, complete preview and details", async () => {
  const body = await (await getSnapshot(clientFor())).text();

  assert.doesNotMatch(body, /<script\b/i);
  assert.match(body, /<svg[^>]*width="320" height="640"/);
  assert.match(body, /<details open>/);
  assert.match(body, /Screen layout \(JSON\)/);
  assert.match(body, /<blockquote class="screen-text">/);
  assert.match(body, /mode=schematic/);
  assert.match(body, /mode=bounds/);
  // The no-JS fallback in the diary row points at this page.
  assert.match(body, new RegExp(`href="/f/${FAMILY}/devices/${DEVICE}/diary"`)); 
});

test("a missing snapshot is a 404 page even when asked for as a fragment", async () => {
  const response = await getSnapshot(clientFor({ payload: null }), { fragment: true });
  assert.equal(response.status, 404);
  const body = await response.text();
  assert.match(body, /<h1>Page not found<\/h1>/);
  assert.doesNotMatch(body, /<svg/i);
});

test("Spanish snapshot uses the Spanish catalog while retaining the same facts", async () => {
  const body = await (await getSnapshot(clientFor(), { locale: "es" })).text();
  assert.match(body, /<h1>Instantánea de pantalla · Test phone<\/h1>/);
  assert.match(body, /<title>Instantánea de pantalla · Test phone · Phone Diary<\/title>/);
  assert.match(body, /Esquema sencillo/);
  assert.match(body, /Límites/);
  assert.match(body, /America\/Los_Angeles/);
  assert.match(body, /Verbatim &lt;screen&gt; &amp; text/);
});

test("a bogus event id is an ordinary stale-link 404 before device or snapshot reads", async () => {
  const client = clientFor();
  const app = appFor(client);
  const response = await app.request(`http://127.0.0.1/f/${FAMILY}/devices/${DEVICE}/diary/not-a-uuid/snapshot`);
  assert.equal(response.status, 404);
  assert.match(await response.text(), /screen snapshot is no longer available/i);
  assert.deepEqual(client.calls, []);
});

test("invalid family or device identifiers remain rejected before reads", async () => {
  const client = clientFor();
  const app = appFor(client);
  const response = await app.request("http://127.0.0.1/f/not-a-uuid/devices/not-a-uuid/diary/not-a-uuid/snapshot");
  assert.equal(response.status, 400);
  assert.deepEqual(client.calls, []);
});

test("missing and expired snapshots return a friendly localized 404 page", async (t) => {
  for (const error of [
    { code: "PT404", message: "NOT_FOUND" },
    { code: "PT410", message: "EXPIRED" },
  ]) {
    await t.test(error.code, async () => {
      const response = await getSnapshot(clientFor({ payload: null, rpcError: error }));
      assert.equal(response.status, 404);
      assert.match(response.headers.get("content-type"), /text\/html/);
      const body = await response.text();
      assert.match(body, /<h1>Page not found<\/h1>/);
      assert.match(body, /This screen snapshot is no longer available/);
      assert.match(body, new RegExp(`href="/f/${FAMILY}/devices/${DEVICE}/diary"`));
      assert.doesNotMatch(body, /<script\b/i);
    });
  }
});

test("missing snapshot fallback is localized in Spanish", async () => {
  const response = await getSnapshot(clientFor({ payload: null }), { locale: "es" });
  assert.equal(response.status, 404);
  const body = await response.text();
  assert.match(body, /<h1>Página no encontrada<\/h1>/);
  assert.match(body, /Esta instantánea de pantalla ya no está disponible/);
  assert.match(body, /Volver al diario/);
});

test("device audit and snapshot RPC failures fail closed with 503", async (t) => {
  await t.test("device audit failure", async () => {
    const response = await getSnapshot(clientFor({ deviceRow: null, deviceError: { message: "audit unavailable" } }));
    assert.equal(response.status, 503);
    assert.deepEqual(await response.json(), { error: "AUDIT_UNAVAILABLE" });
  });
  await t.test("snapshot audit failure", async () => {
    const response = await getSnapshot(clientFor({ rpcError: { code: "PT500", message: "audit failed" } }));
    assert.equal(response.status, 503);
    assert.deepEqual(await response.json(), { error: "AUDIT_UNAVAILABLE" });
  });
});

test("the refresh asset and selector contract remain unchanged by the snapshot route", () => {
  assert.match(PORTAL_REFRESH_JS, /querySelector\("\[data-refresh-url\]"\)/);
  assert.match(PORTAL_REFRESH_JS, /querySelectorAll\("\[data-refresh-target\]"\)/);
  assert.match(PORTAL_REFRESH_JS, /getAttribute\("data-refresh-target"\)/);
  assert.match(PORTAL_REFRESH_JS, /replaceWith\(next\)/);
});

test("snapshot with screenshot_path renders WebP image by default and supports schematic fallback", async () => {
  const shotPath = `${FAMILY}/${DEVICE}/${EVENT}.webp`;
  const payload = {
    ...snapshot,
    screenshot_path: shotPath,
    screenshot_width: 480,
    screenshot_height: 1066,
  };
  const client = clientFor({ payload });
  const defaultBody = await (await getSnapshot(client)).text();
  assert.match(defaultBody, /<img class="screen-preview-screenshot"/);
  assert.match(defaultBody, new RegExp(`src="/f/${FAMILY}/devices/${DEVICE}/diary/${EVENT}/snapshot/image"`));
  assert.match(defaultBody, /width="480" height="1066"/);
  assert.match(defaultBody, /mode=screenshot/);
  assert.match(defaultBody, /mode=schematic/);
  assert.match(defaultBody, /mode=bounds/);
  assert.doesNotMatch(defaultBody, /<svg[^>]*class="screen-preview-svg/);

  const schematicBody = await (await getSnapshot(client, { mode: "schematic" })).text();
  assert.match(schematicBody, /<svg[^>]*class="screen-preview-svg screen-preview-schematic/);
});

test("snapshot image route streams WebP bytes with private no-store headers and rejects foreign paths", async () => {
  const shotPath = `${FAMILY}/${DEVICE}/${EVENT}.webp`;
  const webpBytes = new Uint8Array([0x52, 0x49, 0x46, 0x46, 0x10, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50]);
  const client = clientFor({
    payload: { ...snapshot, screenshot_path: shotPath, screenshot_width: 480, screenshot_height: 960 },
  });
  client.storage = {
    from(bucket) {
      assert.equal(bucket, "screen-screenshots");
      return {
        async download(path) {
          assert.equal(path, shotPath);
          return { data: webpBytes, error: null };
        },
      };
    },
  };
  const app = appFor(client);
  const res = await app.request(`http://127.0.0.1/f/${FAMILY}/devices/${DEVICE}/diary/${EVENT}/snapshot/image`);
  assert.equal(res.status, 200);
  assert.equal(res.headers.get("content-type"), "image/webp");
  assert.equal(res.headers.get("cache-control"), "private, no-store");
  assert.equal(res.headers.get("x-content-type-options"), "nosniff");
  assert.deepEqual(new Uint8Array(await res.arrayBuffer()), webpBytes);

  // Foreign path is rejected with 404 before storage download.
  const badClient = clientFor({
    payload: { ...snapshot, screenshot_path: `99999999-9999-4999-8999-999999999999/${DEVICE}/${EVENT}.webp` },
  });
  const badApp = appFor(badClient);
  const badRes = await badApp.request(`http://127.0.0.1/f/${FAMILY}/devices/${DEVICE}/diary/${EVENT}/snapshot/image`);
  assert.equal(badRes.status, 404);
});
