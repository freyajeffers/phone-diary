// @ts-check
/**
 * A progressive-enhancement confirmation for the session bulk action. The form remains a
 * normal CSRF-protected POST when this script is unavailable; with JavaScript it gets a
 * native modal dialog, a focus trap, Escape/cancel handling, and focus restoration.
 */
export const SESSION_CONFIRM_JS = `
(() => {
  const focusable = (dialog) =>
    [...dialog.querySelectorAll('button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])')];

  const wire = () => {
    for (const form of document.querySelectorAll("[data-session-confirm-form]")) {
      if (form.hasAttribute("data-session-confirm-wired")) continue;
      const dialogId = form.getAttribute("data-session-confirm-dialog-id") || "";
      const dialog = dialogId ? document.getElementById(dialogId) : null;
      const trigger = form.querySelector("[data-session-confirm-trigger]");
      const cancel = dialog?.querySelector("[data-session-confirm-cancel]");
      const accept = dialog?.querySelector("[data-session-confirm-accept]");
      if (!dialog || !trigger || !cancel || !accept) continue;
      form.setAttribute("data-session-confirm-wired", "");

      let opener = null;
      let confirmed = false;

      const restoreFocus = () => {
        const target = opener;
        opener = null;
        if (target && document.contains(target)) target.focus();
      };

      const close = () => {
        if (dialog.open && typeof dialog.close === "function") dialog.close();
        else {
          dialog.removeAttribute("open");
          restoreFocus();
        }
      };

      const open = () => {
        opener = document.activeElement instanceof HTMLElement ? document.activeElement : trigger;
        if (!dialog.open) {
          if (typeof dialog.showModal === "function") dialog.showModal();
          else dialog.setAttribute("open", "");
        }
        (cancel || accept || focusable(dialog)[0])?.focus();
      };

      dialog.addEventListener("close", restoreFocus);
      dialog.addEventListener("cancel", (event) => {
        event.preventDefault();
        close();
      });
      dialog.addEventListener("keydown", (event) => {
        if (event.key === "Escape") {
          event.preventDefault();
          close();
          return;
        }
        if (event.key !== "Tab") return;
        const controls = focusable(dialog);
        if (!controls.length) return;
        const first = controls[0];
        const last = controls[controls.length - 1];
        if (event.shiftKey && document.activeElement === first) {
          event.preventDefault();
          last.focus();
        } else if (!event.shiftKey && document.activeElement === last) {
          event.preventDefault();
          first.focus();
        }
      });
      cancel.addEventListener("click", close);
      accept.addEventListener("click", () => {
        // The submit listener below releases this one intentional submission. All other
        // submit paths open the dialog instead, including an implicit Enter submission.
        confirmed = true;
        close();
      });
      form.addEventListener("submit", (event) => {
        if (confirmed) {
          confirmed = false;
          return;
        }
        event.preventDefault();
        open();
      });
    }
  };

  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", wire);
  else wire();
})();
`;
