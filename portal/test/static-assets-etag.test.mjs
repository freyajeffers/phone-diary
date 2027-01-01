import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";
import { getFavicon, getManifest, getPortalCss } from "../src/routes/static-assets.js";

function appForAssets() {
  const app = new Hono();
  app.get("/portal.css", getPortalCss);
  app.get("/favicon.svg", getFavicon);
  app.get("/manifest.webmanifest", getManifest);
  return app;
}

test("portal.css returns strong ETag and 304 Not Modified on matching If-None-Match", async () => {
  const app = appForAssets();
  const first = await app.request("http://127.0.0.1/portal.css");
  assert.equal(first.status, 200);
  assert.equal(first.headers.get("cache-control"), "no-cache");
  const etag = first.headers.get("etag");
  assert.match(String(etag), /^"[A-Za-z0-9_-]{22}"$/);
  const body = await first.text();
  assert.ok(body.length > 100);

  const cached = await app.request("http://127.0.0.1/portal.css", {
    headers: { "If-None-Match": etag },
  });
  assert.equal(cached.status, 304);
  assert.equal(cached.headers.get("etag"), etag);
  assert.equal(await cached.text(), "");

  const stale = await app.request("http://127.0.0.1/portal.css", {
    headers: { "If-None-Match": '"stale-etag"' },
  });
  assert.equal(stale.status, 200);
});

test("favicon and manifest support ETag conditional revalidation", async () => {
  const app = appForAssets();
  for (const path of ["/favicon.svg", "/manifest.webmanifest"]) {
    const first = await app.request(`http://127.0.0.1${path}`);
    assert.equal(first.status, 200);
    const etag = first.headers.get("etag");
    assert.ok(etag);
    const cached = await app.request(`http://127.0.0.1${path}`, {
      headers: { "If-None-Match": `W/${etag}` },
    });
    assert.equal(cached.status, 304);
  }
});
