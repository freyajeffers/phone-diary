import assert from "node:assert/strict";
import test from "node:test";
import vm from "node:vm";
import { Window } from "happy-dom";

import { DANGER_CONFIRM_JS } from "../src/assets/danger-confirm.js";
import { typedConfirmationMatches } from "../src/lib/portal-controls.js";
import { dangerConfirmationScript } from "../src/views/danger-confirm.js";
import { devicePage } from "../src/views.js";

const base = (overrides = {}) => ({
  device: {
    id: "d1",
    nickname: "Freya phone",
    model: "Pixel 7a",
    policy_state: "active",
    last_seen_at: "2026-12-06T17:55:00Z",
    timezone: "America/Los_Angeles",
  },
  policy: { id: "p1", current_revision: 2, status: "active" },
  revision: {
    revision: 2,
    body: { rules: { apps: [] } },
    published_at: "2026-12-06T17:00:00Z",
    signing_key_id: "k",
  },
  usageRows: [],
  commands: [],
  family: { id: "f1", name: "Household" },
  email: "parent@example.com",
  csrf: "csrf-token",
  capabilities: [],
  required: [],
  ...overrides,
});

function mount(overrides = {}) {
  const window = new Window({ url: "http://localhost/f/f1/devices/d1" });
  // This is trusted HTML produced by the renderer under test, not user-controlled markup.
  window.document.body.innerHTML = devicePage(base(overrides));
  vm.runInNewContext(DANGER_CONFIRM_JS, { document: window.document });
  return window;
}

test("the danger-confirm asset is browser JavaScript", () => {
  assert.doesNotThrow(() => new vm.Script(DANGER_CONFIRM_JS));
  assert.equal(dangerConfirmationScript(), '<script src="/assets/danger-confirm.js" defer></script>');
});

test("Reset and Remove render without SSR disabled so both forms work without JavaScript", () => {
  const window = new Window({ url: "http://localhost/f/f1/devices/d1" });
  window.document.body.innerHTML = devicePage(base());

  for (const [id, inputId] of [
    ["remove-phone", "remove-confirm"],
    ["start-over", "reset-confirm"],
  ]) {
    const disclosure = window.document.getElementById(id);
    const form = disclosure.querySelector("form");
    const input = window.document.getElementById(inputId);
    const button = form.querySelector("button[type=submit]");
    assert.ok(form && input && button, `${id} renders form, input, and submit button`);
    assert.equal(button.hasAttribute("disabled"), false, `${id} submit button omits SSR disabled`);
    assert.equal(button.disabled, false, `${id} submit button is enabled without JavaScript`);
    assert.equal(input.hasAttribute("required"), true, `${id} input retains native required`);
    assert.equal(input.getAttribute("data-danger-confirm-input"), "");
    assert.equal(input.getAttribute("data-confirmation-value"), "Freya phone");
  }
});

test("Reset and Remove render as sibling disclosures with disabled nickname gates", () => {
  const window = mount();
  const zone = window.document.querySelector("#danger-zone");
  const remove = window.document.querySelector("#remove-phone");
  const reset = window.document.querySelector("#start-over");

  assert.ok(zone && remove && reset);
  assert.equal(remove.parentElement, zone);
  assert.equal(reset.parentElement, zone);
  assert.equal(remove.querySelector("#start-over"), null);
  assert.equal(reset.querySelector("#remove-phone"), null);

  for (const [id, inputId, action] of [
    ["remove-phone", "remove-confirm", "/f/f1/devices/d1/remove"],
    ["start-over", "reset-confirm", "/f/f1/devices/d1/commands"],
  ]) {
    const disclosure = window.document.getElementById(id);
    const form = disclosure.querySelector("form");
    const input = window.document.getElementById(inputId);
    const button = form.querySelector("button[type=submit]");
    const label = disclosure.querySelector(`label[for="${inputId}"]`);
    assert.equal(form.getAttribute("action"), action);
    assert.equal(button.disabled, true);
    assert.equal(input.getAttribute("data-danger-confirm-input"), "");
    assert.equal(input.getAttribute("data-confirmation-value"), "Freya phone");
    assert.ok(label, `${inputId} has an associated label`);
  }
});

test("nickname gates use the existing folded comparison and block wrong submissions", () => {
  const window = mount();
  const removeForm = window.document.querySelector("#remove-phone form");
  const input = removeForm.querySelector("[data-danger-confirm-input]");
  const button = removeForm.querySelector("[data-danger-confirm-submit]");

  for (const typed of ["Freya phone", " freya   phone ", "Freya  phone", "FREYA PHONE"]) {
    input.value = typed;
    input.dispatchEvent(new window.Event("input", { bubbles: true }));
    assert.equal(button.disabled, false, typed);
    assert.equal(typedConfirmationMatches(typed, "Freya phone"), true, typed);
  }

  input.value = "Freya tablet";
  input.dispatchEvent(new window.Event("input", { bubbles: true }));
  assert.equal(button.disabled, true);
  assert.equal(typedConfirmationMatches(input.value, "Freya phone"), false);

  const submit = new window.Event("submit", { bubbles: true, cancelable: true });
  removeForm.dispatchEvent(submit);
  assert.equal(submit.defaultPrevented, true, "wrong nickname cannot submit by Enter");
});

test("the browser gate mirrors Unicode and apostrophe folding", () => {
  const name = "Ada's phone";
  const typed = "ＡＤＡ’Ｓ　ＰＨＯＮＥ";
  const window = mount({ device: { ...base().device, nickname: name } });
  const form = window.document.querySelector("#remove-phone form");
  const input = form.querySelector("[data-danger-confirm-input]");
  const button = form.querySelector("[data-danger-confirm-submit]");

  input.value = typed;
  input.dispatchEvent(new window.Event("input", { bubbles: true }));
  assert.equal(typedConfirmationMatches(typed, name), true);
  assert.equal(button.disabled, false);
});

test("a matching nickname permits the destructive submit", () => {
  const window = mount();
  const form = window.document.querySelector("#start-over form");
  const input = form.querySelector("[data-danger-confirm-input]");
  const button = form.querySelector("[data-danger-confirm-submit]");

  input.value = "Freya phone";
  input.dispatchEvent(new window.Event("input", { bubbles: true }));
  assert.equal(button.disabled, false);

  const submit = new window.Event("submit", { bubbles: true, cancelable: true });
  form.dispatchEvent(submit);
  assert.equal(submit.defaultPrevented, false);
});

test("the UNENROLL flow remains its exact typed confirmation and is not nickname-wired", () => {
  const window = mount({ device: { ...base().device, info: { device_owner: "true" } } });
  const form = window.document.querySelector("#unenroll form");
  const input = form.querySelector("input[name=confirmation]");
  const button = form.querySelector("button[type=submit]");

  assert.equal(input.value, "");
  assert.equal(input.hasAttribute("data-danger-confirm-input"), false);
  assert.equal(button.disabled, false);
  assert.match(form.textContent, /UNENROLL/);
  assert.equal(typedConfirmationMatches("Freya phone", "UNENROLL"), false);
});
