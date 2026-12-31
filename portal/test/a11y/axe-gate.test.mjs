// @ts-check
import assert from "node:assert/strict";
import test from "node:test";

import { classifyAxeViolations } from "./axe-gate.mjs";

const node = (target) => ({ target: [target] });

test("axe gate blocks only serious and critical impacts", () => {
  const verdict = classifyAxeViolations("account", [
    { id: "minor-rule", impact: "minor", nodes: [node(".minor")] },
    { id: "moderate-rule", impact: "moderate", nodes: [node(".moderate")] },
    { id: "serious-rule", impact: "serious", nodes: [node(".serious")] },
    { id: "critical-rule", impact: "critical", nodes: [node(".critical")] },
  ]);
  assert.deepEqual(verdict.blocking.map((violation) => violation.id), ["serious-rule", "critical-rule"]);
  assert.deepEqual(verdict.nonBlocking.map((violation) => violation.id), ["minor-rule", "moderate-rule"]);
});

test("axe gate recognizes an exact documented low-impact baseline", () => {
  const verdict = classifyAxeViolations("sessions", [
    { id: "baseline-rule", impact: "minor", nodes: [node(".known-minor")] },
    { id: "new-rule", impact: "minor", nodes: [node(".new-minor")] },
  ], [
    { page: "sessions", id: "baseline-rule", targets: [".known-minor"] },
  ]);
  assert.deepEqual(verdict.baselined.map((violation) => violation.id), ["baseline-rule"]);
  assert.deepEqual(verdict.unbaselined.map((violation) => violation.id), ["new-rule"]);
});

test("a low-impact baseline cannot hide a serious violation", () => {
  const verdict = classifyAxeViolations("sessions", [
    { id: "same-rule", impact: "serious", nodes: [node(".known-minor")] },
  ], [
    { page: "sessions", id: "same-rule", targets: [".known-minor"] },
  ]);
  assert.deepEqual(verdict.blocking.map((violation) => violation.id), ["same-rule"]);
  assert.deepEqual(verdict.baselined, []);
});
