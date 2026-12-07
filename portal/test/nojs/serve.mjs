// @ts-check
// The zero-JS parity fixtures, over HTTP, for a real browser to load twice.
//
// Every page the portal can render is served the way the portal serves it — the real
// markup, the real stylesheet at `/assets/portal.css`, and the real enhancement at
// `/assets/device-refresh.js`. The stylesheet matters more than it looks: half of what
// "readable without scripts" means is decided by the cascade (a `hidden` attribute the
// sheet overrides is not hidden), so the sheet has to be the shipped one and the browser
// has to lay it out.
//
// The two control pages exist because a gate that cannot fail is not a gate. One puts its
// content behind a script; the other's script deletes a paragraph the server sent. The
// test asserts the audit catches the first and the comparison catches the second, then
// runs the same two functions over every real page and expects silence.

import http from "node:http";

import { PORTAL_AUTH_JS, PORTAL_REFRESH_JS } from "../../src/assets.js";
import * as views from "../../src/views.js";
import { RENDERS } from "../a11y/pages.mjs";

const family = { id: "fam1", name: "Winslow household", deletion_state: "active" };
const device = {
  id: "dev1",
  family_id: "fam1",
  nickname: "Sam's phone",
  model: "Pixel 8",
  platform: "android",
  timezone: "America/Los_Angeles",
  last_seen_at: "2026-12-07T08:00:00Z",
  enrolled_at: "2026-11-01T00:00:00Z",
  enrollment_state: "active",
  policy_state: "active",
  info: {},
};

/** The device page as the route builds it: same body renderer, same opt-in helper.
 * @param {{live: boolean}} opts */
function deviceDocument({ live }) {
  const refreshUrl = live ? views.liveRefreshUrl(family.id, device.id) : "";
  return views.layout({
    title: device.nickname,
    email: "parent@example.com",
    familyId: family.id,
    current: "overview",
    scripts: views.liveRefreshScript(refreshUrl),
    body: views.devicePage({
      device,
      family,
      email: "parent@example.com",
      csrf: "token-1",
      policy: { current_revision: 2, state: "active" },
      revision: null,
      usageRows: [],
      usage: { seconds: 0, basis: "today" },
      commands: [],
      liveRefreshUrl: refreshUrl,
    }),
  });
}

/** What `/f/fam1/devices/dev1/live` answers: the same sections, with one usage row. */
const liveFragment = () =>
  views.deviceLiveFragment({
    device,
    family,
    refreshUrl: views.liveRefreshUrl(family.id, device.id),
    usageRows: [
      { package_name: "com.example.live", foreground_seconds: 3600, completeness: "complete" },
    ],
    usageDate: "2026-12-07",
    usageIsToday: true,
    commands: [],
  });

/** @param {string} title @param {string} body @param {string} [scripts] */
const page = (title, body, scripts = "") =>
  `<!doctype html><html lang="en"><head><meta charset="utf-8"><title>${title}</title>` +
  `<link rel="stylesheet" href="/assets/portal.css"></head><body><main id="main-content">${body}</main>${scripts}</body></html>`;

const CONTROL_FILLS = page(
  "control: content behind a script",
  '<h1>Nothing here yet</h1><p><a href="/">Back to sign in</a></p><div id="content"></div>',
  '<script src="/control/fills.js"></script>',
);

const CONTROL_REMOVES = page(
  "control: a script that eats the page",
  "<h1>Ordinary page</h1><p>A paragraph the server rendered, which no script has any business removing.</p>",
  '<script src="/control/clears.js"></script>',
);

/** One fixture per thing the gate checks. `live` marks the page that opted in. */
export const FIXTURES = [
  ...RENDERS.filter((render) => render.fullPage !== false).map((render) => ({
    key: `render-${render.name.replace(/[^a-z0-9]+/gi, "-").toLowerCase()}`,
    name: render.name,
    html: render.html,
    live: false,
    control: null,
  })),
  { key: "device-live", name: "device with the enhancement", html: deviceDocument({ live: true }), live: true, control: null },
  { key: "device-inert", name: "device that did not opt in", html: deviceDocument({ live: false }), live: false, control: null },
  { key: "control-fills", name: "control: content behind a script", html: CONTROL_FILLS, live: false, control: "fills" },
  { key: "control-removes", name: "control: a script that clears the page", html: CONTROL_REMOVES, live: false, control: "removes" },
];

/** @param {import("node:http").ServerResponse} res @param {number} status
 * @param {string} type @param {string} body */
function send(res, status, type, body) {
  res.writeHead(status, { "content-type": type, "cache-control": "no-store" });
  res.end(body);
}

/**
 * Start the fixture server and return the URLs it answers on.
 *
 * Port 0 so the gate can run beside the accessibility layers, which start their own.
 */
export async function serveParity() {
  const byKey = new Map(FIXTURES.map((fixture) => [fixture.key, fixture]));
  const server = http.createServer((req, res) => {
    const path = new URL(req.url ?? "/", "http://127.0.0.1").pathname;

    if (path === "/assets/portal.css") return send(res, 200, "text/css; charset=utf-8", views.CSS);
    if (path === "/assets/device-refresh.js") {
      return send(res, 200, "text/javascript; charset=utf-8", PORTAL_REFRESH_JS);
    }
    if (path === "/assets/portal-auth.js") {
      return send(res, 200, "text/javascript; charset=utf-8", PORTAL_AUTH_JS);
    }
    // The vendored Supabase client is only touched inside a click handler, and this gate
    // never clicks a passkey button; loading 100 KB of it would only slow every fixture.
    if (path === "/assets/supabase.js") {
      return send(res, 200, "text/javascript; charset=utf-8", "/* the passkey flow is tested elsewhere */");
    }

    if (path === "/control/fills.js") {
      return send(
        res,
        200,
        "text/javascript; charset=utf-8",
        'document.getElementById("content").textContent = ' +
          '"All of this text arrived from a script, so a browser without one sees an empty page.";',
      );
    }
    if (path === "/control/clears.js") {
      return send(res, 200, "text/javascript; charset=utf-8", 'document.querySelector("p").remove();');
    }

    if (path === "/f/fam1/devices/dev1/live") {
      return send(res, 200, "text/html; charset=utf-8", liveFragment());
    }
    if (path === "/favicon.ico") {
      res.writeHead(204);
      return res.end();
    }

    const fixture = byKey.get(/^\/page\/(.+)$/.exec(path)?.[1] ?? "");
    if (!fixture) return send(res, 404, "text/plain; charset=utf-8", "no such page");
    return send(res, 200, "text/html; charset=utf-8", fixture.html);
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", () => resolve(undefined)));
  const address = /** @type {import("node:net").AddressInfo} */ (server.address());
  const origin = `http://127.0.0.1:${address.port}`;
  return {
    /** @param {string} key one of FIXTURES' keys */
    url: (key) => `${origin}/page/${key}`,
    close: () => new Promise((resolve) => server.close(() => resolve(undefined))),
  };
}
