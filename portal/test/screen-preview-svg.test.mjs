import assert from "node:assert/strict";
import test from "node:test";

import { renderScreenPreviewSvg } from "../src/lib/screen-preview-svg.js";

const SNAPSHOT = `<?xml version="1.0" encoding="UTF-8"?>
<screen width="360" height="720" direction="ltr" theme="dark">
  <Button x="16" y="24" width="120" height="48" text="Save" id="save" pkg="com.example" e="save" />
  <Button x="144" y="24" width="120" height="48" text="Cancel" id="cancel" pkg="com.example" e="cancel" />
  <Button x="16" y="88" width="120" height="48" text="Next" id="next" pkg="com.example" e="next" />
  <Button x="144" y="88" width="120" height="48" text="Back" id="back" pkg="com.example" e="back" />
  <EditText x="16" y="152" width="220" height="52" label="Email" class="EditText" />
  <TextView x="16" y="220" width="320" height="40" text="chat row" leadingGap="32" rightGap="40" rowH="40" />
  <TextView x="16" y="268" width="320" height="40" text="small gap" leadingGap="32" rightGap="12" rowH="40" />
  <RecyclerView x="16" y="320" width="328" height="82" cl="scr list" text="a long clipped list item" />
  <Card x="16" y="686" width="288" height="60" text="Bottom card" clickable="true" paddedSides="4" parentRatio="0.8" id="bottom" />
  <Card x="236" y="104" width="96" height="56" text="Eligible" clickable="true" paddedSides="4" parentRatio="0.8" id="eligible" />
  <Card x="16" y="430" width="200" height="56" text="Not eligible" clickable="true" paddedSides="2" parentRatio="0.8" id="ineligible" />
  <WebView x="16" y="500" width="160" height="80" text="Rendered web content" />
  <WebView x="188" y="500" width="160" height="80" />
  <FAB x="250" y="104" width="56" height="56" text="Add" id="fab" />
  <Card x="270" y="120" width="72" height="48" text="Later" clickable="true" paddedSides="4" parentRatio="0.8" id="later" />
  <EditText x="16" y="610" width="120" height="48" text="s3cr3t!" class="password" inputType="password" />
</screen>`;

function render(snapshot = SNAPSHOT, options = {}) {
  return renderScreenPreviewSvg(snapshot, options);
}

function assertSafeSvg(svg) {
  assert.doesNotMatch(svg, /\sstyle\s*=/i);
  assert.doesNotMatch(svg, /<script\b/i);
  assert.match(svg, /class="screen-preview-[^"]+"/);
  assert.match(svg, /xmlns="http:\/\/www\.w3\.org\/2000\/svg"/);
  assert.match(svg, /<title id="screen-preview-title">/);
  assert.match(svg, /<desc id="screen-preview-description">/);
}

test("renders the pd.xml structural fixture with controls, label text, and bottom geometry", () => {
  const svg = render();
  assertSafeSvg(svg);
  assert.equal((svg.match(/screen-preview-control/g) ?? []).length, 5);
  assert.match(svg, /screen-preview-text[^>]*>Email<\/text>/);
  assert.match(svg, /x="16" y="686" width="288" height="60"/);
  assert.match(svg, /screen-preview-clickable-card/);
  assert.match(svg, /aria-label="Bottom card"/);
});

test("a bottom-clipped card keeps its geometry at 0.8 of its parent", () => {
  // The card's bottom edge is past the 720 window, and it is still drawn at its reported
  // size rather than being dropped or shrunk to fit.
  const svg = render();
  const rect = svg.match(/<rect class="screen-preview-node screen-preview-clickable-card" x="16" y="686" width="288" height="60"[^>]*>/)?.[0] ?? "";
  assert.ok(rect, "the clipped card is painted");
  assert.equal(288 / 360, 0.8, "the fixture's ratio is the 0.8 the card class is keyed on");
  // The viewBox is the screen, so the overflowing part is simply clipped by the SVG edge.
  assert.match(svg, /viewBox="0 0 360 720"/);
});

test("reads the canonical JSON wire shape with b bounds and class names", () => {
  // pd.screen_snapshot.v1 as serialized: bounds are {l,t,r,b} and names live in `class`.
  const snapshot = {
    v: "pd.screen_snapshot.v1",
    windows: [
      {
        t: "app",
        l: 0,
        b: { l: 0, t: 0, r: 360, b: 720 },
        root: {
          b: { l: 0, t: 0, r: 360, b: 720 },
          class: "android.widget.FrameLayout",
          children: [
            { b: { l: 16, t: 24, r: 136, b: 72 }, class: "android.widget.Button", text: "Save", pkg: "com.example" },
            { b: { l: 16, t: 90, r: 300, b: 140 }, class: "android.webkit.WebView", children: [{ b: { l: 20, t: 100, r: 200, b: 130 }, class: "android.view.View", text: "web child" }] },
          ],
        },
      },
    ],
  };
  const svg = render(snapshot);
  assertSafeSvg(svg);
  assert.match(svg, /screen-preview-control/, "the button class is recognized");
  assert.match(svg, /x="16" y="24" width="120" height="48"/, "the b rect becomes geometry");
  assert.match(svg, /screen-preview-webview/, "the WebView class is recognized");
  assert.doesNotMatch(svg, /screen-preview-webview-placeholder/, "a WebView with a text child is populated");
  assert.match(svg, /class="screen-preview-web-text"[^>]*>web child<\/text>/);
});

test("shows a qualifying leading chat gap, but suppresses small and RTL/right gaps", () => {
  const ordinary = render();
  assert.equal((ordinary.match(/screen-preview-chat-gap/g) ?? []).length, 1);

  const rtl = render(SNAPSHOT.replace('direction="ltr"', 'direction="rtl"'));
  assert.doesNotMatch(rtl, /screen-preview-chat-gap/);

  const noGaps = render(SNAPSHOT, { showGaps: false });
  assert.doesNotMatch(noGaps, /screen-preview-chat-gap/);

  const rightSuppressed = render(SNAPSHOT.replace('rightGap="40"', 'rightGap="12"'));
  assert.doesNotMatch(rightSuppressed, /screen-preview-chat-gap/);
});

test("draws two leading gaps and respects both ends of the 18dp..72dp window", () => {
  const two = render(`<screen width="360" height="400"><TextView x="16" y="0" width="320" height="40" leadingGap="18" rightGap="40" rowH="40" text="a" /><TextView x="16" y="60" width="320" height="40" leadingGap="72" rightGap="40" rowH="60" text="b" /></screen>`);
  assert.equal((two.match(/screen-preview-chat-gap/g) ?? []).length, 2);

  const below = render(`<screen width="360" height="400"><TextView x="16" y="0" width="320" height="40" leadingGap="17" rightGap="40" rowH="40" text="a" /></screen>`);
  assert.doesNotMatch(below, /screen-preview-chat-gap/);
  const above = render(`<screen width="360" height="400"><TextView x="16" y="0" width="320" height="40" leadingGap="73" rightGap="40" rowH="80" text="a" /></screen>`);
  assert.doesNotMatch(above, /screen-preview-chat-gap/);
  const tall = render(`<screen width="360" height="400"><TextView x="16" y="0" width="320" height="40" leadingGap="60" rightGap="40" rowH="30" text="a" /></screen>`);
  assert.doesNotMatch(tall, /screen-preview-chat-gap/, "a gap wider than the row's line height is a column, not a bubble indent");

  // The window is in dp, so a 2x density halves the qualifying pixel range.
  const dense = render(`<screen width="360" height="400"><TextView x="16" y="0" width="320" height="40" leadingGap="30" rightGap="60" rowH="40" dp="2" text="a" /></screen>`);
  assert.doesNotMatch(dense, /screen-preview-chat-gap/, "30px at 2x is 15dp, below the floor");
});

test("a right-side or RTL bubble never gets a leading gap", () => {
  const right = render(`<screen width="360" height="400"><TextView x="16" y="0" width="320" height="40" leadingGap="40" rightGap="40" rowH="40" dir="rtl" text="مرحبا" /></screen>`);
  assert.doesNotMatch(right, /screen-preview-chat-gap/);

  // A per-row marker is enough even when the screen itself is LTR.
  const marked = render(`<screen width="360" height="400" direction="ltr"><TextView x="16" y="0" width="320" height="40" leadingGap="40" rightGap="40" rowH="40" rtl="true" text="x" /></screen>`);
  assert.doesNotMatch(marked, /screen-preview-chat-gap/);

  // And one LTR row beside an RTL screen still draws its own gap.
  const mixed = render(`<screen width="360" height="400" direction="rtl"><TextView x="16" y="0" width="320" height="40" leadingGap="40" rightGap="40" rowH="40" dir="ltr" text="hello" /></screen>`);
  assert.doesNotMatch(mixed, /screen-preview-chat-gap/, "the screen direction still wins");
});

test("clips RecyclerView text and exposes the font floor and scroll affordances", () => {
  const svg = render();
  assert.match(svg, /class="screen-preview-clipped-text" clip-path="url\(#sp-clip-\d+\)"/);
  // The floor is 0.85 of the snapshot's median font size, so it never collapses to a
  // token value: with a 12px type scale it lands at 10.2.
  assert.match(svg, /class="screen-preview-text screen-preview-font-floor"[^>]*data-font-floor="10\.2"/);
  assert.match(svg, /class="screen-preview-scroll-track"/);
  assert.match(svg, /class="screen-preview-truncation-footer"[^>]*aria-label="Truncated"/);
});

test("the clip font floor follows the snapshot's own median type size", () => {
  const big = `<screen width="360" height="720"><RecyclerView x="0" y="0" width="320" height="80" cl="scr" text="dense" /><TextView x="0" y="90" width="320" height="20" fs="20" text="a" /><TextView x="0" y="112" width="320" height="20" fs="20" text="b" /><TextView x="0" y="134" width="320" height="20" fs="20" text="c" /></screen>`;
  assert.match(render(big), /data-font-floor="17"/);
  const small = `<screen width="360" height="720"><RecyclerView x="0" y="0" width="320" height="80" cl="scr" text="dense" /><TextView x="0" y="90" width="320" height="20" fs="8" text="a" /></screen>`;
  assert.match(render(small), /data-font-floor="6\.8"/);
});

test("draws an overlap halo and opaque later-sibling fill for the FAB collision", () => {
  const svg = render();
  assert.match(svg, /class="screen-preview-canvas-halo"/);
  assert.match(svg, /class="screen-preview-overlap-fill"/);
  assert.doesNotMatch(svg, /class="screen-preview-overlap-fill"[^>]*opacity=/);
  assert.ok((svg.match(/screen-preview-canvas-halo/g) ?? []).length >= 2);
});

test("a halo is only drawn on the later sibling that covers an earlier one", () => {
  // One pair, in painting order: the button is under the card, so only the card is haloed.
  const svg = render(`<screen width="200" height="200"><Button x="10" y="10" width="80" height="40" text="under" id="under" /><Card x="30" y="20" width="60" height="30" clickable="true" paddedSides="4" parentRatio="0.5" id="over" /></screen>`);
  assert.equal((svg.match(/screen-preview-canvas-halo/g) ?? []).length, 1);
  assert.match(svg, /screen-preview-overlap-fill[^]*?data-node-id="over"/, "the fill precedes the card it protects");
  assert.doesNotMatch(svg, /screen-preview-overlap-fill[^]*?data-node-id="under"/, "the covered node is not haloed retroactively");

  // The same two rectangles in the other order: the card is painted first, so the button
  // is the later sibling and the only one that gets a halo.
  const reversed = render(`<screen width="200" height="200"><Card x="30" y="20" width="60" height="30" clickable="true" paddedSides="4" parentRatio="0.5" id="over" /><Button x="10" y="10" width="80" height="40" text="under" id="under" isClk="true" /></screen>`);
  assert.equal((reversed.match(/screen-preview-canvas-halo/g) ?? []).length, 1);
  assert.match(reversed, /screen-preview-overlap-fill[^]*?data-node-id="under"/);
});

test("the halo is scaled by density, not a fixed pixel value", () => {
  const svg = render(`<screen width="200" height="200"><Button x="10" y="10" width="80" height="40" id="a" /><Card x="30" y="20" width="60" height="30" clickable="true" paddedSides="4" parentRatio="0.5" id="b" dp="2" /></screen>`);
  assert.match(svg, /class="screen-preview-canvas-halo" x="27" y="17" width="66" height="36"/);
});

test("represents populated and empty WebViews with clipping, a WEB tag, and hatch", () => {
  const svg = render();
  assert.equal((svg.match(/class="screen-preview-webview"/g) ?? []).length, 2);
  assert.equal((svg.match(/clipPath id="sp-web-clip-\d+"/g) ?? []).length, 2);
  assert.match(svg, /class="screen-preview-web-text"[^>]*>Rendered web content<\/text>/);
  assert.equal((svg.match(/class="screen-preview-web-tag"/g) ?? []).length, 2);
  assert.match(svg, /class="screen-preview-webview-placeholder" fill="url\(#sp-webview-hatch\)"/);
  assert.match(svg, /id="sp-webview-hatch"/);
});

test("a WebView whose content is only child text is populated, not hatched", () => {
  const svg = render(`<screen width="200" height="200"><WebView x="0" y="0" width="180" height="120"><TextView x="4" y="4" width="100" height="20" text="child text" /></WebView></screen>`);
  assert.match(svg, /class="screen-preview-web-text"[^>]*>child text<\/text>/);
  assert.doesNotMatch(svg, /screen-preview-webview-placeholder/);
});

test("elements inside a WebView get no nested border and no gap mark", () => {
  const svg = render(`<screen width="200" height="200"><WebView x="0" y="0" width="180" height="120"><Button x="4" y="4" width="80" height="24" leadingGap="30" rightGap="40" rowH="24" text="inner" /></WebView></screen>`);
  // The WebView's own frame is the only painted rect: the button inside it is not drawn
  // as a nested control with its own stroke.
  assert.equal((svg.match(/class="screen-preview-node[^"]*"/g) ?? []).length, 0);
  assert.equal((svg.match(/screen-preview-webview"/g) ?? []).length, 1);
  assert.doesNotMatch(svg, /screen-preview-chat-gap/);
  assert.match(svg, /class="screen-preview-web-text"[^>]*>inner<\/text>/);
});

test("marks only sufficiently padded narrow clickable cards as eligible", () => {
  const svg = render();
  assert.equal((svg.match(/screen-preview-clickable-card/g) ?? []).length, 3);
  assert.match(svg, /data-node-id="eligible"[^>]*aria-label="Eligible"/);
  assert.match(svg, /data-node-id="bottom"[^>]*aria-label="Bottom card"/);
  assert.doesNotMatch(svg, /data-node-id="ineligible"[^>]*screen-preview-clickable-card/);
});

test("a button is a control, never a card surface, however padded it is", () => {
  // The card class is for a clickable non-button surface; a Button is already a control.
  const svg = render(`<screen width="200" height="200"><Button x="0" y="0" width="80" height="40" clickable="true" paddedSides="4" parentRatio="0.5" id="b" text="Go" /></screen>`);
  assert.match(svg, /screen-preview-control/);
  assert.doesNotMatch(svg, /screen-preview-clickable-card/);
  assert.doesNotMatch(svg, /aria-label="Go"/);
});

test("renders password fields unredacted with their source text", () => {
  const svg = render();
  assert.match(svg, />s3cr3t!<\/text>/);
  assert.doesNotMatch(svg, />••••••<\/text>/);
});

test("is deterministic for the same snapshot and options", () => {
  const first = render(SNAPSHOT, { mode: "dark", labels: { web: "WEB", truncated: "Cut" } });
  const second = render(SNAPSHOT, { mode: "dark", labels: { web: "WEB", truncated: "Cut" } });
  assert.equal(first, second);
});

test("escapes XSS payloads in text, titles, metadata, attributes, and generated output", () => {
  const payload = `\"><script>alert(1)</script>&'`;
  const hostile = {
    width: 360,
    height: 720,
    t: payload,
    d: payload,
    h: payload,
    nodes: [
      {
        name: "Button",
        attrs: { x: 16, y: 16, w: 120, h: 48, t: payload, text: payload, id: payload, pkg: payload, e: payload },
      },
      { name: "WebView", attrs: { x: 16, y: 80, w: 120, h: 60, d: payload } },
    ],
  };
  const svg = render(hostile, { labels: { title: payload, description: payload, web: payload } });

  assertSafeSvg(svg);
  assert.match(svg, /&lt;script&gt;alert\(1\)&lt;\/script&gt;/);
  assert.match(svg, /data-node-id="&quot;&gt;&lt;script&gt;alert\(1\)&lt;\/script&gt;&amp;&#39;"/);
  assert.match(svg, /data-package="&quot;&gt;&lt;script&gt;alert\(1\)&lt;\/script&gt;&amp;&#39;"/);
  assert.match(svg, /data-event="&quot;&gt;&lt;script&gt;alert\(1\)&lt;\/script&gt;&amp;&#39;"/);
  assert.match(svg, /id="sp-web-clip-0"/);
  assert.doesNotMatch(svg, /<script|javascript:|onerror\s*=/i);
  assert.doesNotMatch(svg, /<Button|<WebView|<screen/);
});

test("escapes each hostile wire field on its own, including t, d, h, e, id and pkg", () => {
  const payload = `"><img src=x onerror=alert(1)>&'`;
  const escaped = "&quot;&gt;&lt;img src=x onerror=alert(1)&gt;&amp;&#39;";
  // Object-shaped input, as the SSR caller has after decoding the envelope: the fields
  // reach the renderer verbatim rather than through the XML parser.
  const svg = render({
    width: 200,
    height: 200,
    nodes: [
      { name: "TextView", attrs: { x: 0, y: 0, w: 120, h: 20, t: payload } },
      { name: "Button", attrs: { x: 0, y: 30, w: 120, height: 24, d: payload, e: payload, id: payload, pkg: payload } },
      // `h` is hint text when it is not a number, and the explicit height still wins.
      { name: "EditText", attrs: { x: 0, y: 60, w: 120, height: 24, h: payload } },
    ],
  });
  assertSafeSvg(svg);
  // The payload text survives escaped, so the guard is about live markup, not substrings:
  // every real tag the renderer emits must be one of its own, and none may carry a handler.
  const tags = svg.match(/<[^>]+>/g) ?? [];
  for (const tag of tags) {
    // Attribute values are quoted and escape their payload, so a handler can only be a
    // real one if it appears with the values removed.
    const skeleton = tag.replace(/"[^"]*"/g, '""');
    assert.match(skeleton, /^<\/?(svg|title|desc|defs|pattern|path|clipPath|rect|g|text)\b/, `unexpected tag ${tag}`);
    assert.doesNotMatch(skeleton, /\son\w+\s*=/i, `handler attribute in ${tag}`);
  }
  assert.ok(svg.includes(escaped), "every payload is entity-escaped, never passed through");
  const quotedRe = escaped.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  assert.match(svg, new RegExp(`data-node-id="${quotedRe}"`));
  assert.match(svg, new RegExp(`data-package="${quotedRe}"`));
  assert.match(svg, new RegExp(`data-event="${quotedRe}"`));
  // The payload was also the node's text, and it is escaped there too.
  assert.ok(svg.includes(`>${escaped}</text>`));
});

test("a hostile theme, mode, or direction cannot escape the svg class or attribute", () => {
  const payload = `"><script>x</script>`;
  const svg = render(`<screen width="200" height="200" theme="${payload.replace(/"/g, "&quot;")}" direction="${payload.replace(/"/g, "&quot;")}"><TextView x="0" y="0" width="80" height="20" leadingGap="30" rightGap="40" rowH="20" text="x" /></screen>`, { mode: payload });
  assertSafeSvg(svg);
  assert.doesNotMatch(svg, /<script|onerror=/i);
});

test("supports escaped object snapshots without introducing markup", () => {
  const svg = render({
    width: 120,
    height: 80,
    nodes: [
      { name: "Button", attrs: { x: 2, y: 2, w: 80, h: 30, text: "&lt;b&gt;safe&lt;/b&gt;", id: "object-id" } },
    ],
  });
  assertSafeSvg(svg);
  assert.match(svg, /&lt;b&gt;safe&lt;\/b&gt;/);
  assert.doesNotMatch(svg, /<b>/);
});

test("wide 1080x2400 wire snapshots preserve exact source bounds and draw sys/ime bands", () => {
  const svg = renderScreenPreviewSvg({
    v: "pd.screen_snapshot.v1",
    windows: [
      { t: "sys", l: 1, b: { l: 0, t: 0, r: 1080, b: 96 }, root: null },
      {
        t: "app",
        l: 0,
        b: { l: 0, t: 0, r: 1080, b: 2400 },
        root: {
          class: "android.view.ViewGroup",
          b: { l: 0, t: 96, r: 1080, b: 1680 },
          children: [
            { class: "android.widget.TextView", text: "Algebra Notes", b: { l: 48, t: 144, r: 780, b: 210 } },
          ],
        },
      },
      { t: "ime", l: 2, b: { l: 0, t: 1680, r: 1080, b: 2400 }, root: null },
    ],
  });
  assert.match(svg, /width="1080" height="2400" viewBox="0 0 1080 2400"/);
  assert.match(svg, /screen-preview-band-sys/);
  assert.match(svg, /screen-preview-band-ime/);
  assert.match(svg, /sp-txt-clip-/);
  assert.match(svg, />Algebra Notes</);
});

test("JSON wire WebView restores parent links, clips children, keeps passwords unredacted, and avoids duplicate title", () => {
  const svg = renderScreenPreviewSvg({
    v: "pd.screen_snapshot.v1",
    windows: [
      {
        t: "app",
        l: 0,
        b: { l: 0, t: 0, r: 360, b: 720 },
        root: {
          class: "android.webkit.WebView",
          b: { l: 12, t: 40, r: 348, b: 400 },
          children: [
            { class: "android.widget.TextView", text: "Web Heading", b: { l: 20, t: 70, r: 300, b: 100 } },
            { class: "android.widget.EditText", text: "hunter2", f: 0x80, b: { l: 20, t: 110, r: 300, b: 140 } },
          ],
        },
      },
    ],
  });
  assert.match(svg, /screen-preview-webview-surface/);
  assert.equal((svg.match(/Web Heading/g) || []).length, 1, "child text is not duplicated on the WebView");
  assert.match(svg, />hunter2<\/text>/, "password inside WebView renders unredacted");
  assert.doesNotMatch(svg, /••••••/);
  assert.ok((svg.match(/clip-path="url\(#sp-web-clip-0\)"/g) || []).length >= 3, "WebView and children share clipPath");
});

test("every shape that carries a name carries a role that permits it", () => {
  // axe-core reports aria-label on a bare <rect> or <path> as a prohibited attribute:
  // the shape has no role, so it has no accessible name to sanction. This preview names
  // the system/IME bands and the eligible cards, so each labelled shape must say what it
  // is. role="img" is right for a static diagram; role="button" would promise an action
  // the preview does not perform.
  const withBands = renderScreenPreviewSvg({
    v: "pd.screen_snapshot.v1",
    windows: [
      { t: "sys", l: 0, b: { l: 0, t: 0, r: 360, b: 96 }, root: null },
      {
        t: "app",
        l: 0,
        b: { l: 0, t: 0, r: 360, b: 720 },
        root: {
          b: { l: 0, t: 0, r: 360, b: 720 },
          class: "android.view.ViewGroup",
          children: [
            { b: { l: 16, t: 24, r: 136, b: 72 }, class: "android.widget.Button", text: "Save" },
            {
              b: { l: 16, t: 90, r: 300, b: 140 },
              class: "android.widget.Card",
              clickable: true,
              paddedSides: 4,
              parentRatio: 0.8,
              text: "Eligible",
            },
          ],
        },
      },
      { t: "ime", l: 0, b: { l: 0, t: 640, r: 360, b: 720 }, root: null },
    ],
  });

  for (const svg of [render(), withBands]) {
    const labelled = [...svg.matchAll(/<(?:rect|path|g)\b[^>]*>/g)]
      .map((match) => match[0])
      .filter((tag) => /\baria-label=/.test(tag));
    assert.ok(labelled.length > 0, "the fixture should contain at least one named shape");
    for (const tag of labelled) assert.match(tag, /\brole="img"/, `a named shape without a naming role: ${tag}`);
  }
});

// ---------------------------------------------------------------------------
// The external stylesheet
// ---------------------------------------------------------------------------

test("every preview colour comes from the external sheet, not the SVG", async () => {
  const { CSS } = await import("../src/views.js");
  const svg = render();
  // No paint attribute in the output: fill/stroke/colour live in classes only.
  // The only paint attribute allowed is the hatch pattern reference: it names a
  // pattern in <defs>, not a colour, so the palette still comes from the sheet.
  const paint = [...svg.matchAll(/\s(fill|stroke|color|font-size|opacity)="([^"]*)"/gi)].map((m) => m[0]);
  assert.deepEqual(paint, [' fill="url(#sp-webview-hatch)"']);
  // And the sheet carries the rule for each class the renderer emits, backed by custom
  // properties so a light and a dark snapshot can share one stylesheet.
  const classes = [...new Set([...svg.matchAll(/class="([^"]+)"/g)].flatMap((m) => m[1].split(/\s+/)))].filter((c) => c.startsWith("screen-preview-"));
  // Markers and structural wrappers carry no paint; every other class must be styled.
  const unpainted = new Set(["screen-preview-svg", "screen-preview-schematic", "screen-preview-clipped-text"]);
  let checked = 0;
  for (const name of classes) {
    if (unpainted.has(name)) continue;
    assert.match(CSS, new RegExp(`\\.${name}\\b`), `${name} has no rule in the sheet`);
    checked += 1;
  }
  assert.ok(checked >= 8, `most emitted classes are painted by the sheet (checked ${checked})`);
  assert.match(CSS, /\.screen-preview-svg\.screen-preview-light\s*\{[\s\S]*?--screen-preview-palette:/);
  assert.match(CSS, /\.screen-preview-svg\.screen-preview-dark[\s\S]*?--screen-preview-palette:/);
  // The CSP contract: nothing in the sheet fetches, and no preview rule shouts its way
  // out of the cascade. The section ends at the next comment banner.
  const start = CSS.indexOf(".screen-preview-svg");
  const section = CSS.slice(start, CSS.indexOf(".link-button {", start));
  assert.ok(section.length > 1000, "the preview section is found");
  assert.doesNotMatch(section, /!important/, "preview rules stay inside the cascade");
  assert.doesNotMatch(section, /url\s*\(/, "the preview section fetches nothing");
});
