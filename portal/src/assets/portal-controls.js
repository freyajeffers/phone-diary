// @ts-check
/**
 * Progressive enhancement for header preference dropdowns (`#pd-language`, `#pd-theme`).
 * Submits the owning GET form immediately on change so no confirmation button is needed.
 */
export const PORTAL_CONTROLS_JS = `
(() => {
  for (const id of ["pd-language", "pd-theme"]) {
    const select = document.getElementById(id);
    if (!select) continue;
    select.addEventListener("change", () => {
      const form = select.form || select.closest("form");
      if (form) form.submit();
    });
  }
})();
`;
