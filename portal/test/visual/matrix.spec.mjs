// @ts-check
/*
 * The matrix itself: every page, in every theme, at every width, at 100% and 200% type.
 *
 * A screenshot answers one question the source-level tests cannot: what does this page look
 * like once five colour tokens, three widths and a doubled font size are all in play at once.
 * The comparison is exact (config: maxDiffPixels 0) because the inputs are fixed — fixture
 * markup, real stylesheet, frozen clock, pinned browser. A changed pixel is a changed page.
 *
 * Each capture is preceded by a measurement, for the same reason the Android matrix asserts
 * as well as photographs: a golden that was re-recorded without reading it is not a gate. The
 * measurement here is horizontal overflow, which is what 200% type actually breaks — a table,
 * a chip row or a long package name that refuses to wrap. `scrollWidth` is read from the
 * document element, so a child that overflows the page reports it even when the page clips.
 */

import { expect, test } from "@playwright/test";

import { FONT_SCALES, THEMES, VISUAL_PAGES, serveVisual } from "./fixture-server.mjs";

/** @type {Awaited<ReturnType<typeof serveVisual>>} */
let server;

test.beforeAll(async () => {
  server = await serveVisual();
});

test.afterAll(async () => {
  await server.close();
});

/**
 * Which type sizes a theme is photographed at.
 *
 * Every theme is held to the 200% the plan names; the light theme — the one a parent who has
 * not chosen anything actually sees — is also photographed at 100%, so a regression in the
 * default rendering is not hidden behind the larger-type gate. The other four themes at 100%
 * would be 48 more images of the same layout in different colours, and the colour claims are
 * already measured by `theme-tokens.test.mjs` and the axe layer.
 * @param {string} theme
 */
function scalesFor(theme) {
  return theme === "light" ? FONT_SCALES : FONT_SCALES.filter((scale) => scale === 2);
}

for (const page of VISUAL_PAGES) {
  for (const theme of THEMES) {
    for (const scale of scalesFor(theme)) {
      const percent = scale * 100;
      test(`${page.slug} — ${theme} — ${percent}% type`, async ({ page: tab }) => {
        await tab.goto(server.url(page.slug));
        // The theme is a class on <html>, which is exactly how the header's switcher applies
        // it; setting the same class is a real render, not a stylesheet swap.
        await tab.evaluate(
          ([name, size]) => {
            document.documentElement.classList.add(`theme-${name}`);
            if (size !== 1) document.documentElement.style.fontSize = `${size * 100}%`;
          },
          [theme, scale],
        );
        // Web fonts are not used, but a page is only stable once the browser says its fonts
        // are ready and a frame has been produced with the new root size.
        await tab.evaluate(() => document.fonts.ready);
        await tab.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => resolve(undefined))));

        const overflow = await tab.evaluate(() => ({
          scroll: document.documentElement.scrollWidth,
          client: document.documentElement.clientWidth,
        }));
        expect(
          overflow.scroll,
          `${page.slug} overflows horizontally in ${theme} at ${percent}% type: ` +
            `${overflow.scroll}px of content in a ${overflow.client}px window`,
        ).toBeLessThanOrEqual(overflow.client + 1);

        // The viewport, scrolled to the content: a photograph of the top of the document at
        // 200% on a 320px phone is a photograph of the header, and a full-height element
        // capture of a long page is a 10,000px image that nobody reviews and git resents.
        // Scrolling to <main> puts the page under review in the frame; the header is still
        // held by the overflow assertion above, which measures the whole document.
        await tab.locator("main").scrollIntoViewIfNeeded();
        await expect(tab).toHaveScreenshot(`${page.slug}-${theme}-${percent}.png`);
      });
    }
  }
}
