// @ts-check
// The pages the visual matrix photographs, served the way the portal serves them.
//
// The accessibility layers already serve every render over HTTP (`../a11y/serve.mjs`) with
// the real stylesheet at `/assets/portal.css`, so the visual layer reuses that server rather
// than growing a second fixture pipeline that could disagree with the first. What it adds is
// the two things a screenshot needs and an audit does not:
//
//   * a fixed clock, so "7 hours ago" does not become "8 hours ago" between runs
//     (`./freeze-time.mjs` is imported first, before any fixture is rendered);
//   * a name-addressed page list, because a matrix reads better as
//     "device in dark at 200%" than as `/page/22`.

import "./freeze-time.mjs";

import { RENDERS } from "../a11y/pages.mjs";
import { serveRenders } from "../a11y/serve.mjs";

/**
 * The four pages, one per layout archetype. Four rather than forty because the a11y layers
 * already audit the markup of every page: what a screenshot adds is layout under themes,
 * widths and type sizes, and that is a property of the archetype — cards, a dense detail
 * page with tables and forms, the policy editor, the diary — not of every branch of every
 * page.
 */
export const VISUAL_PAGES = Object.freeze([
  { name: "overview", slug: "overview" },
  { name: "device", slug: "device" },
  { name: "policy", slug: "policy" },
  { name: "diary", slug: "diary" },
]);

/** The five modes the product ships, named as the stylesheet names them. */
export const THEMES = Object.freeze(["light", "dark", "oled", "hc-light", "hc-dark"]);

/** 100% and the 200% the plan's gate names. */
export const FONT_SCALES = Object.freeze([1, 2]);

/**
 * Serve the chosen pages and return a URL for each.
 *
 * The server binds port 0, so two runs can coexist and a stale port cannot make the gate
 * pass against yesterday's markup.
 */
export async function serveVisual() {
  const indexes = new Map();
  for (const page of VISUAL_PAGES) {
    const index = RENDERS.findIndex((render) => render.name === page.name);
    if (index < 0) throw new Error(`the visual matrix names a page that is not rendered: ${page.name}`);
    indexes.set(page.slug, index);
  }
  const server = await serveRenders();
  return {
    /** @param {string} slug one of VISUAL_PAGES' slugs */
    url: (slug) => {
      const index = indexes.get(slug);
      if (index === undefined) throw new Error(`no such visual page: ${slug}`);
      return server.url(index);
    },
    close: server.close,
  };
}
