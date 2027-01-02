// @ts-check
// The household page and the routes behind it.
//
// Two properties are tested here rather than left to the browser gates. The first is who
// is offered a control: a viewer is not sent a form that posts a role change, because a
// page that shows a button the database will refuse is a page that teaches a parent to
// distrust it. The second is that the figures a family shares are the derived ones — the
// binding limit and the summed use — not a per-device number relabelled.

import assert from "node:assert/strict";
import test from "node:test";

import { householdPage } from "../src/views.js";
import { indexSource, viewsBundle } from "./source-bundle.mjs";

const family = { id: "fam1", name: "Winslow household" };
const csrf = "csrf-token";

const owner = { user_id: "u1", display_name: "Ada Owner", role: "owner", status: "active", is_self: true };
const coParent = { user_id: "u2", display_name: "Pat Parent", role: "parent", status: "active", is_self: false };
const viewer = { user_id: "u3", display_name: "Vic Viewer", role: "viewer", status: "active", is_self: false };

const child = {
  profile_id: "c1",
  name: "Robin",
  timezone: "America/Los_Angeles",
  offline_grace_margin_seconds: 600,
  budget_seconds: 5400,
  used_seconds: 3600,
  remaining_seconds: 1800,
  overshoot_seconds: 600,
  split_brain: true,
  apps: [
    { package: "com.example.chat", budget_seconds: 1800, used_seconds: 2400, overshoot_seconds: 600 },
    { package: "com.android.chrome", budget_seconds: 3600, used_seconds: 1200, overshoot_seconds: 0 },
  ],
  devices: [
    { id: "dev1", nickname: "Robin's phone", last_seen_at: "2026-12-06T18:00:00Z", stale: false },
    { id: "dev2", nickname: "Robin's tablet", last_seen_at: "2026-12-06T17:00:00Z", stale: true },
  ],
};

const devices = [
  { id: "dev1", nickname: "Robin's phone" },
  { id: "dev2", nickname: "Robin's tablet" },
  { id: "dev3", nickname: "Spare phone" },
];

test("an owner is offered a role for every adult, and every form carries the token", () => {
  const html = householdPage({
    family,
    role: "owner",
    members: [owner, coParent, viewer],
    children: [child],
    devices,
    csrf,
  });

  assert.match(html, /<h1>Household · Winslow household<\/h1>/);
  assert.match(html, /name="role"[\s\S]*?Owner[\s\S]*?Parent[\s\S]*?Viewer/, "the three tiers are named");
  assert.equal((html.match(/name="csrf"/g) ?? []).length, (html.match(/<form /g) ?? []).length, "every form carries the token");
  assert.match(html, /action="\/f\/fam1\/household\/members\/u2\/role"/);
  assert.match(html, /action="\/f\/fam1\/household\/members\/u2\/remove"/);
});

test("the last owner cannot be demoted or removed from this page", () => {
  const single = householdPage({ family, role: "owner", members: [owner], children: [], devices, csrf });
  assert.match(single, /disabled aria-describedby="last-owner-hint"/);
  assert.match(single, /A family always keeps one owner/);

  const two = householdPage({
    family,
    role: "owner",
    members: [owner, { ...coParent, role: "owner" }],
    children: [],
    devices,
    csrf,
  });
  assert.doesNotMatch(two, /disabled aria-describedby="last-owner-hint"/);
});

test("a viewer reads the household and is offered nothing that writes", () => {
  const html = householdPage({ family, role: "viewer", members: [owner, viewer], children: [child], devices, csrf });

  assert.doesNotMatch(html, /name="role"/, "no role control");
  assert.doesNotMatch(html, /household\/members/, "no member action at all");
  assert.doesNotMatch(html, /household\/children"/, "no create-child form");
  assert.match(html, /Only an owner can change these/);
  assert.match(html, /href="\/f\/fam1\/custody\/keys"/, "viewers can open the read-only custody keys page");
  // The limit summary is the one thing the tier is for, so it is still there.
  assert.match(html, /com.example.chat/);
  assert.match(html, /30 minutes/, "the binding limit is shown in minutes, not seconds");
});

test("the household figure says what it is: binding limit, summed use, and the overshoot", () => {
  const html = householdPage({ family, role: "owner", members: [owner], children: [child], devices, csrf });

  assert.match(html, /1h 0m of 1h 30m used today/, "3600 of 5400 seconds as a parent reads them");
  assert.match(html, /10m past the shared limit/);
  assert.match(html, /over by 10m/);
  assert.match(html, /quiet since/, "the silent screen is named");
  assert.match(html, /may be lower than what the household\s+actually spent/, "split brain is explained, not hidden");
});

test("a viewer-visible page still names both screens and their budget", () => {
  const html = householdPage({ family, role: "viewer", members: [owner, viewer], children: [child], devices, csrf });
  assert.match(html, /Robin&#39;s phone/);
  assert.match(html, /Robin&#39;s tablet/);
  assert.match(html, /3 screens/, "the household counts what it shows");
});

test("a screen already filed under the child is not offered back to the same child", () => {
  const html = householdPage({ family, role: "owner", members: [owner], children: [child], devices, csrf });
  const select = html.slice(html.indexOf('name="device_id"'));
  assert.match(select, /Spare phone/, "a free screen can be moved here");
  assert.doesNotMatch(select.slice(0, select.indexOf("</select>")), /Robin&#39;s phone/, "one already here is not offered");
});

test("the page is wired: one GET and five POSTs, all inside the family guard", () => {
  const index = indexSource();
  assert.match(index, /app\.get\("\/f\/:familyId\/household", getHousehold\)/);
  for (const path of [
    "/f/:familyId/household/members/:userId/role",
    "/f/:familyId/household/members/:userId/remove",
    "/f/:familyId/household/children",
    "/f/:familyId/household/children/:profileId",
    "/f/:familyId/household/children/:profileId/devices",
  ]) {
    assert.ok(index.includes(`app.post("${path}"`), `${path} is registered`);
  }
  assert.ok(index.indexOf('app.use("/f/*", familyGuard)') < index.indexOf('"/f/:familyId/household"'), "after the guard");
});

test("both policy editors send the revision they were drawn from", () => {
  const views = viewsBundle();
  assert.equal(
    (views.match(/name="expected_revision"/g) ?? []).length >= 2,
    true,
    "a form without it lets a co-parent's publish be silently overwritten",
  );
});
