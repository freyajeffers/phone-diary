// @ts-check
import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { resolveLocale } = await import("../src/routes/middleware.js");
const { getDeviceScreenSnapshot } = await import("../src/routes/device-data.js");

// ---------------------------------------------------------------------------
// Fixtures
//
// The route answers with the parent read RPC's row, so the fixture is that row and not a
// hand-made page fragment:
//
//   rpc_read_screen_snapshot_v1(device, event) ->
//     { event_id, observed_at, expires_at, package, label, screen_text, truncated,
//       snapshot }
//
// with `snapshot` being one `pd.screen_snapshot.v1` document — the same canonical shape
// android/core-data/.../ScreenSnapshot.kt serializes: a list of windows, each with a type,
// an origin, a {l,t,r,b} bounds rect and an optional root tree of {b, class, pkg, text,
// desc, hint, err, res, f, cl, children}. System and IME windows are metadata-only and
// carry no root.
// ---------------------------------------------------------------------------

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

/** A 1080x2400 phone: a clipped status band, the app tree, and an IME band. */
function wireSnapshot({ width = 1080, height = 2400 } = {}) {
  return {
    v: "pd.screen_snapshot.v1",
    windows: [
      { t: "sys", l: 0, b: { l: 0, t: 0, r: width, b: 96 }, root: null },
      {
        t: "app",
        l: 0,
        b: { l: 0, t: 0, r: width, b: height },
        root: {
          b: { l: 0, t: 0, r: width, b: height },
          class: "android.view.ViewGroup",
          pkg: "com.example.app",
          children: [
            {
              b: { l: 48, t: 144, r: 780, b: 210 },
              class: "android.widget.TextView",
              pkg: "com.example.app",
              text: "Algebra Notes",
            },
            {
              b: { l: 48, t: 240, r: 520, b: 320 },
              class: "android.widget.Button",
              pkg: "com.example.app",
              text: "Submit",
            },
            {
              // A scrolling list: the renderer must clip its text and keep the
              // truncation affordance, and must not clip the frame itself.
              b: { l: 24, t: 600, r: 1056, b: 900 },
              class: "android.widget.ListView",
              cl: 4,
              pkg: "com.example.app",
              text: "Clamped list item",
            },
            {
              b: { l: 24, t: 1700, r: 1056, b: 1820 },
              class: "android.webkit.WebView",
              pkg: "com.android.chrome",
              children: [
                {
                  b: { l: 48, t: 1740, r: 900, b: 1800 },
                  class: "android.widget.TextView",
                  pkg: "com.android.chrome",
                  text: "Web content",
                },
              ],
            },
          ],
        },
      },
      { t: "ime", l: 0, b: { l: 0, t: height - 280, r: width, b: height }, root: null },
    ],
  };
}

/** The same document on the older pd.xml wire form, 320x640. */
const XML_SNAPSHOT = `<screen width="320" height="640" direction="ltr" theme="light">
  <TextView x="16" y="32" width="288" height="48" text="Welcome back" />
  <Button x="16" y="120" width="200" height="52" text="Start" />
  <RecyclerView x="16" y="220" width="288" height="160" cl="scr list" text="One clipped row" />
</screen>`;

/**
 * The RPC row. `snapshot` is the v1 document; the envelope-level `width`/`height` are the
 * display metrics the phone reported alongside it.
 */
function rpcRow(snapshot, overrides = {}) {
  return {
    event_id: EVENT,
    observed_at: OBSERVED,
    expires_at: EXPIRES,
    package: "com.example.app",
    label: "Algebra",
    screen_text: "Algebra Notes Submit",
    truncated: false,
    snapshot,
    ...overrides,
  };
}

function clientFor({ payload = rpcRow(wireSnapshot()), deviceRow = device, rpcError = null } = {}) {
  const calls = [];
  return {
    calls,
    from(table) {
      const chain = {
        select() {
          return chain;
        },
        eq() {
          return chain;
        },
        neq() {
          return chain;
        },
        order() {
          return chain;
        },
        limit() {
          return chain;
        },
        async maybeSingle() {
          return table === "devices" ? { data: deviceRow, error: null } : { data: null, error: null };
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

// The real locale negotiation, not a locale set by hand: the route under test is the same
// Hono app the portal mounts, minus the auth/audit middleware the test stubs.
function appFor(client) {
  const app = new Hono();
  app.use("*", resolveLocale);
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Family" });
    c.set("session", { email: "parent@example.test" });
    c.set("theme", "system");
    c.set("pendingAsksCount", 0);
    await next();
  });
  app.get("/f/:familyId/devices/:deviceId/diary/:eventId/snapshot", (c) => getDeviceScreenSnapshot(c));
  return app;
}

const PATH = `/f/${FAMILY}/devices/${DEVICE}/diary/${EVENT}/snapshot`;

async function render(client, { lang, mode, acceptLanguage } = {}) {
  const params = new URLSearchParams();
  if (lang) params.set("lang", lang);
  if (mode) params.set("mode", mode);
  const query = params.size ? `?${params}` : "";
  const headers = acceptLanguage ? { "accept-language": acceptLanguage } : {};
  const response = await appFor(client).request(`http://127.0.0.1${PATH}${query}`, { headers });
  return { response, body: await response.text() };
}

/**
 * Read the root <svg>'s geometry back out of the document. Asserting on the rendered
 * string with a regex for "width=... height=... viewBox=..." would not notice the three
 * disagreeing with each other; parsing the tag and comparing the numbers does.
 *
 * @param {string} html
 * @returns {{width: number, height: number, viewBox: number[], raw: string}}
 */
function svgGeometry(html) {
  const match = html.match(/<svg\b[^>]*>/i);
  assert.ok(match, "the page contains an inline SVG");
  const raw = match[0];
  const attrs = {};
  for (const attr of raw.matchAll(/([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*"([^"]*)"/g)) attrs[attr[1]] = attr[2];
  assert.ok(attrs.width !== undefined && attrs.height !== undefined && attrs.viewBox !== undefined, `the root svg lacks geometry: ${raw}`);
  const viewBox = attrs.viewBox.trim().split(/\s+/).map(Number);
  assert.equal(viewBox.length, 4, `viewBox must be four numbers, got ${attrs.viewBox}`);
  assert.deepEqual(viewBox.slice(0, 2), [0, 0], "the preview is drawn from the source origin");
  const geometry = { width: Number(attrs.width), height: Number(attrs.height), viewBox, raw };
  assert.equal(geometry.width, viewBox[2], `width (${attrs.width}) must equal the viewBox width`);
  assert.equal(geometry.height, viewBox[3], `height (${attrs.height}) must equal the viewBox height`);
  assert.doesNotMatch(attrs.transform ?? "", /scale|matrix|translate/, "the root must not rescale the source coordinate space");
  return geometry;
}

/** Assert the document carries no inline presentation, handler, or script of any kind. */
function assertCspSafeAndZeroJs(html, label) {
  assert.doesNotMatch(html, /\sstyle\s*=/i, `${label}: inline style attribute`);
  assert.doesNotMatch(html, /<style\b/i, `${label}: <style> block`);
  assert.doesNotMatch(html, /<script\b/i, `${label}: <script> tag`);
  assert.doesNotMatch(html, /\son[a-z]+\s*=\s*["']/i, `${label}: inline event handler`);
  assert.doesNotMatch(html, /javascript:/i, `${label}: javascript: URL`);
  // The one stylesheet must be the portal's external sheet, not an inline or third-party one.
  const links = [...html.matchAll(/<link\b[^>]*>/gi)].map((m) => m[0]);
  const stylesheets = links.filter((link) => /\brel=["']stylesheet["']/i.test(link));
  assert.equal(stylesheets.length, 1, `${label}: exactly one stylesheet, got ${stylesheets.length}`);
  assert.match(stylesheets[0], /href="\/assets\/portal.css"/, `${label}: the portal sheet is the only stylesheet`);
  // Zero-JS: the facts a parent needs are in the document, not behind the one script.
  assert.match(html, /<blockquote class="screen-text">/, `${label}: the screen text is server-rendered`);
  assert.match(html, /<pre class="pre"><code>/, `${label}: the layout JSON is server-rendered`);
  assert.doesNotMatch(html, /data-refresh-target/, `${label}: no refresh-dependent content`);
}

// ---------------------------------------------------------------------------
// 1. The page renders from an ingested-style snapshot
// ---------------------------------------------------------------------------

test("an ingested-style snapshot renders as a 200 page with its recorded facts", async () => {
  const client = clientFor();
  const { response, body } = await render(client);

  assert.equal(response.status, 200);
  assert.match(response.headers.get("content-type") ?? "", /^text\/html; charset=UTF-8$/);

  // Title and heading come from the catalog, and name the device the parent asked for.
  assert.match(body, /<title>Screen snapshot · Test phone · Phone Diary<\/title>/);
  assert.match(body, /<h1>Screen snapshot · Test phone<\/h1>/);
  assert.match(body, new RegExp(`href="/f/${FAMILY}/devices/${DEVICE}/diary"`));

  // The facts, in the device's timezone, both instants and both local times.
  assert.match(body, /datetime="2026-12-15T18:20:00\.000Z"/);
  assert.match(body, /datetime="2026-12-15T19:20:00\.000Z"/);
  assert.match(body, /America\/Los_Angeles/);
  assert.match(body, /10:20 AM/);
  assert.match(body, /11:20 AM/);

  // Both mode links, and the preview heading that labels the SVG for screen readers.
  assert.match(body, /href="[^"]*\?mode=schematic"/);
  assert.match(body, /href="[^"]*\?mode=bounds"/);
  assert.match(body, /<h2 id="screen-preview-heading">Structural screen preview<\/h2>/);
  assert.match(body, /role="img"/);
  assert.match(body, /<title id="screen-preview-title">Structural screen preview<\/title>/);

  // The recorded text is verbatim and escaped, and the full layout document is readable
  // without JavaScript (the <details> is open, but the content is in the HTML either way).
  assert.match(body, /<blockquote class="screen-text">Algebra Notes Submit<\/blockquote>/);
  // The layout document is escaped JSON inside <pre><code>: the quotes are entities, so
  // the assertion reads the escaped form rather than a bare quote that would only match
  // if the renderer had injected unescaped markup.
  assert.match(body, /&quot;v&quot;: &quot;pd\.screen_snapshot\.v1&quot;/);
  assert.match(body, /&quot;class&quot;: &quot;android\.widget\.Button&quot;/);

  // The preview drew the fixture: the texts, the button, and the WebView frame with its
  // own child. (Clipping of a scrolled list is the renderer's contract, covered in
  // screen-preview-svg.test.mjs with the wire form the renderer recognizes.)
  assert.match(body, />Algebra Notes</);
  assert.match(body, />Submit</);
  assert.match(body, /class="screen-preview-webview"/);
  assert.match(body, />Web content</);
  assert.match(body, /x="24" y="600" width="1032" height="300"/, "the list frame keeps its source geometry");

  // The route asked the read RPC for exactly the URL's device/event pair.
  assert.deepEqual(client.calls, [
    { name: "rpc_read_screen_snapshot_v1", params: { p_device: DEVICE, p_event: EVENT } },
  ]);
});

test("the Spanish page renders the same snapshot with the Spanish catalog", async () => {
  const { response, body } = await render(clientFor(), { lang: "es" });

  assert.equal(response.status, 200);
  assert.equal(response.headers.get("content-language"), "es");
  assert.match(body, /<h1>Instantánea de pantalla · Test phone<\/h1>/);
  assert.match(body, /<blockquote class="screen-text">Algebra Notes Submit<\/blockquote>/);
  assert.match(body, /&quot;v&quot;: &quot;pd\.screen_snapshot\.v1&quot;/);
  assert.match(body, /<svg\b[^>]*width="1080" height="2400"/);
});

// ---------------------------------------------------------------------------
// 2. SVG bounds fidelity
// ---------------------------------------------------------------------------

test("the SVG matches the fixture's source dimensions exactly (1080x2400 windows document)", async () => {
  const { body } = await render(clientFor());
  const geometry = svgGeometry(body);

  assert.equal(geometry.width, 1080, "the window bounds are 1080 wide");
  assert.equal(geometry.height, 2400, "the window bounds are 2400 high");
  assert.deepEqual(geometry.viewBox, [0, 0, 1080, 2400]);
  assert.match(geometry.raw, /class="screen-preview-svg screen-preview-schematic screen-preview-light"/);
});

test("the SVG matches the fixture's source dimensions exactly (320x640 pd.xml document)", async () => {
  const { body } = await render(clientFor({ payload: rpcRow(XML_SNAPSHOT) }));
  const geometry = svgGeometry(body);

  assert.equal(geometry.width, 320);
  assert.equal(geometry.height, 640);
  assert.deepEqual(geometry.viewBox, [0, 0, 320, 640]);
});

test("stored envelope dimensions win over a clipped window bound", async () => {
  // The window entry reports a clipped app-window bound (an overlay cut the tree to
  // 360x720), while the root tree and the phone's reported display metrics are the full
  // 1080x2400 source. The page must forward the stored dimensions, not re-derive a
  // frame from the clipped window, or the preview would be a 360x720 window into a
  // 1080x2400 screen.
  const clippedWindow = {
    v: "pd.screen_snapshot.v1",
    windows: [
      {
        t: "app",
        l: 0,
        b: { l: 0, t: 0, r: 360, b: 720 },
        root: {
          b: { l: 0, t: 0, r: 1080, b: 2400 },
          class: "android.view.ViewGroup",
          children: [
            { b: { l: 48, t: 144, r: 780, b: 210 }, class: "android.widget.TextView", text: "Algebra Notes" },
          ],
        },
      },
    ],
  };
  const envelope = rpcRow(clippedWindow, { width: 1080, height: 2400 });

  const { body } = await render(clientFor({ payload: envelope }));
  const geometry = svgGeometry(body);

  assert.equal(geometry.width, 1080, "the envelope's width wins over the window's 360");
  assert.equal(geometry.height, 2400, "the envelope's height wins over the window's 720");
  assert.deepEqual(geometry.viewBox, [0, 0, 1080, 2400]);
  // And the geometry inside the frame is the source's, not rescaled into the clipped box.
  assert.match(body, /x="48" y="144" width="732" height="66"/);
});

// ---------------------------------------------------------------------------
// 3. CSP-safe / zero-JS
// ---------------------------------------------------------------------------

for (const locale of ["en", "es"]) {
  for (const mode of ["schematic", "bounds"]) {
    test(`the ${locale} ${mode} page is CSP-safe and needs no JavaScript`, async () => {
      const { body } = await render(clientFor(), { lang: locale, mode });
      assertCspSafeAndZeroJs(body, `${locale}/${mode}`);

      // The mode is expressed as a class and a link, never as a style or a script flag.
      assert.match(body, new RegExp(`screen-preview-${mode}`));
      assert.match(body, new RegExp(`\\?mode=${mode}`));

      // The preview is an <img>-like drawing with a name, not a bare SVG.
      assert.match(body, /role="img"/);
      assert.match(body, /<title id="screen-preview-title">/);
      assert.match(body, /<desc id="screen-preview-description">/);
    });
  }
}

// ---------------------------------------------------------------------------
// 4. Missing / expired / malformed links
// ---------------------------------------------------------------------------

const STALE_CASES = [
  { label: "PT404", rpcError: { code: "PT404", message: "NOT_FOUND" } },
  { label: "PT410", rpcError: { code: "PT410", message: "EXPIRED" } },
  { label: "null payload", payload: null, rpcError: null },
];

for (const locale of ["en", "es"]) {
  test(`a missing or expired snapshot is a friendly ${locale} 404`, async (t) => {
    for (const scenario of STALE_CASES) {
      await t.test(scenario.label, async () => {
        const spec = scenario.payload === null || scenario.rpcError
          ? { payload: scenario.payload, rpcError: scenario.rpcError }
          : {};
        const { response, body } = await render(clientFor(spec), { lang: locale });

        assert.equal(response.status, 404, `${scenario.label} must be an ordinary stale-link 404, not a 500`);
        assert.match(response.headers.get("content-type") ?? "", /^text\/html/);

        if (locale === "en") {
          assert.match(body, /<h1>Page not found<\/h1>/);
          assert.match(body, /This screen snapshot is no longer available/);
        } else {
          assert.match(body, /<h1>Página no encontrada<\/h1>/);
          assert.match(body, /Esta instantánea de pantalla ya no está disponible/);
          // The English fallback must not leak into the Spanish page.
          assert.doesNotMatch(body, /This screen snapshot is no longer available/);
        }

        // Recovery: a working link back to the diary, not a dead end.
        assert.match(body, new RegExp(`href="/f/${FAMILY}/devices/${DEVICE}/diary"`));

        // A 404 must not draw the snapshot or pretend to have read it.
        assert.doesNotMatch(body, /<svg\b/i, `${scenario.label}: no preview on a 404`);
        assert.doesNotMatch(body, /<script\b/i, `${scenario.label}: no script on a 404`);
        assert.doesNotMatch(body, /\sstyle\s*=/i, `${scenario.label}: no inline style on a 404`);
      });
    }
  });
}

test("a malformed event id is the same stale-link 404, in both locales", async () => {
  for (const locale of ["en", "es"]) {
    const response = await appFor(clientFor()).request(
      `http://127.0.0.1/f/${FAMILY}/devices/${DEVICE}/diary/not-a-uuid/snapshot${locale === "es" ? "?lang=es" : ""}`,
    );
    assert.equal(response.status, 404, `${locale}: malformed event id is a 404, not a 400`);
    const body = await response.text();
    if (locale === "es") {
      assert.match(body, /Esta instantánea de pantalla ya no está disponible/);
    } else {
      assert.match(body, /This screen snapshot is no longer available/);
    }
  }
});

test("an unreadable device or audit failure still fails closed with 503", async () => {
  const missingDevice = await render(clientFor({ deviceRow: null }));
  assert.equal(missingDevice.response.status, 404);
  assert.match(missingDevice.body, /This screen snapshot is no longer available/);

  const auditFailure = await render(clientFor({ rpcError: { code: "PT500", message: "audit unavailable" } }));
  assert.equal(auditFailure.response.status, 503);
  assert.deepEqual(JSON.parse(auditFailure.body), { error: "AUDIT_UNAVAILABLE" });
});