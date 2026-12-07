// @ts-check
// What "the same page with and without scripts" means, as data.
//
// The gate needs a question a browser can answer. "Does this page work without
// JavaScript?" is not measurable directly, so it is split into two that are:
//
//   1. The page a browser gets with scripts off has to stand on its own: real text, a
//      heading, every refresh target already filled, a CSRF token on every POST form, and
//      something to click.
//   2. Turning scripts on may only add. Nothing a parent could read or press may
//      disappear or be rewritten — an enhancement that replaces server content is not an
//      enhancement, it is content that was in the wrong place to begin with.
//
// A script is allowed to fill a space the server left empty and hidden (the live status
// region, the auth error box), which is why ("may only add", not "must not change").

/**
 * Read the page as a list of text entries and controls. Runs inside the browser, so it
 * uses the DOM and the computed style — an element hidden by the stylesheet counts as
 * hidden, not just one carrying the attribute.
 *
 * Returns every text node under `main`, whether it is visible, plus the page's forms,
 * controls and refresh targets. Deliberately not a screenshot or a hash: a finding has to
 * say which sentence moved.
 */
export const SNAPSHOT = () => {
  const norm = (/** @type {string|null} */ value) => (value || "").replace(/\s+/g, " ").trim();
  const main = document.querySelector("main");
  if (!main) return null;

  const hiddenBecause = (/** @type {Element|null} */ element) => {
    for (let node = element; node; node = node.parentElement) {
      if (node.hasAttribute("hidden")) return true;
      const style = getComputedStyle(node);
      if (style.display === "none" || style.visibility === "hidden") return true;
    }
    return false;
  };

  /** @type {{text: string, hidden: boolean, enhanceOnly: boolean}[]} */
  const entries = [];
  const walker = document.createTreeWalker(main, NodeFilter.SHOW_TEXT);
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    const text = norm(node.textContent);
    const parent = node.parentElement;
    if (!text || !parent) continue;
    // <noscript> is a fallback, not content: with scripts off its children are elements
    // and visible, with scripts on they are raw text and not rendered. Either way it is
    // held separately so a page is never compared with itself and differs.
    if (parent.closest("noscript")) continue;
    entries.push({
      text,
      hidden: hiddenBecause(parent),
      enhanceOnly: Boolean(parent.closest("[data-enhance-only]")),
    });
  }

  const visibleText = norm(entries.filter((entry) => !entry.hidden).map((entry) => entry.text).join(" "));

  // The way out a page offers when nothing else can run. With scripts on, these selectors
  // match nothing at all, which is the point.
  const fallbackControls = [...main.querySelectorAll("noscript a[href], noscript button, noscript input, noscript summary")].map(
    (control) => ({
      tag: control.tagName.toLowerCase(),
      label: norm(control.textContent) || control.getAttribute("href") || "",
    }),
  );

  return {
    visibleText,
    entries,
    fallbackControls,
    headings: [...main.querySelectorAll("h1, h2, h3, h4, h5, h6")]
      .filter((heading) => !heading.closest("noscript"))
      .map((heading) => ({
        level: Number(heading.tagName.slice(1)),
        text: norm(heading.textContent),
        hidden: hiddenBecause(heading),
      })),
    targets: [...main.querySelectorAll("[data-refresh-target]")].map((target) => ({
      id: target.getAttribute("data-refresh-target") || "",
      text: norm(target.textContent),
    })),
    forms: [...main.querySelectorAll("form")]
      .filter((form) => !form.closest("noscript"))
      .map((form) => ({
        action: form.getAttribute("action") || "",
        method: (form.getAttribute("method") || "get").toLowerCase(),
        csrf: Boolean(form.querySelector('input[name="csrf"]')),
      })),
    controls: [...main.querySelectorAll("a[href], button, input, select, textarea, summary")]
      // A control inside <noscript> is the fallback, already counted above; with scripts
      // on it does not exist, and counting it here would look like a control the script
      // removed.
      .filter((control) => !control.closest("noscript"))
      .map((control) => ({
        tag: control.tagName.toLowerCase(),
        label:
          norm(control.textContent) ||
          control.getAttribute("value") ||
          control.getAttribute("aria-label") ||
          control.getAttribute("name") ||
          "",
        hidden: hiddenBecause(control),
      })),
  };
};

/** A minimal floor, not the real test. The shortest page the portal renders is
 * "Choose a family" at 32 characters; a page that cannot manage 20 is not a page. The
 * substantive checks are the per-page ones below, and the comparison for the pages that
 * put their content behind a script. */
export const MIN_VISIBLE_TEXT = 20;

/**
 * The checks that apply to the page on its own, with scripts off.
 *
 * @param {any} snapshot from SNAPSHOT
 * @param {string} name
 * @returns {string[]} findings; empty means the page stands alone
 */
export function audit(snapshot, name) {
  if (!snapshot) return [`${name}: no <main> element`];
  const findings = [];
  const visible = (/** @type {any} */ entry) => !entry.hidden;

  if (snapshot.visibleText.length < MIN_VISIBLE_TEXT) {
    findings.push(
      `${name}: only ${snapshot.visibleText.length} characters are readable without scripts ` +
        `("${snapshot.visibleText}") — the rest is behind a script`,
    );
  }

  const headings = snapshot.headings.filter(visible);
  if (headings.length === 0) findings.push(`${name}: no visible heading without scripts`);
  if (!headings.some((/** @type {any} */ heading) => heading.level === 1)) {
    findings.push(`${name}: no visible h1 without scripts`);
  }

  for (const target of snapshot.targets.filter((/** @type {any} */ t) => !t.text)) {
    findings.push(`${name}: the refresh target "${target.id}" is empty until a script fills it`);
  }

  for (const form of snapshot.forms.filter((/** @type {any} */ f) => f.method === "post" && !f.csrf)) {
    findings.push(`${name}: POST ${form.action} has no CSRF token`);
  }

  // A <noscript> link is a real way out for exactly the reader this gate is about, so it
  // counts as a control even though a scripted browser never sees it.
  if (!snapshot.controls.some(visible) && snapshot.fallbackControls.length === 0) {
    findings.push(`${name}: nothing to click without scripts`);
  }

  // A page with no script has nothing that can refresh it, so it must not say otherwise.
  if (/Live updates are on|Live data refresh is active/.test(snapshot.visibleText)) {
    findings.push(`${name}: claims a live refresh a page without scripts cannot perform`);
  }

  return findings;
}

/**
 * What turning scripts on is allowed to do.
 *
 * Every entry the page showed with scripts off must still be there, and the page may only
 * grow: no sentence removed, no control lost, no refresh target renamed. New text is
 * allowed, because a script that fills an empty status region is doing its job — but it
 * can never be the only source of something the page already had.
 *
 * @param {any} before snapshot with scripts off
 * @param {any} after snapshot with scripts on
 * @param {string} name
 * @returns {string[]} findings; empty means scripts only added
 */
export function compare(before, after, name) {
  if (!before || !after) return [`${name}: one of the two renders is missing`];
  const findings = [];

  const shown = new Set(before.entries.filter((/** @type {any} */ e) => !e.hidden).map((/** @type {any} */ e) => e.text));
  const still = new Set(after.entries.map((/** @type {any} */ e) => e.text));
  for (const text of shown) {
    if (!still.has(text)) findings.push(`${name}: "${text}" disappears when scripts are on`);
  }

  // A script may only fill voids the server declared with data-enhance-only. Text that
  // appears anywhere else is content that was in the wrong place: a browser without the
  // script never gets it.
  const had = new Set(before.entries.map((/** @type {any} */ e) => e.text));
  for (const entry of after.entries) {
    if (entry.hidden || had.has(entry.text) || entry.enhanceOnly) continue;
    findings.push(`${name}: "${entry.text}" exists only when scripts run, outside an enhancement-only region`);
  }

  if (after.visibleText.length < before.visibleText.length) {
    findings.push(`${name}: scripts made the page shorter (${before.visibleText.length} → ${after.visibleText.length} characters)`);
  }

  const beforeForms = JSON.stringify(before.forms);
  const afterForms = JSON.stringify(after.forms);
  if (beforeForms !== afterForms) findings.push(`${name}: the forms differ with scripts on`);

  const beforeControls = before.controls.filter((/** @type {any} */ c) => !c.hidden).length;
  const afterControls = after.controls.filter((/** @type {any} */ c) => !c.hidden).length;
  if (afterControls < beforeControls) {
    findings.push(`${name}: scripts removed usable controls (${beforeControls} → ${afterControls})`);
  }

  const afterTargets = new Set(after.targets.map((/** @type {any} */ t) => t.id));
  for (const target of before.targets) {
    if (!afterTargets.has(target.id)) findings.push(`${name}: refresh target "${target.id}" vanished with scripts on`);
  }

  return findings;
}
