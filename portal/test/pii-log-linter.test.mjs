// The CI PII-leak linter for operational logs (W09-04 acceptance gate).
//
// It injects the four kinds of thing the product must never write — notification text,
// coordinates, a JWT and a TOTP code — plus a Wi-Fi password and an e-mail address, into
// every field name the logger knows and a few it does not, then reads the serialised
// output back. A negative control runs first: an unsafe serialiser is fed the same values
// and the linter must find them, so a broken scanner cannot report a clean pass.

import assert from "node:assert/strict";
import test from "node:test";

import { createLogger, logRecord } from "../src/lib/logging.js";

const SYNTHETIC = Object.freeze({
  notification: "Casey: are you coming home? I'm outside the library",
  screenText: "Messages — Casey — 9:41 PM — see you at 10",
  coordinates: "39.5296329,-119.8138027",
  jwt:
    "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
  totp: "483920",
  wifiPassword: "correct-horse-battery-staple",
  email: "jane.doe@example.com",
});

/** The linter: every synthetic value that must never appear in a log line. */
const FORBIDDEN = Object.values(SYNTHETIC);

// A deterministic payload matching the retained screen_snapshot shape. Every leaf is
// intentionally unique so a logger that serialises any part of the snapshot is caught.
const SCREEN_SNAPSHOT = Object.freeze({
  screen_text: "Private message: meet at the north entrance after class",
  tree: Object.freeze([
    Object.freeze({
      class_name: "android.widget.TextView",
      text: "North entrance — 7:30 PM",
      resource_id: "com.example.messages:id/private_preview",
      bounds: Object.freeze({ x: 113, y: 227, width: 641, height: 59 }),
    }),
  ]),
  bounds: Object.freeze({ x: 7, y: 83, width: 701, height: 1193 }),
  metadata: Object.freeze({
    package_name: "com.example.messages",
    activity_name: "com.example.messages.PrivateThreadActivity",
    device_label: "Casey's personal phone",
    orientation: "portrait-private-thread",
  }),
});

// Enumerate each snapshot-derived leaf rather than checking only the whole JSON blob:
// screen_text, tree node content, both sets of bounds, and metadata are all PII.
const SNAPSHOT_FORBIDDEN = Object.freeze([
  SCREEN_SNAPSHOT.screen_text,
  SCREEN_SNAPSHOT.tree[0].class_name,
  SCREEN_SNAPSHOT.tree[0].text,
  SCREEN_SNAPSHOT.tree[0].resource_id,
  `"x":${SCREEN_SNAPSHOT.tree[0].bounds.x}`,
  `"y":${SCREEN_SNAPSHOT.tree[0].bounds.y}`,
  `"width":${SCREEN_SNAPSHOT.tree[0].bounds.width}`,
  `"height":${SCREEN_SNAPSHOT.tree[0].bounds.height}`,
  `"x":${SCREEN_SNAPSHOT.bounds.x}`,
  `"y":${SCREEN_SNAPSHOT.bounds.y}`,
  `"width":${SCREEN_SNAPSHOT.bounds.width}`,
  `"height":${SCREEN_SNAPSHOT.bounds.height}`,
  SCREEN_SNAPSHOT.metadata.package_name,
  SCREEN_SNAPSHOT.metadata.activity_name,
  SCREEN_SNAPSHOT.metadata.device_label,
  SCREEN_SNAPSHOT.metadata.orientation,
]);

/** @param {string} text */
function leaksIn(text) {
  return FORBIDDEN.filter((value) => text.includes(value));
}

/** @param {string} text */
function snapshotLeaksIn(text) {
  return SNAPSHOT_FORBIDDEN.filter((value) => text.includes(value));
}

/** A deliberately unsafe serialiser, used only as the negative control. */
function unsafeLog(fields) {
  return JSON.stringify(fields);
}

test("negative control: the linter detects a plain JSON dump of the payload", () => {
  const leaked = leaksIn(
    unsafeLog({
      notification: SYNTHETIC.notification,
      screen: SYNTHETIC.screenText,
      at: SYNTHETIC.coordinates,
      token: SYNTHETIC.jwt,
      code: SYNTHETIC.totp,
      password: SYNTHETIC.wifiPassword,
      email: SYNTHETIC.email,
    }),
  );
  assert.equal(leaked.length, FORBIDDEN.length, "the scanner must find every injected value");
});

test("the logger's serialised stdout contains none of the injected values", () => {
  const lines = [];
  const log = createLogger({ write: (line) => lines.push(line) });

  // Every allow-listed field, plus plausible names a careless caller would reach for.
  log.log({
    event: `request ${SYNTHETIC.notification}`,
    level: SYNTHETIC.wifiPassword,
    request_id: SYNTHETIC.jwt,
    method: `POST ${SYNTHETIC.screenText}`,
    route: `/f/${SYNTHETIC.email}/devices/${SYNTHETIC.coordinates}`,
    status: SYNTHETIC.totp,
    status_class: SYNTHETIC.coordinates,
    duration_ms: SYNTHETIC.wifiPassword,
    principal: SYNTHETIC.email,
    error_class: SYNTHETIC.screenText,
    code: SYNTHETIC.totp,
    severity: SYNTHETIC.notification,
    runbook: SYNTHETIC.screenText,
    notification_text: SYNTHETIC.notification,
    screen_text: SYNTHETIC.screenText,
    latitude: 39.5296329,
    longitude: -119.8138027,
    wifi_password: SYNTHETIC.wifiPassword,
    email: SYNTHETIC.email,
    totp: SYNTHETIC.totp,
    authorization: `Bearer ${SYNTHETIC.jwt}`,
  });
  // A second line with the values nested inside an allow-listed field's object shape,
  // which must be stringified by a careless implementation and dropped by this one.
  log.log({ event: "request_error", error_class: { message: SYNTHETIC.notification } });

  const stdout = lines.join("\n");
  assert.deepEqual(leaksIn(stdout), []);
  for (const line of lines) JSON.parse(line); // still one JSON document per line
  // The hostile event value was dropped, but the record is not empty: the benign
  // second line proves the logger still writes.
  assert.match(stdout, /"event":"request_error"/);
  assert.match(stdout, /"route":"other"/);
});

test("the logger never serialises screen snapshot contents", () => {
  const unsafe = unsafeLog({ screen_snapshot: SCREEN_SNAPSHOT });
  assert.deepEqual(snapshotLeaksIn(unsafe), [...SNAPSHOT_FORBIDDEN]);

  const lines = [];
  const log = createLogger({ write: (line) => lines.push(line) });
  log.log({
    event: "request",
    route: "/f/demo/devices/demo/events/demo",
    screen_snapshot: SCREEN_SNAPSHOT,
    screen_text: SCREEN_SNAPSHOT.screen_text,
    screen_tree: SCREEN_SNAPSHOT.tree,
    bounds: SCREEN_SNAPSHOT.bounds,
    metadata: SCREEN_SNAPSHOT.metadata,
    error_class: { screen_snapshot: SCREEN_SNAPSHOT },
  });

  const stdout = lines.join("\\n");
  assert.deepEqual(snapshotLeaksIn(stdout), []);
  for (const line of lines) JSON.parse(line);
});

test("a record with a malformed coordinate still cannot carry one", () => {
  const line = JSON.stringify(
    logRecord({
      event: "request",
      route: "/somewhere",
      // The value a caller might think is safe: a numeric-looking string in a text field.
      error_class: "39.5296329",
    }),
  );
  assert.equal(line.includes("39.5296329"), false);
});
