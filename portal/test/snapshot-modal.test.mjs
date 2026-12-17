import assert from "node:assert/strict";
import test from "node:test";

import { SNAPSHOT_MODAL_JS } from "../src/assets/snapshot-modal.js";
import { CSS, diaryPage } from "../src/views.js";
import { screenSnapshotModal, snapshotModal } from "../src/lib/diary-view.js";

const family = { id: "family-1" };
const device = { id: "device-1", nickname: "Sam's phone", timezone: "UTC" };
const snapshot = {
  observed_at: "2026-12-05T18:00:00Z",
  expires_at: "2026-12-06T18:00:00Z",
  screen_text: "Dinner at seven",
  snapshot: { width: 100, height: 200, nodes: [] },
};

test("diary ships an accessible dialog shell and a no-script details fallback", () => {
  const html = diaryPage({
    family,
    device,
    entries: [],
    activity: [{ event_type: "SCREEN_TEXT", event_id: "event-1", has_snapshot: true, text: "Dinner" }],
  });
  assert.match(html, /<dialog class="snapshot-modal" aria-modal="true"/);
  assert.match(html, /data-snapshot-open/);
  assert.match(html, /data-snapshot-url="\/f\/family-1\/devices\/device-1\/diary\/event-1\/snapshot\?fragment=1"/);
  assert.match(html, /<details class="snapshot-fallback">/);
  assert.doesNotMatch(html, /\son(click|change|submit)=/i);
  assert.doesNotMatch(html, /\sstyle="/i);
});

test("snapshot fragment contains the SSR SVG, schematic details, and close control", () => {
  const html = screenSnapshotModal({ device, snapshot, snapshotHref: "/snapshot" });
  assert.match(html, /^<dialog class="snapshot-modal"/);
  assert.match(html, /aria-modal="true"/);
  assert.match(html, /data-snapshot-close/);
  assert.match(html, /data-snapshot-open/);
  assert.match(html, /fragment=1&amp;mode=schematic/);
  assert.match(html, /screen-preview-svg/);
  assert.match(html, /Screen layout \(JSON\)/);
  assert.doesNotMatch(html, /style="/i);
});

test("overlay client is external CSP-safe code with focus and Escape handling", () => {
  assert.match(SNAPSHOT_MODAL_JS, /showModal\(\)/);
  assert.match(SNAPSHOT_MODAL_JS, /event\.key !== "Tab"/);
  assert.match(SNAPSHOT_MODAL_JS, /event\.preventDefault\(\);/);
  assert.match(SNAPSHOT_MODAL_JS, /addEventListener\("cancel"/);
  assert.match(SNAPSHOT_MODAL_JS, /returnFocus\.focus\(\)/);
  assert.doesNotMatch(SNAPSHOT_MODAL_JS, /on(click|keydown|close)=/i);
  assert.doesNotMatch(SNAPSHOT_MODAL_JS, /innerHTML/);
});

test("dialog styles keep the backdrop and fallback in the external stylesheet", () => {
  assert.match(CSS, /\.snapshot-modal::backdrop/);
  assert.match(CSS, /\.snapshot-modal-enhanced \.snapshot-fallback/);
  assert.match(snapshotModal(), /aria-labelledby="snapshot-modal-title"/);
});
