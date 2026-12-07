// @ts-check
// The five theme token sets, and the custom properties they generate.

/**
 * The five themes, as tokens.
 *
 * One object per mode, the same keys in every mode, so a token cannot exist in light and
 * be forgotten in OLED. The stylesheet is generated from this table rather than written
 * out five times: a value that appears once cannot be corrected in four places and missed
 * in the fifth, and `portal/test/theme-tokens.test.mjs` measures these values directly —
 * 34 pairs in each of the five themes, 170 measurements, each held to its WCAG floor.
 *
 * The names are the words the product uses: `bg` is the page, `card` a raised surface,
 * `sunken` an inset one (a command box), `fg` the reading ink, `muted` the quiet ink,
 * `line` the hairline between rows, `cardEdge` the edge of a raised surface — a hairline
 * everywhere, and on OLED a step lighter than `line`, because true black has no room for a
 * shadow and the edge is the only elevation there is — `rule` a boundary that carries meaning, `accent` the
 * action fill, `tertiary` the warm amber that means "close to a limit" — never failure,
 * which is `bad` — and `ok` the one thing that went right.
 *
 * Light and dark are the same two surfaces the Android app draws on (#FBFAF8 and
 * #16171A), so a parent moving between the phone and the portal is looking at one product.
 *
 * @type {Readonly<Record<string, Readonly<Record<string, string>>>>}
 */
export const THEME_TOKENS = Object.freeze({
  light: Object.freeze({
    bg: "#fbfaf8",
    card: "#ffffff",
    sunken: "#f2efe8",
    fg: "#1c1b18",
    muted: "#5c574e",
    line: "#e2ded7",
    cardEdge: "#e2ded7",
    rule: "#6f6a60",
    accent: "#2f6f5e",
    onAccent: "#ffffff",
    accentSoft: "#d9e7e0",
    onAccentSoft: "#14372c",
    tertiary: "#8a5a1a",
    onTertiary: "#ffffff",
    tertiarySoft: "#f5e3c6",
    // The deeper parchment an illustration's shadow shapes are drawn in. Not text,
    // never measured against a reading floor — it exists so artwork has a second
    // warm step that is not a semantic role pretending to mean something.
    parchmentDeep: "#e4cfa8",
    onTertiarySoft: "#3a2505",
    bad: "#8c2f2f",
    onBad: "#ffffff",
    badSoft: "#f8dcdc",
    onBadSoft: "#410e0e",
    ok: "#2f6b3f",
    onOk: "#ffffff",
    okSoft: "#dcede1",
    onOkSoft: "#102f1c",
    // The search-hit highlight. `<mark>` is the one place a reader is asked to see a wash
    // rather than read a word, so it is measured twice: the ink on it is AA text (5.28:1)
    // and the wash itself clears 1.4.11's 3:1 against both the page (3.41:1) and the card
    // (3.55:1) it sits on. A pale yellow — the obvious choice — is 1.2:1 on white, which is
    // a highlight nobody can see.
    mark: "#b07f24",
    onMark: "#1a1000",
  }),
  dark: Object.freeze({
    bg: "#16171a",
    card: "#1d1f23",
    sunken: "#101114",
    fg: "#ecebee",
    muted: "#9a978f",
    line: "#2b2d31",
    cardEdge: "#2b2d31",
    rule: "#8c8578",
    accent: "#7fc3ac",
    // --accent-fg: #0b1f19. The ink a filled accent carries, in Dark, OLED and HC-Dark:
    // a literal white was 2:1 on this pale green. It is declared as --on-accent and
    // aliased as --accent-fg so the two names can never disagree.
    onAccent: "#0b1f19",
    accentSoft: "#23372f",
    onAccentSoft: "#c8e8da",
    tertiary: "#d8a75c",
    onTertiary: "#241703",
    tertiarySoft: "#40331b",
    parchmentDeep: "#4c4231",
    onTertiarySoft: "#f5dfb8",
    bad: "#e08585",
    onBad: "#2b0a0a",
    badSoft: "#4a1f1f",
    onBadSoft: "#fbdcdc",
    ok: "#8fd4a8",
    onOk: "#08210f",
    okSoft: "#1e3a28",
    onOkSoft: "#cff3dc",
    // 5.09:1 against the card and 5.53:1 against the page; the ink on it is 5.80:1.
    mark: "#b8862a",
    onMark: "#1a1000",
  }),
  oled: Object.freeze({
    bg: "#000000",
    card: "#0b0b0c",
    sunken: "#050506",
    fg: "#f2f1ee",
    muted: "#b9b5ac",
    line: "#1a1a1a",
    cardEdge: "#262626",
    rule: "#a9a499",
    accent: "#8fd4bb",
    // --accent-fg: #0b1f19, the same ink as Dark: the accent is lifted, the text on it
    // is not flipped to white.
    onAccent: "#0b1f19",
    accentSoft: "#123a2e",
    onAccentSoft: "#bff0de",
    tertiary: "#e4b46a",
    onTertiary: "#261a05",
    tertiarySoft: "#463317",
    parchmentDeep: "#3a3327",
    onTertiarySoft: "#f7e3be",
    bad: "#f09a9a",
    onBad: "#2e0808",
    badSoft: "#4a1d1d",
    onBadSoft: "#fbdede",
    ok: "#9be7ae",
    onOk: "#052210",
    okSoft: "#14351f",
    onOkSoft: "#cff3d8",
    // On a true-black page the same wash clears 6.07:1 against the card.
    mark: "#b8862a",
    onMark: "#1a1000",
  }),
  "hc-light": Object.freeze({
    bg: "#ffffff",
    card: "#ffffff",
    sunken: "#f2f2f2",
    fg: "#000000",
    muted: "#2e2e2e",
    line: "#767676",
    cardEdge: "#767676",
    rule: "#3a3a3a",
    accent: "#00402f",
    onAccent: "#ffffff",
    accentSoft: "#d5ede3",
    onAccentSoft: "#00140d",
    tertiary: "#5c3500",
    onTertiary: "#ffffff",
    tertiarySoft: "#fbe7c6",
    parchmentDeep: "#d8c6a4",
    onTertiarySoft: "#1f1100",
    bad: "#7a1010",
    onBad: "#ffffff",
    badSoft: "#fbdcdc",
    onBadSoft: "#2a0000",
    ok: "#0b4a22",
    onOk: "#ffffff",
    okSoft: "#d9f0de",
    onOkSoft: "#00230c",
    // Reverse video, not a tint: in a theme whose whole point is that nothing depends on
    // telling two colours apart, a matched word is white on black.
    mark: "#000000",
    onMark: "#ffffff",
  }),
  "hc-dark": Object.freeze({
    bg: "#000000",
    card: "#000000",
    sunken: "#000000",
    fg: "#ffffff",
    muted: "#e4e4e4",
    line: "#767676",
    cardEdge: "#767676",
    rule: "#d0d0d0",
    accent: "#a8f2d6",
    // --accent-fg: #0b1f19 again: the pale mint carries the same near-black green as the
    // dark theme's sage, at 13:1.
    onAccent: "#0b1f19",
    accentSoft: "#00301f",
    onAccentSoft: "#cff7e8",
    tertiary: "#ffc46b",
    onTertiary: "#1a1000",
    tertiarySoft: "#3a2600",
    parchmentDeep: "#3c3c3c",
    onTertiarySoft: "#ffe0a8",
    bad: "#ffabab",
    onBad: "#2a0000",
    badSoft: "#450909",
    onBadSoft: "#ffd7d7",
    ok: "#9cf0b4",
    onOk: "#00210c",
    okSoft: "#10331a",
    onOkSoft: "#cff7d8",
    mark: "#ffffff",
    onMark: "#000000",
  }),
});

/** Every theme in the order the stylesheet declares them. */
export const THEME_NAMES = Object.freeze(Object.keys(THEME_TOKENS));

/** `onAccent` → `--on-accent`. @param {string} key @returns {string} */
export function cssTokenName(key) {
  return `--${key.replace(/([A-Z])/g, "-$1").toLowerCase()}`;
}

/**
 * One theme's declarations, in a stable order.
 *
 * `--accent-fg` and `--warn` are aliases, not values: the first is the older name for
 * "what sits on the accent" and the second is the older name for the amber, and both are
 * kept so a stylesheet from an earlier release still resolves. Aliasing them here means
 * they cannot drift from the token they name.
 *
 * @param {keyof typeof THEME_TOKENS} name
 */
export function themeDeclarations(name) {
  const tokens = THEME_TOKENS[name];
  const declared = Object.entries(tokens).map(([key, value]) => `${cssTokenName(key)}: ${value};`);
  return `${declared.join(" ")} --accent-fg: var(--on-accent); --warn: var(--tertiary);`;
}

/**
 * The non-colour tokens: one type scale, one spacing scale, one radius scale.
 *
 * The type scale is modular — every step is 1.125× the one below it, a major second —
 * rather than six sizes chosen at the call site, because a page whose small text is
 * sometimes 13px and sometimes 14px reads as unsettled even when no single size is wrong.
 * Digits are tabular everywhere: this is a product full of counts, durations and
 * timestamps, and proportional figures make a number jump as it changes.
 *
 * The spacing and radius scales are on a 4px grid, so a gap is a step rather than a guess.
 */
export const SCALE_TOKENS = `
  --font-sans: ui-sans-serif, system-ui, -apple-system, "Segoe UI", sans-serif;
  --font-mono: ui-monospace, SFMono-Regular, Menlo, monospace;
  --text-2xs: 0.79rem; --text-xs: 0.889rem; --text-base: 1rem; --text-md: 1.125rem;
  --text-lg: 1.266rem; --text-xl: 1.424rem; --text-2xl: 1.602rem;
  --space-1: 0.25rem; --space-2: 0.5rem; --space-3: 0.75rem; --space-4: 1rem;
  --space-5: 1.25rem; --space-6: 1.5rem; --space-8: 2rem;
  --radius-sm: 0.25rem; --radius-md: 0.5rem; --radius-lg: 0.75rem; --radius-xl: 1rem;
  --radius-pill: 999px;
  /* W02-34's motion vocabulary: three lengths and one easing, so a transition is a choice
     between them rather than a number typed at the rule. A page that fades a notice in is
     answering something the parent just did; nothing else on the portal moves, because a
     parent reading a diary does not need to be shown the page arriving. The reduced-motion
     block zeroes all three, which is how a reader who asked for stillness gets the end
     state instead of a very fast animation. */
  --motion-fast: 120ms; --motion-base: 200ms; --motion-slow: 280ms;
  --motion-ease: cubic-bezier(.2, 0, 0, 1);
`;
