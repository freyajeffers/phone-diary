// @ts-check
// Zero-PII operational logging (§13.17, W09-04).
//
// The rule is structural, not a promise in a comment: a log record is built from an
// allow-list of field names and types. There is no free-text field, so notification
// text, screen text, a diary line or a Wi-Fi password cannot be logged even by a
// caller that tries — the field is dropped before the record is serialised.
//
// `redactText()` is the second line of defence, for the places a string does exist:
// an error message or an operator-supplied note. It removes JWTs, bearer tokens,
// e-mail addresses, coordinates and long base64 blobs. A PII-leak linter feeds
// synthetic secrets through both paths and asserts the serialised line contains
// none of them (portal/test/observability.test.mjs).

import { randomBytes } from "node:crypto";

import { routeClassForPath } from "./metrics.js";

/** Field name → coercion. Anything else is dropped, never serialised. */
const FIELDS = new Map([
  ["ts", "timestamp"],
  ["level", "level"],
  ["event", "enum"],
  ["request_id", "uuid"],
  ["method", "method"],
  ["route", "route"],
  ["status", "status"],
  ["status_class", "status_class"],
  ["duration_ms", "duration"],
  ["principal", "principal"],
  ["error_class", "enum"],
  ["code", "code"],
  ["severity", "severity"],
  ["runbook", "runbook"],
]);

/** Values accepted for the closed enums. */
const LEVELS = new Set(["info", "warn", "error"]);
const PRINCIPALS = new Set(["session", "anonymous"]);
const SEVERITIES = new Set(["warning", "critical"]);
const METHODS = new Set(["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"]);

/** Every event this process is allowed to emit. */
export const EVENTS = Object.freeze([
  "request",
  "request_error",
  "startup",
  "shutdown",
  "slo_alert",
  "slo_resolved",
]);

/**
 * Route classes come from the metrics module so a log line and a metric series agree
 * on what a route is called, and so neither can be labelled with a raw path that
 * carries a family or device id.
 */

/** JWT: three base64url segments beginning with the standard header prefix. */
const JWT = /\beyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\b/g;
/** Authorization values and bare bearer tokens. */
const BEARER = /\bBearer\s+[A-Za-z0-9._~+/=-]+/gi;
/** E-mail addresses. */
const EMAIL = /\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/g;
/** Decimal degrees: a coordinate, not a duration or a byte count. */
const COORDINATE = /\b-?\d{1,3}\.\d{4,}\b/g;
/** A long unbroken base64/hex run (keys, signatures, session tokens). */
const OPAQUE = /\b[A-Za-z0-9+/_-]{40,}={0,2}\b/g;
/** device token-ish hex ids are covered by OPAQUE; uuids are not PII but are not needed. */

/**
 * Removes the classes of secret and personal data the product must never log.
 * Exported for the linter test and for callers that hold free text.
 * @param {unknown} value
 * @returns {string}
 */
export function redactText(value) {
  const text = String(value ?? "")
    .replace(JWT, "[redacted:jwt]")
    .replace(BEARER, "[redacted:token]")
    .replace(EMAIL, "[redacted:email]")
    .replace(COORDINATE, "[redacted:coordinate]")
    .replace(OPAQUE, "[redacted:opaque]");
  // A message longer than this is not an operational fact; it is payload.
  return text.length > 160 ? `${text.slice(0, 160)}[truncated]` : text;
}

/**
 * RFC 9562 version 7 UUID: 48 bits of millisecond time, then version and variant,
 * then randomness. Time-ordered so a journal can be sorted by id as well as by ts.
 * @param {number} [now]
 * @returns {string}
 */
export function uuidv7(now = Date.now()) {
  const bytes = randomBytes(16);
  let ts = now;
  for (let i = 5; i >= 0; i -= 1) {
    bytes[i] = ts % 256;
    ts = Math.floor(ts / 256);
  }
  bytes[6] = (bytes[6] & 0x0f) | 0x70;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = bytes.toString("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

/** @param {unknown} value */
function asInteger(value, min, max) {
  const n = Number(value);
  if (!Number.isFinite(n)) return null;
  const rounded = Math.round(n);
  return rounded < min || rounded > max ? null : rounded;
}

/**
 * Builds one sanitised record. Unknown fields are dropped silently: a logger that
 * throws would turn a diagnostic into an outage, and a logger that logs the field it
 * does not understand would defeat the allow-list.
 *
 * @param {Record<string, unknown>} fields
 * @param {number} [now]
 * @returns {Record<string, unknown>}
 */
export function logRecord(fields, now = Date.now()) {
  /** @type {Record<string, unknown>} */
  const record = { ts: new Date(now).toISOString() };
  for (const [name, kind] of FIELDS) {
    if (name === "ts") continue;
    if (!Object.hasOwn(fields, name)) continue;
    const value = fields[name];
    switch (kind) {
      case "uuid": {
        const text = String(value ?? "");
        if (/^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(text)) {
          record.request_id = text;
        }
        break;
      }
      case "enum": {
        const text = redactText(value);
        if (/^[a-z0-9_:-]{1,64}$/i.test(text)) record[name] = text;
        break;
      }
      case "level": {
        const text = String(value ?? "");
        record.level = LEVELS.has(text) ? text : "info";
        break;
      }
      case "principal": {
        const text = String(value ?? "");
        record.principal = PRINCIPALS.has(text) ? text : "anonymous";
        break;
      }
      case "severity": {
        const text = String(value ?? "");
        if (SEVERITIES.has(text)) record.severity = text;
        break;
      }
      case "code": {
        // Alert codes are upper-case words: `PD-ALERT-BACKUP-STALE`. A six-digit TOTP
        // code placed here is not a code this product has, and is dropped.
        const text = String(value ?? "");
        if (/^[A-Z][A-Z0-9-]{2,48}$/.test(text)) record.code = text;
        break;
      }
      case "runbook": {
        const text = String(value ?? "");
        if (/^RB-0[1-9]$/.test(text)) record.runbook = text;
        break;
      }
      case "method": {
        const text = String(value ?? "").toUpperCase();
        record.method = METHODS.has(text) ? text : "OTHER";
        break;
      }
      case "route":
        record.route = routeClassForPath(String(value ?? ""));
        break;
      case "status": {
        const n = asInteger(value, 100, 599);
        if (n !== null) record.status = n;
        break;
      }
      case "status_class": {
        const text = String(value ?? "");
        if (/^[1-5]xx$/.test(text)) record.status_class = text;
        break;
      }
      case "duration": {
        const n = asInteger(value, 0, 3_600_000);
        if (n !== null) record.duration_ms = n;
        break;
      }
      default:
        break;
    }
  }
  record.level ??= "info";
  return record;
}

/**
 * A logger writing NDJSON to a sink. Under systemd the sink is stdout, which
 * journald captures; the default keeps that true and lets the linter test capture
 * the bytes instead.
 * @param {{write?: (line: string) => void, now?: () => number}} [options]
 */
export function createLogger({ write = (line) => process.stdout.write(`${line}\n`), now = Date.now } = {}) {
  return {
    /** @param {Record<string, unknown>} fields */
    log(fields) {
      write(JSON.stringify(logRecord(fields, now())));
    },
  };
}

export const logger = createLogger();

/**
 * Status class rather than the status itself in a metric label: five values instead
 * of ninety-nine.
 * @param {number} status
 */
export function statusClass(status) {
  if (!Number.isFinite(status) || status < 100 || status > 599) return "5xx";
  return `${Math.floor(status / 100)}xx`;
}
