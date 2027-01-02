// Direct OTLP/HTTP JSON trace export for the Hono parent portal.
//
// Verifies:
//   1. NO default endpoint: tracing is completely disabled (no-op, no network calls, no
//      startup errors) when no OTLP endpoint env var is configured.
//   2. Standard OTel env parsing & validation in portal/src/env.js (including Axiom-style
//      endpoint + headers).
//   3. Hono route SERVER spans and Supabase round-trip CLIENT child spans (PostgREST,
//      RPC, Auth, Edge Functions, Storage) share traceId and parentSpanId, and export
//      valid OTLP/HTTP JSON on batch/shutdown.
//   4. Zero-PII and bounded-cardinality guarantees: emails, JWTs, bearer tokens, cookies,
//      family/device IDs, query params, coordinates, notification/screen text, and
//      arbitrary error messages never appear in exported spans.

import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createServer } from "node:http";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { createClient } from "@supabase/supabase-js";
import { Hono } from "hono";

import { parseOtlpConfig, parseOtlpHeaders } from "../src/env.js";
import { createRequestLogging } from "../src/routes/middleware.js";
import {
  KNOWN_ROUTE_TEMPLATES,
  SPAN_KIND,
  SPAN_STATUS,
  classifySupabaseUrl,
  createTracedFetch,
  createTracer,
  routeTemplateForRequest,
  sanitizeAttributes,
} from "../src/lib/tracing.js";

const JWT =
  "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U";

function captureStdout() {
  const original = process.stdout.write;
  const lines = [];
  /** @type {any} */ (process.stdout).write = (chunk, ...rest) => {
    const text = String(chunk);
    if (text.startsWith("{")) {
      lines.push(text);
      return true;
    }
    return original.call(process.stdout, chunk, ...rest);
  };
  return {
    lines,
    restore() {
      process.stdout.write = original;
    },
  };
}

/**
 * Extracts a key -> primitive value map from OTLP KeyValue attributes.
 * @param {Array<{ key: string, value: Record<string, unknown> }>} attrs
 */
function attrMap(attrs) {
  /** @type {Record<string, unknown>} */
  const out = {};
  for (const entry of attrs ?? []) {
    if ("stringValue" in entry.value) out[entry.key] = entry.value.stringValue;
    else if ("intValue" in entry.value) out[entry.key] = Number(entry.value.intValue);
    else if ("boolValue" in entry.value) out[entry.key] = entry.value.boolValue;
  }
  return out;
}

test("parseOtlpConfig has NO default endpoint and stays disabled when unset", () => {
  const cfg = parseOtlpConfig({});
  assert.equal(cfg.enabled, false);
  assert.equal(cfg.endpoint, "");
  assert.deepEqual(cfg.headers, {});
  assert.equal(cfg.serviceName, "phone-diary-portal");
  assert.equal(cfg.timeoutMs, 10_000);
  assert.equal(cfg.error, "");
});

test("parseOtlpConfig honours OTEL_SDK_DISABLED and OTEL_TRACES_EXPORTER=none", () => {
  const base = {
    OTEL_EXPORTER_OTLP_TRACES_ENDPOINT: "https://us-east-1.aws.edge.axiom.co/v1/traces",
    OTEL_EXPORTER_OTLP_HEADERS: "Authorization=Bearer secret,X-Axiom-Dataset=freyajeffers-traces",
  };
  assert.equal(parseOtlpConfig({ ...base, OTEL_SDK_DISABLED: "true" }).enabled, false);
  assert.equal(parseOtlpConfig({ ...base, OTEL_TRACES_EXPORTER: "none" }).enabled, false);
});

test("parseOtlpConfig supports Axiom-style traces endpoint, base endpoint, headers, and service name", () => {
  const exact = parseOtlpConfig({
    OTEL_EXPORTER_OTLP_TRACES_ENDPOINT: "https://us-east-1.aws.edge.axiom.co/v1/traces",
    OTEL_EXPORTER_OTLP_HEADERS:
      "Authorization=Bearer%20xaat-test-token,X-Axiom-Dataset=freyajeffers-traces",
    OTEL_SERVICE_NAME: "phone-diary-portal-prod",
    OTEL_EXPORTER_OTLP_TIMEOUT: "4500",
  });
  assert.equal(exact.enabled, true);
  assert.equal(exact.error, "");
  assert.equal(exact.endpoint, "https://us-east-1.aws.edge.axiom.co/v1/traces");
  assert.deepEqual(exact.headers, {
    Authorization: "Bearer xaat-test-token",
    "X-Axiom-Dataset": "freyajeffers-traces",
  });
  assert.equal(exact.serviceName, "phone-diary-portal-prod");
  assert.equal(exact.timeoutMs, 4500);

  // Base endpoint appends /v1/traces automatically; trace-specific headers override base headers.
  const fromBase = parseOtlpConfig({
    OTEL_EXPORTER_OTLP_ENDPOINT: "https://us-east-1.aws.edge.axiom.co",
    OTEL_EXPORTER_OTLP_HEADERS: "Authorization=Bearer base,X-Axiom-Dataset=freyajeffers-logs",
    OTEL_EXPORTER_OTLP_TRACES_HEADERS: "x-axiom-dataset=freyajeffers-traces",
    OTEL_RESOURCE_ATTRIBUTES: "service.name=portal-from-resource",
  });
  assert.equal(fromBase.enabled, true);
  assert.equal(fromBase.endpoint, "https://us-east-1.aws.edge.axiom.co/v1/traces");
  assert.deepEqual(fromBase.headers, {
    Authorization: "Bearer base",
    "x-axiom-dataset": "freyajeffers-traces",
  });
  assert.equal(fromBase.serviceName, "portal-from-resource");

  // Traces endpoint takes precedence over base endpoint.
  const precedence = parseOtlpConfig({
    OTEL_EXPORTER_OTLP_ENDPOINT: "http://127.0.0.1:4318",
    OTEL_EXPORTER_OTLP_TRACES_ENDPOINT: "https://us-east-1.aws.edge.axiom.co/v1/traces",
  });
  assert.equal(precedence.endpoint, "https://us-east-1.aws.edge.axiom.co/v1/traces");
});

test("parseOtlpConfig rejects malformed endpoints, embedded credentials, and unsupported protocols", () => {
  const badUrl = parseOtlpConfig({ OTEL_EXPORTER_OTLP_TRACES_ENDPOINT: "not a url" });
  assert.equal(badUrl.enabled, false);
  assert.match(badUrl.error, /valid http\(s\) URL/);

  const badScheme = parseOtlpConfig({ OTEL_EXPORTER_OTLP_ENDPOINT: "ftp://collector.local" });
  assert.equal(badScheme.enabled, false);
  assert.match(badScheme.error, /http\(s\) URL/);

  const creds = parseOtlpConfig({
    OTEL_EXPORTER_OTLP_TRACES_ENDPOINT: "https://user:supersecret@collector.local/v1/traces",
  });
  assert.equal(creds.enabled, false);
  assert.match(creds.error, /without embedded credentials/);
  assert.equal(creds.error.includes("supersecret"), false);

  const grpc = parseOtlpConfig({
    OTEL_EXPORTER_OTLP_ENDPOINT: "http://127.0.0.1:4317",
    OTEL_EXPORTER_OTLP_PROTOCOL: "grpc",
  });
  assert.equal(grpc.enabled, false);
  assert.match(grpc.error, /http\/json/);
});

test("parseOtlpHeaders handles values containing '=' and drops control characters", () => {
  const headers = parseOtlpHeaders(
    "Authorization=Bearer abc==,X-Bad=line1\r\nInjected: 1,Bad Header=foo,X-Axiom-Dataset=freyajeffers-traces",
  );
  assert.deepEqual(headers, {
    Authorization: "Bearer abc==",
    "X-Axiom-Dataset": "freyajeffers-traces",
  });
});

test("disabled tracer is a complete no-op and makes zero network calls", async () => {
  let networkCalls = 0;
  const noopTracer = createTracer({
    enabled: false,
    endpoint: "",
    fetchImpl: async () => {
      networkCalls += 1;
      return new Response("ok", { status: 200 });
    },
  });
  assert.equal(noopTracer.enabled, false);

  const tracedFetch = createTracedFetch(noopTracer, async () => {
    return new Response(JSON.stringify([{ id: "f1" }]), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  });

  const capture = captureStdout();
  try {
    const app = new Hono();
    app.use("*", createRequestLogging(noopTracer));
    app.get("/f/:familyId", async (c) => {
      const res = await tracedFetch("http://127.0.0.1:54321/rest/v1/families?id=eq.abc");
      return c.text(String(res.status));
    });

    const response = await app.request("/f/family-123");
    assert.equal(response.status, 200);
    await noopTracer.flush();
    await noopTracer.shutdown();
    assert.equal(networkCalls, 0, "disabled tracer must never call fetch to export spans");
  } finally {
    capture.restore();
  }
});

test("route spans and Supabase round-trip child spans export over OTLP/HTTP JSON", async () => {
  /** @type {Array<{ url: string, headers: Record<string, string>, body: any }>} */
  const received = [];

  const collector = createServer((req, res) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => {
      received.push({
        url: req.url ?? "",
        headers: /** @type {Record<string, string>} */ ({ ...req.headers }),
        body: JSON.parse(Buffer.concat(chunks).toString("utf8")),
      });
      res.writeHead(200, { "content-type": "application/json" });
      res.end("{}");
    });
  });

  await new Promise((resolve) => collector.listen(0, "127.0.0.1", resolve));
  const address = /** @type {import("node:net").AddressInfo} */ (collector.address());
  const endpoint = `http://127.0.0.1:${address.port}/v1/traces`;

  const tracer = createTracer({
    enabled: true,
    endpoint,
    headers: {
      Authorization: "Bearer xaat-secret-token",
      "X-Axiom-Dataset": "freyajeffers-traces",
    },
    serviceName: "phone-diary-portal",
    serviceVersion: "0.84.0",
    flushIntervalMs: 60_000,
  });

  // Mock Supabase HTTP backend for PostgREST, RPC, and Auth calls.
  const supabaseFetch = createTracedFetch(tracer, async (input) => {
    const url = typeof input === "string" ? input : input instanceof URL ? input.toString() : input.url;
    if (url.includes("/rest/v1/rpc/rpc_call_log_v1")) {
      return new Response(JSON.stringify({ results: [], total: 0 }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }
    if (url.includes("/rest/v1/devices")) {
      return new Response(JSON.stringify([{ id: "dev-1", nickname: "Phone" }]), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }
    if (url.includes("/auth/v1/user")) {
      return new Response(JSON.stringify({ id: "user-1", email: "parent@example.com" }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }
    return new Response("not found", { status: 404 });
  });

  const capture = captureStdout();
  try {
    const app = new Hono();
    app.use("*", createRequestLogging(tracer));
    app.get("/f/:familyId/devices/:deviceId/diary", async (c) => {
      const client = createClient("http://127.0.0.1:54321", "anon-key", {
        global: { fetch: supabaseFetch },
        auth: { persistSession: false, autoRefreshToken: false },
      });
      await client.from("devices").select("id, nickname").eq("family_id", c.req.param("familyId"));
      await client.rpc("rpc_call_log_v1", { p_device: c.req.param("deviceId") });
      await client.auth.getUser(JWT);
      return c.html("<h1>Diary</h1>");
    });

    const response = await app.request(
      "/f/9a1c7e3d-0000-7000-8000-000000000000/devices/44ab99cd-0000-7000-8000-000000000000/diary?q=casey%40example.com&token=secret123",
      {
        headers: {
          Cookie: "pd_session_abc=sealed-secret-cookie",
          Authorization: `Bearer ${JWT}`,
        },
      },
    );
    assert.equal(response.status, 200);

    await tracer.shutdown();

    assert.equal(received.length, 1);
    assert.equal(received[0].url, "/v1/traces");
    assert.equal(received[0].headers["content-type"], "application/json");
    assert.equal(received[0].headers["authorization"], "Bearer xaat-secret-token");
    assert.equal(received[0].headers["x-axiom-dataset"], "freyajeffers-traces");

    const payload = received[0].body;
    const resourceAttrs = attrMap(payload.resourceSpans[0].resource.attributes);
    assert.equal(resourceAttrs["service.name"], "phone-diary-portal");
    assert.equal(resourceAttrs["service.version"], "0.84.0");

    const spans = payload.resourceSpans[0].scopeSpans[0].spans;
    assert.equal(spans.length, 4, "expected 1 SERVER route span + 3 Supabase CLIENT child spans");

    const serverSpan = spans.find((s) => s.kind === SPAN_KIND.SERVER);
    assert.ok(serverSpan, "missing SERVER span");
    assert.equal(serverSpan.name, "GET /f/:familyId/devices/:deviceId/diary");
    assert.equal(serverSpan.parentSpanId, undefined);
    assert.match(serverSpan.traceId, /^[0-9a-f]{32}$/);
    assert.match(serverSpan.spanId, /^[0-9a-f]{16}$/);
    assert.ok(BigInt(serverSpan.endTimeUnixNano) >= BigInt(serverSpan.startTimeUnixNano));

    const serverAttrs = attrMap(serverSpan.attributes);
    assert.equal(serverAttrs["http.request.method"], "GET");
    assert.equal(serverAttrs["http.route"], "/f/:familyId/devices/:deviceId/diary");
    assert.equal(serverAttrs["portal.route_class"], "device-diary");
    assert.equal(serverAttrs["http.response.status_code"], 200);
    assert.equal(serverAttrs["http.response.status_class"], "2xx");
    assert.equal(serverAttrs["portal.principal"], "anonymous");

    const childSpans = spans.filter((s) => s.kind === SPAN_KIND.CLIENT);
    assert.equal(childSpans.length, 3);
    for (const child of childSpans) {
      assert.equal(child.traceId, serverSpan.traceId, "child span must share traceId");
      assert.equal(child.parentSpanId, serverSpan.spanId, "child span must parent to route span");
      assert.ok(BigInt(child.endTimeUnixNano) >= BigInt(child.startTimeUnixNano));
    }

    const byName = new Map(childSpans.map((s) => [s.name, attrMap(s.attributes)]));
    assert.deepEqual(byName.get("supabase.rest devices"), {
      "http.request.method": "GET",
      "supabase.component": "rest",
      "supabase.operation": "devices",
      "http.response.status_code": 200,
      "http.response.status_class": "2xx",
    });
    assert.deepEqual(byName.get("supabase.rpc rpc_call_log_v1"), {
      "http.request.method": "POST",
      "supabase.component": "rpc",
      "supabase.operation": "rpc_call_log_v1",
      "http.response.status_code": 200,
      "http.response.status_class": "2xx",
    });
    assert.deepEqual(byName.get("supabase.auth user"), {
      "http.request.method": "GET",
      "supabase.component": "auth",
      "supabase.operation": "user",
      "http.response.status_code": 200,
      "http.response.status_class": "2xx",
    });

    // Zero-PII check across the entire serialised OTLP payload.
    const serialized = JSON.stringify(payload);
    for (const forbidden of [
      "9a1c7e3d-0000-7000-8000-000000000000",
      "44ab99cd-0000-7000-8000-000000000000",
      "casey@example.com",
      "casey%40example.com",
      "parent@example.com",
      "secret123",
      "sealed-secret-cookie",
      JWT,
      "xaat-secret-token",
      "anon-key",
    ]) {
      assert.equal(serialized.includes(forbidden), false, `PII/secret leaked in OTLP span: ${forbidden}`);
    }
  } finally {
    capture.restore();
    collector.close();
  }
});

test("zero-PII and bounded-cardinality invariants hold under hostile inputs and errors", async () => {
  const exportedBatches = [];
  const tracer = createTracer({
    enabled: true,
    endpoint: "http://127.0.0.1:4318/v1/traces",
    maxBatchSize: 1000,
    maxQueueSize: 1000,
    flushIntervalMs: 60_000,
    fetchImpl: async (_url, init) => {
      exportedBatches.push(JSON.parse(String(init?.body ?? "{}")));
      return new Response("{}", { status: 200 });
    },
  });

  const secrets = [
    "jane.doe@example.com",
    JWT,
    "39.5296329,-119.8138027",
    "Casey: meet at the library at 9pm",
    "wifi-password-hunter2",
    "9a1c7e3d-1111-7000-8000-000000000001",
    "super-secret-bearer-token-987654321",
  ];

  // Hostile attribute injection is structurally dropped or coerced.
  const sanitized = sanitizeAttributes({
    "http.request.method": `GET ${secrets[0]}`,
    "http.route": `/f/${secrets[5]}/devices/${secrets[0]}?email=${secrets[0]}`,
    "portal.route_class": `/f/${secrets[5]}/unknown`,
    "http.response.status_code": 200,
    "http.response.status_class": "2xx",
    "portal.principal": secrets[0],
    "supabase.component": secrets[3],
    "supabase.operation": `rpc_${secrets[0]}`,
    "error.type": `Error: ${secrets[3]}`,
    // Non-allowlisted attributes must be dropped completely:
    "url.full": `https://portal.example.com/f/${secrets[5]}?token=${secrets[6]}`,
    "http.request.header.authorization": `Bearer ${secrets[1]}`,
    "http.request.header.cookie": `pd_session=${secrets[6]}`,
    "db.statement": `SELECT * FROM diary WHERE text = '${secrets[3]}'`,
    "enduser.id": secrets[5],
    "user.email": secrets[0],
    "exception.message": secrets[4],
  });
  const sanitizedJson = JSON.stringify(sanitized);
  for (const secret of secrets) {
    assert.equal(sanitizedJson.includes(secret), false, `attribute leaked secret: ${secret}`);
  }

  // Classify hostile Supabase URLs (dynamic auth paths, storage object keys, query params).
  assert.deepEqual(
    classifySupabaseUrl(
      `https://proj.supabase.co/storage/v1/object/sign/snapshots/family-${secrets[5]}/casey.png?token=${secrets[1]}`,
    ),
    { component: "storage", operation: "sign", spanName: "supabase.storage sign" },
  );
  assert.deepEqual(
    classifySupabaseUrl(
      `https://proj.supabase.co/auth/v1/factors/${secrets[5]}?email=${secrets[0]}`,
    ),
    { component: "auth", operation: "other", spanName: "supabase.auth other" },
  );
  assert.deepEqual(
    classifySupabaseUrl(
      `https://proj.supabase.co/rest/v1/families?id=eq.${secrets[5]}&email=eq.${secrets[0]}`,
    ),
    { component: "rest", operation: "families", spanName: "supabase.rest families" },
  );
  assert.deepEqual(
    classifySupabaseUrl(`https://proj.supabase.co/functions/v1/sign-policy?secret=${secrets[4]}`),
    { component: "functions", operation: "sign-policy", spanName: "supabase.functions sign-policy" },
  );

  // 200 random unmatched URLs + an uncaught error with PII in error.message stay bounded.
  const capture = captureStdout();
  try {
    const app = new Hono();
    app.use("*", createRequestLogging(tracer));
    app.get("/boom", () => {
      throw new TypeError(`parent ${secrets[0]} token ${secrets[1]} msg ${secrets[3]}`);
    });

    for (let i = 0; i < 200; i += 1) {
      await app.request(`/random-${i}/family-${secrets[5]}/user-${i}?email=${secrets[0]}`);
    }
    const boomRes = await app.request("/boom");
    assert.equal(boomRes.status, 500);
  } finally {
    capture.restore();
  }

  await tracer.shutdown();

  const allSpans = exportedBatches.flatMap((b) => b.resourceSpans[0].scopeSpans[0].spans);
  assert.equal(allSpans.length, 201);

  const uniqueRoutes = new Set(allSpans.map((s) => attrMap(s.attributes)["http.route"]));
  assert.deepEqual([...uniqueRoutes], ["other"], "unmatched routes must collapse to 'other'");

  const serializedAll = JSON.stringify(exportedBatches);
  for (const secret of secrets) {
    assert.equal(serializedAll.includes(secret), false, `exported spans leaked secret: ${secret}`);
  }
});

test("routeTemplateForRequest normalises assets and known templates without leaking IDs", () => {
  assert.equal(routeTemplateForRequest("/assets/portal.css", "/assets/portal.css"), "/assets/*");
  assert.equal(
    routeTemplateForRequest("/f/*", "/f/9a1c7e3d/devices/44ab/diary"),
    "/f/:familyId/devices/:deviceId/diary",
  );
  assert.equal(
    routeTemplateForRequest("/f/*", "/f/9a1c7e3d/devices/provision-qr"),
    "/f/:familyId/devices/provision-qr",
  );
  assert.equal(routeTemplateForRequest("*", "/f/jane@example.com/devices/123"), "other");
  assert.ok(KNOWN_ROUTE_TEMPLATES.length < 120, "route template list must remain bounded");
});

test("OTLP export failures are swallowed and never break portal requests", async () => {
  const failingTracer = createTracer({
    enabled: true,
    endpoint: "http://127.0.0.1:1/v1/traces",
    flushIntervalMs: 60_000,
    fetchImpl: async () => {
      throw new Error("ECONNREFUSED");
    },
  });

  const capture = captureStdout();
  try {
    const app = new Hono();
    app.use("*", createRequestLogging(failingTracer));
    app.get("/health", (c) => c.json({ status: "ok" }));

    const res = await app.request("/health");
    assert.equal(res.status, 200);
    await assert.doesNotReject(() => failingTracer.shutdown());
  } finally {
    capture.restore();
  }
});

test("portal server exports route + Supabase spans and flushes on SIGTERM", async () => {
  const received = [];
  const collector = createServer((req, res) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => {
      received.push({
        url: req.url ?? "",
        headers: { ...req.headers },
        body: JSON.parse(Buffer.concat(chunks).toString("utf8")),
      });
      res.writeHead(200, { "content-type": "application/json" });
      res.end("{}");
    });
  });

  const fakeSupabase = createServer((req, res) => {
    if (req.url === "/auth/v1/health") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ status: "ok" }));
      return;
    }
    res.writeHead(404);
    res.end();
  });

  await Promise.all([
    new Promise((resolve) => collector.listen(0, "127.0.0.1", resolve)),
    new Promise((resolve) => fakeSupabase.listen(0, "127.0.0.1", resolve)),
  ]);
  const collectorPort = /** @type {import("node:net").AddressInfo} */ (collector.address()).port;
  const supabasePort = /** @type {import("node:net").AddressInfo} */ (fakeSupabase.address()).port;

  // Pick a free ephemeral port for the portal server.
  const probe = createServer();
  await new Promise((resolve) => probe.listen(0, "127.0.0.1", resolve));
  const portalPort = /** @type {import("node:net").AddressInfo} */ (probe.address()).port;
  await new Promise((resolve) => probe.close(resolve));

  const portalDir = fileURLToPath(new URL("..", import.meta.url));
  const child = spawn(process.execPath, ["src/index.js"], {
    cwd: portalDir,
    env: {
      PATH: process.env.PATH,
      PORT: String(portalPort),
      PORTAL_HOSTNAME: "127.0.0.1",
      SUPABASE_URL: `http://127.0.0.1:${supabasePort}`,
      SUPABASE_ANON_KEY: "test-anon-key",
      OTEL_EXPORTER_OTLP_TRACES_ENDPOINT: `http://127.0.0.1:${collectorPort}/v1/traces`,
      OTEL_EXPORTER_OTLP_HEADERS:
        "Authorization=Bearer%20test-axiom-key,X-Axiom-Dataset=freyajeffers-traces",
      OTEL_SERVICE_NAME: "phone-diary-portal-e2e",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });

  try {
    await new Promise((resolve, reject) => {
      const timeout = setTimeout(() => reject(new Error("portal failed to start in time")), 8000);
      let stdout = "";
      let stderr = "";
      child.stdout.on("data", (chunk) => {
        stdout += String(chunk);
        if (stdout.includes("phone-diary portal listening")) {
          clearTimeout(timeout);
          resolve(undefined);
        }
      });
      child.stderr.on("data", (chunk) => {
        stderr += String(chunk);
      });
      child.once("exit", (code) => {
        clearTimeout(timeout);
        reject(new Error(`portal exited early (${code}): ${stderr}`));
      });
    });

    const healthRes = await fetch(`http://127.0.0.1:${portalPort}/health`);
    assert.equal(healthRes.status, 200);

    const exitCode = await new Promise((resolve, reject) => {
      const timeout = setTimeout(() => reject(new Error("portal did not exit on SIGTERM")), 5000);
      child.once("exit", (code) => {
        clearTimeout(timeout);
        resolve(code);
      });
      child.kill("SIGTERM");
    });
    assert.equal(exitCode, 0);

    assert.equal(received.length, 1, "expected flushed OTLP batch on SIGTERM");
    assert.equal(received[0].headers["authorization"], "Bearer test-axiom-key");
    assert.equal(received[0].headers["x-axiom-dataset"], "freyajeffers-traces");

    const spans = received[0].body.resourceSpans[0].scopeSpans[0].spans;
    const routeSpan = spans.find((s) => s.kind === SPAN_KIND.SERVER && s.name === "GET /health");
    const authSpan = spans.find(
      (s) => s.kind === SPAN_KIND.CLIENT && s.name === "supabase.auth health",
    );
    assert.ok(routeSpan, "expected GET /health SERVER span");
    assert.ok(authSpan, "expected supabase.auth health CLIENT child span");
    assert.equal(authSpan.traceId, routeSpan.traceId);
    assert.equal(authSpan.parentSpanId, routeSpan.spanId);
  } finally {
    if (!child.killed) child.kill("SIGKILL");
    collector.close();
    fakeSupabase.close();
  }
});
