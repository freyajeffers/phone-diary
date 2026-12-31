// @ts-check
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

/** @typedef {{id: string, impact: string|null, nodes: {target: string[]}[]}} AxeViolation */
/** @typedef {{page: string, id: string, targets?: string[]}} AxeBaselineEntry */

const baselinePath = fileURLToPath(new URL("./axe-baseline.json", import.meta.url));
const baselineDocument = JSON.parse(readFileSync(baselinePath, "utf8"));
/** @type {AxeBaselineEntry[]} */
export const AXE_MINOR_ALLOWLIST = baselineDocument.violations ?? [];
const BLOCKING_IMPACTS = new Set(["serious", "critical"]);

/**
 * @param {string} page
 * @param {AxeViolation} violation
 * @param {AxeBaselineEntry[]} allowlist
 */
function isBaselined(page, violation, allowlist) {
  if (BLOCKING_IMPACTS.has(violation.impact ?? "")) return false;
  return allowlist.some((entry) => {
    if (entry.page !== page || entry.id !== violation.id) return false;
    const targets = entry.targets ?? [];
    return targets.length === 0 || violation.nodes.every((node) => targets.includes(node.target.join(" ")));
  });
}

/**
 * Keep the threshold decision in one small, unit-tested module. Minor and moderate findings
 * remain visible in the report; only serious/critical findings fail this layer. A low-impact
 * finding can be recorded in `axe-baseline.json` without weakening the blocking threshold.
 *
 * @param {string} page
 * @param {AxeViolation[]} violations
 * @param {AxeBaselineEntry[]} [allowlist]
 */
export function classifyAxeViolations(page, violations, allowlist = AXE_MINOR_ALLOWLIST) {
  const blocking = violations.filter((violation) => BLOCKING_IMPACTS.has(violation.impact ?? ""));
  const nonBlocking = violations.filter((violation) => !BLOCKING_IMPACTS.has(violation.impact ?? ""));
  const baselined = nonBlocking.filter((violation) => isBaselined(page, violation, allowlist));
  const unbaselined = nonBlocking.filter((violation) => !isBaselined(page, violation, allowlist));
  return { blocking, nonBlocking, baselined, unbaselined };
}
