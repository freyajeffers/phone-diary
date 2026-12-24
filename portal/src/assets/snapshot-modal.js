// @ts-check
/**
 * The diary snapshot overlay. It is a same-origin enhancement: the diary remains a
 * complete server-rendered page and the details link remains available without scripts.
 */
export const SNAPSHOT_MODAL_JS = `
(() => {
  const ready = () => {
    document.documentElement.classList.add("snapshot-modal-enhanced");
    const dialog = document.querySelector("dialog.snapshot-modal");
    let returnFocus = null;

    const close = () => {
      if (!dialog) return;
      dialog.close();
    };

    const focusables = () => [...dialog.querySelectorAll(
      "a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex='-1'])"
    )].filter((element) => element.offsetParent !== null);

    // The fragment is content-only, so the shell owns the content area the overlay fills
    // and the close control that stays put while the content is swapped (including
    // between schematic and bounds). The pre-shell empty dialog had no close control to
    // lose, so falling back to the dialog is safe for it; the panel is never a content
    // target, because it also holds the close button.
    const content = () => dialog.querySelector("[data-snapshot-body]") ?? dialog;
    const placeholderTitle = () => dialog.querySelector("[data-snapshot-title-placeholder]");
    const closeButton = () => dialog.querySelector("[data-snapshot-close]");

    const onKeydown = (event) => {
      // Browsers fire a cancel event for Escape on a modal dialog, but the key is
      // the documented contract and some engines only surface it as a key. Closing on
      // the key keeps the behaviour explicit; the cancel listener below remains
      // for engines that cancel without a key event.
      if (event.key === "Escape") {
        event.preventDefault();
        close();
        return;
      }
      if (event.key !== "Tab") return;
      const items = focusables();
      if (!items.length) return;
      const first = items[0];
      const last = items[items.length - 1];
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    };

    const wire = () => {
      if (!dialog) return;
      dialog.addEventListener("keydown", onKeydown);
      dialog.addEventListener("cancel", (event) => {
        event.preventDefault();
        close();
      });
      dialog.addEventListener("click", (event) => {
        if (event.target === dialog) close();
        if (event.target.closest("[data-snapshot-close]")) close();
      });
      dialog.addEventListener("close", () => {
        if (returnFocus && document.contains(returnFocus)) returnFocus.focus();
        returnFocus = null;
      });
    };

    const show = async (button) => {
      const url = button.getAttribute("data-snapshot-url") || button.getAttribute("href");
      if (!dialog || !url) return;
      const switchingInside = dialog.open && dialog.contains(button);
      if (dialog.open && !switchingInside) return;
      if (!switchingInside) returnFocus = button;
      const loading = document.createElement("p");
      loading.className = "meta";
      loading.textContent = dialog.dataset.loadingLabel || "Loading layout preview…";
      content().replaceChildren(loading);
      if (!dialog.open) {
        try {
          dialog.showModal();
        } catch {
          returnFocus = null;
          return;
        }
      }
      try {
        const controller = new AbortController();
        const timeout = setTimeout(() => controller.abort(), 10000);
        const response = await fetch(url, {
          headers: { Accept: "text/html" },
          signal: controller.signal,
        });
        clearTimeout(timeout);
        if (!response.ok) throw new Error("Snapshot unavailable");
        const text = await response.text();
        // The fragment is the content only: the diary page already owns the open dialog,
        // its close button and its focus handling. Inject the content into the shell's
        // content area and label the dialog from its heading, rather than swapping in a
        // second <dialog> and dropping the close control.
        const loaded = new DOMParser().parseFromString(text, "text/html").body;
        const heading = loaded.querySelector("h1");
        if (!heading) throw new Error("Snapshot unavailable");
        // The placeholder heading names the dialog while the fragment loads. The
        // fragment's h1 takes that id only after the placeholder is gone, so
        // aria-labelledby resolves to exactly one element and a mode swap cannot
        // remove the heading it is currently labelling.
        placeholderTitle()?.remove();
        heading.id = "snapshot-modal-title";
        content().replaceChildren(...loaded.childNodes);
        dialog.setAttribute("aria-labelledby", heading.id);
        closeButton()?.focus();
      } catch {
        const message = document.createElement("p");
        message.setAttribute("role", "alert");
        message.textContent = dialog.dataset.errorLabel || "This layout preview is no longer available.";
        const placeholder = placeholderTitle();
        if (placeholder) placeholder.textContent = message.textContent;
        content().replaceChildren(message);
        closeButton()?.focus();
      }
    };

    wire();
    document.addEventListener("click", (event) => {
      const button = event.target.closest("[data-snapshot-open]");
      if (!button) return;
      event.preventDefault();
      show(button);
    });
  };
  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", ready);
  else ready();
})();
`;
