import assert from "node:assert/strict";
import test from "node:test";

import { overviewPage, requestsPage } from "../src/views.js";
import { relativeTime } from "../src/lib/format.js";

const family = { id: "f1", name: "Winslow household" };
const device = {
  id: "d1",
  nickname: "Freya phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: "2026-12-05 11:00:00+00",
};
const ask = {
  id: "r1",
  device_id: "d1",
  package_name: "com.google.android.youtube",
  minutes_requested: 15,
  note: "one more video",
  created_at: "2026-12-05 11:55:00+00",
};

function overview(extra = {}) {
  return overviewPage({
    devices: [device],
    usage: { d1: { seconds: 600, basis: "today" } },
    family,
    email: "parent@example.com",
    csrf: "csrf",
    ...extra,
  });
}

function requests(extra = {}) {
  return requestsPage({
    family,
    commands: [],
    devices: [device],
    email: "parent@example.com",
    csrf: "csrf",
    ...extra,
  });
}

function datetimeValues(html) {
  return [...html.matchAll(/<time\s+datetime="([^"]+)"[^>]*>/g)].map((match) => match[1]);
}

test("Overview and Requests expose the ask as a named landmark under the page heading", () => {
  for (const html of [overview({ asks: [ask] }), requests({ asks: [ask] })]) {
    assert.match(html, /<h1(?: [^>]*)?>[^<]+<\/h1>/);
    assert.match(html, /<section class="card asks" aria-labelledby="asks-waiting">/);
    assert.match(html, /<h2 id="asks-waiting">1 ask waiting for an answer<\/h2>/);
  }
});

test("every triage timestamp uses canonical ISO datetime values", () => {
  const overviewHtml = overview({ asks: [ask] });
  const requestsHtml = requests({
    asks: [ask],
    commands: [{ device_id: "d1", kind: "pause", state: "queued", issued_at: "2026-12-06 18:00:00+00" }],
  });

  for (const value of [...datetimeValues(overviewHtml), ...datetimeValues(requestsHtml)]) {
    assert.match(value, /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/);
    assert.equal(new Date(value).toISOString(), value);
  }
  assert.match(overviewHtml, /<time datetime="2026-12-05T11:55:00\.000Z"/);
  assert.match(requestsHtml, /<time datetime="2026-12-06T18:00:00\.000Z"/);
});

test("Overview check-in, setup age, and guard-disabled timestamps keep their visible words", () => {
  const pairedAt = "2026-12-05 10:00:00+00";
  const observedAt = "2026-12-05 09:00:00+00";
  const html = overview({
    usage: { d1: { seconds: 600, basis: "since_pairing", paired_at: pairedAt } },
    guardOff: [device],
    guardByDevice: { d1: { event_type: "GUARD_DISABLED", observed_at: observedAt } },
  });

  assert.match(html, /Last check-in: <time datetime="2026-12-05T11:00:00\.000Z"[^>]*>[^<]+<\/time>/);
  assert.match(html, new RegExp(`set-up \\(<time datetime="2026-12-05T10:00:00\\.000Z"[^>]*>${relativeTime(pairedAt)}<\\/time>\\)`));
  assert.match(html, new RegExp(`switched off <time datetime="2026-12-05T09:00:00\\.000Z"[^>]*>${relativeTime(observedAt)}<\\/time>`));
  assert.doesNotMatch(html, /datetime="2026-12-05 (?:11|10|09):00:00\+00/);
});
