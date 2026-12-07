import assert from "node:assert/strict";
import test from "node:test";
import vm from "node:vm";

import { PORTAL_REFRESH_JS } from "../src/assets.js";
import { deviceLiveFragment } from "../src/views.js";

/**
 * The refresh asset is a string the browser runs, so the only honest way to test what
 * it does is to run it. This is the smallest DOM the script touches: the status line,
 * the element carrying the refresh URL, the fragments being replaced, and a parsed
 * document that hands back the replacement markup.
 */
function detailsNode({ id = "", summary = "", key = null, open = false } = {}) {
  return {
    id,
    open,
    getAttribute: (name) => (name === "data-details-key" ? key : null),
    querySelector: (selector) =>
      selector === ":scope > summary" ? { textContent: summary } : null,
    querySelectorAll: () => [],
  };
}

function targetNode(id, details = []) {
  const node = {
    replacement: null,
    getAttribute: (name) => (name === "data-refresh-target" ? id : null),
    contains: () => false,
    querySelectorAll: (selector) => (selector === "details" ? details : []),
    replaceWith(next) {
      node.replacement = next;
    },
  };
  return node;
}

function runRefresh({ response, targets = [], replacements = {}, marker = true }) {
  const timers = [];
  const fetchCalls = [];
  // What the server sends: an empty region, hidden, waiting for the script that fills it.
  const status = { textContent: "", hidden: true };
  const urlHolder = marker
    ? {
        getAttribute: (name) =>
          name === "data-refresh-url" ? "/f/family-1/devices/device-1/live" : null,
      }
    : null;
  const parsed = {
    querySelector: (selector) => {
      const match = /^\[data-refresh-target="(.*)"\]$/.exec(selector);
      return (match && replacements[match[1]]) || null;
    },
  };

  const sandbox = {
    document: {
      hidden: false,
      activeElement: null,
      querySelector: (selector) => {
        if (selector === "[data-refresh-url]") return urlHolder;
        if (selector === "[data-refresh-status]") return status;
        return null;
      },
      querySelectorAll: (selector) => (selector === "[data-refresh-target]" ? targets : []),
      addEventListener: () => {},
    },
    DOMParser: class {
      parseFromString() {
        return parsed;
      }
    },
    CSS: { escape: (value) => String(value) },
    fetch: async (url, options) => {
      fetchCalls.push({ url, options });
      return response;
    },
    setTimeout: (fn, ms) => {
      timers.push({ fn, ms });
      return timers.length;
    },
    clearTimeout: () => {},
    console,
  };

  vm.runInNewContext(PORTAL_REFRESH_JS, sandbox);
  return { timers, status, fetchCalls };
}

test("the refresh asset is JavaScript the browser can parse", () => {
  // A parse check only: the source is this repository's own constant, never input.
  assert.doesNotThrow(() => new vm.Script(PORTAL_REFRESH_JS));
});

test("the script announces the enhancement itself, after the page has opted in", () => {
  const { timers, status } = runRefresh({
    response: { type: "basic", status: 200, ok: true, text: async () => "<html></html>" },
  });

  // The server ships the region hidden and says nothing about refreshing; the sentence a
  // parent reads is written by the code that then does the refreshing.
  assert.equal(status.hidden, false);
  assert.match(status.textContent, /Live updates are on/);
  assert.match(status.textContent, /every 15 seconds/);
  assert.equal(timers.length, 1);
});

test("a page with no opt-in marker is left completely alone", () => {
  const { timers, status, fetchCalls } = runRefresh({
    response: { type: "basic", status: 200, ok: true, text: async () => "<html></html>" },
    marker: false,
  });

  assert.equal(timers.length, 0, "no marker means no polling and no timer");
  assert.equal(fetchCalls.length, 0);
  assert.equal(status.textContent, "", "the region stays empty, as the server sent it");
  assert.equal(status.hidden, true, "and it stays hidden rather than claiming anything");
});

test("an expired session stops the refresh instead of claiming a fresh one", async () => {
  // What fetch actually hands back for a 303 to /sign-in under redirect: "manual".
  const { timers, status, fetchCalls } = runRefresh({
    response: { type: "opaqueredirect", status: 0, ok: false, redirected: false },
  });
  assert.equal(timers.length, 1, "the first refresh should be scheduled");

  await timers[0].fn();

  assert.equal(fetchCalls.length, 1);
  assert.equal(fetchCalls[0].options.redirect, "manual", "the redirect must not be followed");
  assert.equal(fetchCalls[0].options.credentials, "same-origin");
  assert.equal(fetchCalls[0].options.cache, "no-store");
  assert.match(status.textContent, /session expired/i);
  assert.doesNotMatch(status.textContent, /Updated just now/);
  assert.equal(timers.length, 1, "a dead session must stop polling, not keep retrying");
});

test("a redirect that arrives as a visible 3xx stops the refresh too", async () => {
  const { timers, status, fetchCalls } = runRefresh({
    response: { type: "basic", status: 303, ok: false, redirected: true, url: "/sign-in" },
  });

  await timers[0].fn();

  assert.equal(fetchCalls.length, 1);
  assert.match(status.textContent, /session expired/i);
  assert.doesNotMatch(status.textContent, /Updated just now/);
  assert.equal(timers.length, 1);
});

test("a 401 still ends the refresh with the sign-in sentence", async () => {
  const { timers, status } = runRefresh({
    response: { type: "basic", status: 401, ok: false, redirected: false },
  });

  await timers[0].fn();

  assert.match(status.textContent, /session expired/i);
  assert.equal(timers.length, 1);
});

test("a 304 is not a redirect: the refresh retries instead of ending the session", async () => {
  const { timers, status } = runRefresh({
    response: { type: "basic", status: 304, ok: false, redirected: false },
  });

  await timers[0].fn();

  assert.doesNotMatch(status.textContent, /session expired|Updated just now/);
  assert.match(status.textContent, /will retry/i);
  assert.equal(timers.length, 2, "a failed refresh should be rescheduled");
});

test("a live fragment keeps the panels the parent had open", async () => {
  const current = targetNode("device-live-summary", [
    detailsNode({ summary: "Phone details", open: true }),
    detailsNode({ summary: "Start over on this phone", open: false }),
  ]);
  const nextOpen = detailsNode({ summary: "Phone details" });
  const nextShut = detailsNode({ summary: "Start over on this phone" });
  const next = targetNode("device-live-summary", [nextOpen, nextShut]);

  const { timers, status } = runRefresh({
    response: { type: "basic", status: 200, ok: true, text: async () => "<html></html>" },
    targets: [current],
    replacements: { "device-live-summary": next },
  });

  await timers[0].fn();

  assert.match(status.textContent, /Updated just now/);
  assert.equal(current.replacement, next, "the fragment should be replaced");
  assert.equal(nextOpen.open, true, "an open panel must stay open");
  assert.equal(nextShut.open, false, "a closed panel must stay closed");
});

test("an open panel is matched by id or explicit key, not just its summary", async () => {
  const current = targetNode("device-live-commands", [
    detailsNode({ id: "recent-commands", open: true }),
    detailsNode({ key: "advanced", open: true }),
  ]);
  const nextById = detailsNode({ id: "recent-commands" });
  const nextByKey = detailsNode({ key: "advanced" });
  const next = targetNode("device-live-commands", [nextById, nextByKey]);

  const { timers } = runRefresh({
    response: { type: "basic", status: 200, ok: true, text: async () => "<html></html>" },
    targets: [current],
    replacements: { "device-live-commands": next },
  });

  await timers[0].fn();

  assert.equal(nextById.open, true);
  assert.equal(nextByKey.open, true);
});

test("the live fragment still carries the hooks this script refreshes", () => {
  const html = deviceLiveFragment({
    device: { id: "device-1", nickname: "Child phone", model: "Pixel", last_seen_at: null },
    family: { id: "family-1" },
    usageRows: [],
    usageDate: "2026-12-05",
    usageIsToday: true,
    usageStatus: "empty",
    usage: null,
    commands: [],
    installedApps: [],
    refreshUrl: "/f/family-1/devices/device-1/live",
  });

  assert.match(html, /data-refresh-url="\/f\/family-1\/devices\/device-1\/live"/);
  assert.match(html, /data-refresh-target="device-live-summary"/);
  assert.match(html, /data-refresh-target="device-live-commands"/);
});
