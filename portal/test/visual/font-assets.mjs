// @ts-check

import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const FONT_ROOT = fileURLToPath(new URL("./assets/fonts/", import.meta.url));
const FONT_FILES = Object.freeze({
  "/assets/fonts/Roboto-Regular.ttf": "Roboto-Regular.ttf",
  "/assets/fonts/Roboto-Medium.ttf": "Roboto-Medium.ttf",
  "/assets/fonts/Roboto-SemiBold.ttf": "Roboto-SemiBold.ttf",
  "/assets/fonts/Roboto-Bold.ttf": "Roboto-Bold.ttf",
});

const FONT_BODIES = new Map(
  Object.entries(FONT_FILES).map(([path, filename]) => [path, readFileSync(`${FONT_ROOT}/${filename}`)]),
);

/**
 * Return a bundled font response for a fixture URL, or null for an ordinary asset path.
 * @param {string} path
 */
export function visualFontResponse(path) {
  const body = FONT_BODIES.get(path);
  return body ? { type: "font/ttf", body } : null;
}
