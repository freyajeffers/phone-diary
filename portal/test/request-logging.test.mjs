// The request pipeline's observable contract (W09-04): one NDJSON line per request, a
// UUIDv7 request id in the response and in the log, a route *class* rather than the raw
// path, and the same id available to backend calls through AsyncLocalStorage.

import assert from "node:assert/strict";
import test from "node:test";

import { Hono } from "hono";

import { requestLogging } from "../src/routes/middleware.js";
import { currentRequestId } from "../src/lib/request-context.js";

function captureStdout() {
  const original = process.stdout.write;
  const lines = [];
  /** @type {any} */ (process.stdout).write = (chunk) => {
    lines.push(String(chunk));
    return true;
  };
  return {
    lines,
    restore() {
      process.stdout.write = original;
    },
  };
}

test("a request produces one line with a v7 id, a route class and no raw path", async () => {
  const capture = captureStdout();
  try {
    const app = new Hono();
    let insideRequest = "";
    app.use("*", requestLogging);
    app.get("/f/:familyId/devices/:deviceId/diary", (c) => {
      insideRequest = currentRequestId();
      return c.text("diary");
    });

    const response = await app.request("/f/9a1c7e3d-0000-7000-8000-000000000000/devices/44ab/diary");
    assert.equal(response.status, 200);
    const header = response.headers.get("x-request-id");
    assert.match(
      String(header),
      /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/,
    );
    assert.equal(insideRequest, header, "the handler must see the same id the client does");

    const lines = capture.lines.join("").trim().split("\n");
    assert.equal(lines.length, 1);
    const line = JSON.parse(lines[0]);
    assert.equal(line.event, "request");
    assert.equal(line.request_id, header);
    assert.equal(line.route, "device-diary");
    assert.equal(line.status, 200);
    assert.equal(line.status_class, "2xx");
    assert.equal(line.principal, "anonymous");
    assert.equal(typeof line.duration_ms, "number");
    assert.equal(lines[0].includes("9a1c7e3d"), false, "a family id reached the log");
    assert.equal(lines[0].includes("44ab"), false, "a device id reached the log");
  } finally {
    capture.restore();
  }
});

test("an error response is still logged once, without the message, and reaches the client", async () => {
  const capture = captureStdout();
  try {
    const app = new Hono();
    app.use("*", requestLogging);
    app.get("/boom", () => {
      throw new Error("parent jane.doe@example.com at 39.5296329");
    });
    app.onError((_error, c) => c.text("error", 500));

    const response = await app.request("/boom");
    assert.equal(response.status, 500);

    // Hono's error boundary answers before the middleware resumes, so the line is the
    // ordinary request line carrying status 500 — not a second line with a message.
    const lines = capture.lines.join("").trim().split("\n");
    assert.equal(lines.length, 1);
    assert.equal(lines[0].includes("jane.doe@example.com"), false);
    assert.equal(lines[0].includes("39.5296329"), false);
    const line = JSON.parse(lines[0]);
    assert.equal(line.event, "request");
    assert.equal(line.status, 500);
    assert.equal(line.route, "other");
  } finally {
    capture.restore();
  }
});

test("a request that carries the session cookie is logged as a session, not as anonymous", async () => {
  // Found by running it: /account is not under /f/*, so no route-level session object is
  // ever set, and the first version of this middleware logged every signed-in page as
  // "anonymous" — the one distinction the field exists to make.
  const capture = captureStdout();
  try {
    const { config } = await import("../src/env.js");
    const app = new Hono();
    app.use("*", requestLogging);
    app.get("/account", (c) => c.text("account"));

    await app.request("/account", { headers: { Cookie: `${config.cookieName}=abc` } });
    const line = JSON.parse(capture.lines.join("").trim().split("\n")[0]);
    assert.equal(line.principal, "session");
    assert.equal(line.route, "account");
  } finally {
    capture.restore();
  }
});
