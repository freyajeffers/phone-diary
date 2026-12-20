// The loopback endpoints as routes, not just as a helper (W09-04 acceptance gate).
//
// `healthDetailAllowed` is tested directly next door; this mounts the real handlers in a
// Hono app and asks HTTP what an operator gets. The gate the plan names — "404 when proxy
// headers are present" — is only true if the *route* refuses, and the only place to prove
// that is the route.

import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { Hono } from "hono";

import { config } from "../src/env.js";
import { getHealthDetail, getMetrics } from "../src/routes/public.js";

function app() {
  const instance = new Hono();
  instance.get("/health/detail", getHealthDetail);
  instance.get("/metrics", getMetrics);
  return instance;
}

test("a proxied request gets 404 from both endpoints, whatever the proxy calls itself", async () => {
  const routes = app();
  const headers = [
    { "cf-connecting-ip": "203.0.113.4" },
    { "x-forwarded-for": "203.0.113.4" },
    { "x-real-ip": "203.0.113.4" },
    { forwarded: "for=203.0.113.4" },
  ];
  for (const header of headers) {
    for (const path of ["/health/detail", "/metrics"]) {
      const response = await routes.request(path, { headers: header });
      assert.equal(response.status, 404, `${path} answered ${response.status} for ${Object.keys(header)}`);
      assert.deepEqual(await response.json(), { error: "not_found" });
    }
  }
});

test("without a loopback peer or the token, both endpoints deny by default", async () => {
  const routes = app();
  // `app.request` has no socket, so remoteIp is null — the same shape as a proxied
  // request whose headers were stripped.
  const detail = await routes.request("/health/detail");
  assert.equal(detail.status, 404);
  const metricsResponse = await routes.request("/metrics");
  assert.equal(metricsResponse.status, 404);
});

test("loopback peers can read detail and non-loopback peers never reach the upstream probe", async () => {
  const routes = app();
  const previousFetch = globalThis.fetch;
  let probes = 0;
  globalThis.fetch = async () => {
    probes += 1;
    return new Response(null, { status: 200 });
  };
  try {
    for (const remoteAddress of ["127.0.0.1", "::1"]) {
      const response = await routes.fetch(
        new Request("http://portal.test/health/detail"),
        { incoming: { socket: { remoteAddress } } },
      );
      assert.equal(response.status, 200, remoteAddress);
      assert.equal((await response.json()).status, "ok");
    }
    const refused = await routes.fetch(
      new Request("http://portal.test/health/detail"),
      { incoming: { socket: { remoteAddress: "203.0.113.4" } } },
    );
    assert.equal(refused.status, 404);
    assert.equal(probes, 2, "only loopback requests may trigger the upstream probe");
  } finally {
    globalThis.fetch = previousFetch;
  }
});


test("a non-loopback token cannot bypass the loopback-only metrics guard", async () => {
  const dir = mkdtempSync(join(tmpdir(), "pd-metrics-"));
  const opsPath = join(dir, "ops-status.json");
  const backupPath = join(dir, "backup-status.json");
  writeFileSync(
    opsPath,
    JSON.stringify({
      checked_at: new Date().toISOString(),
      database: { bytes: 400_000_000, budget_bytes: 524_288_000, percent: 76.3, band: "warn" },
      shedding: false,
      jobs: { late: 0 },
      ingest: null,
      sync: null,
    }),
  );
  writeFileSync(
    backupPath,
    JSON.stringify({
      status: "ok",
      started_at: "2026-12-09T02:00:00Z",
      finished_at: new Date().toISOString(),
      exit_code: 0,
      bytes: 1234567,
      sha256: "a".repeat(64),
      artifact: "pd-test.dump.age",
    }),
  );

  const previousOps = config.opsStatusPath;
  const previousBackup = config.backupStatusPath;
  process.env.PORTAL_HEALTH_TOKEN = "scrape-token";
  config.opsStatusPath = opsPath;
  config.backupStatusPath = backupPath;

  try {
    const routes = app();
    const response = await routes.request("/metrics", {
      headers: { Authorization: "Bearer scrape-token" },
    });
    assert.equal(response.status, 404);
  } finally {
    delete process.env.PORTAL_HEALTH_TOKEN;
    config.opsStatusPath = previousOps;
    config.backupStatusPath = previousBackup;
  }
});
