// @ts-check
import http from "node:http";

import * as views from "../../src/views.js";
import { visualFontResponse } from "../visual/font-assets.mjs";
import { RENDERS } from "./pages.mjs";

// The rendered pages, over HTTP, for a real browser to load.
//
// axe and Pa11y both want a URL: they navigate, let the engine lay the document out, and
// measure what was painted. A `file://` page would half work and a `setContent()` page
// would need each runner to know how to seed it, so the fixtures are served the way the
// portal serves them — same markup, same stylesheet at `/assets/portal.css`, which is
// where the themes and therefore every contrast measurement come from.
//
// The stylesheet is the real one. An audit with no CSS would pass every colour rule
// vacuously: unstyled text is black on white, and the five themes this product ships
// would be untested.

// The pages the harness checks itself against. A gate that cannot fail is not a gate, so
// each browser layer audits one hand-made page with exactly one defect and asserts that
// its own pipeline reports it. They are served rather than navigated to as `data:` URLs
// because a `data:` URL is a different security context, and would prove the runner works
// on something the portal never is.
const CONTROLS = {
  "/control/button-name":
    '<!doctype html><html lang="en"><head><meta charset="utf-8"><title>control</title></head>' +
    "<body><main><h1>control</h1><button></button></main></body></html>",
  "/control/image-alt":
    '<!doctype html><html lang="en"><head><meta charset="utf-8"><title>control</title></head>' +
    '<body><main><h1>control</h1><img src="/assets/control.png"></main></body></html>',
};

/**
 * A fragment is what one route puts into a page, not a page: serving it bare would ask
 * axe to judge a document nobody ever sees and report the landmarks it is missing because
 * its frame is missing. The audit in `../a11y-csp-audit.test.mjs` already skips those
 * renders for the one-main/one-h1 rule, for the same reason. They are framed here so the
 * browser layers audit what a parent would actually be looking at.
 *
 * @param {{source: string|null, name: string, html: string, fullPage?: boolean}} render
 */
export function documentFor(render) {
  if (render.fullPage !== false) return render.html;
  return views.layout({
    title: "Phone Diary",
    body: render.html,
    email: "parent@example.com",
    familyId: "fam1",
    current: "overview",
  });
}

/** @param {http.ServerResponse} res @param {number} status @param {string} type @param {string|Buffer} body */
function send(res, status, type, body) {
  res.writeHead(status, { "content-type": type, "cache-control": "no-store" });
  res.end(body);
}

/**
 * Start the server and return the URLs it answers on.
 *
 * Port 0 lets the kernel pick a free port, so two gates can run at once without the
 * second one failing to bind. Compose passes a fixed port and 0.0.0.0; local tests keep
 * the loopback defaults. The returned `url()` closes over the advertised origin.
 *
 * @param {{host?: string, port?: number, publicHost?: string}} [options]
 */
export async function serveRenders(options = {}) {
  const host = options.host ?? "127.0.0.1";
  const port = options.port ?? 0;
  const documents = RENDERS.map((render) => documentFor(render));
  const server = http.createServer((req, res) => {
    const path = new URL(req.url ?? "/", "http://127.0.0.1").pathname;
    if (path === "/health") {
      return send(res, 200, "application/json; charset=utf-8", JSON.stringify({ status: "ok" }));
    }
    if (path === "/assets/portal.css") {
      return send(res, 200, "text/css; charset=utf-8", views.CSS);
    }
    const visualFont = visualFontResponse(path);
    if (visualFont) return send(res, 200, visualFont.type, visualFont.body);
    // The pages reference their client script; the audits read markup and paint, never
    // behaviour, and a 404 for it would be noise in the browser's console rather than a
    // finding. An empty script keeps the document's own shape honest.
    if (path.startsWith("/assets/")) {
      return send(res, 200, "text/javascript; charset=utf-8", "/* not needed by the audit */");
    }
    if (path === "/favicon.ico") {
      res.writeHead(204);
      return res.end();
    }
    if (path in CONTROLS) {
      return send(res, 200, "text/html; charset=utf-8", CONTROLS[/** @type {keyof typeof CONTROLS} */ (path)]);
    }
    const index = Number(/^\/page\/(\d+)$/.exec(path)?.[1]);
    if (!Number.isInteger(index) || index < 0 || index >= documents.length) {
      return send(res, 404, "text/plain; charset=utf-8", "no such page");
    }
    return send(res, 200, "text/html; charset=utf-8", documents[index]);
  });
  await new Promise((resolve) => server.listen(port, host, resolve));
  const address = /** @type {import("node:net").AddressInfo} */ (server.address());
  const advertisedHost = options.publicHost ?? (host === "0.0.0.0" || host === "::" ? "127.0.0.1" : host);
  const origin = `http://${advertisedHost.includes(":") ? `[${advertisedHost}]` : advertisedHost}:${address.port}`;
  return {
    origin,
    /** @param {number} index the position in RENDERS */
    url: (index) => `${origin}/page/${index}`,
    /** @param {keyof typeof CONTROLS} path one of the hand-made pages */
    control: (path) => `${origin}${path}`,
    close: () => new Promise((resolve) => server.close(() => resolve(undefined))),
  };
}
