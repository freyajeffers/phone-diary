// @ts-check
// Shared plain-language copy registry loader for Parent Portal.
//
// Reads `contracts/plain-language-copy.json` so Portal and Android use the exact
// same plain-language labels for command kinds, command states, sensitive-read
// categories, custody actions, update outcomes, and audit tables.

import { readFileSync } from "node:fs";

const REGISTRY_URL = new URL("../../../contracts/plain-language-copy.json", import.meta.url);

/**
 * @typedef {{
 *   version: number,
 *   commandKinds: Record<string, string>,
 *   commandStates: Record<string, string>,
 *   sensitiveReadCategories: Record<string, string>,
 *   custodyActions: Record<string, string>,
 *   updateOutcomes: Record<string, string>,
 *   auditTables: Record<string, string>,
 *   hardeningProfiles: Record<string, string>,
 *   attestationLevels: Record<string, string>,
 * }} PlainLanguageRegistry
 */

/** @type {Readonly<PlainLanguageRegistry>} */
export const PLAIN_LANGUAGE_REGISTRY = Object.freeze(JSON.parse(readFileSync(REGISTRY_URL, "utf8")));

/**
 * Convert an unknown snake_case or kebab-case identifier into plain words as a safe fallback
 * so raw enum tokens never leak into primary family copy.
 *
 * @param {unknown} raw
 * @param {string} fallback
 * @returns {string}
 */
function humanizeFallback(raw, fallback) {
  const cleaned = String(raw ?? "")
    .trim()
    .replace(/[_-]+/g, " ")
    .replace(/\s+/g, " ");
  if (!cleaned) return fallback;
  return cleaned.charAt(0).toUpperCase() + cleaned.slice(1).toLowerCase();
}

/**
 * @param {Record<string, string>} map
 * @param {unknown} key
 * @param {string} fallback
 * @param {{ caseMode?: "lower" | "upper" }} [options]
 * @returns {string}
 */
function lookup(map, key, fallback, { caseMode = "lower" } = {}) {
  const text = String(key ?? "").trim();
  if (!text) return fallback;
  const normalized = caseMode === "upper" ? text.toUpperCase() : text.toLowerCase();
  if (Object.hasOwn(map, normalized)) return map[normalized];
  if (Object.hasOwn(map, text)) return map[text];
  return humanizeFallback(text, fallback);
}

/** @param {unknown} kind */
export function commandKindLabel(kind) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.commandKinds, kind, "Phone action");
}

/** @param {unknown} state */
export function commandStateLabel(state) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.commandStates, state, "Unknown");
}

/** @param {unknown} category */
export function sensitiveReadCategoryLabel(category) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.sensitiveReadCategories, category, "Records");
}

/** @param {unknown} action */
export function custodyActionLabel(action) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.custodyActions, action, "Family change");
}

/** @param {unknown} outcome */
export function updateOutcomeLabel(outcome) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.updateOutcomes, outcome, "Unknown", { caseMode: "upper" });
}

/** @param {unknown} table */
export function auditTableLabel(table) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.auditTables, table, "Record");
}

/** @param {unknown} profile */
export function hardeningProfileLabel(profile) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.hardeningProfiles, profile, "Unknown");
}

/** @param {unknown} level */
export function attestationLevelLabel(level) {
  return lookup(PLAIN_LANGUAGE_REGISTRY.attestationLevels, level, "Not reported yet");
}
