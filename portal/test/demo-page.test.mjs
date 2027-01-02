import assert from "node:assert/strict";
import test from "node:test";

import { DEMO, devicePage, layout, statsPage } from "../src/views.js";

// `/demo` is the one page a visitor sees before installing anything on a child's phone.
// It was composed from the real device page and the real stats page, which meant the real
// subnav too — Home, Device status, Limits, Stats, Advanced collection, Diary — pointed at
// `/f/demo-family/...`, and every one of those is behind the session guard. "Change the
// limits", "Diary", both export buttons and the whole subnav answered with a redirect to
// sign-in: a demo whose every control leads to a login page reads as broken, and it is the
// first thing this product ever shows anyone.
//
// The fix is not to build a fake diary backend. It is to stop pointing at pages that
// cannot exist for inventing data: the demo navigates the sections it renders, and says in
// words where the real controls would be.

const demoDevice = () => ({
  device: DEMO.device,
  policy: { current_revision: 3, state: "active" },
  revision: {
    body: { rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 3600 }] } },
  },
  usageRows: DEMO.top_apps.map((a) => ({ package: a.package, foreground_seconds: a.seconds })),
  commands: [],
  family: DEMO.family,
  email: "",
  csrf: "",
  readOnly: true,
  demo: true,
});

const demoStats = () => ({
  device: DEMO.device,
  stats: {
    daily: DEMO.days,
    mix: DEMO.mix,
    top_apps: DEMO.top_apps,
    health: DEMO.health,
    timezone: DEMO.device.timezone,
  },
  family: DEMO.family,
  email: "",
  days: 5,
  demo: true,
});

const demoDevicePage = () => devicePage(demoDevice());
const demoBody = () => `${demoDevicePage()}${statsPage(demoStats())}`;

const realDevice = () => ({
  ...demoDevice(),
  demo: false,
  readOnly: false,
  csrf: "token",
  liveRefreshUrl: "/f/demo-family/devices/demo-device/live",
});

test("nothing on the demo links into the session-guarded family routes", () => {
  const html = demoBody();
  assert.doesNotMatch(html, /href="\/f\//);
  assert.doesNotMatch(html, /<form\b/);
  assert.doesNotMatch(html, /action="/);
  assert.doesNotMatch(html, /name="csrf"/);
});

test("the demo's navigation points at sections the page renders", () => {
  const html = demoBody();
  const anchors = [...html.matchAll(/href="#([^"]+)"/g)].map((match) => match[1]);
  // Four sections, named twice: once by the phone half and once by the stats half.
  assert.deepEqual([...new Set(anchors)].sort(), [
    "device-live-commands",
    "device-live-summary",
    "limits",
    "stats",
  ]);
  for (const id of new Set(anchors)) {
    assert.ok(html.includes(`id="${id}"`), `#${id} should exist on the demo page`);
  }
});

test("the demo says what the real controls would do, instead of linking to them", () => {
  const device = devicePage(demoDevice());
  assert.match(device, /In a real family this is where you would change the limits/);
  const stats = statsPage(demoStats());
  assert.match(stats, /In a real family this is where you would download that copy/);
  assert.doesNotMatch(stats, /export\?format=/);
});

test("the demo still shows the screens a parent came to judge", () => {
  const html = demoBody();
  assert.match(html, /Sam&#39;s phone/);
  assert.match(html, /Take a copy/);
  assert.match(html, /Capture health/);
  assert.match(html, /Revision 3/);
  assert.deepEqual(
    DEMO.activity.filter((event) => event.event_type === "NOTIFICATION_POSTED").map((event) => event.title),
    ["Parent", "Parent"],
  );
  // The demo's own state has to be a believable one: the invented phone has an active
  // policy and checked in minutes ago, so neither "unknown" nor "never checked in" turns
  // the first impression into a fault report.
  assert.match(html, />policy active</);
  assert.doesNotMatch(html, /has not checked in since it was paired/);
});

test("the demo does not claim a live refresh it never starts", () => {
  // The sentence "live updates are on" is now written by the script, so it must appear in
  // neither page's markup — the demo has no endpoint behind it, and the real page has no
  // script until the server opts it in. What the real page carries is the empty, hidden
  // region the script fills and the <noscript> sentence for a browser without it.
  assert.doesNotMatch(demoDevicePage(), /Live updates are on/);
  assert.doesNotMatch(demoDevicePage(), /data-refresh-status|data-refresh-url/);
  assert.doesNotMatch(demoDevicePage(), /<noscript>/);
  assert.doesNotMatch(devicePage(realDevice()), /Live updates are on/);
  assert.match(devicePage(realDevice()), /data-refresh-status data-enhance-only/);
  assert.match(devicePage(realDevice()), /This page does not update itself\. Reload it/);
});

test("the real pages still link to the real routes", () => {
  const device = devicePage(realDevice());
  assert.match(device, /href="\/f\/demo-family\/devices\/demo-device\/diary"/);
  assert.match(device, /href="\/f\/demo-family\/devices\/demo-device\/controls"/);
  assert.match(device, /href="\/f\/demo-family\/devices\/demo-device\/settings"/);
  const stats = statsPage({ ...demoStats(), demo: false });
  assert.match(stats, /export\?format=json/);
  assert.match(stats, /export\?format=csv/);
});

test("only the invented page asks search engines to stay away", () => {
  assert.match(layout({ title: "Demo", body: "", noindex: true }), /<meta name="robots" content="noindex">/);
  assert.doesNotMatch(layout({ title: "Sign in", body: "" }), /name="robots"/);
});
