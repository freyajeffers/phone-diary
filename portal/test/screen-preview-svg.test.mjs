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
  <EditText x="16" y="610" width="120" height="48" text="••••" class="password" inputType="password" />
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

test("clips RecyclerView text and exposes the font floor and scroll affordances", () => {
  const svg = render();
  assert.match(svg, /class="screen-preview-clipped-text" clip-path="url\(#sp-clip-\d+\)"/);
  assert.match(svg, /class="screen-preview-text screen-preview-font-floor"[^>]*data-font-floor="0\.85"/);
  assert.match(svg, /class="screen-preview-scroll-track"/);
  assert.match(svg, /class="screen-preview-truncation-footer"[^>]*aria-label="Truncated"/);
});

test("draws an overlap halo and opaque later-sibling fill for the FAB collision", () => {
  const svg = render();
  assert.match(svg, /class="screen-preview-canvas-halo"/);
  assert.match(svg, /class="screen-preview-overlap-fill"/);
  assert.doesNotMatch(svg, /class="screen-preview-overlap-fill"[^>]*opacity=/);
  assert.ok((svg.match(/screen-preview-canvas-halo/g) ?? []).length >= 2);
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

test("marks only sufficiently padded narrow clickable cards as eligible", () => {
  const svg = render();
  assert.equal((svg.match(/screen-preview-clickable-card/g) ?? []).length, 3);
  assert.match(svg, /data-node-id="eligible"[^>]*aria-label="Eligible"/);
  assert.match(svg, /data-node-id="bottom"[^>]*aria-label="Bottom card"/);
  assert.doesNotMatch(svg, /data-node-id="ineligible"[^>]*screen-preview-clickable-card/);
});

test("renders password fields as bullets rather than source text", () => {
  const svg = render();
  assert.match(svg, />••••••<\/text>/);
  assert.doesNotMatch(svg, />••••<\/text>/);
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
