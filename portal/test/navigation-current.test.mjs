import assert from "node:assert/strict";
import test from "node:test";

import { THEMES, html } from "../src/routes/page-frame.js";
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
  };

  for (const [key, href] of Object.entries(destinations)) {
    const entries = links(navBody(layout({ title: "Family", familyId: family.id, current: key, body: "" }), "Family navigation"));
    const marked = current(entries);
    assert.equal(marked.length, 1, `${key} should have one current link`);
    assert.equal(marked[0].href, href, `${key} should mark its own link`);
    assert.ok(
      entries.filter((entry) => entry.href !== href).every((entry) => !/\baria-current=/.test(entry.attrs)),
      `${key} should leave inactive links unmarked`,
    );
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

/** @param {string} documentHtml */
function themeLinks(documentHtml) {
  return [...documentHtml.matchAll(/<a href="(\/theme\?set=[a-z-]+)"([^>]*)>/g)].map(([, href, attrs]) => ({
    href,
    attrs,
  }));
}

/** @param {string | undefined} theme */
function renderWithTheme(theme, page = layout({ title: "Home", familyId: family.id, current: "overview", body: "" })) {
  const ctx = {
    get: (/** @type {string} */ key) => (key === "theme" ? theme : undefined),
    html: (/** @type {string} */ body, status = 200) => ({ body, status }),
  };
  return html(ctx, page).body;
}

test("html() marks exactly one theme link with aria-current=\"true\" for every theme in THEMES", () => {
  for (const theme of THEMES) {
    const rendered = renderWithTheme(theme);
    const entries = themeLinks(rendered);
    assert.equal(entries.length, THEMES.size, `${theme}: expected all ${THEMES.size} theme links`);
    const marked = entries.filter((entry) => /\baria-current="true"/.test(entry.attrs));
    assert.equal(marked.length, 1, `${theme}: expected exactly one active theme link`);
    assert.equal(marked[0].href, `/theme?set=${theme}`, `${theme}: wrong active theme link`);
    assert.ok(
      entries.filter((entry) => entry.href !== `/theme?set=${theme}`).every((entry) => !/\baria-current=/.test(entry.attrs)),
      `${theme}: inactive theme links must remain unmarked`,
    );
    if (theme === "system") {
      assert.doesNotMatch(rendered, /<html[^>]*class="theme-/);
    } else {
      assert.match(rendered, new RegExp(`<html[^>]*class="theme-${theme}"`));
    }
  }
});

test("html() falls back to marking system when the theme is absent or invalid", () => {
  for (const invalid of [undefined, "", "neon", "constructor"]) {
    const rendered = renderWithTheme(invalid);
    const entries = themeLinks(rendered);
    const marked = entries.filter((entry) => /\baria-current="true"/.test(entry.attrs));
    assert.equal(marked.length, 1, `${String(invalid)}: expected one active theme link`);
    assert.equal(marked[0].href, "/theme?set=system", `${String(invalid)}: should fall back to system`);
    assert.doesNotMatch(rendered, /<html[^>]*class="theme-/);
  }
});

test("layout() accepts an optional theme parameter and html() normalizes pre-marked links", () => {
  const direct = layout({ title: "Home", body: "", theme: "oled" });
  const directMarked = themeLinks(direct).filter((entry) => /\baria-current="true"/.test(entry.attrs));
  assert.equal(directMarked.length, 1);
  assert.equal(directMarked[0].href, "/theme?set=oled");

  const normalized = renderWithTheme("hc-dark", direct);
  const normalizedMarked = themeLinks(normalized).filter((entry) => /\baria-current="true"/.test(entry.attrs));
  assert.equal(normalizedMarked.length, 1);
  assert.equal(normalizedMarked[0].href, "/theme?set=hc-dark");
});
