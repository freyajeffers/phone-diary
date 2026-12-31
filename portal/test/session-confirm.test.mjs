// @ts-check
import assert from "node:assert/strict";
import test from "node:test";
import vm from "node:vm";
import { Window } from "happy-dom";

import { SESSION_CONFIRM_JS } from "../src/assets/session-confirm.js";
import { sessionsPage } from "../src/views.js";
import { sessionConfirmationScript } from "../src/views/session-confirm.js";

const current = {
  id: "0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f",
  user_agent: "Mozilla/5.0 Chrome/131.0.0.0 Safari/537.36",
  started_at: "2026-12-05T10:00:00Z",
  last_seen_at: "2026-12-06T18:00:00Z",
  idle_expires_at: "2026-12-06T18:30:00Z",
};
const laptop = {
  ...current,
  id: "1c8e0f1a-2b3c-4d5e-9f60-6b7c8d9e0f1a",
  user_agent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/605.1.15 Version/18.1 Safari/605.1.15",
};

function markup() {
  return sessionsPage({
    csrf: "csrf-token",
    sessions: [current, laptop],
    currentSessionId: current.id,
    email: "parent@example.test",
  });
}

/** @returns {{ window: Window, form: HTMLFormElement, trigger: HTMLButtonElement, dialog: HTMLDialogElement, cancel: HTMLButtonElement, accept: HTMLButtonElement }} */
function mount() {
  const window = new Window({ url: "http://localhost/account/sessions" });
  window.document.body.innerHTML = markup();
  window.eval(SESSION_CONFIRM_JS);
  const form = /** @type {HTMLFormElement} */ (window.document.querySelector("[data-session-confirm-form]"));
  const trigger = /** @type {HTMLButtonElement} */ (window.document.querySelector("[data-session-confirm-trigger]"));
  const dialog = /** @type {HTMLDialogElement} */ (window.document.querySelector("dialog.session-confirm"));
  const cancel = /** @type {HTMLButtonElement} */ (dialog.querySelector("[data-session-confirm-cancel]"));
  const accept = /** @type {HTMLButtonElement} */ (dialog.querySelector("[data-session-confirm-accept]"));
  assert.ok(form && trigger && dialog && cancel && accept, "the sessions page renders the confirmation controls");
  return { window, form, trigger, dialog, cancel, accept };
}

test("the session confirmation is an external CSP-safe dialog with a no-JS form fallback", () => {
  const html = markup();
  assert.match(html, /<form[^>]+class="stack session-end-others"[^>]+data-session-confirm-form/);
  assert.match(html, /<dialog[^>]+class="session-confirm"[^>]+role="dialog" aria-modal="true"/);
  assert.match(html, /aria-labelledby="session-confirm-title"/);
  assert.match(html, /aria-describedby="session-confirm-description"/);
  assert.match(html, /id="sessions-feedback"[^>]+aria-live="polite"/);
  assert.match(html, /id="session-confirm-cancel"[^>]+data-session-confirm-cancel/);
  assert.match(html, /id="session-confirm-accept"[^>]+data-session-confirm-accept/);
  assert.equal(sessionConfirmationScript(), '<script src="/assets/session-confirm.js" defer></script>');
  assert.doesNotMatch(html, /\son[a-z]+\s*=/i);
  assert.doesNotMatch(html, /\sstyle\s*=/i);
});

test("the served session confirmation script parses as JavaScript", () => {
  assert.doesNotThrow(() => new vm.Script(SESSION_CONFIRM_JS));
});

test("opening moves focus into the dialog and cancel restores it", () => {
  const { window, trigger, dialog, cancel } = mount();
  trigger.focus();
  trigger.click();

  assert.equal(dialog.open, true, "the confirmation dialog opens before the destructive POST");
  assert.equal(window.document.activeElement, cancel, "focus moves to the first safe dialog action");

  cancel.click();
  assert.equal(dialog.open, false, "Cancel closes the dialog");
  assert.equal(window.document.activeElement, trigger, "Cancel restores focus to the opener");
});

test("Escape cancels, prevents the native close race, and restores focus", () => {
  const { window, trigger, dialog } = mount();
  trigger.focus();
  trigger.click();
  const event = new window.KeyboardEvent("keydown", { key: "Escape", bubbles: true, cancelable: true });
  dialog.dispatchEvent(event);

  assert.equal(event.defaultPrevented, true, "Escape is handled by the dialog script");
  assert.equal(dialog.open, false, "Escape cancels without submitting");
  assert.equal(window.document.activeElement, trigger, "Escape restores focus to the opener");
});

test("confirm closes the dialog and allows exactly one POST submission", () => {
  const { form, trigger, dialog, accept } = mount();
  let submissions = 0;
  form.addEventListener("submit", (event) => {
    if (event.defaultPrevented) return;
    event.preventDefault();
    submissions += 1;
  });

  trigger.click();
  accept.click();

  assert.equal(dialog.open, false, "confirm closes the dialog");
  assert.equal(submissions, 1, "confirm releases one form submission");
});
