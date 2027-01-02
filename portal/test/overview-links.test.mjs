import assert from "node:assert/strict";
import test from "node:test";

import { overviewPage, policyPage } from "../src/views.js";

// The review's last open complaint: a parent could see "Most used today: TikTok 1h 12m"
// on the family card and then had to find the limits page herself. The number she reacts
// to is now a link to the control that answers it — and a link is only useful if both
// ends agree on the anchor, which is what these tests pin.

const family = { id: "f1", name: "Winslow household" };
const device = {
  id: "d1",
  nickname: "Freya phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: new Date().toISOString(),
};

const overview = (tops) =>
  overviewPage({
    devices: [device],
    usage: { d1: { seconds: 3600, basis: "today" } },
    topByDevice: { d1: tops },
    family,
    email: "parent@example.com",
    csrf: "c",
  });

const policy = (packages) =>
  policyPage({
    device,
    policy: { id: "p1", current_revision: 1, status: "active" },
    revision: { revision: 1, body: { rules: { apps: [] } } },
    family,
    email: "parent@example.com",
    csrf: "c",
    installedApps: packages.map((p) => ({ package: p, label: p })),
  });

test("an app on the family card links to its own row on the limits page", () => {
  const html = overview([{ package: "org.lineageos.jelly", label: "Browser", seconds: 300 }]);
  assert.match(html, /href="\/f\/f1\/devices\/d1\/policy#app-org_lineageos_jelly"/);
  assert.match(html, />Browser 5m</, "the number the parent reacts to stays visible");
  assert.match(html, /title="Set a limit for Browser"/, "the link says where it goes");
});

test("dots and hyphens in a package name are sanitised the same way on both pages", () => {
  const pkg = "com.example.my-app";
  const html = overview([{ package: pkg, label: "My app", seconds: 300 }]);
  assert.match(html, /#app-com_example_my_app"/);
  assert.match(policy([pkg]), /id="app-com_example_my_app"/, "the row the link points at exists");
});

test("the link target is the same anchor the form fields use, so a submit still works", () => {
  const pkg = "com.example.my-app";
  const html = policy([pkg]);
  assert.match(html, /id="app-com_example_my_app"/);
  assert.doesNotMatch(html, /name="pick_com_example_my_app"/);
  assert.match(html, /name="minutes_com_example_my_app"/, "row anchor and input stay in step");
});

test("with no usage reported there is nothing to link, and nothing is invented", () => {
  const html = overview([]);
  assert.doesNotMatch(html, /Most used/);
});

test("an app with usage but no entry in the phone's list still gets a row to link to", () => {
  // The deep link exposed this: Chrome had 1h 30m of reported usage and was nowhere on
  // the limits page, because that page is built from the phone's app list and package
  // visibility hides most of it. A link to a row that does not exist is worse than no link.
  const html = policyPage({
    device,
    policy: { id: "p1", current_revision: 1, status: "active" },
    revision: { revision: 1, body: { rules: { apps: [] } } },
    family,
    email: "parent@example.com",
    csrf: "c",
    installedApps: [],
    usageOnlyApps: ["com.android.chrome"],
  });
  assert.match(html, /id="app-com_android_chrome"/, "the row the family card links to exists");
  assert.match(html, /name="minutes_com_android_chrome"/, "and it can take a limit");
  assert.match(html, />Chrome</, "named the way the parent saw it on the card");
  // The old wording ("not in the phone's app list") contradicted the usage table on the
  // page before, which lists these same packages. The row now says what it means.
  assert.match(html, /used, not listed/, "and it says how it is known");
});

test("an app that is both listed and used appears once", () => {
  const html = policyPage({
    device,
    policy: { id: "p1", current_revision: 1, status: "active" },
    revision: { revision: 1, body: { rules: { apps: [] } } },
    family,
    email: "parent@example.com",
    csrf: "c",
    installedApps: [{ package: "com.android.chrome", label: "Chrome" }],
    usageOnlyApps: ["com.android.chrome"],
  });
  assert.equal(html.match(/id="app-com_android_chrome"/g)?.length, 1, "no duplicate row");
  assert.doesNotMatch(html, /used, not listed/, "a listed app is not flagged");
});
