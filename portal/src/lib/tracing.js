// @ts-check
// Direct OTLP/HTTP JSON trace export with structural zero-PII and bounded-cardinality
// guarantees (mirrors portal/src/lib/logging.js and portal/src/lib/metrics.js).
//
// Design invariants:
//   1. NO default endpoint: when `endpoint` is empty or `enabled` is false, tracing is a
//      complete no-op (no timers, no buffers, no network calls).
//   2. Structural zero-PII: only allow-listed span attributes with closed/bounded coercions
//      are ever serialised. Emails, tokens, cookies, Authorization headers, user/family/
//      device IDs, query parameters, request/response bodies, and free-text error messages
//      cannot be emitted even if a caller passes them.
//   3. Bounded cardinality: route span names and `http.route` come from a closed table of
//      route templates (falling back to `"other"`), and Supabase operations come from
//      validated low-cardinality identifiers (never raw URLs, query strings, or paths).
//   4. Resilience: export failures are caught and never fail a portal request or leak
//      configured OTLP auth headers.

import { AsyncLocalStorage } from "node:async_hooks";
import { randomBytes } from "node:crypto";

import { config } from "../env.js";
import { routeClassForRequest } from "./metrics.js";

/** OpenTelemetry OTLP SpanKind enum values. */
export const SPAN_KIND = Object.freeze({
  INTERNAL: 1,
  SERVER: 2,
  CLIENT: 3,
});

/** OpenTelemetry OTLP StatusCode enum values. */
export const SPAN_STATUS = Object.freeze({
  UNSET: 0,
  OK: 1,
  ERROR: 2,
});

/** Closed set of HTTP methods, matching logging.js. */
const METHODS = new Set(["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"]);

/** Closed set of principals, matching logging.js. */
const PRINCIPALS = new Set(["session", "anonymous"]);

/** Closed set of Supabase components. */
const SUPABASE_COMPONENTS = new Set(["rest", "rpc", "auth", "functions", "storage", "other"]);

/** Closed allow-list of GoTrue /auth/v1 operations so dynamic sub-paths never leak IDs. */
const AUTH_OPERATIONS = new Set([
  "health",
  "token",
  "user",
  "otp",
  "verify",
  "logout",
  "authorize",
  "signup",
  "recover",
  "magiclink",
  "factors",
  "passkeys/registration/options",
  "passkeys/registration/verify",
]);

/**
 * Closed list of registered Hono route templates from portal/src/index.js.
 * Static routes appear before parameterised siblings so fallback path matching
 * resolves `/f/:familyId/devices/provision-qr` before `/f/:familyId/devices/:deviceId`.
 */
export const KNOWN_ROUTE_TEMPLATES = Object.freeze([
  "/health",
  "/health/detail",
  "/metrics",
  "/favicon.svg",
  "/manifest.webmanifest",
  "/verify.html",
  "/attest/challenge",
  "/attest",
  "/theme",
  "/language",
  "/demo",
  "/docs",
  "/docs/getting-started",
  "/docs/provisioning",
  "/docs/privacy",
  "/docs/changelogs",
  "/changelogs",
  "/deletion-receipt/:code",
  "/start",
  "/start/family",
  "/start/join",
  "/join/:token",
  "/sign-in",
  "/sign-out",
  "/auth/magic-link",
  "/auth/google",
  "/auth/callback",
  "/auth/session",
  "/account",
  "/account/passkeys",
  "/account/passkeys/registration",
  "/account/passkeys/registration/verify",
  "/account/passkeys/step-up",
  "/account/sessions",
  "/account/sessions/end-all",
  "/account/sessions/end-others",
  "/account/sessions/:id/end",
  "/",
  "/f/:familyId",
  "/f/:familyId/autonomy",
  "/f/:familyId/pause",
  "/f/:familyId/pause/end",
  "/f/:familyId/household",
  "/f/:familyId/household/children",
  "/f/:familyId/household/children/:profileId",
  "/f/:familyId/household/children/:profileId/devices",
  "/f/:familyId/household/members/:userId/role",
  "/f/:familyId/household/members/:userId/remove",
  "/f/:familyId/audit",
  "/f/:familyId/audit/verify-bundle",
  "/f/:familyId/custody/keys",
  "/f/:familyId/custody/keys/challenge",
  "/f/:familyId/custody/keys/:keyId/retire",
  "/f/:familyId/custody/cosign",
  "/f/:familyId/home",
  "/f/:familyId/home/clear",
  "/f/:familyId/delete",
  "/f/:familyId/delete/cancel",
  "/f/:familyId/delete/approve",
  "/f/:familyId/invite",
  "/f/:familyId/pairing-code",
  "/f/:familyId/requests",
  "/f/:familyId/reports",
  "/f/:familyId/alerts/:alertId/ack",
  "/f/:familyId/time-requests/:requestId",
  "/f/:familyId/devices/provision-qr",
  "/f/:familyId/devices/provision-qr/revoke",
  "/f/:familyId/devices/:deviceId",
  "/f/:familyId/devices/:deviceId/managed",
  "/f/:familyId/devices/:deviceId/live",
  "/f/:familyId/devices/:deviceId/owner",
  "/f/:familyId/devices/:deviceId/diary",
  "/f/:familyId/devices/:deviceId/diary/:eventId/snapshot",
  "/f/:familyId/devices/:deviceId/diary/:eventId/snapshot/image",
  "/f/:familyId/devices/:deviceId/calls",
  "/f/:familyId/devices/:deviceId/files",
  "/f/:familyId/devices/:deviceId/sms",
  "/f/:familyId/devices/:deviceId/stats",
  "/f/:familyId/devices/:deviceId/export",
  "/f/:familyId/devices/:deviceId/policy",
  "/f/:familyId/devices/:deviceId/policy/advanced",
  "/f/:familyId/devices/:deviceId/policy/preset",
  "/f/:familyId/devices/:deviceId/updates",
  "/f/:familyId/devices/:deviceId/calendar",
  "/f/:familyId/devices/:deviceId/capture",
  "/f/:familyId/devices/:deviceId/capture/apply",
  "/f/:familyId/devices/:deviceId/remove",
  "/f/:familyId/devices/:deviceId/delete-child-entity",
  "/f/:familyId/devices/:deviceId/merge-child-entity",
  "/f/:familyId/devices/:deviceId/restore-code",
  "/f/:familyId/devices/:deviceId/recovery-code",
  "/f/:familyId/devices/:deviceId/recovery-code/revoke",
  "/f/:familyId/devices/:deviceId/breakglass",
  "/f/:familyId/devices/:deviceId/sync",
  "/f/:familyId/devices/:deviceId/commands",
  "/f/:familyId/devices/:deviceId/sneakernet/policy",
  "/f/:familyId/devices/:deviceId/sneakernet/events",
  "/f/:familyId/devices/:deviceId/media",
  "/f/:familyId/devices/:deviceId/media/:artifactId/playback",
  "/f/:familyId/devices/:deviceId/trust-level",
  "/f/:familyId/devices/:deviceId/graduation",
]);

const KNOWN_ROUTE_SET = new Set(KNOWN_ROUTE_TEMPLATES);

const ROUTE_MATCHERS = KNOWN_ROUTE_TEMPLATES.map((template) => ({
  template,
  pattern: new RegExp(`^${template.replace(/:[^/]+/g, "[^/]+")}$`),
}));

/**
 * Resolves a request to a low-cardinality route template from the closed allow-list.
 * Raw dynamic IDs, query strings, emails, and unknown paths never survive: they map
 * to `"/assets/*"` (for static assets) or `"other"`.
 *
 * @param {string | undefined | null} template Hono's `c.req.routePath`
 * @param {string | undefined | null} [concretePath] Hono's `c.req.path`
 * @returns {string}
 */
export function routeTemplateForRequest(template, concretePath = "") {
  const rawTemplate = String(template ?? "");
  if (rawTemplate.startsWith("/assets/")) return "/assets/*";
  if (KNOWN_ROUTE_SET.has(rawTemplate)) return rawTemplate;

  const rawPath = String(concretePath ?? "").split("?")[0];
  if (rawPath.startsWith("/assets/")) return "/assets/*";
  if (KNOWN_ROUTE_SET.has(rawPath)) return rawPath;
  if (!rawPath || /[.@]/.test(rawPath)) return "other";
  for (const matcher of ROUTE_MATCHERS) {
    if (matcher.pattern.test(rawPath)) return matcher.template;
  }
  return "other";
}

/**
 * Normalises an HTTP method to the closed set.
 * @param {unknown} method
 * @returns {string}
 */
function normaliseMethod(method) {
  const upper = String(method ?? "GET").toUpperCase();
  return METHODS.has(upper) ? upper : "OTHER";
}

/**
 * Normalises an error class name to a short safe identifier (never error.message).
 * @param {unknown} value
 * @returns {string}
 */
function normaliseErrorType(value) {
  const raw =
    value instanceof Error ? value.name : typeof value === "string" ? value : "Error";
  return /^[A-Za-z][A-Za-z0-9_.-]{0,63}$/.test(raw) ? raw : "Error";
}

/**
 * Classifies an outgoing Supabase HTTP URL into a bounded component and operation name.
 * Strips origin, query parameters, fragments, and dynamic path segments so no IDs,
 * tokens, emails, or storage object keys can ever enter a span name or attribute.
 *
 * @param {string | URL | Request} input
 * @returns {{ component: string, operation: string, spanName: string }}
 */
export function classifySupabaseUrl(input) {
  let pathname = "";
  try {
    const rawUrl =
      typeof input === "string"
        ? input
        : input instanceof URL
          ? input.toString()
          : typeof input === "object" && input !== null && "url" in input
            ? String(input.url)
            : "";
    pathname = new URL(rawUrl, "http://localhost").pathname;
  } catch {
    return { component: "other", operation: "other", spanName: "supabase.other" };
  }

  // PostgREST RPC: /rest/v1/rpc/<fn_name>
  const rpcMatch = /^\/rest\/v1\/rpc\/([^/]+)\/?$/.exec(pathname);
  if (rpcMatch) {
    const fn = rpcMatch[1];
    const op = /^[a-z][a-z0-9_]{0,63}$/.test(fn) ? fn : "other";
    return { component: "rpc", operation: op, spanName: `supabase.rpc ${op}` };
  }

  // PostgREST table/view: /rest/v1/<table>
  const restMatch = /^\/rest\/v1\/([^/]+)\/?$/.exec(pathname);
  if (restMatch) {
    const table = restMatch[1];
    const op = /^[a-z][a-z0-9_]{0,63}$/.test(table) ? table : "other";
    return { component: "rest", operation: op, spanName: `supabase.rest ${op}` };
  }

  // Supabase Auth (GoTrue): /auth/v1/<subpath>
  const authMatch = /^\/auth\/v1\/(.+?)\/?$/.exec(pathname);
  if (authMatch) {
    const subpath = authMatch[1];
    const op = AUTH_OPERATIONS.has(subpath) ? subpath : "other";
    return { component: "auth", operation: op, spanName: `supabase.auth ${op}` };
  }

  // Supabase Edge Functions: /functions/v1/<fn_name>
  const fnMatch = /^\/functions\/v1\/([^/]+)\/?$/.exec(pathname);
  if (fnMatch) {
    const fn = fnMatch[1];
    const op = /^[a-z][a-z0-9_-]{0,63}$/.test(fn) ? fn : "other";
    return { component: "functions", operation: op, spanName: `supabase.functions ${op}` };
  }

  // Supabase Storage: /storage/v1/... (never include bucket or object paths)
  if (/^\/storage\/v1(\/|$)/.test(pathname)) {
    const op = pathname.includes("/object/sign/") ? "sign" : "object";
    return { component: "storage", operation: op, spanName: `supabase.storage ${op}` };
  }

  return { component: "other", operation: "other", spanName: "supabase.other" };
}

/**
 * Closed allow-list of span attributes and their coercions.
 * Anything not in this map is dropped silently — structural zero-PII enforcement.
 */
const ALLOWED_ATTRIBUTES = new Map([
  ["http.request.method", "method"],
  ["http.route", "route_template"],
  ["portal.route_class", "route_class"],
  ["http.response.status_code", "status_code"],
  ["http.response.status_class", "status_class"],
  ["portal.principal", "principal"],
  ["supabase.component", "supabase_component"],
  ["supabase.operation", "supabase_operation"],
  ["error.type", "error_type"],
]);

/**
 * Coerces a raw attribute map through the closed allow-list into OTLP KeyValue entries.
 *
 * @param {Record<string, unknown>} raw
 * @returns {Array<{ key: string, value: { stringValue?: string, intValue?: string } }>}
 */
export function sanitizeAttributes(raw) {
  /** @type {Array<{ key: string, value: { stringValue?: string, intValue?: string } }>} */
  const out = [];
  if (!raw || typeof raw !== "object") return out;

  for (const [key, kind] of ALLOWED_ATTRIBUTES) {
    if (!Object.hasOwn(raw, key)) continue;
    const val = raw[key];
    if (val === undefined || val === null) continue;

    switch (kind) {
      case "method":
        out.push({ key, value: { stringValue: normaliseMethod(val) } });
        break;
      case "route_template": {
        const text = routeTemplateForRequest(String(val));
        out.push({ key, value: { stringValue: text } });
        break;
      }
      case "route_class": {
        const text = routeClassForRequest(String(val), String(val));
        out.push({ key, value: { stringValue: text } });
        break;
      }
      case "status_code": {
        const n = Number(val);
        if (Number.isFinite(n)) {
          const code = Math.round(n);
          if (code >= 100 && code <= 599) {
            out.push({ key, value: { intValue: String(code) } });
          }
        }
        break;
      }
      case "status_class": {
        const text = String(val);
        if (/^[1-5]xx$/.test(text)) {
          out.push({ key, value: { stringValue: text } });
        }
        break;
      }
      case "principal": {
        const text = String(val);
        out.push({
          key,
          value: { stringValue: PRINCIPALS.has(text) ? text : "anonymous" },
        });
        break;
      }
      case "supabase_component": {
        const text = String(val);
        out.push({
          key,
          value: { stringValue: SUPABASE_COMPONENTS.has(text) ? text : "other" },
        });
        break;
      }
      case "supabase_operation": {
        const text = String(val);
        const safe =
          AUTH_OPERATIONS.has(text) || /^[a-z][a-z0-9_-]{0,63}$/.test(text) ? text : "other";
        out.push({ key, value: { stringValue: safe } });
        break;
      }
      case "error_type":
        out.push({ key, value: { stringValue: normaliseErrorType(val) } });
        break;
      default:
        break;
    }
  }
  return out;
}

/**
 * Serialises a batch of finished spans into an OTLP/HTTP JSON `ExportTraceServiceRequest`.
 *
 * @param {object[]} spans
 * @param {{ serviceName: string, serviceVersion?: string }} resource
 */
export function buildOtlpPayload(spans, { serviceName, serviceVersion = config.version }) {
  const safeService = /^[A-Za-z0-9._-]{1,64}$/.test(String(serviceName ?? ""))
    ? String(serviceName)
    : "phone-diary-portal";
  const safeVersion = /^[A-Za-z0-9._+-]{1,32}$/.test(String(serviceVersion ?? ""))
    ? String(serviceVersion)
    : "0.0.0";

  return {
    resourceSpans: [
      {
        resource: {
          attributes: [
            { key: "service.name", value: { stringValue: safeService } },
            { key: "service.version", value: { stringValue: safeVersion } },
          ],
        },
        scopeSpans: [
          {
            scope: {
              name: "phone-diary-portal",
              version: safeVersion,
            },
            spans,
          },
        ],
      },
    ],
  };
}

/**
 * Anchors wall-clock nanoseconds against monotonic hrtime so span durations are
 * sub-millisecond accurate and never negative across clock adjustments.
 */
const EPOCH_BASE_NS = BigInt(Date.now()) * 1_000_000n - process.hrtime.bigint();

function nowUnixNano() {
  return EPOCH_BASE_NS + process.hrtime.bigint();
}

/** @type {AsyncLocalStorage<{ traceId: string, spanId: string }>} */
const spanContextStore = new AsyncLocalStorage();

/**
 * Returns the active trace context inside a traced request, or null outside one.
 * @returns {{ traceId: string, spanId: string } | null}
 */
export function activeSpanContext() {
  return spanContextStore.getStore() ?? null;
}

/**
 * Creates an OTLP/HTTP JSON tracer instance.
 *
 * When `enabled` is false or `endpoint` is empty, every operation is a zero-cost no-op:
 * no timers are started, no spans are queued, and no network calls are ever made.
 *
 * @param {{
 *   enabled?: boolean,
 *   endpoint?: string,
 *   headers?: Record<string, string>,
 *   serviceName?: string,
 *   serviceVersion?: string,
 *   timeoutMs?: number,
 *   maxBatchSize?: number,
 *   maxQueueSize?: number,
 *   flushIntervalMs?: number,
 *   fetchImpl?: typeof fetch,
 * }} [options]
 */
export function createTracer(options = {}) {
  const endpoint = String(options.endpoint ?? "").trim();
  const enabled = Boolean(options.enabled ?? Boolean(endpoint)) && Boolean(endpoint);
  const headers = { ...(options.headers ?? {}) };
  const serviceName = options.serviceName ?? "phone-diary-portal";
  const serviceVersion = options.serviceVersion ?? config.version;
  const timeoutMs =
    Number.isFinite(options.timeoutMs) && /** @type {number} */ (options.timeoutMs) > 0
      ? Math.round(/** @type {number} */ (options.timeoutMs))
      : 10_000;
  const maxBatchSize =
    Number.isFinite(options.maxBatchSize) && /** @type {number} */ (options.maxBatchSize) > 0
      ? Math.round(/** @type {number} */ (options.maxBatchSize))
      : 64;
  const maxQueueSize =
    Number.isFinite(options.maxQueueSize) && /** @type {number} */ (options.maxQueueSize) > 0
      ? Math.round(/** @type {number} */ (options.maxQueueSize))
      : 512;
  const flushIntervalMs =
    Number.isFinite(options.flushIntervalMs) && /** @type {number} */ (options.flushIntervalMs) > 0
      ? Math.round(/** @type {number} */ (options.flushIntervalMs))
      : 5_000;

  /** @type {object[]} */
  let queue = [];
  let closed = false;
  /** @type {Promise<void> | null} */
  let inFlightFlush = null;
  /** @type {ReturnType<typeof setInterval> | null} */
  let timer = null;

  function ensureTimer() {
    if (!enabled || closed || timer !== null) return;
    timer = setInterval(() => {
      if (queue.length > 0) void flush();
    }, flushIntervalMs);
    if (typeof timer.unref === "function") timer.unref();
  }

  /** @param {object} span */
  function enqueue(span) {
    if (!enabled || closed) return;
    if (queue.length >= maxQueueSize) {
      queue.shift();
    }
    queue.push(span);
    ensureTimer();
    if (queue.length >= maxBatchSize) {
      void flush();
    }
  }

  /**
   * Sends a single batch to the configured OTLP/HTTP JSON endpoint.
   * Failures are caught silently so tracing never breaks portal availability or leaks
   * configured headers.
   *
   * @param {object[]} batch
   */
  async function sendBatch(batch) {
    if (!enabled || batch.length === 0) return;
    const doFetch = options.fetchImpl ?? globalThis.fetch;
    if (typeof doFetch !== "function") return;
    const payload = buildOtlpPayload(batch, { serviceName, serviceVersion });
    try {
      const response = await doFetch(endpoint, {
        method: "POST",
        headers: {
          ...headers,
          "content-type": "application/json",
        },
        body: JSON.stringify(payload),
        signal: AbortSignal.timeout(timeoutMs),
      });
      // Drain body so keep-alive sockets can be reused cleanly.
      if (response && typeof response.text === "function") {
        await response.text().catch(() => {});
      }
    } catch {
      // Drop batch on transport/timeout failure; never throw into request handlers.
    }
  }

  /** Flushes all currently buffered spans. */
  async function flush() {
    if (!enabled) return;
    if (inFlightFlush) {
      await inFlightFlush;
      if (queue.length === 0) return;
    }
    const batch = queue;
    queue = [];
    if (batch.length === 0) return;
    inFlightFlush = sendBatch(batch).finally(() => {
      inFlightFlush = null;
    });
    await inFlightFlush;
    if (queue.length > 0 && closed) {
      const remaining = queue;
      queue = [];
      await sendBatch(remaining);
    }
  }

  /** Stops background timers and flushes any remaining buffered spans. */
  async function shutdown() {
    closed = true;
    if (timer !== null) {
      clearInterval(timer);
      timer = null;
    }
    await flush();
  }

  /**
   * Runs `fn` inside a new span (automatically parented to the active span in
   * AsyncLocalStorage when one exists). When tracing is disabled, invokes `fn` directly
   * with a no-op span handle.
   *
   * @template T
   * @param {{ name: string, kind?: number, attributes?: Record<string, unknown> }} spec
   * @param {(span: {
   *   traceId: string,
   *   spanId: string,
   *   setName: (name: string) => void,
   *   setAttributes: (attrs: Record<string, unknown>) => void,
   *   setStatus: (code: number) => void,
   * }) => Promise<T> | T} fn
   * @returns {Promise<T>}
   */
  async function withSpan(spec, fn) {
    if (!enabled || closed) {
      const noop = {
        traceId: "",
        spanId: "",
        setName() {},
        setAttributes() {},
        setStatus() {},
      };
      return await fn(noop);
    }

    const parent = spanContextStore.getStore();
    const traceId = parent?.traceId || randomBytes(16).toString("hex");
    const spanId = randomBytes(8).toString("hex");
    const parentSpanId = parent?.spanId || "";

    const startHr = process.hrtime.bigint();
    const startUnixNs = nowUnixNano();

    let name = String(spec.name ?? "span").slice(0, 128);
    const kind =
      spec.kind === SPAN_KIND.SERVER ||
      spec.kind === SPAN_KIND.CLIENT ||
      spec.kind === SPAN_KIND.INTERNAL
        ? spec.kind
        : SPAN_KIND.INTERNAL;
    /** @type {Record<string, unknown>} */
    const rawAttributes = { ...(spec.attributes ?? {}) };
    let statusCode = SPAN_STATUS.UNSET;

    const handle = {
      traceId,
      spanId,
      /** @param {string} nextName */
      setName(nextName) {
        const clean = String(nextName ?? "").trim();
        if (clean) name = clean.slice(0, 128);
      },
      /** @param {Record<string, unknown>} attrs */
      setAttributes(attrs) {
        if (attrs && typeof attrs === "object") {
          Object.assign(rawAttributes, attrs);
        }
      },
      /** @param {number} code */
      setStatus(code) {
        if (
          code === SPAN_STATUS.UNSET ||
          code === SPAN_STATUS.OK ||
          code === SPAN_STATUS.ERROR
        ) {
          statusCode = code;
        }
      },
    };

    try {
      return await spanContextStore.run({ traceId, spanId }, () => fn(handle));
    } catch (error) {
      statusCode = SPAN_STATUS.ERROR;
      rawAttributes["error.type"] = normaliseErrorType(error);
      throw error;
    } finally {
      const elapsedNs = process.hrtime.bigint() - startHr;
      const endUnixNs = startUnixNs + (elapsedNs > 0n ? elapsedNs : 0n);
      /** @type {Record<string, unknown>} */
      const record = {
        traceId,
        spanId,
        name,
        kind,
        startTimeUnixNano: startUnixNs.toString(),
        endTimeUnixNano: endUnixNs.toString(),
        attributes: sanitizeAttributes(rawAttributes),
        status: { code: statusCode },
      };
      if (parentSpanId) record.parentSpanId = parentSpanId;
      enqueue(record);
    }
  }

  return {
    get enabled() {
      return enabled;
    },
    get endpoint() {
      return endpoint;
    },
    withSpan,
    flush,
    shutdown,
  };
}

/**
 * Wraps a `fetch` function to record Supabase round-trips (PostgREST, RPC, Auth,
 * Edge Functions, Storage) as CLIENT child spans under the active request trace.
 *
 * When `targetTracer.enabled` is false, delegates directly to `baseFetch` with zero
 * overhead and zero network calls.
 *
 * @param {ReturnType<typeof createTracer>} [targetTracer]
 * @param {typeof fetch} [baseFetch]
 * @returns {typeof fetch}
 */
export function createTracedFetch(targetTracer = tracer, baseFetch) {
  /** @type {typeof fetch} */
  return async function tracedFetch(input, init) {
    const doFetch = baseFetch ?? globalThis.fetch;
    if (!targetTracer.enabled) {
      return doFetch(input, init);
    }

    const method = normaliseMethod(
      init?.method ??
        (typeof input === "object" && input !== null && "method" in input ? input.method : "GET"),
    );
    const { component, operation, spanName } = classifySupabaseUrl(input);

    return targetTracer.withSpan(
      {
        name: spanName,
        kind: SPAN_KIND.CLIENT,
        attributes: {
          "http.request.method": method,
          "supabase.component": component,
          "supabase.operation": operation,
        },
      },
      async (span) => {
        const response = await doFetch(input, init);
        const status = Number(response?.status ?? 0);
        if (Number.isFinite(status) && status >= 100 && status <= 599) {
          span.setAttributes({
            "http.response.status_code": status,
            "http.response.status_class": `${Math.floor(status / 100)}xx`,
          });
          if (status >= 400) {
            span.setStatus(SPAN_STATUS.ERROR);
          }
        }
        return response;
      },
    );
  };
}

/** Process-wide tracer configured from `config.otlp` (disabled by default when unset). */
export const tracer = createTracer({
  enabled: config.otlp.enabled,
  endpoint: config.otlp.endpoint,
  headers: config.otlp.headers,
  serviceName: config.otlp.serviceName,
  serviceVersion: config.version,
  timeoutMs: config.otlp.timeoutMs,
});

/** Process-wide traced `fetch` for Supabase client and direct Supabase HTTP round-trips. */
export const tracedSupabaseFetch = createTracedFetch(tracer);
