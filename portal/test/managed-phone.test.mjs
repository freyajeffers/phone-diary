import assert from "node:assert/strict";
import test from "node:test";

import { managedPhonePage } from "../src/views.js";

// The Device Owner code shipped before anything told a parent it existed. This page is the
// only path to it, so it has to name the exact component and lead with what it costs.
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
