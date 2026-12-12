// @ts-check
// The pre-publish safety panel: what the linter found, in the page's own words.
//
// The panel appears above the publish button on the advanced page and at the top of a
// refused publish. It is a list, not an alert dialog: a parent reads it, changes a field,
// and publishes — nothing is hidden behind a second click.

import { escapeHtml } from "../lib/format.js";
import { lintSummarySentence } from "../lib/policy-linter.js";

/**
 * @param {ReadonlyArray<{severity: string, sentence: string, path: string, inForce?: boolean}>} findings
 * @returns {string} HTML, or "" when the policy is clean
 */
export function policyLintSection(findings = []) {
  if (!Array.isArray(findings) || findings.length === 0) return "";
  const items = findings
    .map((finding) => {
      const label = finding.inForce
        ? "Already in force"
        : finding.severity === "block" ? "Cannot publish" : "Worth knowing";
      const tone = finding.inForce ? "warn" : finding.severity === "block" ? "bad" : "warn";
      return `<li><span class="pill ${tone}">${label}</span> <span>${escapeHtml(finding.sentence)}</span></li>`;
    })
    .join("\n");

  return `<section class="card" aria-labelledby="policy-lint-heading">
  <h2 id="policy-lint-heading">Before you publish</h2>
  <p class="meta">${escapeHtml(lintSummarySentence(findings))}</p>
  <ul class="list-plain">${items}</ul>
</section>`;
}
