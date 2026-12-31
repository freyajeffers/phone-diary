import assert from "node:assert/strict";
import test from "node:test";

import { CSS, statsPage } from "../src/views.js";
import { buildManifest, redactionSummary, sha256Hex } from "../src/lib/export.js";

// W02-31, part three: an export says what it leaves out, before it is downloaded.
//
// The file itself cannot carry the explanation: the manifest hashes the body exactly as
// served, so a comment header would change the bytes `sha256sum` is asked to agree with,
// and the CSV column list is a contract shared byte-for-byte with the phone. What can
// carry it is the page ("Unredacted screen text.") and the manifest's own `redactions`
// object, which is a separate document from the file it describes.

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Sam's phone" };
const common = { device, family, email: "parent@example.com", csrf: "csrf", days: 7 };
const stats = { timezone: "America/Los_Angeles", daily: [], mix: {}, top_apps: [], health: {} };

test("a screen capture with no text in the file is counted as withheld", () => {
  const rows = [
    { event_type: "SCREEN_TEXT", payload: { package_name: "com.example.chat", label: "Chat" } },
    { event_type: "SCREEN_TEXT", payload: { screen_text: "Dinner at seven" } },
    { event_type: "NOTIFICATION_POSTED", payload: { title: "Parent" } },
    { event_type: "APP_FOREGROUND_STARTED", payload: { package_name: "com.example.chat" } },
  ];

  const summary = redactionSummary(rows);
  assert.equal(summary.screen_text_withheld, 1);
  assert.match(summary.note, /unredacted and may include text shown in password fields/);
  assert.doesNotMatch(summary.note, /Password fields are never captured/);
  assert.match(summary.note, /block list are never recorded/);
  assert.doesNotMatch(summary.note, /screen_text_withheld/);
});

test("a notification without text is not claimed to have been withheld", () => {
  // A notification genuinely can carry no text; counting it would put a number on a
  // guess. Only a capture — which the phone drops when empty — is evidence.
  const summary = redactionSummary([
    { event_type: "NOTIFICATION_POSTED", payload: { package_name: "com.example.chat" } },
    { event_type: "NOTIFICATION_POSTED", payload: {} },
  ]);
  assert.equal(summary.screen_text_withheld, 0);
});

test("an empty or absent row list still yields a summary", () => {
  for (const rows of [[], null, undefined]) {
    const summary = redactionSummary(rows);
    assert.equal(summary.screen_text_withheld, 0);
    assert.equal(typeof summary.note, "string");
  }
});

test("the manifest carries the redactions without changing the hash of the file", () => {
  const rows = [
    { event_id: "e1", event_type: "SCREEN_TEXT", observed_at: "2026-12-05T18:00:00Z", payload: {} },
  ];
  const body = "event_id,event_type\r\ne1,SCREEN_TEXT\r\n";
  const manifest = buildManifest({ device, rows, format: "csv", body });

  assert.deepEqual(manifest.redactions, redactionSummary(rows));
  assert.equal(manifest.redactions.screen_text_withheld, 1);
  // The hash still covers the body alone: the manifest is the account of the file.
  assert.equal(manifest.sha256, sha256Hex(body));
});

test("the export links are real buttons at the 44px floor, inside the components layer", () => {
  const html = statsPage({ ...common, stats, screenTime: [] });

  assert.match(
    html,
    /<a class="button secondary" href="\/f\/family-1\/devices\/device-1\/export\?format=json" download>Export JSON<\/a>/,
  );
  assert.match(
    html,
    /<a class="button secondary" href="\/f\/family-1\/devices\/device-1\/export\?format=csv" download>Export CSV<\/a>/,
  );

  const components = CSS.slice(CSS.indexOf("@layer components {"), CSS.indexOf("\n@layer utilities"));
  assert.match(components, /\.export-actions \.button \{[^}]*min-height: 44px/);
  // "secondary" has to mean secondary: the class was on every pager and recovery link
  // with no rule behind it, so they were painted as the page's primary action.
  assert.match(components, /\.button\.secondary \{[^}]*background: transparent/);
  assert.match(components, /\.button\.secondary \{[^}]*border: 1px solid var\(--line\)/);
});

test("the page says what the file leaves out, in words a parent reads first", () => {
  const html = statsPage({ ...common, stats, screenTime: [] });

  assert.match(html, /<ul class="export-notes">/);
  assert.match(html, /<strong>Unredacted screen text\.<\/strong>/);
  assert.doesNotMatch(html, /No passwords, ever/);
  assert.match(html, /<strong>A blocked app is missing, not blank\.<\/strong>/);
  assert.match(html, /<strong>Text is stored only with consent\.<\/strong>/);
  // The notices are not a replacement for the buttons, and they cost no script.
  assert.doesNotMatch(html, /<script/i);
  assert.doesNotMatch(html, /style="/);
});

test("the demo offers the sentence, not a download of invented data", () => {
  const html = statsPage({ ...common, stats, screenTime: [], demo: true });

  assert.match(html, /In a real family this is where you would download that copy as JSON or CSV\./);
  assert.doesNotMatch(html, /href="\/f\/family-1\/devices\/device-1\/export/);
  assert.doesNotMatch(html, /class="export-notes"/);
});
