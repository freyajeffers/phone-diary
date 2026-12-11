// Parent push copy and the order of SSRF validation against WebPush encryption.
//
//   node supabase/functions/_shared/notify-push-copy.test.mjs
//
// Two things are being pinned here, and they are the two halves of T23:
//
//   1. A push endpoint is a string a device owns. It is checked against the
//      private/loopback/link-local/metadata policy *before* RFC 8291 touches it,
//      so a blocked URL costs no ECDH, no key import, and no request. The proof
//      is black-box: an invalid key pair plus a private endpoint must report the
//      endpoint, never the key.
//   2. The only copy a parent-facing alert may carry is built by push-copy.js:
//      plain sentences, relative deep links, and at most 3072 UTF-8 bytes. A
//      device wake stays exactly {"v":1,"t":"sync"} and shares no field with it.

import assert from "node:assert/strict";
import test from "node:test";

import {
  MAX_DEVICE_NAME_CHARS,
  PARENT_PUSH_BYTE_BUDGET,
  encodeParentPush,
  fitParentPush,
  parentDeepLink,
  parentPushCopy,
  truncateUtf8,
} from "./push-copy.js";
import { deliverParentAlert, deliverWake, WAKE_PAYLOAD } from "./deliver.js";

// Every endpoint below is a name, and delivery resolves a name before it makes a
// request (R12-CR-06). A fixed public answer keeps these cases about copy and
// ordering rather than about DNS.
const resolveHost = async () => ["93.184.216.34"];
import { preflightTarget } from "../notify-push/dispatch.js";

const encoder = new TextEncoder();
const decoder = new TextDecoder();
const text = (bytes) => decoder.decode(bytes);
const byteLength = (value) => encoder.encode(value).length;

const FAMILY = "d0d0d0d0-0000-0000-0000-000000000001";
const DEVICE = "d0d0d0d0-0000-0000-0000-000000000002";
const ENDPOINT = "https://push.example.org/up/device";

// RFC 8291 Appendix A user-agent keys — the pair deliver_test.mjs proves the
// encryption against. Here they prove the positive control: these keys *do*
// encrypt, so the refusal below was about the endpoint and not about them.
const UA_PUBLIC = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4";
const AUTH = "BTBZMqHH6r4Tts7J_aSIgg";

/**
 * A fetch stand-in that records exactly what would have been sent.
 *
 * @param {number} [status]
 */
function recordingFetch(status = 204) {
  /** @type {Array<{url: string, init: RequestInit, headers: Headers, body: Buffer}>} */
  const seen = [];
  /** @type {typeof fetch} */
  const impl = async (url, init = {}) => {
    seen.push({
      url: String(url),
      init,
      headers: new Headers(init.headers),
      body: Buffer.from(/** @type {Uint8Array} */ (init.body)),
    });
    return new Response(null, { status });
  };
  return { seen, impl };
}

const timeRequest = {
  kind: /** @type {const} */ ("time_request"),
  familyId: FAMILY,
  deviceName: "Zoë's phone",
  minutes: 15,
  appLabel: "Chrome",
};

test("a blocked endpoint is refused before any WebPush encryption or request", async () => {
  const recorder = recordingFetch();

  // Invalid keys on purpose: if encryption ran first, this would fail while
  // parsing the key pair and say so. The endpoint sentence can only appear
  // first if validation really runs first.
  const refused = await deliverParentAlert({
    endpoint: "https://169.254.169.254/latest/meta-data/",
    alert: timeRequest,
    p256dh: "not-a-key",
    auth: "not-a-secret",
    fetchImpl: recorder.impl,
    resolveHost,
  });

  assert.equal(refused.ok, false);
  assert.equal(refused.status, 0);
  assert.match(refused.detail, /unsupported push endpoint/i);
  assert.equal(recorder.seen.length, 0, "nothing may be fetched");
});

test("the same ordering holds for deliverWake itself", async () => {
  const recorder = recordingFetch();

  const blocked = await deliverWake({
    endpoint: "http://push.example.org/x",
    p256dh: "not-a-key",
    auth: "not-a-secret",
    fetchImpl: recorder.impl,
    resolveHost,
  });
  assert.equal(blocked.ok, false);
  assert.match(blocked.detail, /unsupported push endpoint/i);

  // Positive control: the keys are usable, so the refusal above was about the
  // endpoint. Encryption still runs when the endpoint passes.
  const reachable = await deliverWake({
    endpoint: ENDPOINT,
    p256dh: UA_PUBLIC,
    auth: AUTH,
    fetchImpl: recorder.impl,
    resolveHost,
  });
  assert.equal(reachable.ok, true);
  assert.equal(recorder.seen.length, 1);
  assert.equal(recorder.seen[0].headers.get("content-encoding"), "aes128gcm");
});

test("preflight refuses the same endpoints the delivery path does", async () => {
  assert.deepEqual(preflightTarget(ENDPOINT), { ok: true, detail: "" });

  const blocked = [
    "http://push.example.org/path",
    "https://localhost/path",
    "https://10.0.0.1/path",
    "https://192.168.1.20/path",
    "https://172.16.5.4/path",
    "https://169.254.169.254/latest/meta-data/",
    "https://[::1]/path",
  ];
  for (const endpoint of blocked) {
    const verdict = preflightTarget(endpoint);
    assert.equal(verdict.ok, false, `${endpoint} must not pass preflight`);
    assert.match(verdict.detail, /unsupported push endpoint/i);

    const delivery = await deliverWake({ endpoint, fetchImpl: recordingFetch().impl, resolveHost });
    assert.equal(delivery.ok, false, `${endpoint} must fail delivery too`);
  }
});

test("a device wake stays content-free and a parent alert carries no wake marker", async () => {
  const wake = JSON.parse(text(WAKE_PAYLOAD));
  assert.deepEqual(wake, { v: 1, t: "sync" });
  assert.deepEqual(Object.keys(wake).sort(), ["t", "v"]);

  const recorder = recordingFetch();
  await deliverWake({ endpoint: ENDPOINT, fetchImpl: recorder.impl, resolveHost });
  const sentWake = JSON.parse(recorder.seen[0].body.toString());
  assert.deepEqual(sentWake, { v: 1, t: "sync" });
  assert.equal(
    Object.values(sentWake).every((value) => String(value).length <= 4),
    true,
    "the wake carries no sentence and no identifier",
  );

  const { copy, payload } = encodeParentPush(timeRequest);
  const alert = JSON.parse(text(payload));
  assert.deepEqual(Object.keys(alert).sort(), ["body", "kind", "tag", "title", "url"]);
  assert.equal("t" in alert, false);
  assert.equal("v" in alert, false);
  assert.equal(text(payload).includes("sync"), false);
  assert.equal(text(payload).includes(copy.body), true);
});

test("deep links are relative portal paths, never a URL", () => {
  assert.equal(parentDeepLink(FAMILY, "time_request"), `/f/${FAMILY}/requests`);
  assert.equal(parentDeepLink(FAMILY, "limit_reached", DEVICE), `/f/${FAMILY}/devices/${DEVICE}`);
  assert.equal(parentDeepLink(FAMILY, "device_silent", DEVICE), `/f/${FAMILY}/devices/${DEVICE}`);

  assert.throws(() => parentDeepLink(FAMILY, "limit_reached"), /device id/);
  assert.throws(() => parentDeepLink("../../admin", "time_request"), /family id/);
  assert.throws(() => parentDeepLink(FAMILY, "constructor"), /unknown parent alert kind/);

  const copies = [
    parentPushCopy(timeRequest),
    parentPushCopy({ kind: "limit_reached", familyId: FAMILY, deviceId: DEVICE, deviceName: "Sam's tablet", appLabel: "YouTube" }),
    parentPushCopy({ kind: "device_silent", familyId: FAMILY, deviceId: DEVICE, silentSeconds: 3 * 86400 }),
  ];
  for (const copy of copies) {
    assert.equal(copy.url.startsWith("/f/"), true, `${copy.url} must be a portal path`);
    assert.equal(copy.url.includes("://"), false, `${copy.url} must not name a host`);
    assert.equal(copy.url.startsWith("//"), false, `${copy.url} must not be scheme-relative`);
    assert.equal(/[\s"'<>]/.test(copy.url), false, `${copy.url} must not need escaping`);
  }
});

test("the copy says what happened in one calm sentence", () => {
  const request = parentPushCopy(timeRequest);
  assert.deepEqual(request, {
    kind: "time_request",
    title: "A phone asked for more time",
    body: "Zoë's phone asked for 15 more minutes of Chrome.",
    url: `/f/${FAMILY}/requests`,
    tag: "pd-time-request",
  });

  assert.equal(
    parentPushCopy({ kind: "time_request", familyId: FAMILY, minutes: 1, deviceName: "Sam's phone" }).body,
    "Sam's phone asked for 1 more minute.",
  );
  assert.equal(
    parentPushCopy({ kind: "limit_reached", familyId: FAMILY, deviceId: DEVICE, deviceName: "Sam's tablet", appLabel: "YouTube" }).body,
    "Sam's tablet reached today's limit for YouTube.",
  );
  assert.equal(
    parentPushCopy({ kind: "device_silent", familyId: FAMILY, deviceId: DEVICE, deviceName: "the old phone", silentSeconds: 3 * 86400 }).body,
    "Nothing has arrived from the old phone for 3 days.",
  );
  assert.equal(
    parentPushCopy({ kind: "device_silent", familyId: FAMILY, deviceId: DEVICE, silentSeconds: 3600 }).body,
    "Nothing has arrived from the phone for an hour.",
  );
  assert.equal(
    parentPushCopy({ kind: "limit_reached", familyId: FAMILY, deviceId: DEVICE }).body,
    "The phone reached today's limit for an app.",
  );

  // Calm is a rule, not a mood: no exclamation, no alarm word, no accusation.
  const alarm = /\b(urgent|warning|alert|danger|violation|caught|spy|spying|tamper|unauthori[sz]ed|emergency|immediately)\b/i;
  for (const copy of [
    request,
    parentPushCopy({ kind: "limit_reached", familyId: FAMILY, deviceId: DEVICE, deviceName: "Sam's tablet", appLabel: "YouTube" }),
    parentPushCopy({ kind: "device_silent", familyId: FAMILY, deviceId: DEVICE, deviceName: "the old phone", silentSeconds: 7200 }),
  ]) {
    for (const line of [copy.title, copy.body]) {
      assert.equal(line.includes("!"), false, `"${line}" must not shout`);
      assert.equal(alarm.test(line), false, `"${line}" must not alarm`);
      assert.equal(/\s{2,}/.test(line), false, `"${line}" must not double-space`);
      assert.equal(line, line.trim(), `"${line}" must not be padded`);
    }
    assert.equal(copy.title, copy.title.charAt(0).toUpperCase() + copy.title.slice(1));
    assert.equal(copy.title.length <= 60, true, "a title has to fit a notification shade");
    assert.equal(copy.body.endsWith("."), true);
    assert.equal(copy.body.split(".").length - 1, 1, "one sentence and no more");
  }
});

test("names are cleaned before they reach a notification shade", () => {
  const bidi = parentPushCopy({
    kind: "limit_reached",
    familyId: FAMILY,
    deviceId: DEVICE,
    deviceName: "Sam\u202Ephone",
    appLabel: "Chrome",
  });
  assert.equal(bidi.body, "Sam phone reached today's limit for Chrome.");

  const quoted = parentPushCopy({
    kind: "limit_reached",
    familyId: FAMILY,
    deviceId: DEVICE,
    deviceName: 'Sam "the tank" phone',
  });
  // Quotes are removed so the sentence's UTF-8 length is its length on the
  // wire — nothing is escaped into extra bytes.
  assert.equal(quoted.body, "Sam the tank phone reached today's limit for an app.");

  const control = parentPushCopy({
    kind: "limit_reached",
    familyId: FAMILY,
    deviceId: DEVICE,
    deviceName: "Sam\u0007phone\u0000",
    appLabel: "Chrome",
  });
  assert.equal(control.body, "Sam phone reached today's limit for Chrome.");

  const loneSurrogate = parentPushCopy({
    kind: "limit_reached",
    familyId: FAMILY,
    deviceId: DEVICE,
    deviceName: "A\uD800B",
    appLabel: "Chrome",
  });
  assert.equal(loneSurrogate.body.includes("\uFFFD"), false);
  assert.equal(loneSurrogate.body, "AB reached today's limit for Chrome.");

  const longName = parentPushCopy({
    kind: "limit_reached",
    familyId: FAMILY,
    deviceId: DEVICE,
    deviceName: "🙂".repeat(200),
  });
  assert.equal(Array.from(longName.body.split(" reached")[0]).length, MAX_DEVICE_NAME_CHARS);
  assert.equal(longName.body.includes("…"), true);
});

test("an unknown or malformed alert is refused rather than given generic copy", () => {
  const refused = [
    null,
    {},
    { kind: "constructor", familyId: FAMILY, minutes: 5 },
    { kind: "__proto__", familyId: FAMILY, minutes: 5 },
    { kind: "time_request", familyId: FAMILY },
    { kind: "time_request", familyId: FAMILY, minutes: 0 },
    { kind: "time_request", familyId: FAMILY, minutes: 1.5 },
    { kind: "time_request", familyId: FAMILY, minutes: 1441 },
    { kind: "time_request", familyId: "../admin", minutes: 5 },
    { kind: "time_request", familyId: "", minutes: 5 },
    { kind: "limit_reached", familyId: FAMILY },
    { kind: "limit_reached", familyId: FAMILY, deviceId: "a/b" },
    { kind: "limit_reached", familyId: FAMILY, deviceId: "..%2f" },
    { kind: "limit_reached", familyId: FAMILY, deviceId: DEVICE.padEnd(65, "a") },
    { kind: "device_silent", familyId: FAMILY, deviceId: DEVICE },
    { kind: "device_silent", familyId: FAMILY, deviceId: DEVICE, silentSeconds: 60 },
    { kind: "device_silent", familyId: FAMILY, deviceId: DEVICE, silentSeconds: Number.NaN },
  ];
  for (const alert of refused) {
    assert.throws(
      () => parentPushCopy(/** @type {any} */ (alert)),
      /parent alert|plain identifier|minutes|silentSeconds|unknown parent alert kind/,
      `${JSON.stringify(alert)} must be refused`,
    );
  }
});

test("truncation never splits a character and always announces itself", () => {
  assert.equal(truncateUtf8("abc", 3), "abc");
  assert.equal(truncateUtf8("abcd", 3), "…");
  assert.equal(truncateUtf8("abcd", 2), "");
  assert.equal(truncateUtf8("🙂🙂🙂", 7), "🙂…");
  assert.equal(truncateUtf8("🙂🙂🙂", 6), "…");
  assert.equal(truncateUtf8("a🙂", 4), "a…");

  const shortened = truncateUtf8("Zoë's phone ".repeat(40), 30);
  assert.equal(shortened.endsWith("…"), true);
  assert.equal(byteLength(shortened) <= 30, true);
  assert.equal(shortened.includes("\uFFFD"), false);
});

test("the payload is held to 3072 bytes even when the sentence is not", () => {
  const oversized = {
    kind: /** @type {const} */ ("limit_reached"),
    title: "A daily limit was reached",
    body: `Sam's phone reached today's limit for Chrome. ${"🙂".repeat(1000)}`,
    url: `/f/${FAMILY}/devices/${DEVICE}`,
    tag: "pd-limit-reached",
  };

  const fitted = fitParentPush(oversized);
  assert.equal(fitted.truncated, true);
  assert.equal(fitted.bytes <= PARENT_PUSH_BYTE_BUDGET, true);
  assert.equal(fitted.bytes, byteLength(JSON.stringify(fitted.copy)));
  assert.equal(fitted.copy.url, oversized.url, "the link is never shortened");
  assert.equal(fitted.copy.tag, oversized.tag);
  assert.equal(fitted.copy.title, oversized.title, "the title survives a long body");
  assert.equal(fitted.copy.body.startsWith("Sam's phone reached today's limit for Chrome."), true);

  const encoded = encodeParentPush({
    kind: "limit_reached",
    familyId: FAMILY,
    deviceId: DEVICE,
    deviceName: "Sam's tablet",
    appLabel: "Chrome",
  });
  assert.equal(encoded.bytes, byteLength(JSON.stringify(encoded.copy)));
  assert.equal(encoded.payload.length, encoded.bytes);
  assert.equal(encoded.copy.url, `/f/${FAMILY}/devices/${DEVICE}`);
  assert.equal(encoded.bytes <= PARENT_PUSH_BYTE_BUDGET, true);
});

test("a delivered parent alert is the copy, with parent urgency and a vetted POST", async () => {
  const recorder = recordingFetch();
  const delivered = await deliverParentAlert({
    endpoint: ENDPOINT,
    alert: timeRequest,
    fetchImpl: recorder.impl,
    resolveHost,
  });

  assert.equal(delivered.ok, true);
  assert.equal(recorder.seen.length, 1);
  const [call] = recorder.seen;
  assert.equal(call.url, ENDPOINT);
  assert.equal(call.init.method, "POST");
  assert.equal(call.init.redirect, "error", "a redirect must not be followed");
  assert.equal(call.headers.get("content-type"), "application/json");
  assert.equal(call.headers.get("urgency"), "normal");
  assert.equal(call.headers.get("ttl"), "3600");
  assert.equal(call.headers.get("authorization"), null);
  assert.deepEqual(JSON.parse(call.body.toString()), delivered.copy);
  assert.equal(call.body.length, delivered.bytes);
  assert.equal(delivered.bytes <= PARENT_PUSH_BYTE_BUDGET, true);
});

test("a distributor token travels as a bearer header, and encryption still applies", async () => {
  const recorder = recordingFetch();
  const delivered = await deliverParentAlert({
    endpoint: ENDPOINT,
    alert: { ...timeRequest, deviceName: "Zoë" },
    authSecret: "tk_secret_value",
    p256dh: UA_PUBLIC,
    auth: AUTH,
    fetchImpl: recorder.impl,
    resolveHost,
  });

  assert.equal(delivered.ok, true);
  const [call] = recorder.seen;
  assert.equal(call.headers.get("authorization"), "Bearer tk_secret_value");
  assert.equal(call.headers.get("content-encoding"), "aes128gcm");
  assert.equal(call.headers.get("content-type"), "application/octet-stream");
  // 86-byte header + plaintext + 0x02 delimiter + 16-byte GCM tag
  assert.equal(call.body.length, 86 + delivered.bytes + 1 + 16);
  assert.equal(call.body.toString().includes("Zoë"), false, "ciphertext must not leak the phone");
});

test("a gone subscription reports 410 so the caller can disable the endpoint", async () => {
  const recorder = recordingFetch(410);
  const delivered = await deliverParentAlert({
    endpoint: ENDPOINT,
    alert: timeRequest,
    fetchImpl: recorder.impl,
    resolveHost,
  });
  assert.equal(delivered.ok, false);
  assert.equal(delivered.status, 410);
  assert.match(delivered.detail, /HTTP 410/);
});

test("an oversized copy gives up its sentence, never its link", async () => {
  const squeezed = fitParentPush({
    kind: /** @type {const} */ ("limit_reached"),
    title: `A daily limit was reached ${"A".repeat(4000)}`,
    body: "B".repeat(4000),
    url: `/f/${FAMILY}/devices/${DEVICE}`,
    tag: "pd-limit-reached",
  });

  assert.equal(squeezed.bytes <= PARENT_PUSH_BYTE_BUDGET, true);
  assert.equal(squeezed.copy.url, `/f/${FAMILY}/devices/${DEVICE}`);
  assert.equal(squeezed.copy.tag, "pd-limit-reached");
  assert.equal(squeezed.copy.title.endsWith("…"), true, "the title announces what it lost");
  assert.equal(squeezed.copy.body, "", "the body is given up before the title");
});

test("an alert with unusable copy is refused before any request is built", async () => {
  const recorder = recordingFetch();

  await assert.rejects(
    deliverParentAlert({
      endpoint: ENDPOINT,
      alert: /** @type {any} */ ({ kind: "shout", familyId: FAMILY }),
      fetchImpl: recorder.impl,
    resolveHost,
    }),
    /unknown parent alert kind/,
  );
  assert.equal(recorder.seen.length, 0);
});
