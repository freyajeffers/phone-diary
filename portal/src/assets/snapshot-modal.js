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
      \"a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex='-1'])\"
    )].filter((element) => element.offsetParent !== null);

    const trap = (event) => {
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
      dialog.addEventListener("keydown", trap);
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
      dialog.replaceChildren(loading);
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
        // its close button and its focus handling. Inject the content and label the dialog
        // from its heading, rather than swapping in a second <dialog>.
        const loaded = new DOMParser().parseFromString(text, "text/html").body;
        const title = loaded.querySelector("h1");
        if (!title) throw new Error("Snapshot unavailable");
        title.id = "snapshot-modal-title";
        dialog.replaceChildren(...loaded.childNodes);
        dialog.setAttribute("aria-labelledby", title.id);
        dialog.querySelector("[data-snapshot-close]")?.focus();
      } catch {
        const message = document.createElement("p");
        message.setAttribute("role", "alert");
        message.textContent = dialog.dataset.errorLabel || "This layout preview is no longer available.";
        const closeButton = document.createElement("button");
        closeButton.type = "button";
        closeButton.dataset.snapshotClose = "";
        closeButton.textContent = dialog.dataset.closeLabel || "Close";
        dialog.replaceChildren(message, closeButton);
        dialog.querySelector("[data-snapshot-close]")?.focus();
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
