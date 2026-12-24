// @ts-check
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import http from "node:http";
import { after, before, test } from "node:test";

import pa11y from "pa11y";

import { launchBrowser } from "./browser.mjs";
import * as views from "../../src/views.js";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { resolveLocale } = await import("../../src/routes/middleware.js");
const { getDeviceScreenSnapshot } = await import("../../src/routes/device-data.js");

// ---------------------------------------------------------------------------
// The snapshot page, audited in both locales, through the route that serves it.
//
// The existing layers (axe.test.mjs, pa11y.test.mjs) audit every page in `pages.mjs`,
// and those include two snapshot renders. This file exists for the part those cannot
// reach: the page a parent actually gets from `/f/.../diary/.../snapshot`, with the real
// locale negotiation and the route's own HTML, in both languages. It runs axe with the
// same pinned WCAG tags as layer 2 and Pa11y with the same WCAG2AA/errors-only ceiling
// as layer 3, so a regression in this route is caught by the same rule set as the rest
// of the portal rather than by a separate, weaker one.
//
// A gate that cannot fail is not a gate: each browser layer here audits a hand-made page
// with exactly one defect first and asserts that its own pipeline reports it.
// ---------------------------------------------------------------------------

const TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa", "wcag22a"];

const require = createRequire(import.meta.url);
const axeSource = readFileSync(join(dirname(require.resolve("axe-core")), "axe.min.js"), "utf8");

const FAMILY = "11111111-1111-4111-8111-111111111111";
const DEVICE = "22222222-2222-4222-8222-222222222222";
const EVENT = "33333333-3333-4333-8333-333333333333";

const device = { id: DEVICE, family_id: FAMILY, nickname: "Test phone", timezone: "America/Los_Angeles" };

// A 1080x2400 snapshot in the canonical v1 shape: an app window with a title, a button,
// a WebView with its own child, and an IME band. The page must be usable with JavaScript
// off, so the content is in the document rather than behind a script.
const snapshot = {
  v: "pd.screen_snapshot.v1",
  windows: [
    { t: "sys", l: 0, b: { l: 0, t: 0, r: 1080, b: 96 }, root: null },
    {
      t: "app",
      l: 0,
      b: { l: 0, t: 0, r: 1080, b: 2400 },
      root: {
        b: { l: 0, t: 0, r: 1080, b: 2400 },
        class: "android.view.ViewGroup",
        pkg: "com.example.app",
        children: [
          { b: { l: 48, t: 144, r: 780, b: 210 }, class: "android.widget.TextView", pkg: "com.example.app", text: "Algebra Notes" },
          { b: { l: 48, t: 240, r: 520, b: 320 }, class: "android.widget.Button", pkg: "com.example.app", text: "Submit" },
          {
            b: { l: 24, t: 1700, r: 1056, b: 1820 },
            class: "android.webkit.WebView",
            pkg: "com.android.chrome",
            children: [
              { b: { l: 48, t: 1740, r: 900, b: 1800 }, class: "android.widget.TextView", pkg: "com.android.chrome", text: "Web content" },
            ],
          },
        ],
      },
    },
    { t: "ime", l: 0, b: { l: 0, t: 2120, r: 1080, b: 2400 }, root: null },
  ],
};

const row = {
  event_id: EVENT,
  observed_at: "2026-12-15T18:20:00.000Z",
  expires_at: "2026-12-15T19:20:00.000Z",
  package: "com.example.app",
  label: "Algebra",
  screen_text: "Algebra Notes Submit",
  truncated: false,
  snapshot,
};

function clientFor() {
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
          return table === "devices" ? { data: device, error: null } : { data: null, error: null };
        },
      };
      return chain;
    },
    async rpc(name, params) {
      calls.push({ name, params });
      return { data: row, error: null };
    },
  };
}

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

const CONTROLS = {
  // The same single defect the shared layers use: a button with no accessible name.
  "/control/button-name":
    '<!doctype html><html lang="en"><head><meta charset="utf-8"><title>control</title></head>' +
    '<body><main><h1>control</h1><button></button></main></body></html>',
};

/**
 * Render one page through the route in one locale, in one mode.
 *
 * @param {"en" | "es"} locale
 * @param {"schematic" | "bounds"} mode
 */
async function renderSnapshot(locale, mode) {
  const response = await appFor(clientFor()).request(
    `http://127.0.0.1/f/${FAMILY}/devices/${DEVICE}/diary/${EVENT}/snapshot?lang=${locale}&mode=${mode}`,
  );
  assert.equal(response.status, 200, `${locale}/${mode} should render`);
  return response.text();
}

const PAGES = [
  { name: "English, schematic", path: "/snapshot/en", locale: "en", mode: "schematic" },
  { name: "Spanish, schematic", path: "/snapshot/es", locale: "es", mode: "schematic" },
  { name: "English, bounds", path: "/snapshot/en/bounds", locale: "en", mode: "bounds" },
  { name: "Spanish, bounds", path: "/snapshot/es/bounds", locale: "es", mode: "bounds" },
];

const documents = new Map();

/** @type {import("puppeteer-core").Browser} */
let browser;
/** @type {Awaited<ReturnType<typeof serve>>} */
let site;

async function serve() {
  const server = http.createServer((req, res) => {
    const path = new URL(req.url ?? "/", "http://127.0.0.1").pathname;
    const send = (status, type, body) => {
      res.writeHead(status, { "content-type": type, "cache-control": "no-store" });
      res.end(body);
    };
    if (path === "/assets/portal.css") return send(200, "text/css; charset=utf-8", views.CSS);
    if (path.startsWith("/assets/")) return send(200, "text/javascript; charset=utf-8", "/* not needed by the audit */");
    if (path === "/favicon.ico") {
      res.writeHead(204);
      return res.end();
    }
    if (path in CONTROLS) return send(200, "text/html; charset=utf-8", CONTROLS[/** @type {keyof typeof CONTROLS} */ (path)]);
    const page = PAGES.find((entry) => entry.path === path);
    if (!page) return send(404, "text/plain; charset=utf-8", "no such page");
    return send(200, "text/html; charset=utf-8", documents.get(path));
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = /** @type {import("node:net").AddressInfo} */ (server.address());
  const origin = `http://127.0.0.1:${address.port}`;
  return {
    url: (path) => `${origin}${path}`,
    close: () => new Promise((resolve) => server.close(() => resolve(undefined))),
  };
}

before(async () => {
  for (const page of PAGES) documents.set(page.path, await renderSnapshot(page.locale, page.mode));
  site = await serve();
  browser = await launchBrowser();
});

after(async () => {
  await browser?.close();
  await site?.close();
});

/**
 * Run axe in the engine the parent uses, against the served page and the portal's own
 * stylesheet, and hand back the violations.
 *
 * @param {string} url
 * @param {{requirePreview?: boolean}} [options]
 */
async function analyse(url, { requirePreview = false } = {}) {
  const page = await browser.newPage();
  try {
    await page.goto(url, { waitUntil: "load" });
    // Wait out the notice's opacity fade so contrast is measured on the shipped colours.
    await page.evaluate(() =>
      Promise.race([
        Promise.all(document.getAnimations().map((animation) => animation.finished.catch(() => undefined))),
        new Promise((resolve) => setTimeout(resolve, 500)),
      ]),
    );
    if (requirePreview) {
      // Prove the audit is looking at the snapshot page, not at a blank frame.
      const hasPreview = await page.evaluate(() => Boolean(document.querySelector(".screen-preview-svg")));
      assert.ok(hasPreview, "the served page must contain the snapshot SVG before it is audited");
    }
    await page.evaluate(axeSource);
    // Await inside the try: returning the promise outright would let the finally block
    // close the page before the audit resolves, which surfaces as "Target closed".
    return await page.evaluate(
      (tags) => window.axe.run(document, { runOnly: { type: "tag", values: tags }, resultTypes: ["violations"] }),
      TAGS,
    );
  } finally {
    await page.close();
  }
}

/**
 * One line per violation, because a failing gate is read in a terminal.
 *
 * @param {{id: string, impact: string, help: string, nodes: {target: string[]}[]}[]} violations
 */
function describe(violations) {
  return violations
    .map((violation) => {
      const where = violation.nodes.slice(0, 3).map((node) => node.target.join(" ")).join(" | ");
      return `${violation.id} [${violation.impact}] ${violation.help} — ${where}`;
    })
    .join("\n");
}

for (const page of PAGES) {
  test(`axe: snapshot page, ${page.name}`, async () => {
    const result = await analyse(site.url(page.path), { requirePreview: true });
    assert.ok(result.passes.length > 0, `${page.name}: axe ran no rules at all`);
    assert.equal(result.violations.length, 0, `${page.name}: ${result.violations.length} WCAG violation(s)\n${describe(result.violations)}`);
  });

  test(`pa11y: snapshot page, ${page.name}`, async () => {
    const result = await pa11y(site.url(page.path), {
      browser,
      standard: "WCAG2AA",
      runners: ["axe"],
      includeNotices: false,
      includeWarnings: true,
      levelCapWhenNeedsReview: "warning",
      timeout: 60_000,
    });
    const errors = result.issues.filter((issue) => issue.type === "error");
    assert.equal(errors.length, 0, `${page.name}: ${errors.length} WCAG error(s)\n${errors.map((issue) => `${issue.code} ${issue.selector}: ${issue.message}`).join("\n")}`);
  });
}

test("negative control: axe catches a button with no accessible name", async () => {
  const result = await analyse(site.url("/control/button-name"));
  assert.ok(result.violations.some((violation) => violation.id === "button-name"), "axe should refuse an unnamed button");
});

test("negative control: pa11y catches a button with no accessible name", async () => {
  const result = await pa11y(site.url("/control/button-name"), {
    browser,
    standard: "WCAG2AA",
    runners: ["axe"],
    includeNotices: false,
    includeWarnings: true,
    levelCapWhenNeedsReview: "warning",
    timeout: 60_000,
  });
  assert.ok(
    result.issues.some((issue) => issue.code === "button-name" && issue.type === "error"),
    `pa11y should refuse an unnamed button; got ${JSON.stringify(result.issues.map((issue) => issue.code))}`,
  );
});
