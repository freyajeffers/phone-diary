import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

// `index.js` serves at import time, so the routes cannot be imported by a test. What can
// be checked is the rule the routes have to follow: a page whose path names a family and
// a device reads that device *inside that family*. Row-level security is not the answer
// here — a parent who belongs to two households may read a phone in either one — so a
// lookup by id alone renders the other household's phone under this family's name,
// navigation and controls.
const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "../src/index.js"), "utf8");

/**
 * Every `GET /f/:familyId/devices/:deviceId…` handler, as `{route, body}`.
 *
 * Found by the route prefix rather than by a remembered list, so a page added later is
 * covered by this test the moment it exists.
 *
 * @returns {Array<{route: string, body: string}>}
 */
function devicePages() {
  const pages = [];
  const needle = 'app.get("/f/:familyId/devices/:deviceId';
  let from = 0;
  for (;;) {
    const start = source.indexOf(needle, from);
    if (start < 0) return pages;
    const close = source.indexOf("\n});", start);
    assert.ok(close > start, "a route handler should close");

    const head = source.slice(start, source.indexOf("\n", start));
    pages.push({
      route: head.slice(head.indexOf('"') + 1, head.lastIndexOf('"')),
      body: source.slice(start, close),
    });
    from = close;
  }
}

/** The two shapes the rule is written in: the helper, and the inline comparison. */
const FAMILY_SCOPED = [/deviceInFamily\(/, /\.family_id !== family\.id/];

test("every page that names a device resolves it inside the family in the path", () => {
  const pages = devicePages();
  assert.ok(pages.length >= 9, `found ${pages.length} device pages; the route scan is broken`);

  for (const { route, body } of pages) {
    assert.ok(
      FAMILY_SCOPED.some((rule) => rule.test(body)),
      `${route} reads a device without checking it belongs to the family in the path`,
    );
  }
});

test("a device read by id alone is never enough", () => {
  for (const { route, body } of devicePages()) {
    if (!/getDevice\(/.test(body)) continue;
    assert.ok(
      FAMILY_SCOPED.some((rule) => rule.test(body)),
      `${route} calls getDevice() and never compares the family afterwards`,
    );
  }
});

test("the managed-phone page and the Device Owner page are family-scoped (T47)", () => {
  const pages = devicePages();
  for (const route of ["/f/:familyId/devices/:deviceId/managed", "/f/:familyId/devices/:deviceId/owner"]) {
    const page = pages.find((candidate) => candidate.route === route);
    assert.ok(page, `${route} should exist`);
    assert.match(page.body, /deviceInFamily\(/, `${route} must ask for the device within this family`);
    assert.doesNotMatch(page.body, /await getDevice\(/, `${route} must not read the device by id alone`);
  }
});

test("a device that is not this family's is a 404, not a rendering", () => {
  const pages = devicePages();
  const owner = pages.find((page) => page.route === "/f/:familyId/devices/:deviceId/owner");
  assert.match(owner.body, /if \(!device\) return c\.notFound\(\)/, "/owner answers an unknown device with 404");

  const managed = pages.find((page) => page.route === "/f/:familyId/devices/:deviceId/managed");
  assert.match(managed.body, /if \(!device\) return html\([\s\S]*?404\)/, "/managed answers an unknown device with a 404 page");
  assert.match(managed.body, /not part of this family/, "and says which rule it did not meet");
});
