import assert from "node:assert/strict";
import test from "node:test";
import { callLog } from "../src/lib/queries.js";
import { callsPage, smsMessagesPage, smsThreadsPage } from "../src/views.js";

const family = { id: "fam1", name: "Household" };
const device = { id: "dev1", nickname: "Child phone", timezone: "America/Los_Angeles" };

test("callLog uses the audited paginated RPC shape", async () => {
  const calls = [];
  const client = { rpc: async (...args) => { calls.push(args); return { data: { results: [], total: 0 }, error: null }; } };
  const result = await callLog(client, device.id, 25, 50);
  assert.deepEqual(result, { results: [], total: 0 });
  assert.deepEqual(calls, [["rpc_call_log_v1", { p_device: "dev1", p_limit: 25, p_offset: 50 }]]);
});

test("calls page renders unredacted numbers, full call metadata, and extended call types", () => {
  const html = callsPage({
    family,
    device,
    total: 26,
    page: 1,
    rows: [
      {
        observed_at: "2026-12-06T18:00:00Z",
        call_type: "outgoing",
        number: "+17755550199",
        cached_name: "Alex Rivera",
        geocoded_location: "Reno, NV",
        country_iso: "US",
        features: ["hd_call"],
        duration_seconds: 125,
      },
      {
        observed_at: "2026-12-06T17:00:00Z",
        call_type: "blocked",
        number: "+17755550100",
        duration_seconds: 0,
      },
    ],
  });
  assert.match(html, /Dec 6, 2026, 10:00 AM/);
  assert.match(html, /\+17755550199/);
  assert.match(html, /Alex Rivera/);
  assert.match(html, /Reno, NV/);
  assert.match(html, /hd_call/);
  assert.match(html, /aria-label="2 minutes"/);
  assert.match(html, /href="\/f\/fam1\/devices\/dev1\/calls\?page=2"/);
  assert.match(html, /class="pill call-type call-outgoing"/);
  assert.match(html, /class="pill call-type call-blocked"/);
  assert.doesNotMatch(html, /<script/i);
});

test("calls and SMS pages each render a collapsed plaintext and READ_SENSITIVE_DATA disclosure", () => {
  const pages = [
    callsPage({ family, device, rows: [], total: 0 }),
    smsThreadsPage({ family, device, rows: [] }),
    smsMessagesPage({ family, device, peer: "+17755550199", backHref: "/f/fam1/devices/dev1/sms", rows: [] }),
  ];
  for (const html of pages) {
    const disclosure = html.match(/<details class="trust-note">([\s\S]*?)<\/details>/)?.[0] ?? "";
    assert.ok(disclosure, "expected collapsed trust disclosure");
    assert.doesNotMatch(disclosure, /<details[^>]*\bopen\b/);
    assert.match(disclosure, /plaintext in Postgres/i);
    assert.match(disclosure, /not end-to-end encrypted/i);
    assert.match(disclosure, /READ_SENSITIVE_DATA/);
    assert.doesNotMatch(disclosure, /passkey step-up|key retirement|GET invite/i);
  }
});

test("empty calls page provides a status message", () => {
  const html = callsPage({ family, device, rows: [], total: 0 });
  assert.match(html, /No call records have been reported yet/);
  assert.match(html, /role="status"/);
});

test("SMS pages render MMS badges, subjects, participants, and attachments", () => {
  const threadsHtml = smsThreadsPage({
    family,
    device,
    rows: [
      {
        peer_address: "+17755550199",
        message_count: 2,
        last_direction: "incoming",
        last_message_kind: "mms",
        last_subject: "Weekend photos",
        has_attachments: true,
        last_snippet: "Check this out",
        last_observed_at: "2026-12-06T18:00:00Z",
      },
    ],
  });
  assert.match(threadsHtml, /sms-kind-mms/);
  assert.match(threadsHtml, /Weekend photos/);
  assert.match(threadsHtml, /Includes attachments/);

  const messagesHtml = smsMessagesPage({
    family,
    device,
    peer: "+17755550199",
    backHref: "/f/fam1/devices/dev1/sms",
    rows: [
      {
        direction: "incoming",
        message_kind: "mms",
        observed_at: "2026-12-06T18:00:00Z",
        subject: "Weekend photos",
        from: "+17755550199",
        to: ["+17755550111"],
        body: "Check this out",
        attachments: [{ filename: "hike.jpg", content_type: "image/jpeg", size_bytes: 42000 }],
      },
    ],
  });
  assert.match(messagesHtml, /sms-kind-mms/);
  assert.match(messagesHtml, /Subject: Weekend photos/);
  assert.match(messagesHtml, /Participants: \+17755550199, \+17755550111/);
  assert.match(messagesHtml, /Attachments: hike\.jpg \(42000 B\)/);
});
