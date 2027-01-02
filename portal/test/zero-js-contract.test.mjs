// The zero-JS baseline, pinned at the source level.
//
// The parent portal is server-rendered HTML and must stay that way: a parent with scripts
// switched off — an old browser, a locked-down work laptop, a screen reader driver, a
// reader that mangles JavaScript — has to be able to read every fact and use every control.
// `PORTAL_REFRESH_JS` is the one exception, and it is an enhancement: the device page is
// complete without it, and it runs only where the server has opted in.
//
// This file holds the fast half of the guarantee (markup and script text, no browser). The
// slow half — every page rendered in Chromium with scripts off and again with them on, the
// two compared — lives in `test/nojs/zero-js-parity.test.mjs` and runs in the CI gate
// beside the accessibility layers.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import { PORTAL_REFRESH_JS } from "../src/assets.js";
import {
  LIVE_REFRESH_SCRIPT_URL,
  LIVE_REFRESH_SCRIPT_URL as scriptUrl,
  deviceControlsPage,
  deviceLiveFragment,
  devicePage,
  layout,
  liveRefreshScript,
  liveRefreshUrl,
} from "../src/views.js";
import { RENDERS } from "./a11y/pages.mjs";

/** The page as a browser with scripts off would read it: tags removed, entities left. */
const textOf = (html) => html.replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim();

const device = {
  id: "d1",
  family_id: "f1",
  nickname: "Sam's phone",
  last_seen_at: "2026-12-07T08:00:00Z",
  enrolled_at: "2026-11-01T00:00:00Z",
  enrollment_state: "active",
  info: {},
};

/** The smallest real device page: enough for the summary and the commands section. */
const page = (liveRefreshUrl) =>
  devicePage({
    device,
    policy: { current_revision: 1, state: "active" },
    revision: null,
    usageRows: [],
    commands: [],
    family: { id: "f1", name: "Household" },
    email: "parent@example.com",
    csrf: "token-1",
    liveRefreshUrl,
  });

test("one value produces both halves of the opt-in", () => {
  const url = liveRefreshUrl("f1", "d1");
  assert.equal(url, "/f/f1/devices/d1/live");
  assert.equal(scriptUrl, "/assets/device-refresh.js");

  // The marker goes in the page, the script tag in the frame, and both come from the URL.
  assert.match(liveRefreshScript(url), /<script src="\/assets\/device-refresh\.js" defer><\/script>/);
  assert.equal(liveRefreshScript(""), "", "a page that did not opt in gets no script at all");
  assert.equal(LIVE_REFRESH_SCRIPT_URL, "/assets/device-refresh.js");
});

test("the device route opts the page in through that one value", () => {
  // A source check because the pairing is the invariant: the route must not hand the
  // renderer a URL it does not also give the script tag, or the other way round.
  const route = readFileSync(new URL("../src/routes/device.js", import.meta.url), "utf8");
  assert.match(route, /const refreshUrl = liveRefreshUrl\(family\.id, device\.id\);/);
  // Overview and Controls & Safety opt into live refresh; Settings carries the countdown
  // and danger confirmation scripts paired with its recovery code and danger zone.
  assert.match(route, /scripts: liveRefreshScript\(refreshUrl\),/);
  assert.match(route, /scripts: countdownScript\(recoveryCode\) \+ dangerConfirmationScript\(\),/);
  assert.match(route, /liveRefreshUrl: refreshUrl,/);
  assert.doesNotMatch(route, /"\/assets\/device-refresh\.js"/, "the path may only live in live-refresh.js");
});

test("a device page that opts in carries the hooks, an empty hidden status, and a noscript", () => {
  const html = page("/f/f1/devices/d1/live");

  assert.match(html, /data-refresh-url="\/f\/f1\/devices\/d1\/live"/);
  assert.match(html, /data-refresh-status data-enhance-only/);
  // The status region is shipped hidden and empty: with no script there is nothing true
  // to put in it.
  const status = html.match(/<p[^>]*data-refresh-status[^>]*>([\s\S]*?)<\/p>/)?.[0] ?? "";
  assert.match(status, /\shidden/);
  assert.equal(textOf(status.replace(/<\/?p[^>]*>/g, "")), "");

  const noscript = html.match(/<noscript>([\s\S]*?)<\/noscript>/)?.[1] ?? "";
  assert.match(noscript, /does not update itself/i);
  assert.match(noscript, /Reload/i);
  assert.doesNotMatch(noscript, /<script/i, "the fallback must not smuggle a script back in");
});

test("a device page that does not opt in carries none of the enhancement", () => {
  const html = page("");
  assert.doesNotMatch(html, /data-refresh-url/);
  assert.doesNotMatch(html, /data-refresh-status/);
  assert.doesNotMatch(html, /data-enhance-only/);
  assert.doesNotMatch(html, /device-refresh\.js/);
  assert.doesNotMatch(html, /<noscript>/);
});

test("no rendered page prints a sentence only the script can make true", () => {
  // The claim belongs to the code that keeps it. If this phrase reappears in markup, a
  // browser with scripts off is being told about a refresh nothing will perform.
  for (const render of RENDERS) {
    assert.doesNotMatch(render.html, /Live updates are on/, `${render.name} claims a live refresh`);
    assert.doesNotMatch(render.html, /Live data refresh is active/, `${render.name} claims a live refresh`);
  }
  // And the renderer's own source must not carry it either.
  const renderer = readFileSync(new URL("../src/views/pages-device.js", import.meta.url), "utf8");
  assert.doesNotMatch(renderer, /Live updates are on/);
});

test("every enhancement-only region the server sends reads as nothing at all", () => {
  // A script may only fill voids the server declared: an empty or hidden element. Anything
  // else is content the script is supplying, which a browser without it never receives.
  const pages = [...RENDERS.map((render) => render.html), page("/f/f1/devices/d1/live")];
  let seen = 0;
  for (const html of pages) {
    for (const match of html.matchAll(/<(\w+)([^>]*\sdata-enhance-only[^>]*)>([\s\S]*?)<\/\1>/g)) {
      seen += 1;
      const [tag, , attrs, inner] = match;
      const hidden = /\shidden(\s|$|>)/.test(attrs);
      const empty = textOf(inner) === "";
      assert.ok(hidden || empty, `enhancement-only element must ship hidden or empty: ${tag}`);
    }
  }
  assert.ok(seen >= 5, "the device status region and the auth boxes carry the marker");
});

test("every refresh target already has server-rendered content", () => {
  // The script replaces a region with a newer copy of itself. A target that only the
  // fragment could fill would be an empty hole to a browser with scripts off.
  const controls = deviceControlsPage({
    device,
    policy: { current_revision: 1, state: "active" },
    revision: null,
    commands: [],
    family: { id: "f1", name: "Household" },
    csrf: "token-1",
    liveRefreshUrl: "/f/f1/devices/d1/live",
  });
  const cases = [
    { name: "overview", html: page("/f/f1/devices/d1/live"), expected: 1 },
    { name: "controls", html: controls, expected: 1 },
    { name: "fragment", html: deviceLiveFragment({ device, family: { id: "f1" }, refreshUrl: "/f/f1/devices/d1/live" }), expected: 2 },
  ];
  for (const { name, html, expected } of cases) {
    const targets = html.match(/<section[^>]*data-refresh-target="[^"]+"[^>]*>[\s\S]*?<\/section>/g) ?? [];
    assert.equal(targets.length, expected, `${name} should expose ${expected} refresh target(s)`);
    for (const section of targets) {
      assert.ok(textOf(section).length > 0, `empty refresh target: ${section.slice(0, 80)}`);
    }
  }
});

test("the script writes to one region and never invents content", () => {
  assert.match(PORTAL_REFRESH_JS, /if \(!initial\) return;/, "it must bail without the opt-in marker");
  assert.match(PORTAL_REFRESH_JS, /status\.textContent = message;/);
  assert.match(PORTAL_REFRESH_JS, /current\.replaceWith\(next\);/);
  assert.match(PORTAL_REFRESH_JS, /recentlyScrolled\(\)/, "refresh waits for scrolling to stop");
  assert.match(PORTAL_REFRESH_JS, /globalThis\.scrollTo\(\{ top: scrollY/, "refresh restores the scroll position");
  // Content only ever arrives from the fetched fragment; the script has no data of its own.
  assert.doesNotMatch(PORTAL_REFRESH_JS, /innerHTML|outerHTML|insertAdjacentHTML|document\.write/);
  assert.doesNotMatch(PORTAL_REFRESH_JS, /localStorage|sessionStorage/);
  // And it never touches anything outside the two documented hooks.
  const selectors = [...PORTAL_REFRESH_JS.matchAll(/querySelector(?:All)?\("([^"]+)"/g)].map((m) => m[1]);
  assert.deepEqual(
    [...new Set(selectors)].sort(),
    ["[data-refresh-status]", "[data-refresh-target]", "[data-refresh-url]", "details", ":scope > summary"].sort(),
    "the script's selectors are the opt-in marker, its two hooks, and the panel state it preserves",
  );
});

test("the layout frame has somewhere for the script tag and nowhere else", () => {
  // The frame appends whatever the route passes; it must not add a script of its own.
  const frame = layout({ title: "Device", body: page("/f/f1/devices/d1/live"), email: "p@example.com" });
  assert.doesNotMatch(frame, /<script/i, "layout() renders no script unless the route asks for one");
  assert.match(frame, /<main id="main-content">/);
});
