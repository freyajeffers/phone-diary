import assert from "node:assert/strict";
import test from "node:test";

import { ownerPage } from "../src/views.js";

// The Device Owner code existed with no way to reach it: provisioning needs a factory reset
// and one adb command, and a feature a parent cannot find is a feature nobody has. These pin
// the two things that page must never lose — the command, and the price.
const render = (managed) => ownerPage({ family: { id: "f1" }, device: { id: "d1", nickname: "Pixel" }, managed });

test("the page gives the exact command", () => {
  assert.match(render(false), /adb shell dpm set-device-owner com\.jeffers\.phonediary\/\.admin\.PhoneDiaryAdmin/);
});

test("the cost is stated before the steps", () => {
  const html = render(false);
  assert.match(html, /must be reset to factory settings first/);
  assert.match(html, /erases everything on it/);
  assert.ok(
    html.indexOf("erases everything") < html.indexOf("Setting it up"),
    "the price comes before the instructions",
  );
});

test("it does not claim a phone is unmanaged, only that it has not said otherwise", () => {
  assert.match(render(false), /has not reported that it is managed/);
  assert.doesNotMatch(render(false), /This phone is not managed\./);
});

test("a managed phone says what that buys", () => {
  const html = render(true);
  assert.match(html, /is managed by Phone Diary/);
  assert.match(html, /cannot be uninstalled without your approval/);
});
