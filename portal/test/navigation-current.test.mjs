import assert from "node:assert/strict";
import test from "node:test";

import { layout } from "../src/views.js";
import { accountSubNav, deviceNavigation } from "../src/views/frame.js";

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Child phone" };

/** @param {string} html @param {string} label */
function navBody(html, label) {
  const escaped = label.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const body = html.match(new RegExp(`<nav[^>]*aria-label="${escaped}"[^>]*>([\\s\\S]*?)</nav>`))?.[1];
  assert.ok(body, `${label} navigation should render`);
  return body;
}

/** @param {string} nav */
function links(nav) {
  return [...nav.matchAll(/<a href="([^"]+)"([^>]*)>([\s\S]*?)<\/a>/g)].map(([, href, attrs, content]) => ({
    href,
    attrs,
    content,
  }));
}

/** @param {{href: string, attrs: string}[]} entries */
function current(entries) {
  return entries.filter((entry) => /\baria-current="page"/.test(entry.attrs));
}

test("family navigation marks exactly its active destination and omits the attribute on inactive links", () => {
  const destinations = {
    overview: `/f/${family.id}`,
    requests: `/f/${family.id}/requests`,
    household: `/f/${family.id}/household`,
    reports: `/f/${family.id}/reports`,
    integrity: `/f/${family.id}/audit`,
  };

  for (const [key, href] of Object.entries(destinations)) {
    const html = layout({ title: "Family", familyId: family.id, current: key, body: "" });
    const navs = [...html.matchAll(/<nav[^>]*aria-label="Family navigation"[^>]*>([\s\S]*?)<\/nav>/g)].map((m) => m[1]);
    assert.equal(navs.length, 2, `${key} should render both mobile drawer and desktop bar navigation`);
    for (const body of navs) {
      const entries = links(body);
      const marked = current(entries);
      assert.equal(marked.length, 1, `${key} should have one current link`);
      assert.equal(marked[0].href, href, `${key} should mark its own link`);
      assert.ok(
        entries.filter((entry) => entry.href !== href).every((entry) => !/\baria-current=/.test(entry.attrs)),
        `${key} should leave inactive links unmarked`,
      );
    }
  }
});

test("unknown and nested family keys do not guess a current page from a URL", () => {
  for (const key of ["devices/device-1/stats", "not-a-route"]) {
    const entries = links(navBody(layout({ title: "Family", familyId: family.id, current: key, body: "" }), "Family navigation"));
    assert.equal(current(entries).length, 0, `${key} should not claim an unrelated family link`);
  }
});

test("phone navigation marks the nested page only, with a named landmark and accessible link text", () => {
  const expected = {
    status: `/f/${family.id}/devices/${device.id}`,
    limits: `/f/${family.id}/devices/${device.id}/policy`,
    stats: `/f/${family.id}/devices/${device.id}/stats`,
    advanced: `/f/${family.id}/devices/${device.id}/policy/advanced`,
    calendar: `/f/${family.id}/devices/${device.id}/calendar`,
    diary: `/f/${family.id}/devices/${device.id}/diary`,
    calls: `/f/${family.id}/devices/${device.id}/calls`,
    sms: `/f/${family.id}/devices/${device.id}/sms`,
    files: `/f/${family.id}/devices/${device.id}/files`,
  };

  for (const [key, href] of Object.entries(expected)) {
    const entries = links(navBody(deviceNavigation(family, device, key), "Phone navigation"));
    const marked = current(entries);
    assert.equal(marked.length, 1, `${key} should have one current link`);
    assert.equal(marked[0].href, href, `${key} should mark its own nested link`);
    assert.ok(entries.every((entry) => entry.href === href || !/\baria-current=/.test(entry.attrs)));
  }

  const calls = deviceNavigation(family, device, "calls");
  assert.match(calls, /aria-label="Phone navigation"/);
  assert.match(calls, />Calls<\/a>/);
});

test("account navigation marks a nested page without changing the link's accessible name", () => {
  const entries = links(navBody(accountSubNav("passkeys"), "Account navigation"));
  const marked = current(entries);
  assert.equal(marked.length, 1);
  assert.equal(marked[0].href, "/account/passkeys");
  assert.equal(marked[0].content, "Passkeys");
  assert.ok(entries.some((entry) => entry.href === "/account" && !/\baria-current=/.test(entry.attrs)));
});

test("the Requests badge remains part of one spoken link name", () => {
  const entries = links(navBody(layout({ title: "Requests", familyId: family.id, current: "requests", pendingAsksCount: 2, body: "" }), "Family navigation"));
  const requests = entries.find((entry) => entry.href === `/f/${family.id}/requests`);
  assert.ok(requests);
  const spoken = requests.content
    .replace('<span class="pill" aria-hidden="true">2</span>', "")
    .replace('<span class="sr-only">(2 pending)</span>', "(2 pending)");
  assert.equal(spoken, "Requests (2 pending)");
});
