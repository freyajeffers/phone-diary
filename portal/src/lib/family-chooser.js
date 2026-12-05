import { escapeHtml } from "./format.js";

/** @param {Array<{id: string, name: string}>} families */
export function familyChooserPage(families) {
  return `<h1>Families</h1><ul>${families
    .map(
      (family) =>
        `<li><a href="/f/${encodeURIComponent(String(family.id))}">${escapeHtml(family.name)}</a></li>`,
    )
    .join("")}</ul>`;
}
