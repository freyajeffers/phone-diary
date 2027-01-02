import assert from "node:assert/strict";
import test from "node:test";

import { screenSnapshotFragment, screenSnapshotModal, screenSnapshotPage } from "../src/lib/diary-view.js";
import { diaryPage } from "../src/views.js";

const family = { id: "fam1", name: "Household" };
const device = { id: "dev1", nickname: "Sam's phone", timezone: "America/Los_Angeles" };
const snapshot = {
  observed_at: "2026-12-06T17:00:00Z",
  expires_at: "2026-12-09T17:00:00Z",
  screen_text: "Homework plan",
  snapshot: { v: "pd.screen_snapshot.v1", windows: [] },
};

function assertSensitiveDisclosure(html, label) {
  const disclosure = html.match(/<details class="trust-note">([\s\S]*?)<\/details>/)?.[0] ?? "";
  assert.ok(disclosure, `${label}: expected collapsed <details class="trust-note">`);
  assert.doesNotMatch(disclosure, /<details[^>]*\bopen\b/, `${label}: must start collapsed`);
  assert.match(disclosure, /plaintext in Postgres/i, `${label}: must disclose plaintext Postgres storage`);
  assert.match(disclosure, /not end-to-end encrypted/i, `${label}: must disclose non-E2EE status`);
  assert.match(disclosure, /72 hours by default/i, `${label}: must disclose 72-hour default snapshot expiry`);
  assert.match(disclosure, /READ_SENSITIVE_DATA/, `${label}: must disclose child-visible READ_SENSITIVE_DATA audit`);
  assert.doesNotMatch(disclosure, /<script/i, `${label}: disclosure must be zero-JS`);
  assert.doesNotMatch(disclosure, /passkey step-up|key retirement|GET invite/i, `${label}: must not make unverified claims`);
}

test("diary page renders a collapsed trust disclosure whether empty or populated", () => {
  const emptyHtml = diaryPage({ family, device, entries: [] });
  assertSensitiveDisclosure(emptyHtml, "empty diary");

  const populatedHtml = diaryPage({
    family,
    device,
    entries: [
      {
        package: "com.example.chat",
        latest_at: "2026-12-06T17:00:00Z",
        latest: { title: "Chat", text: "Hello" },
      },
    ],
  });
  assertSensitiveDisclosure(populatedHtml, "populated diary");
});

test("screen snapshot page, modal, and fragment each render a collapsed trust disclosure", () => {
  const base = {
    device,
    snapshot,
    backHref: "/f/fam1/devices/dev1/diary",
    snapshotHref: "/f/fam1/devices/dev1/diary/evt1/snapshot",
  };
  assertSensitiveDisclosure(screenSnapshotPage(base), "snapshot page");
  assertSensitiveDisclosure(screenSnapshotModal(base), "snapshot modal");
  assertSensitiveDisclosure(screenSnapshotFragment(base), "snapshot fragment");
});
