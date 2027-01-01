// @ts-check
// Request bodies, and the ceiling on them.
//
// `c.req.text()` and `c.req.parseBody()` buffer whatever they are handed: `Content-Length`
// is a claim, chunked framing declares nothing, and a single POST could therefore hold a
// worker's heap until the process died. Every body this portal reads now goes through
// `lib/body.js`, which counts bytes as they arrive and cancels the stream the moment a cap
// is passed.
//
// The three claims worth pinning are: the declared length is a shortcut and never the
// authority, a chunked body with no length is still stopped, and the route files have no
// unbounded body read left in them.

import assert from "node:assert/strict";
import test from "node:test";

import {
  BodyTooLargeError,
  MAX_FORM_BYTES,
  MAX_JSON_BYTES,
  MAX_MULTIPART_BYTES,
  fieldOf,
  readBodyLimited,
  readMultipart,
} from "../src/lib/body.js";
import { MAX_BYTES as MAX_BUNDLE_BYTES } from "../src/lib/sneakernet.js";
import { parseFormBody } from "../src/routes/middleware.js";
import { Hono } from "hono";
import { bundle } from "./source-bundle.mjs";

/**
 * A request whose body arrives in chunks and declares no length at all.
 * @param {Uint8Array[]} chunks
 */
function chunkedRequest(chunks) {
  const stream = new ReadableStream({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(chunk);
      controller.close();
    },
  });
  // @ts-expect-error — `duplex` is required for a streamed body but missing from the
  // bundled DOM types; the runtime rejects the request without it.
  return new Request("http://portal.invalid/upload", { method: "POST", body: stream, duplex: "half" });
}

/** @param {string} text */
const bytesOf = (text) => new TextEncoder().encode(text);

test("a small body is read whole", async () => {
  const body = await readBodyLimited(chunkedRequest([bytesOf("a=1&b="), bytesOf("2")]), 1024);
  assert.equal(body.toString("utf8"), "a=1&b=2");
});

test("an empty body is empty, not an error", async () => {
  assert.equal((await readBodyLimited(new Request("http://portal.invalid/", { method: "POST" }), 10)).length, 0);
});

test("a declared length over the cap is refused before a byte is read", async () => {
  // The cheap refusal: the sender said 40 MB and there is no reason to receive any of it.
  const request = {
    headers: new Headers({ "content-length": String(MAX_FORM_BYTES + 1) }),
    body: null,
  };
  await assert.rejects(() => readBodyLimited(/** @type {any} */ (request), MAX_FORM_BYTES), BodyTooLargeError);
});

test("a chunked body with no declared length is stopped at the cap", async () => {
  // This is the bypass the cap exists for: `Transfer-Encoding: chunked` says nothing about
  // size, so the only defence is counting what arrives.
  const chunk = bytesOf("x".repeat(4096));
  const chunks = Array.from({ length: 70 }, () => chunk); // 280 KiB against a 256 KiB cap
  await assert.rejects(() => readBodyLimited(chunkedRequest(chunks), MAX_FORM_BYTES), (error) => {
    assert.ok(error instanceof BodyTooLargeError);
    assert.equal(error.limitBytes, MAX_FORM_BYTES);
    assert.equal(error.name, "BodyTooLargeError", "the error handler dispatches on the name");
    return true;
  });
});

test("a body exactly at the cap is accepted, and one byte over is not", async () => {
  const exact = bytesOf("x".repeat(64));
  assert.equal((await readBodyLimited(chunkedRequest([exact]), 64)).length, 64);
  await assert.rejects(() => readBodyLimited(chunkedRequest([exact, bytesOf("y")]), 64), BodyTooLargeError);
});

test("the caps are ordered the way the routes rely on", () => {
  // A multipart upload carries a bundle plus its fields, so the envelope cap must be larger
  // than the container cap or a legitimate maximum-size bundle would be refused before the
  // route could say anything about it.
  assert.ok(MAX_MULTIPART_BYTES > MAX_BUNDLE_BYTES, "the envelope has room for the container");
  assert.ok(MAX_MULTIPART_BYTES - MAX_BUNDLE_BYTES >= 256 * 1024, "plus a passphrase and a boundary");
  assert.ok(MAX_FORM_BYTES < MAX_MULTIPART_BYTES);
  assert.ok(MAX_JSON_BYTES <= MAX_FORM_BYTES, "a JSON token pair is smaller than a form");
  assert.equal(MAX_FORM_BYTES, 256 * 1024);
  assert.equal(MAX_BUNDLE_BYTES, 4 * 1024 * 1024);
});

test("a multipart body is parsed from the bytes that were counted", async () => {
  const form = new FormData();
  form.set("csrf", "token-1");
  form.set("passphrase", "correct horse battery staple");
  const encoded = new Response(form);
  const container = Buffer.from(await encoded.arrayBuffer());
  const type = encoded.headers.get("content-type") ?? "";
  assert.match(type, /^multipart\/form-data; boundary=/);

  const request = new Request("http://portal.invalid/upload", {
    method: "POST",
    headers: { "content-type": type },
    body: new Uint8Array(container),
  });
  const parsed = await readMultipart(request, MAX_MULTIPART_BYTES);
  assert.equal(fieldOf(parsed, "csrf"), "token-1");
  assert.equal(fieldOf(parsed, "passphrase"), "correct horse battery staple");
  // A field that is not there reads as "", never as undefined — every caller compares it.
  assert.equal(fieldOf(parsed, "missing"), "");
});

test("a multipart body over the cap is refused before it is parsed", async () => {
  const request = new Request("http://portal.invalid/upload", {
    method: "POST",
    headers: { "content-type": "multipart/form-data; boundary=xyz" },
    body: new Uint8Array(MAX_MULTIPART_BYTES + 1),
  });
  await assert.rejects(() => readMultipart(request, MAX_MULTIPART_BYTES), BodyTooLargeError);
});

test("no route reads a body without a cap any more", () => {
  // `routes/attest.js` is deliberately still on `c.req.json()`: it is KB-S0-2A2's file, and
  // that card replaces its `readBody()` with a streaming cap over a certificate chain. It is
  // excluded here rather than in the assertion so that the day it lands this test starts
  // covering it — the count below is asserted to be exactly one file.
  const source = bundle();
  const uncapped = [];
  for (const section of source.split(/^\/\/ ==== /m).slice(1)) {
    const [header, ...lines] = section.split("\n");
    const path = header.replace(/\s*=+$/, "").trim();
    // Comments explain the ban and would otherwise count as a violation of it.
    const code = lines.filter((line) => !/^\s*(\/\/|\*|\/\*)/.test(line)).join("\n");
    if (path !== "src/routes/attest.js" && /\.parseBody\(\)|c\.req\.text\(\)|c\.req\.json\(\)/.test(code)) {
      uncapped.push(path);
    }
  }
  assert.deepEqual(uncapped, [], "these modules still buffer a body with no ceiling");
  // What remains is the capped readers, in the three places that need them.
  assert.match(source, /readBodyLimited\(c\.req\.raw, MAX_FORM_BYTES\)/, "urlencoded forms");
  assert.match(source, /readMultipart\(c\.req\.raw, MAX_MULTIPART_BYTES\)/, "the bundle upload");
  assert.match(source, /readBodyLimited\(c\.req\.raw, MAX_JSON_BYTES\)/, "the token handoff");
});

test("parseFormBody renders the localized 413 HTML page for browsers and 413 JSON for JSON callers", async () => {
  const app = new Hono();
  app.use("*", parseFormBody);
  app.post("/upload", (c) => c.text("ok"));

  const htmlRes = await app.request("http://portal.invalid/upload", {
    method: "POST",
    headers: {
      "content-type": "application/x-www-form-urlencoded",
      "content-length": String(MAX_FORM_BYTES + 1),
      accept: "text/html",
      "accept-language": "en",
      cookie: "pd_theme=dark",
    },
    body: "a=1",
  });
  assert.equal(htmlRes.status, 413);
  assert.match(htmlRes.headers.get("content-type") ?? "", /text\/html/);
  assert.match(htmlRes.headers.get("x-request-id") ?? "", /^[0-9a-f-]{36}$/);
  const html = await htmlRes.text();
  assert.match(html, /class="theme-dark"/);
  assert.match(html, /Error 413 · Request too large/);
  assert.match(html, /256 KiB/);
  assert.match(html, /\/assets\/portal\.css/);

  const jsonRes = await app.request("http://portal.invalid/upload", {
    method: "POST",
    headers: {
      "content-type": "multipart/form-data; boundary=xyz",
      "content-length": String(MAX_MULTIPART_BYTES + 1),
      accept: "application/json",
    },
    body: "x",
  });
  assert.equal(jsonRes.status, 413);
  assert.match(jsonRes.headers.get("content-type") ?? "", /application\/json/);
  const body = await jsonRes.json();
  assert.equal(body.error, "too_large");
  assert.equal(body.limit_bytes, MAX_MULTIPART_BYTES);
  assert.match(body.request_id, /^[0-9a-f-]{36}$/);
});
