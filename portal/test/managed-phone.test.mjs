import assert from "node:assert/strict";
import test from "node:test";
import { Window } from "happy-dom";

import { escapeHtml } from "../src/lib/format.js";
import { managedPhonePage } from "../src/views.js";

// The Device Owner code shipped before anything told a parent it existed. This page is the
// only path to it, so it has to name the exact component and lead with what it costs.
const ADB_COMMAND = "adb shell dpm set-device-owner com.jeffers.phonediary/.admin.PhoneDiaryAdmin";

const html = managedPhonePage({
  device: { id: "d1", nickname: "Maddie phone" },
  family: { id: "f1", name: "Winslow household" },
});

test("the command matches the receiver the app registers", () => {
  assert.match(html, /com\.jeffers\.phonediary\/\.admin\.PhoneDiaryAdmin/);
  assert.match(html, /adb shell dpm set-device-owner/);
});

test("it says the phone is erased, before anything else", () => {
  const warningAt = html.indexOf("erases the phone");
  const stepsAt = html.indexOf("<h2>Steps</h2>");
  assert.ok(warningAt > -1 && stepsAt > warningAt, "the cost comes before the steps");
  assert.match(html, /no way round this/);
});

test("it is offered as optional and names the family it is joining", () => {
  assert.match(html, /Optional\./);
  assert.match(html, /Winslow household/);
  assert.match(html, /keeps working without this/);
});

test("the command is a focusable code block a parent can retype", () => {
  assert.match(
    html,
    /<pre class="command" tabindex="0"><code>adb shell dpm set-device-owner [^<]*<\/code><\/pre>/,
  );
});

test("the managed-phone command is exact, escaped, and keyboard-focusable", () => {
  const window = new Window();
  // This is trusted renderer output mounted only to exercise native focus behavior.
  window.document.body.innerHTML = html;
  const pre = window.document.querySelector("pre.command");
  const code = pre?.querySelector("code");
  assert.ok(pre, "the managed-phone page renders a command block");
  assert.ok(code, "the command block contains code text");
  assert.equal(pre.getAttribute("tabindex"), "0", "the command block is tab-indexed");
  assert.equal(pre.tabIndex, 0, "the command block is keyboard-focusable");
  assert.equal(code.textContent, ADB_COMMAND, "the command text is exact");
  assert.equal(code.innerHTML, escapeHtml(ADB_COMMAND), "the command text is HTML-escaped");

  pre.focus();
  assert.equal(window.document.activeElement, pre, "keyboard focus lands on the command block");
});
