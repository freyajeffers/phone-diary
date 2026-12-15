// The body cap on the Edge Functions (R5-04).

import assert from "node:assert/strict";
import test from "node:test";

import { MAX_REQUEST_BODY_BYTES, readBoundedBody } from "./request-body.js";

test("a small body is read intact", async () => {
  const req = new Request("https://example.test/fn", { method: "POST", body: '{"a":1}' });
  const read = await readBoundedBody(req);
  assert.equal(read.ok, true);
  assert.equal(read.text, '{"a":1}');
});

test("an empty body is allowed and empty", async () => {
  const req = new Request("https://example.test/fn", { method: "POST" });
  const read = await readBoundedBody(req);
  assert.deepEqual(read, { ok: true, text: "" });
});

test("a body exactly at the limit is accepted", async () => {
  const body = "x".repeat(MAX_REQUEST_BODY_BYTES);
  const req = new Request("https://example.test/fn", { method: "POST", body });
  const read = await readBoundedBody(req);
  assert.equal(read.ok, true);
  assert.equal(read.text.length, MAX_REQUEST_BODY_BYTES);
});

test("a body one byte over is refused, whether or not content-length says so", async () => {
  const body = "x".repeat(MAX_REQUEST_BODY_BYTES + 1);
  const withHeader = await readBoundedBody(
    new Request("https://example.test/fn", { method: "POST", body }),
  );
  assert.deepEqual(withHeader, { ok: false, status: 413, error: "payload_too_large" });

  const stream = new ReadableStream({
    start(controller) {
      controller.enqueue(new TextEncoder().encode(body));
      controller.close();
    },
  });
  const chunked = await readBoundedBody(
    new Request("https://example.test/fn", { method: "POST", body: stream, duplex: "half" }),
  );
  assert.deepEqual(chunked, { ok: false, status: 413, error: "payload_too_large" });
});

test("a lying content-length does not get a large chunked body through", async () => {
  const big = new Uint8Array(MAX_REQUEST_BODY_BYTES + 10);
  let pulls = 0;
  const stream = new ReadableStream({
    pull(controller) {
      pulls += 1;
      if (pulls < 4) controller.enqueue(big);
      else controller.close();
    },
  });
  const req = new Request("https://example.test/fn", { method: "POST", body: stream, duplex: "half" });
  const read = await readBoundedBody(req);
  assert.equal(read.ok, false);
  assert.equal(read.status, 413);
  assert.ok(pulls < 4, "the reader stops pulling once the cap is crossed");
});

test("a stream that errors is a 400, not an unhandled rejection", async () => {
  const stream = new ReadableStream({
    start(controller) {
      controller.error(new Error("boom"));
    },
  });
  const req = new Request("https://example.test/fn", { method: "POST", body: stream, duplex: "half" });
  const read = await readBoundedBody(req);
  assert.deepEqual(read, { ok: false, status: 400, error: "invalid_body" });
});
