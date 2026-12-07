// @ts-check
import assert from "node:assert/strict";
import { after, before, test } from "node:test";

import pa11y from "pa11y";

import { launchBrowser } from "./browser.mjs";
import { RENDERS } from "./pages.mjs";
import { serveRenders } from "./serve.mjs";

// Layer 3 of the accessibility gate: Pa11y.
//
// Pa11y is not a second copy of axe — it is the same engine driven through its own
// pipeline, with its own notion of what a page is (it waits for the load event, applies
// WCAG2AA, and reports what it finds in a shape CI readers expect). Running both is
// deliberate: axe is pinned to the tags this repository chose, while Pa11y brings the
// standard as its authors define it, so a rule that changes meaning upstream surfaces
// here even though the axe gate was not changed.
//
// The ceiling is errors. Warnings are printed and do not fail the build: they are the
// "should" half of WCAG and Pa11y's own heuristics, and a gate that fails on them teaches
// people to add an exception rather than to fix a page. Errors are the "must" half.
//
// `levelCapWhenNeedsReview: "warning"` is the one option this gate sets against Pa11y's
// default. axe returns a third category besides pass and fail — "incomplete", meaning a
// machine could not tell — and Pa11y's default promotes those to errors. The case that
// forced it is every chart on the stats page: axe reports each SVG `<text>` label as
// `imgNode`, because the label is inside an inline drawing and a drawing is an image, so
// it cannot measure the ink. That is not a finding, and failing on it would mean failing
// every release for a sentence the tool cannot write. Capping it at warning keeps the
// measurement where axe can make one (the HTML text, which is most of the product) and
// prints what it could not: the chart's own colours are held to WCAG by
// `theme-tokens.test.mjs`, which measures each token pair in all five themes.

/** @type {import("puppeteer-core").Browser} */
let browser;
/** @type {Awaited<ReturnType<typeof serveRenders>>} */
let site;

before(async () => {
  site = await serveRenders();
  browser = await launchBrowser();
});

after(async () => {
  await browser?.close();
  await site?.close();
});

/**
 * @param {string} url
 * @returns {Promise<import("pa11y").Result>}
 */
function audit(url) {
  return pa11y(url, {
    // One browser for the whole file: a launch per page would dominate the runtime, and
    // Pa11y's own default would download a browser this gate does not need.
    browser,
    standard: "WCAG2AA",
    runners: ["axe"],
    includeNotices: false,
    includeWarnings: true,
    levelCapWhenNeedsReview: "warning",
    timeout: 60_000,
  });
}

for (const [index, render] of RENDERS.entries()) {
  test(`pa11y: ${render.name}`, async () => {
    const result = await audit(site.url(index));
    const errors = result.issues.filter((issue) => issue.type === "error");
    const described = errors.map((issue) => `${issue.code} ${issue.selector}: ${issue.message}`).join("\n");
    assert.equal(errors.length, 0, `${render.name}: ${errors.length} WCAG error(s)\n${described}`);
  });
}

test("negative control: pa11y catches an image with no alternative text", async () => {
  const result = await pa11y(site.control("/control/image-alt"), {
    browser,
    standard: "WCAG2AA",
    runners: ["axe"],
    includeNotices: false,
    levelCapWhenNeedsReview: "warning",
    timeout: 60_000,
  });
  assert.ok(
    result.issues.some((issue) => issue.code === "image-alt" && issue.type === "error"),
    `pa11y should refuse an image with no alt text; got ${JSON.stringify(result.issues.map((issue) => issue.code))}`,
  );
});
