import assert from "node:assert/strict";
import test from "node:test";

import { resolveEventType } from "../src/lib/search.js";

// KB-FILTER-01: one vocabulary, one resolver. Every word a `type:` clause or a
// `?type=` parameter may mean resolves through `resolveEventType`, so the search
// box, the diary route and the filter chips can never disagree about what
// "calls" means. These tests pin the map down entry by entry: a missing alias
// or a changed meaning is a fail here, not a parent who cannot find her calls.

/** Every word the resolver must answer, with the exact spec it answers with. */
const EXPECTED_ALIASES = {
  call: { types: ["CALL_LOG"] },
  calls: { types: ["CALL_LOG"] },
  call_log: { types: ["CALL_LOG"] },
  sms: { types: ["SMS_MESSAGE", "SMS_METADATA", "SMS_TEXT", "MMS_MESSAGE", "MMS_METADATA"] },
  message: { types: ["SMS_MESSAGE", "SMS_METADATA", "SMS_TEXT", "MMS_MESSAGE", "MMS_METADATA"] },
  messages: { types: ["SMS_MESSAGE", "SMS_METADATA", "SMS_TEXT", "MMS_MESSAGE", "MMS_METADATA"] },
  sms_text: { types: ["SMS_TEXT"] },
  sms_meta: { types: ["SMS_METADATA"] },
  sms_metadata: { types: ["SMS_METADATA"] },
  snapshot: { types: ["SCREEN_TEXT"], hasSnapshot: true },
  snapshots: { types: ["SCREEN_TEXT"], hasSnapshot: true },
  screen_snapshot: { types: ["SCREEN_TEXT"], hasSnapshot: true },
  file: { types: ["FILE_INVENTORY"] },
  files: { types: ["FILE_INVENTORY"] },
  storage: { types: ["FILE_INVENTORY"] },
  // "lock" is the state the parent watches, not one event: the four
  // lock/screen types together, matching the `screen` capability bucket.
  lock: { types: ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"] },
  locks: { types: ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"] },
  screen: { types: ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"] },
  app: { types: ["APP_FOREGROUND_STARTED"] },
  apps: { types: ["APP_FOREGROUND_STARTED"] },
  opened: { types: ["APP_FOREGROUND_STARTED"] },
  installed: { types: ["APP_INSTALLED"] },
  uninstalled: { types: ["APP_UNINSTALLED"] },
  removed: { types: ["APP_UNINSTALLED"] },
  notification: { types: ["NOTIFICATION_POSTED"] },
  notifications: { types: ["NOTIFICATION_POSTED"] },
  location: { types: ["LOCATION_SAMPLE"] },
  gps: { types: ["LOCATION_SAMPLE"] },
};

test("every alias resolves to exactly the canonical spec the task names", () => {
  for (const [token, expected] of Object.entries(EXPECTED_ALIASES)) {
    const spec = resolveEventType(token);
    assert.deepEqual(
      spec,
      expected,
      `${token} should resolve to ${JSON.stringify(expected)}`,
    );
  }
});

test("alias resolution is case-insensitive and forgives surrounding space", () => {
  for (const token of [
    "calls",
    "Calls",
    "CALLS",
    "cAlLs",
    " calls ",
    "\tsnapshot\n",
    "SMS_Meta",
    "GPS",
  ]) {
    const spec = resolveEventType(token);
    assert.ok(spec, `${JSON.stringify(token)} should resolve`);
    assert.ok(spec.types.length > 0, `${JSON.stringify(token)} narrows to at least one type`);
  }
  // Case and padding change nothing about the answer.
  assert.deepEqual(resolveEventType("SNAPSHOT"), resolveEventType("snapshot"));
  assert.deepEqual(resolveEventType(" Lock "), resolveEventType("lock"));
});

test("the words the task names by hand resolve the way the task says", () => {
  assert.deepEqual(resolveEventType("calls"), { types: ["CALL_LOG"] });
  assert.deepEqual(resolveEventType("sms"), { types: ["SMS_MESSAGE", "SMS_METADATA", "SMS_TEXT", "MMS_MESSAGE", "MMS_METADATA"] });
  assert.deepEqual(resolveEventType("sms_meta"), { types: ["SMS_METADATA"] });
  assert.deepEqual(resolveEventType("snapshot"), {
    types: ["SCREEN_TEXT"],
    hasSnapshot: true,
  });
  assert.deepEqual(resolveEventType("lock"), {
    types: ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"],
  });
  assert.deepEqual(resolveEventType("app"), { types: ["APP_FOREGROUND_STARTED"] });
  assert.deepEqual(resolveEventType("notification"), { types: ["NOTIFICATION_POSTED"] });
  assert.deepEqual(resolveEventType("gps"), { types: ["LOCATION_SAMPLE"] });
  assert.deepEqual(resolveEventType("file"), { types: ["FILE_INVENTORY"] });
});

test("a canonical type name passes through as a one-entry spec", () => {
  // Names no alias shadows. A canonical name is a list of exactly one.
  for (const name of [
    "SMS_METADATA",
    "SCREEN_TEXT",
    "SCREEN_OFF",
    "SCREEN_ON",
    "UNLOCK",
    "APP_FOREGROUND_STARTED",
    "APP_INSTALLED",
    "APP_UNINSTALLED",
    "NOTIFICATION_POSTED",
    "LOCATION_SAMPLE",
    "FILE_INVENTORY",
    "BOOT",
    "DEVICE_HEARTBEAT",
    "REMOTE_WIPE_EXECUTED",
  ]) {
    assert.deepEqual(resolveEventType(name), { types: [name] }, `${name} passes through`);
    // Lowercase and padded spell the same filter.
    assert.deepEqual(resolveEventType(name.toLowerCase()), { types: [name] });
  }
});

test("aliases that share a canonical spelling shadow it, by design", () => {
  // CALL_LOG/SMS_TEXT/SMS_METADATA lowercase into aliases that mean exactly
  // the same single type, so both spellings agree.
  assert.deepEqual(resolveEventType("CALL_LOG"), { types: ["CALL_LOG"] });
  assert.deepEqual(resolveEventType("SMS_TEXT"), { types: ["SMS_TEXT"] });
  assert.deepEqual(resolveEventType("SMS_METADATA"), { types: ["SMS_METADATA"] });
  // But "lock" is broader than the LOCK event, and the alias wins even when the
  // word arrives as the canonical spelling: LOCK names the screen state the
  // parent watches, the four event types together — the same filter ?type=lock
  // gives, never a single LOCK row the chip row would not mark active.
  assert.deepEqual(resolveEventType("LOCK"), {
    types: ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"],
  });
});

test("a canonical name never grows a hasSnapshot flag by itself", () => {
  // SCREEN_TEXT is the snapshot-bearing type, but naming the type alone means
  // every SCREEN_TEXT event — only the snapshot *word* narrows on the snapshot.
  assert.equal(resolveEventType("SCREEN_TEXT").hasSnapshot, undefined);
});

test("unknown words return null rather than a filter that cannot match", () => {
  for (const token of [
    "",
    "   ",
    null,
    undefined,
    "unicorn",
    "CALLLOG",
    "CALL-LOG",
    "sms-meta",
    "call log",
    "snapshots2",
    "<script>",
    0,
    {},
  ]) {
    assert.equal(
      resolveEventType(token),
      null,
      `${JSON.stringify(String(token))} should resolve to null`,
    );
  }
});

test("the answer is a fresh object: mutating it cannot rewrite the vocabulary", () => {
  const first = resolveEventType("calls");
  first.types.push("SMS_TEXT");
  first.hasSnapshot = true;
  const second = resolveEventType("calls");
  assert.deepEqual(second, { types: ["CALL_LOG"] });
  // The alias map itself is unchanged for the next caller too.
  assert.deepEqual(resolveEventType("call"), { types: ["CALL_LOG"] });
});
