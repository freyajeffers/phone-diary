// @ts-check
/**
 * The fixture behind the modal's accessibility tests: the real diary page, the real dialog
 * shell, the real overlay script and the real fragment endpoint, served over HTTP so a
 * browser can run axe against what a parent actually sees.
 *
 * The portal's a11y harness (`serve.mjs`) serves static renders with an empty
 * `/assets/*` script, because those audits are about markup and paint, not behaviour. The
 * overlay is behaviour: it fetches a fragment, injects it into a shell it did not render,
 * and moves focus. Auditing that page with an empty script would prove nothing about the
 * thing being audited, so this fixture keeps every real piece in place and replaces only
 * the data: one diary entry with a retained screen snapshot, and the RPC-shaped object the
 * fragment route would have read.
 */

import http from "node:http";

import { SNAPSHOT_MODAL_JS } from "../../src/assets/snapshot-modal.js";
import { visualFontResponse } from "../visual/font-assets.mjs";
import { runWithLocale } from "../../src/i18n/index.js";
import { screenSnapshotFragment } from "../../src/lib/diary-view.js";
import { diaryPage } from "../../src/views/pages-stats.js";
import * as views from "../../src/views.js";

export const MODAL_FIXTURE = Object.freeze({
  familyId: "11111111-2222-4333-8444-555555555555",
  deviceId: "22222222-3333-4444-8555-666666666666",
  eventId: "33333333-4444-4555-8666-777777777777",
  diaryPath: "/f/11111111-2222-4333-8444-555555555555/devices/22222222-3333-4444-8555-666666666666/diary",
  snapshotPath: "/f/11111111-2222-4333-8444-555555555555/devices/22222222-3333-4444-8555-666666666666/diary/33333333-4444-4555-8666-777777777777/snapshot",
});

const device = {
  id: MODAL_FIXTURE.deviceId,
  family_id: MODAL_FIXTURE.familyId,
  nickname: "Robin's phone",
  timezone: "America/Los_Angeles",
};

const family = { id: MODAL_FIXTURE.familyId, name: "The Jeffers household" };

const snapshot = {
  observed_at: "2026-12-06T17:40:00.000Z",
  expires_at: "2026-12-06T18:40:00.000Z",
  screen_text: "Homework plan: read chapter 4 & submit by 7:00",
  snapshot: {
    width: 360,
    height: 720,
    theme: "light",
    screen_text: "Homework plan: read chapter 4 & submit by 7:00",
    nodes: [
      { name: "TextView", attrs: { x: 24, y: 32, width: 300, height: 48, text: "Homework plan" } },
      { name: "Button", attrs: { x: 24, y: 112, width: 180, height: 52, text: "Submit" } },
    ],
  },
};

const entry = {
  event_type: "SCREEN_TEXT",
  event_id: MODAL_FIXTURE.eventId,
  package: "com.example.chat",
  label: "Chat",
  text: "Homework plan: read chapter 4 & submit by 7:00",
  observed_at: "2026-12-06T17:40:00.000Z",
  has_snapshot: true,
};

const entryCard = {
  package: "com.example.chat",
  group_key: "thread-1",
  category: "notification",
  updates: 1,
  latest_at: "2026-12-06T17:40:00.000Z",
  latest: { title: "Homework plan", text: "Read chapter 4, then submit", channel_id: "messages" },
};

/**
 * The diary page exactly as the route renders it, with the overlay's own script and the
 * dialog shell the route appends. Everything else is fixture data.
 *
 * @returns {string}
 */
export function diaryPageHtml() {
  return runWithLocale("en", () =>
    views.layout({
      title: "Diary · Robin's phone",
      body: diaryPage({
        device,
        entries: [entryCard],
        activity: [entry],
        family,
        email: "parent@example.test",
        csrf: "fixture-csrf-token",
        page: 1,
        entriesHasNext: false,
        timeZone: device.timezone,
      }),
      email: "parent@example.test",
      familyId: family.id,
      current: "diary",
      pendingAsksCount: 0,
      scripts: '<script src="/assets/snapshot-modal.js" defer></script>',
    }),
  );
}

/**
 * The fragment the overlay fetches: content-only markup, no document and no dialog, so it
 * can be injected into the page's own shell. Same renderer the `?fragment=1` route serves.
 *
 * @param {"schematic" | "bounds"} [mode]
 * @returns {string}
 */
export function fragmentHtml(mode = "schematic") {
  return runWithLocale("en", () =>
    screenSnapshotFragment({
      device,
      snapshot,
      snapshotHref: MODAL_FIXTURE.snapshotPath,
      mode,
    }),
  );
}

/**
 * Serve the fixture. Routes are the three things the overlay touches: the page, the script
 * the page loads, and the fragment it fetches. The stylesheet is the real one, so contrast
 * is measured against the colours the portal ships.
 */
export async function serveModalFixture() {
  const documents = {
    "/diary": { type: "text/html; charset=utf-8", body: diaryPageHtml() },
    "/assets/portal.css": { type: "text/css; charset=utf-8", body: views.CSS },
    "/assets/snapshot-modal.js": { type: "text/javascript; charset=utf-8", body: SNAPSHOT_MODAL_JS },
    "/favicon.ico": { type: null, status: 204, body: "" },
  };

  const server = http.createServer((req, res) => {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");
    const path = url.pathname;
    // The overlay fetches the same snapshot URL the page links to, with ?fragment=1. Serve
    // that path so the click exercises the real href, not a stand-in route.
    if (path.endsWith("/snapshot")) {
      const mode = url.searchParams.get("mode") === "bounds" ? "bounds" : "schematic";
      const body = fragmentHtml(mode);
      res.writeHead(200, { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" });
      res.end(body);
      return;
    }
    if (path === "/manifest.webmanifest") {
      res.writeHead(200, { "content-type": "application/manifest+json", "cache-control": "no-store" });
      res.end('{"name":"Phone Diary","start_url":"/"}');
      return;
    }
    if (path === "/favicon.svg") {
      res.writeHead(200, { "content-type": "image/svg+xml", "cache-control": "no-store" });
      res.end('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><rect width="16" height="16" rx="4"/></svg>');
      return;
    }
    const visualFont = visualFontResponse(path);
    if (visualFont) {
      res.writeHead(200, { "content-type": visualFont.type, "cache-control": "no-store" });
      res.end(visualFont.body);
      return;
    }
    const document = documents[path];
    if (!document) {
      res.writeHead(404, { "content-type": "text/plain; charset=utf-8" });
      res.end("not found");
      return;
    }
    if (document.status === 204) {
      res.writeHead(204);
      res.end();
      return;
    }
    res.writeHead(200, { "content-type": document.type, "cache-control": "no-store" });
    res.end(document.body);
  });

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = /** @type {import("node:net").AddressInfo} */ (server.address());
  const origin = `http://127.0.0.1:${address.port}`;
  return {
    /** @param {string} path */
    url: (path) => `${origin}${path}`,
    close: () => new Promise((resolve) => server.close(() => resolve(undefined))),
  };
}