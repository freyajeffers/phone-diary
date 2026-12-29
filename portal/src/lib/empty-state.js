// @ts-check
// The calm drawing every page shows where there is nothing to show.
//
// It lives in its own module because two renderers need it — the page functions in
// views.js and the diary's own timeline and search in lib/diary-view.js. Leaving it in
// views.js would have made diary-view.js import the file that imports diary-view.js, and
// a cycle between two view modules is the kind of thing that works until the day one of
// them is imported first. views.js re-exports it, because its callers and its tests have
// always reached for it there.

import { illustrationSvg } from "./illustrations.js";

/**
 * A drawing, a sentence, and nothing else: the shape a page takes when there is no data
 * rather than a problem. `html` is required because an illustration with no sentence is a
 * shrug — the reader learns that something is absent and not what.
 *
 * @param {{illustration: string, html: string, className?: string, role?: "status"}} opts
 */
export function emptyState({ illustration, html, className = "", role = "" }) {
  if (typeof html !== "string" || html.trim() === "") {
    throw new Error("an empty state needs the sentence that explains it");
  }
  const roleAttr = role === "status" ? ` role="${role}"` : "";
  return `<div class="empty${className ? ` ${className}` : ""}"${roleAttr}>
  ${illustrationSvg(illustration)}
  <div class="empty-copy">${html}</div>
</div>`;
}
