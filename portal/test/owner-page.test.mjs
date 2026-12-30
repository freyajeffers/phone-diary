import assert from "node:assert/strict";
import test from "node:test";
import { Window } from "happy-dom";

import { escapeHtml } from "../src/lib/format.js";
import { deviceOwnerPage } from "../src/views.js";

// Provisioning needs a factory reset and one adb command, so the page has to give the command
// and state the price before it asks for anything. These pin the properties that matter:
// the command, the cost coming first, and no claim that a silent phone is an unmanaged one.
const ADB_COMMAND = "adb shell dpm set-device-owner com.jeffers.phonediary/.admin.PhoneDiaryAdmin";

const render = (isOwner, nickname = "Pixel") =>
  deviceOwnerPage({
    family: { id: "f1" },
    device: { id: "d1", nickname },
    email: "p@example.com",
    isOwner,
  });

test("the page gives the exact command", () => {
  assert.match(render(false), /adb shell dpm set-device-owner com\.jeffers\.phonediary\/\.admin\.PhoneDiaryAdmin/);
});

test("the cost is stated before the steps", () => {
  const html = render(false);
  // The property, not the phrasing: a factory reset is named, and it is named first. Pinning
  // exact words made this fail when the wording was fine.
  assert.match(html, /A factory reset/);
  assert.match(html, /no\s+accounts/);
  assert.ok(
    html.indexOf("What it costs") < html.indexOf("What to do"),
    "the price comes before the instructions",
  );
});

test("it does not claim a phone is unmanaged, only that it has not said otherwise", () => {
  assert.match(render(false), /has not reported that it is managed/);
});

test("a managed phone says what that buys", () => {
  const html = render(true);
  assert.match(html, /is managed by Phone Diary/);
  assert.match(html, /records that it did/);
});

// The command is retyped on another computer, from a page read on this one. A <pre> that
// wraps breaks it into something the shell refuses, and one that scrolls without taking
// focus cannot be scrolled by a keyboard at all.
test("the command is a focusable code block, not a wrapped line", () => {
  const html = render(false);
  assert.match(
    html,
    /<pre class="command" tabindex="0"><code>adb shell dpm set-device-owner [^<]*<\/code><\/pre>/,
  );
  assert.doesNotMatch(html, /<pre><code>adb/, "an unclassed <pre> is the box with no scroll or focus");
});

test("the owner command is exact, escaped, and keyboard-focusable", () => {
  const window = new Window();
  // The renderer output is trusted fixture markup; this DOM mount checks focus behavior
  // while the nickname fixture itself verifies that the renderer escaped user text.
  window.document.body.innerHTML = render(false, "<Pixel & phone>");
  const pre = window.document.querySelector("pre.command");
  const code = pre?.querySelector("code");
  assert.ok(pre, "the owner page renders a command block");
  assert.ok(code, "the command block contains code text");
  assert.equal(pre.getAttribute("tabindex"), "0", "the command block is tab-indexed");
  assert.equal(pre.tabIndex, 0, "the command block is keyboard-focusable");
  assert.equal(code.textContent, ADB_COMMAND, "the command text is exact");
  assert.equal(code.innerHTML, escapeHtml(ADB_COMMAND), "the command text is HTML-escaped");
  assert.match(window.document.querySelector("h1").innerHTML, /&lt;Pixel &amp; phone&gt;/, "device text stays escaped");

  pre.focus();
  assert.equal(window.document.activeElement, pre, "keyboard focus lands on the command block");
});
