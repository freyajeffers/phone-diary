// W01-10B / T23 acceptance tests, one named test per guide criterion.
//
//   node --test supabase/functions/notify-push/notify-push-copy.test.mjs
//
// This file checks the *contract* the guide states for notify-push, from the
// outside:
//
//   1. copy parity      the parent title/body notify-push can produce are the
//                       calm, deep-linked sentences, exactly;
//   2. byte budget      the serialized payload is <= 3072 UTF-8 bytes;
//   3. deep links       present, relative, and pointing at the right page;
//   4. UnifiedPush      a device wake is content-free: no title/body/content;
//   5. validation order an invalid or SSRF-flagged destination is refused
//                       before the encryption helper is ever invoked.
//
// Determinism: no network, no Supabase, no clock. Hostnames resolve through an
// injected resolver with a fixed public answer, fetch is a recorder, and the
// encryption helper is a node:test mock over crypto.subtle.generateKey.
//
// The deeper invariants (closed vocabulary, truncation, name cleaning, the
// delivered request) live in ../_shared/notify-push-copy.test.mjs; this file is
// the guide's checklist and deliberately spells the expected strings out in
// full rather than deriving them, so a change in push-copy.js has to be
// argued with here as well.

import assert from "node:assert/strict";
import { mock, test } from "node:test";

import {
  PARENT_PUSH_BYTE_BUDGET,
  encodeParentPush,
  parentDeepLink,
  parentPushCopy,
} from "../_shared/push-copy.js";
import { deliverParentAlert, deliverWake, WAKE_PAYLOAD } from "../_shared/deliver.js";

const encoder = new TextEncoder();
/** @param {string} value */
const byteLength = (value) => encoder.encode(value).length;

const FAMILY = "d0d0d0d0-0000-0000-0000-000000000001";
const DEVICE = "d0d0d0d0-0000-0000-0000-000000000002";
const ENDPOINT = "https://push.example.org/up/device";

// Every endpoint is a name, and delivery resolves a name before requesting it.
// A fixed public answer keeps these tests about copy and ordering, not DNS.
const resolveHost = async () => ["93.184.216.34"];

/** A fetch that records everything and reaches nothing. */
function recordingFetch(status = 204) {
  const seen = [];
  const impl = async (url, init = {}) => {
    seen.push({ url: String(url), headers: new Headers(init.headers), body: init.body });
    return new Response(null, { status });
  };
  return { seen, impl };
}

/**
 * The guide's three parent alerts, with the exact sentences W01-10 specifies
 * for them (calm, plain language, one sentence each).
 */
const ALERTS = [
  {
    alert: { kind: "time_request", familyId: FAMILY, deviceName: "Zoë's phone", minutes: 15, appLabel: "Chrome" },
    title: "A phone asked for more time",
    body: "Zoë's phone asked for 15 more minutes of Chrome.",
    url: `/f/${FAMILY}/requests`,
  },
  {
    alert: { kind: "limit_reached", familyId: FAMILY, deviceId: DEVICE, deviceName: "Sam's tablet", appLabel: "YouTube" },
    title: "A daily limit was reached",
    body: "Sam's tablet reached today's limit for YouTube.",
    url: `/f/${FAMILY}/devices/${DEVICE}`,
  },
  {
    alert: { kind: "device_silent", familyId: FAMILY, deviceId: DEVICE, deviceName: "the old phone", silentSeconds: 3 * 86400 },
    title: "A phone has not checked in",
    body: "Nothing has arrived from the old phone for 3 days.",
    url: `/f/${FAMILY}/devices/${DEVICE}`,
  },
];

// --- 1. copy parity ----------------------------------------------------------

test("copy parity: each parent alert is exactly the guide's calm sentence", () => {
  for (const { alert, title, body, url } of ALERTS) {
    const copy = parentPushCopy(alert);
    assert.equal(copy.title, title, `${alert.kind} title`);
    assert.equal(copy.body, body, `${alert.kind} body`);
    assert.equal(copy.url, url, `${alert.kind} link`);
  }
});

test("copy parity: the exported payload carries the same copy, unshortened", () => {
  for (const { alert, title, body, url } of ALERTS) {
    const encoded = encodeParentAlertForTest(alert);
    assert.equal(encoded.truncated, false, `${alert.kind} must not need truncation`);
    assert.deepEqual(JSON.parse(new TextDecoder().decode(encoded.payload)), {
      kind: alert.kind,
      title,
      body,
      url,
      tag: encoded.copy.tag,
    });
  }
});

test("copy parity: the copy is calm - no exclamation, alarm word, or blame", () => {
  const alarm = /\b(urgent|warning|alert|danger|violation|caught|spy|spying|tamper|unauthori[sz]ed|emergency|immediately)\b/i;
  for (const { alert } of ALERTS) {
    const copy = parentPushCopy(alert);
    for (const line of [copy.title, copy.body]) {
      assert.equal(line.includes("!"), false, `"${line}" must not shout`);
      assert.equal(alarm.test(line), false, `"${line}" must not alarm`);
    }
  }
});

// --- 2. byte budget ----------------------------------------------------------

test("byte budget: every constructed payload is within the guide's 3072 bytes", () => {
  // The guide's number, not only the module's constant: a change to the
  // constant has to be argued here too.
  assert.equal(PARENT_PUSH_BYTE_BUDGET, 3072);

  for (const { alert } of ALERTS) {
    const encoded = encodeParentAlertForTest(alert);
    assert.equal(encoded.bytes, byteLength(JSON.stringify(encoded.copy)), "bytes are measured, not estimated");
    assert.equal(encoded.payload.length, encoded.bytes);
    assert.equal(encoded.bytes <= 3072, true, `${alert.kind} is ${encoded.bytes} bytes`);
  }

  // Worst case the builders allow: maximum-length astral names and labels.
  const capped = encodeParentAlertForTest({
    kind: "limit_reached",
    familyId: FAMILY,
    deviceId: DEVICE,
    deviceName: "🙂".repeat(200),
    appLabel: "🙂".repeat(200),
  });
  assert.equal(capped.bytes <= 3072, true, `capped copy is ${capped.bytes} bytes`);
});

// --- 3. deep link presence and target ----------------------------------------

test("deep link: present, relative, and the guide's target for each kind", () => {
  assert.equal(parentDeepLink(FAMILY, "time_request"), `/f/${FAMILY}/requests`);
  assert.equal(parentDeepLink(FAMILY, "limit_reached", DEVICE), `/f/${FAMILY}/devices/${DEVICE}`);
  assert.equal(parentDeepLink(FAMILY, "device_silent", DEVICE), `/f/${FAMILY}/devices/${DEVICE}`);

  for (const { alert } of ALERTS) {
    const { url } = parentPushCopy(alert);
    assert.equal(typeof url, "string");
    assert.equal(url.startsWith("/f/"), true, `${url} is a portal path`);
    assert.equal(url.includes("://"), false, `${url} names no host`);
    assert.equal(url.startsWith("//"), false, `${url} is not scheme-relative`);
  }
});

// --- 4. UnifiedPush wakes are content-free ----------------------------------

test("UnifiedPush wake: the payload has no title, body, or content key", () => {
  const wake = JSON.parse(new TextDecoder().decode(WAKE_PAYLOAD));
  assert.deepEqual(wake, { v: 1, t: "sync" });

  const forbidden = ["title", "body", "content", "message", "text", "data"];
  for (const key of forbidden) {
    assert.equal(key in wake, false, `wake must not carry "${key}"`);
  }
});

test("UnifiedPush wake: what is actually POSTed is the same content-free marker", async () => {
  const recorder = recordingFetch();
  await deliverWake({ endpoint: ENDPOINT, fetchImpl: recorder.impl, resolveHost });

  assert.equal(recorder.seen.length, 1);
  const sent = JSON.parse(Buffer.from(recorder.seen[0].body).toString());
  assert.deepEqual(sent, { v: 1, t: "sync" });
  for (const key of ["title", "body", "content"]) {
    assert.equal(key in sent, false);
  }

  // And a parent alert never inherits it: the two shapes share no field.
  const alert = JSON.parse(new TextDecoder().decode(encodeParentAlertForTest(ALERTS[0].alert).payload));
  assert.deepEqual(
    Object.keys(alert).filter((key) => key in sent),
    [],
    "parent copy and wake marker must not share a field",
  );
});

// --- 5. validation order -----------------------------------------------------

test("validation order: a literal private destination is refused without encryption", async () => {
  const encrypt = mock.method(globalThis.crypto.subtle, "generateKey", async () => {
    throw new Error("encryption helper must not run");
  });
  const recorder = recordingFetch();
  try {
    const refused = await deliverWake({
      endpoint: "https://169.254.169.254/latest/meta-data/",
      p256dh: "not-a-key",
      auth: "not-a-secret",
      fetchImpl: recorder.impl,
      resolveHost,
    });
    assert.equal(refused.ok, false);
    assert.equal(refused.status, 0);
    assert.match(refused.detail, /unsupported push endpoint/i);
    assert.equal(encrypt.mock.callCount(), 0, "encryption helper must never be invoked");
    assert.equal(recorder.seen.length, 0, "nothing may be fetched");
  } finally {
    encrypt.mock.restore();
  }
});

test("validation order: an SSRF-flagged resolution is refused without encryption", async () => {
  const encrypt = mock.method(globalThis.crypto.subtle, "generateKey", async () => {
    throw new Error("encryption helper must not run");
  });
  const recorder = recordingFetch();
  try {
    const refused = await deliverParentAlert({
      endpoint: "https://rebind.example.org/push",
      alert: ALERTS[0].alert,
      p256dh: "not-a-key",
      auth: "not-a-secret",
      fetchImpl: recorder.impl,
      // The stored string looks public; the name answers with metadata.
      resolveHost: async () => ["169.254.169.254"],
    });
    assert.equal(refused.ok, false);
    assert.match(refused.detail, /resolves to a private address/i);
    assert.equal(encrypt.mock.callCount(), 0, "encryption helper must never be invoked");
    assert.equal(recorder.seen.length, 0, "nothing may be fetched");
  } finally {
    encrypt.mock.restore();
  }
});

test("validation order: the same keys do encrypt once the destination is public", async () => {
  // Positive control for the two refusals above: they were about the
  // destination, not about the mocked helper or the key material.
  const recorder = recordingFetch();
  const delivered = await deliverWake({
    endpoint: ENDPOINT,
    p256dh: "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
    auth: "BTBZMqHH6r4Tts7J_aSIgg",
    fetchImpl: recorder.impl,
    resolveHost,
  });
  assert.equal(delivered.ok, true);
  assert.equal(recorder.seen.length, 1);
  assert.equal(recorder.seen[0].headers.get("content-encoding"), "aes128gcm");
});

/**
 * encodeParentPush, named locally so the encoding step is obvious at each
 * call site in this file.
 *
 * @param {import("../_shared/push-copy.js").ParentAlert} alert
 */
function encodeParentAlertForTest(alert) {
  return encodeParentPush(alert);
}
