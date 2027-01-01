// @ts-check
// GET /f/:familyId/devices/:deviceId/files — the file inventory, as JSON.
//
// The handler is driven through a real Hono app with the real route module and a
// fake database at the client boundary, so the assertions are about the deployed
// shape: which RPC is called, with which arguments, and what a refusal becomes.
//
// The refusals matter as much as the happy path. `rpc_file_inventory_v1` raises
// PT403 for a viewer and PT404 for another household or an unknown device, and a
// route that turned either into a 502 would read as an outage.

import assert from "node:assert/strict";
import test from "node:test";

import { Hono } from "hono";

import {
  FILES_MAX_OFFSET,
  FILES_MAX_PAGE_SIZE,
  FILES_PAGE_SIZE,
  getDeviceFiles,
  parseInventoryQuery,
  toFileRecord,
} from "../src/routes/files.js";

const FAMILY = "11111111-1111-1111-1111-111111111111";
const DEVICE = "22222222-2222-2222-2222-222222222222";
const OTHER_DEVICE = "33333333-3333-3333-3333-333333333333";

/** One row as the RPC returns it: exactly the seven contract columns. */
const row = (/** @type {string} */ relative, /** @type {object} */ extra = {}) => ({
  file_name: relative.split("/").pop(),
  relative_path: relative,
  size_bytes: 1234,
  mime_type: "application/pdf",
  sha256: "a".repeat(64),
  modified_at: "2026-12-19T18:00:00+00:00",
  is_directory: false,
  ...extra,
});

/**
 * A fake database: the devices table knows one device in FAMILY, and the RPC
 * answers from `rpcResult` while recording every call.
 */
function fakeClient({ rpcResult = { data: { results: [] }, error: null }, device = { id: DEVICE, family_id: FAMILY, nickname: "Child phone", timezone: "America/Los_Angeles" } } = {}) {
  const rpcCalls = [];
  const client = {
    rpcCalls,
    from(/** @type {string} */ table) {
      const chain = {
        select: () => chain,
        eq: () => chain,
        order: () => chain,
        limit: () => chain,
        maybeSingle: async () => ({ data: table === "devices" ? device : null, error: null }),
      };
      return chain;
    },
    async rpc(/** @type {string} */ name, /** @type {any} */ args) {
      rpcCalls.push({ name, args });
      return rpcResult;
    },
  };
  return client;
}

/** The handler behind the real path shape, with the guard's context preloaded. */
function appFor(client, family = { id: FAMILY, name: "Family" }) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", family);
    c.set("session", { email: "parent@example.test", user_id: "u-1" });
    await next();
  });
  app.get("/f/:familyId/devices/:deviceId/files", getDeviceFiles);
  return app;
}

test("a known family and device returns 200 with the inventory payload", async () => {
  const client = fakeClient({ rpcResult: { data: { results: [row("Documents/paper.pdf")] }, error: null } });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/files`);

  assert.equal(res.status, 200);
  assert.match(res.headers.get("content-type") ?? "", /application\/json/);
  assert.equal(res.headers.get("cache-control"), "no-store");
  const body = await res.json();
  assert.deepEqual(body.device, { id: DEVICE, nickname: "Child phone", timezone: "America/Los_Angeles" });
  assert.deepEqual(body.query, { path: null, limit: FILES_PAGE_SIZE, offset: 0, page: 1 });
  assert.equal(body.count, 1);
  assert.equal(body.has_more, false);
  assert.deepEqual(body.results[0], {
    path: "Documents/paper.pdf",
    relative_path: "Documents/paper.pdf",
    file_name: "paper.pdf",
    directory: "Documents",
    size_bytes: 1234,
    mime_type: "application/pdf",
    sha256: "a".repeat(64),
    modified_at: "2026-12-19T18:00:00+00:00",
    is_directory: false,
  });
  // The RPC is called with the device from the path and the default window; the
  // +1 is how `has_more` is known without a count.
  assert.deepEqual(client.rpcCalls, [
    { name: "rpc_file_inventory_v1", args: { p_device: DEVICE, p_path: null, p_limit: FILES_PAGE_SIZE + 1, p_offset: 0 } },
  ]);
});

test("a fileless device is an empty inventory, not an error", async () => {
  const client = fakeClient({ rpcResult: { data: { results: [] }, error: null } });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/files`);

  assert.equal(res.status, 200);
  const body = await res.json();
  assert.deepEqual(body.results, []);
  assert.equal(body.count, 0);
  assert.equal(body.has_more, false);
});

test("query params reach the RPC: path prefix, page window", async () => {
  const client = fakeClient();
  const res = await appFor(client).request(
    `/f/${FAMILY}/devices/${DEVICE}/files?path=Download&page=3&limit=10`,
  );

  assert.equal(res.status, 200);
  assert.deepEqual(client.rpcCalls[0].args, { p_device: DEVICE, p_path: "Download", p_limit: 11, p_offset: 20 });
  const body = await res.json();
  assert.deepEqual(body.query, { path: "Download", limit: 10, offset: 20, page: 3 });
});

test("a hand-edited window is clamped to what the RPC accepts", () => {
  const query = (/** @type {Record<string, string>} */ params) =>
    parseInventoryQuery({ query: (/** @type {string} */ name) => params[name] });

  assert.deepEqual(query({ limit: "100000" }), { path: null, limit: FILES_MAX_PAGE_SIZE, offset: 0, page: 1 });
  assert.deepEqual(query({ limit: "0" }), { path: null, limit: 1, offset: 0, page: 1 });
  assert.deepEqual(query({ limit: "nope", page: "x" }), { path: null, limit: FILES_PAGE_SIZE, offset: 0, page: 1 });
  assert.equal(query({ offset: "99999999" }).offset, FILES_MAX_OFFSET);
  assert.equal(query({ offset: "-5" }).offset, 0);
  // `dir` is the view's spelling of the same filter; an explicit `path` wins.
  assert.equal(query({ dir: "Pictures" }).path, "Pictures");
  assert.equal(query({ dir: "Pictures", path: "Documents" }).path, "Documents");
  assert.equal(query({ path: "   " }).path, null);
});

test("a foreign device is a 404, and the RPC is never asked", async () => {
  const client = fakeClient({ device: { id: OTHER_DEVICE, family_id: "another-family", nickname: "Other phone", timezone: "" } });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${OTHER_DEVICE}/files`);

  assert.equal(res.status, 404);
  assert.deepEqual(await res.json(), { error: "NOT_FOUND" });
  assert.deepEqual(client.rpcCalls, []);
});

test("a device id that is not a uuid is a 404 before any round trip", async () => {
  const client = fakeClient();
  const res = await appFor(client).request(`/f/${FAMILY}/devices/not-a-uuid/files`);

  assert.equal(res.status, 404);
  assert.deepEqual(client.rpcCalls, []);
});

test("a viewer's PT403 is a 403 with a sentence, not a 502", async () => {
  const client = fakeClient({ rpcResult: { data: null, error: { code: "PT403", message: "FORBIDDEN" } } });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/files`);

  assert.equal(res.status, 403);
  const body = await res.json();
  assert.equal(body.error, "forbidden");
  assert.match(body.message, /viewer/);
  assert.doesNotMatch(JSON.stringify(body), /FORBIDDEN/);
});

test("a PT404 from the RPC is a 404", async () => {
  const client = fakeClient({ rpcResult: { data: null, error: { code: "PT404", message: "NOT_FOUND" } } });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/files`);

  assert.equal(res.status, 404);
  assert.deepEqual(await res.json(), { error: "NOT_FOUND" });
});

test("any other RPC failure is a 502 that keeps the database's detail out of the body", async () => {
  const client = fakeClient({
    rpcResult: { data: null, error: { code: "PT500", message: "audit chain unavailable at db-7.internal" } },
  });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/files`);

  assert.equal(res.status, 502);
  const body = await res.json();
  assert.equal(body.error, "UPSTREAM_FAILED");
  assert.doesNotMatch(JSON.stringify(body), /db-7\.internal|audit chain/);
});

test("has_more is decided by the extra row, and that row is not served", async () => {
  const results = Array.from({ length: FILES_PAGE_SIZE + 1 }, (_, i) => row(`dir/file-${String(i).padStart(3, "0")}.txt`));
  const client = fakeClient({ rpcResult: { data: { results }, error: null } });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/files`);

  const body = await res.json();
  assert.equal(body.has_more, true);
  assert.equal(body.count, FILES_PAGE_SIZE);
  assert.equal(body.results.length, FILES_PAGE_SIZE);
});

test("a record keeps the RPC's nulls null and derives path fields", () => {
  assert.deepEqual(toFileRecord({ relative_path: "top.txt", file_name: "", size_bytes: null, is_directory: true }), {
    path: "top.txt",
    relative_path: "top.txt",
    file_name: "top.txt",
    directory: "",
    size_bytes: null,
    mime_type: null,
    sha256: null,
    modified_at: null,
    is_directory: true,
  });
  assert.equal(toFileRecord({ relative_path: "a/b/c.bin" }).directory, "a/b");
});

test("the route is registered after the family guard, as a GET only", async () => {
  const { indexSource } = await import("./source-bundle.mjs");
  const source = indexSource();
  const guard = source.indexOf('app.use("/f/*", familyGuard)');
  const route = source.indexOf('app.get("/f/:familyId/devices/:deviceId/files", getDeviceFiles)');
  assert.ok(guard > 0, "the family guard is registered");
  assert.ok(route > guard, "the files route is registered after the family guard");
  assert.doesNotMatch(source, /app\.(post|put|patch|delete)\("\/f\/:familyId\/devices\/:deviceId\/files/);
});

test("an unauthenticated JSON caller gets 401 from the family guard, not a redirect", async () => {
  // The guard is driven with no session cookie: `loadSession` reads the cookie
  // first and answers null without touching the network.
  const { familyGuard } = await import("../src/routes/middleware.js");
  const app = new Hono();
  app.use("/f/*", familyGuard);
  app.get("/f/:familyId/devices/:deviceId/files", getDeviceFiles);

  const json = await app.request(`http://127.0.0.1/f/${FAMILY}/devices/${DEVICE}/files`, {
    headers: { accept: "application/json" },
  });
  assert.equal(json.status, 401);
  assert.deepEqual(await json.json(), { error: "unauthenticated" });

  // A browser asking for the page still gets the sign-in redirect with its
  // return-to cookie, which is the behaviour every other /f/ page has.
  const browser = await app.request(`http://127.0.0.1/f/${FAMILY}/devices/${DEVICE}/files`, {
    headers: { accept: "text/html" },
  });
  assert.equal(browser.status, 303);
  assert.equal(browser.headers.get("location"), "/sign-in");
  assert.match(browser.headers.get("set-cookie") ?? "", /pd_return_to=/);
});

test("a browser requesting text/html receives the HTML File Explorer page", async () => {
  const client = fakeClient({
    rpcResult: {
      data: {
        results: [
          row("Documents", { is_directory: true, size_bytes: null, mime_type: null }),
          row("Documents/paper.pdf"),
        ],
      },
      error: null,
    },
  });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/files`, {
    headers: { accept: "text/html,application/xhtml+xml" },
  });

  assert.equal(res.status, 200);
  assert.match(res.headers.get("content-type") ?? "", /text\/html/);
  const body = await res.text();
  assert.match(body, /Files · Child phone/);
  assert.match(body, /Documents\//);
  assert.match(body, /paper\.pdf/);
  assert.match(body, /1\.2 KB/);
  assert.match(body, /aria-current="page">Files<\/a>/);
});

test("?format=json returns JSON even when Accept includes text/html", async () => {
  const client = fakeClient({ rpcResult: { data: { results: [row("Documents/paper.pdf")] }, error: null } });
  const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/files?format=json`, {
    headers: { accept: "text/html" },
  });

  assert.equal(res.status, 200);
  assert.match(res.headers.get("content-type") ?? "", /application\/json/);
  const body = await res.json();
  assert.equal(body.count, 1);
});
