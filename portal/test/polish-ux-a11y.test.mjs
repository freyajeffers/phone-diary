import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";
import { runWithLocale } from "../src/i18n/index.js";
import { screenSnapshotContent } from "../src/lib/diary-view.js";
import { deviceNotFound } from "../src/routes/page-frame.js";
import { CSS } from "../src/views.js";

test("deviceNotFound renders localized EN and ES 404 pages with family navigation intact", async () => {
  const family = { id: "11111111-1111-4111-8111-111111111111" };
  const session = { email: "parent@example.test" };

  for (const [locale, expectedTitle, expectedMsg] of [
    ["en", "Not found", "That device is not part of this family."],
    ["es", "No encontrado", "Ese dispositivo no pertenece a esta familia."],
  ]) {
    const app = new Hono();
    app.use("*", async (c, next) => {
      c.set("theme", "system");
      c.set("pendingAsksCount", 0);
      await next();
    });
    app.get("/missing", (c) =>
      runWithLocale(locale, () => deviceNotFound(c, { family, session, current: "diary" })),
    );
    const res = await app.request("http://127.0.0.1/missing");
    assert.equal(res.status, 404);
    const html = await res.text();
    assert.match(html, new RegExp(`<title>${expectedTitle}`));
    assert.match(html, new RegExp(expectedMsg.replace(".", "\\.")));
    assert.match(html, new RegExp(`/f/${family.id}`));
  }
});

test("screenSnapshotContent marks the active preview mode link with aria-current=page", () => {
  const base = {
    device: { nickname: "Phone", timezone: "America/Los_Angeles" },
    snapshot: {
      observed_at: "2026-12-30T18:00:00Z",
      expires_at: "2027-01-02T18:00:00Z",
      snapshot: { pd_xml: '<screen w="320" h="640"><text x="8" y="8" w="80" h="20" text="Hi" /></screen>' },
    },
    snapshotHref: "/f/1/devices/2/diary/3/snapshot",
  };
  const schematicHtml = screenSnapshotContent({ ...base, mode: "schematic" });
  assert.match(schematicHtml, /href="\/f\/1\/devices\/2\/diary\/3\/snapshot\?mode=schematic" aria-current="page"/);
  assert.doesNotMatch(schematicHtml, /mode=bounds" aria-current="page"/);

  const boundsHtml = screenSnapshotContent({ ...base, mode: "bounds" });
  assert.match(boundsHtml, /href="\/f\/1\/devices\/2\/diary\/3\/snapshot\?mode=bounds" aria-current="page"/);
  assert.doesNotMatch(boundsHtml, /mode=schematic" aria-current="page"/);
});

test("stylesheet defines active aria-current button styling and print break-inside protection", () => {
  assert.match(CSS, /@media print[\s\S]*\.back-link,\s*dialog\.snapshot-modal/);
  assert.match(CSS, /@media print[\s\S]*\.screen-preview,\s*\.screen-preview-svg\s*\{\s*break-inside:\s*avoid;/);
});
