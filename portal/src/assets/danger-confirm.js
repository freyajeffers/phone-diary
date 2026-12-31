// @ts-check
/**
 * The Reset and Remove confirmation gate. The server still validates the submitted nickname,
 * while this enhancement keeps the destructive submit disabled until the same folded
 * comparison succeeds. The submit listener also closes the implicit-submit path from
 * pressing Enter with a wrong or empty value.
 */
export const DANGER_CONFIRM_JS = `
(() => {
  const fold = (value) =>
    String(value ?? "")
      .normalize("NFKC")
      .replace(/[\\u2018\\u2019\\u201b\`\\u00b4]/g, "'")
      .replace(/\\s+/g, " ")
      .trim()
      .toLowerCase();

  const wire = () => {
    for (const form of document.querySelectorAll("[data-danger-confirm-form]")) {
      if (form.hasAttribute("data-danger-confirm-wired")) continue;
      const input = form.querySelector("[data-danger-confirm-input]");
      const button = form.querySelector("[data-danger-confirm-submit]");
      if (!input || !button) continue;
      form.setAttribute("data-danger-confirm-wired", "");

      const expected = fold(input.getAttribute("data-confirmation-value") || "");
      const matches = () => expected !== "" && fold(input.value) === expected;
      const sync = () => {
        button.disabled = !matches();
      };

      input.addEventListener("input", sync);
      form.addEventListener("submit", (event) => {
        if (matches()) return;
        event.preventDefault();
        sync();
      });
      sync();
    }
  };

  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", wire);
  else wire();
})();
`;
