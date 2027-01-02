import assert from "node:assert/strict";
import test from "node:test";

import { CSS, deviceLiveFragment, devicePage, deviceSettingsPage } from "../src/views.js";

// Two complaints about the device page, both about what sits where.
//
// The summary was a single lede carrying the model, the policy pill and the clock, with
// the phone's own time zone buried in a collapsed drawer and "is a limit actually
// enforced?" five sections further down under the pause controls. Nothing was wrong with
// any one of those sentences; the page simply never answered, at a glance, the three
// questions a parent opens it with.
//
// And the destructive controls were in two places, one inside the other: "Remove this
// phone from the family" was a disclosure nested inside "Start over on this phone", so a
// parent who opened the erase confirmation read a second action's consequences in the
// middle of it. Both sat a half-screen below "Pause for 15 minutes" with only a border
// colour between an ordinary control and an irreversible one.

const base = (overrides = {}) => ({
  device: {
    id: "d1",
    nickname: "Freya phone",
    model: "Pixel 7a",
    policy_state: "active",
    last_seen_at: "2026-12-06T17:55:00Z",
    timezone: "America/Los_Angeles",
  },
  policy: { id: "p1", current_revision: 2, status: "active" },
  revision: {
    revision: 2,
    body: { rules: { apps: [{ package: "com.android.chrome", daily_budget_seconds: 1800 }] } },
    published_at: "2026-12-06T17:00:00Z",
    signing_key_id: "local-dev-1",
  },
  usageRows: [],
  commands: [],
  family: { id: "f1", name: "Household" },
  email: "parent@example.com",
  csrf: "csrf-token",
  capabilities: [],
  required: [],
  ...overrides,
});

const summaryOf = (html) => {
  const start = html.indexOf('<section id="device-live-summary"');
  assert.notEqual(start, -1, "the summary section should be rendered");
  return html.slice(start, html.indexOf("</section>", start));
};
const factsOf = (html) => {
  const start = html.indexOf('<dl class="facts">');
  assert.notEqual(start, -1, "the facts list should be rendered");
  return html.slice(start, html.indexOf("</dl>", start));
};
const dangerOf = (html) => {
  const start = html.indexOf('<section id="danger-zone"');
  assert.notEqual(start, -1, "the danger zone should be rendered");
  return html.slice(start, html.indexOf("</section>", start));
};

test("the summary is a description list of the three things a parent checks", () => {
  const summary = summaryOf(devicePage(base()));
  assert.match(summary, /<dl class="facts">/);
  for (const label of ["Last check-in", "Its own time zone", "Will a limit hold\\?"]) {
    assert.match(summary, new RegExp(`<dt>${label}</dt>`));
  }
  // Labels and values are pairs, not bold paragraphs: a screen reader reads
  // "Last check-in, 3 minutes ago" rather than a heading and a loose sentence.
  assert.equal((summary.match(/<dt>/g) ?? []).length, 3);
  assert.equal((summary.match(/<dd>/g) ?? []).length, 3);
});

test("the last check-in is a machine-readable time, said in the phone's own zone", () => {
  const summary = summaryOf(devicePage(base()));
  assert.match(summary, /<time datetime="2026-12-06T17:55:00Z">/);
  // 17:55 UTC is 09:55 in Los Angeles — the phone's clock, not the server's.
  assert.match(summary, /Dec 6, 2026, 9:55 AM/);
});

test("a phone that has never checked in is not given a time", () => {
  const summary = summaryOf(devicePage(base({ device: { ...base().device, last_seen_at: null } })));
  assert.match(summary, /has not checked in since it was paired/);
  assert.doesNotMatch(summary, /<time datetime="null"/);
});

test("the phone's time zone is shown, and an unreported one is not invented as UTC", () => {
  const reported = summaryOf(devicePage(base()));
  assert.match(reported, /America\/Los_Angeles/);
  assert.match(reported, /this phone's own/);

  const unreported = summaryOf(
    devicePage(base({ device: { ...base().device, timezone: "" } })),
  );
  assert.match(unreported, /Not reported yet/);
  assert.match(unreported, /counted in UTC/);
  assert.doesNotMatch(unreported, /<dd>UTC</);
});

test("whether a limit can hold is a summary fact, said once", () => {
  const html = devicePage(base());
  assert.match(summaryOf(html), /<span class="badge badge-warn" data-shape="triangle">[\s\S]*?<span class="badge-label">not managed<\/span>/);
  assert.equal((html.match(/Anyone can switch time limits off in Settings/g) ?? []).length, 1);

  const managed = devicePage(base({ device: { ...base().device, info: { device_owner: "true" } } }));
  assert.match(summaryOf(managed), /<span class="badge badge-active" data-shape="diamond">[\s\S]*?<span class="badge-label">managed phone<\/span>/);
  assert.equal((managed.match(/Limits that are switched off are switched back on/g) ?? []).length, 1);
});

test("a removed phone says so in the summary instead of offering to manage it", () => {
  const html = devicePage(
    base({ device: { ...base().device, enrollment_state: "revoked", info: { device_owner: "true" } } }),
  );
  const summary = summaryOf(html);
  assert.match(summary, /<span class="badge badge-bad" data-shape="square">[\s\S]*?<span class="badge-label">removed<\/span>/);
  assert.match(summary, /removed from the family/i);
  assert.doesNotMatch(summary, /managed phone/);
});

// The refresh swaps `[data-refresh-target]` elements wholesale, so the page's summary and
// the fifteen-second fragment have to be the same markup. They were not: the page put the
// enforcement and collection warnings inside the summary and the fragment did not, so a
// page left open lost both on the first tick.
test("the live fragment renders the same facts the page does", () => {
  const device = base().device;
  const family = base().family;
  const page = devicePage({ ...base(), liveRefreshUrl: "/f/f1/devices/d1/live" });
  const fragment = deviceLiveFragment({
    device,
    family,
    usageRows: [],
    usageDate: "2026-12-06",
    usageIsToday: true,
    usageStatus: "empty",
    commands: [],
    refreshUrl: "/f/f1/devices/d1/live",
  });

  // The facts are compared exactly: a live refresh that renders an older summary is the
  // drift this guards against, and it would show up as a page whose cards change after
  // fifteen seconds.
  assert.equal(factsOf(fragment), factsOf(page));
  // The wrapper too — same target, same accessible name, same refresh URL.
  const opening = (html) => summaryOf(html).slice(0, summaryOf(html).indexOf(">") + 1);
  assert.equal(opening(fragment), opening(page));
});

test("the warnings a refresh cannot rebuild sit outside the refreshed summary", () => {
  const html = devicePage(
    base({
      capabilities: [{ capability: "accessibility", state: "denied" }],
      required: ["screen"],
      revision: { revision: 2, body: { rules: { apps: [{ package: "com.android.chrome", daily_budget_seconds: 1800 }] } }, published_at: "2026-12-06T17:00:00Z", signing_key_id: "k" },
    }),
  );
  // Both sentences are on the page…
  assert.match(html, /These limits are not being enforced/);
  assert.match(html, /cannot collect everything your policy asks for/);
  // …and neither is inside the element /live replaces.
  const summary = summaryOf(html);
  assert.doesNotMatch(summary, /These limits are not being enforced/);
  assert.doesNotMatch(summary, /cannot collect everything your policy asks for/);
});

test("the dangerous actions live in one labelled Danger Zone", () => {
  const zone = dangerOf(deviceSettingsPage(base()));
  assert.match(zone, /<section id="danger-zone" class="panel danger" aria-labelledby="danger-zone-heading">/);
  assert.match(zone, /<h2 id="danger-zone-heading">Danger Zone<\/h2>/);
  assert.match(zone, /none of them can be undone from this page/);
});

test("a managed phone offers all four actions, each behind its own confirmation", () => {
  const zone = dangerOf(deviceSettingsPage(base({ device: { ...base().device, info: { device_owner: "true" } } })));
  const disclosures = zone.match(/<details id="[a-z-]+" class="danger-action">/g) ?? [];
  assert.deepEqual(disclosures, [
    '<details id="unenroll" class="danger-action">',
    '<details id="remove-phone" class="danger-action">',
    '<details id="start-over" class="danger-action">',
    '<details id="child-entity" class="danger-action">',
  ]);
  // The Device Owner offboarding keeps the word `v0.5.3` shipped — it signs a payload the
  // phone verifies — while the actions that decide this phone's place in the family
  // ask for the phone's own name instead of one that is true of every phone. The
  // child-entity card asks once here (delete only: the fixture family has no other
  // phone to merge into), so the name appears three times.
  assert.match(zone, /Type <strong>UNENROLL<\/strong> to confirm/);
  assert.equal((zone.match(/Type <strong>Freya phone<\/strong> to confirm/g) ?? []).length, 3);
  assert.doesNotMatch(zone, /Type <strong>(REMOVE|RESET)<\/strong>/, "a word that fits any phone cannot catch the wrong one");
  // The one thing a parent has to know before erasing: pairing the phone again does not
  // bring back what it cleared.
  assert.match(zone, /pairing again does not undo\s+what was cleared on the phone/);
  // Every one of them posts its own token; the guardrails require the restore/remove/
  // unenroll forms to keep carrying CSRF. child-entity carries one per form (delete and
  // merge), and the merge form is absent here: the fixture family has no other phone.
  assert.equal((zone.match(/<input type="hidden" name="csrf" value="csrf-token">/g) ?? []).length, 4);
});

// A merge needs somewhere to merge into: with a second phone in the family the merge
// form appears, names it, and neither a tombstoned row nor a revoked one is offered.
test("the merge form lists the family's other phones, and only live ones", () => {
  const html = deviceSettingsPage(
    base({
      familyDevices: [
        { id: "d1", nickname: "Freya phone" },
        { id: "d2", nickname: "Spare phone", model: "Pixel 6" },
        { id: "d3", nickname: "Gone phone", tombstone_kind: "merged" },
        { id: "d4", nickname: "Removed phone", enrollment_state: "revoked" },
      ],
    }),
  );
  const zone = dangerOf(html);
  assert.match(zone, /action="\/f\/f1\/devices\/d1\/merge-child-entity"/);
  assert.match(zone, /<option value="d2">Spare phone \(Pixel 6\)<\/option>/);
  assert.doesNotMatch(zone, /<option value="d1"/, "a phone cannot be merged into itself");
  assert.doesNotMatch(zone, /<option value="d3"/, "a tombstone is not a survivor");
  // Revoked is excluded too: nothing reactivates a survivor, so both phones would stop
  // syncing while the notice said the kept one was open.
  assert.doesNotMatch(zone, /<option value="d4"/, "a revoked phone is not a survivor");
  assert.doesNotMatch(zone, /no other phone in this family/);
});

test("with no other phone the card says so instead of offering a merge", () => {
  const zone = dangerOf(deviceSettingsPage(base()));
  assert.match(zone, /id="child-entity"/);
  assert.match(zone, /action="\/f\/f1\/devices\/d1\/delete-child-entity"/);
  assert.doesNotMatch(zone, /merge-child-entity/);
  assert.match(zone, /There is no other phone in this family to merge it into/);
});

test("a tombstoned row is offered neither a delete nor a merge again", () => {
  const zone = dangerOf(
    deviceSettingsPage(base({ device: { ...base().device, tombstone_kind: "deleted" } })),
  );
  assert.doesNotMatch(zone, /id="child-entity"/);
});

// The reason the name replaced the word: two handsets in one family, one scroll apart.
// A confirmation that reads the same on both is a confirmation that confirms nothing.
test("each phone asks for its own name, not the other phone's", () => {
  const kitchen = dangerOf(deviceSettingsPage(base({ device: { ...base().device, nickname: "Kitchen phone" } })));
  assert.equal((kitchen.match(/Type <strong>Kitchen phone<\/strong> to confirm/g) ?? []).length, 3);
  assert.doesNotMatch(kitchen, /Freya phone/);

  const freya = dangerOf(deviceSettingsPage(base()));
  assert.doesNotMatch(freya, /Kitchen phone/);
});

test("a phone with no name falls back to the old words rather than asking for nothing", () => {
  // `devices.nickname` is not-null and 1–60 characters, so this is a damaged row rather
  // than a design: it must stay possible to remove, and it must not ask a parent to type
  // an empty string.
  const zone = dangerOf(deviceSettingsPage(base({ device: { ...base().device, nickname: "" } })));
  assert.match(zone, /Type <strong>REMOVE<\/strong> to confirm/);
  assert.match(zone, /Type <strong>RESET<\/strong> to confirm/);
});

test("an unmanaged phone is not offered a Device Owner removal it cannot perform", () => {
  const zone = dangerOf(deviceSettingsPage(base()));
  assert.doesNotMatch(zone, /id="unenroll"/);
  assert.match(zone, /id="remove-phone"/);
  assert.match(zone, /id="start-over"/);
});

// The regression this file exists for: Remove was a `<details>` inside the Start over
// `<details>`, so opening the erase confirmation showed a second action's consequences in
// the middle of it.
test("removing a phone is its own disclosure, not a panel inside Start over", () => {
  const zone = dangerOf(deviceSettingsPage(base()));
  const startOver = zone.slice(zone.indexOf('id="start-over"'));
  assert.doesNotMatch(startOver, /id="remove-phone"/);
  assert.doesNotMatch(startOver, /action="\/f\/f1\/devices\/d1\/remove"/);
  // …and the erase is the last thing in the zone, because it is the one that costs the
  // most: the phone keeps nothing.
  assert.ok(zone.indexOf('id="start-over"') > zone.indexOf('id="remove-phone"'));
});

test("the Danger Zone comes after the ordinary controls, not beside them", () => {
  const html = deviceSettingsPage(base());
  const zoneAt = html.indexOf('id="danger-zone"');
  for (const anchor of ["Phone details", 'id="device-restore-code"', 'id="device-recovery-code"']) {
    assert.ok(html.indexOf(anchor) < zoneAt, `the danger zone should follow ${anchor}`);
  }
});

test("a removed phone gets no Danger Zone at all", () => {
  const html = deviceSettingsPage(base({ device: { ...base().device, enrollment_state: "revoked" } }));
  assert.equal(html.includes('id="danger-zone"'), false);
  assert.equal(html.includes('action="/f/f1/devices/d1/remove"'), false);
  assert.doesNotMatch(html, /name="kind"/);
});

test("the demo phone keeps the zone but no controls", () => {
  const zone = dangerOf(deviceSettingsPage(base({ readOnly: true })));
  assert.doesNotMatch(zone, /<details/);
  assert.doesNotMatch(zone, /name="csrf"/);
  assert.match(zone, /In a real family this is where you would stop managing this phone/);
});

test("the summary and the zone add no inline style, so the CSP stays default-src 'self'", () => {
  const html = devicePage(base({ device: { ...base().device, info: { device_owner: "true" } } }));
  assert.doesNotMatch(html, /style="/);
  assert.match(CSS, /\.facts\s*\{/);
  assert.match(CSS, /\.danger-action\s*\{/);
});
