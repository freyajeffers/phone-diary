// @ts-check
// Pin the clock for the visual fixtures.
//
// Every fixture page prints relative times — "7 hours ago", "2 days ago" — computed when the
// render is built from `Date.now()`. A screenshot of that page changes every hour of the day,
// which would turn the visual matrix into a test that fails on its own between runs rather
// than when the layout changes. Freezing the clock at the instant the fixtures already use
// for their newest event makes the images depend on the markup and the stylesheet alone.
//
// This module must be imported *before* anything that renders a fixture: ES modules evaluate
// their imports in source order, so a bare `import "./freeze-time.mjs"` at the top of the
// fixture server pins `Date` before `views.js` builds its first page.

export const FIXED_TIME_ISO = "2026-12-06T18:00:00Z";
export const FIXED_NOW_MS = Date.parse(FIXED_TIME_ISO);

/** The browser-side equivalent of the server fixture clock, installed before navigation. */
export const BROWSER_CLOCK_SCRIPT = `
(() => {
  const fixedNow = ${FIXED_NOW_MS};
  const RealDate = Date;
  function FrozenDate(...args) {
    if (new.target) {
      return Reflect.construct(RealDate, args.length === 0 ? [fixedNow] : args, new.target);
    }
    return new RealDate(fixedNow).toString();
  }
  FrozenDate.now = () => fixedNow;
  FrozenDate.parse = RealDate.parse;
  FrozenDate.UTC = RealDate.UTC;
  FrozenDate.prototype = RealDate.prototype;
  Object.setPrototypeOf(FrozenDate, RealDate);
  globalThis.Date = FrozenDate;
})();
`;

const FIXED = FIXED_NOW_MS;
const RealDate = Date;

/**
 * A `Date` whose no-argument form answers the fixture instant.
 *
 * A function rather than a subclass: `new Date(...)` only needs a constructible callable
 * that returns a real Date, and every static (`parse`, `UTC`, `now`) is inherited by setting
 * the prototype, so code that calls `Date.parse` on a fixture string keeps working.
 *
 * @param {...unknown} args
 * @returns {Date}
 */
function FrozenDate(...args) {
  if (args.length === 0) return new RealDate(FIXED);
  // @ts-expect-error - the Date constructor's overloads cannot be expressed on a rest tuple
  return new RealDate(...args);
}

FrozenDate.now = () => FIXED;
Object.setPrototypeOf(FrozenDate, RealDate);

globalThis.Date = /** @type {DateConstructor} */ (/** @type {unknown} */ (FrozenDate));
