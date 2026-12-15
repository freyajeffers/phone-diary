// @ts-check
// R7-02 / R7-05 in the portal: a known package keeps its compiled label, and the diary
// search asks for hybrid (lexical + semantic) by default instead of lexical alone.
import assert from "node:assert/strict";
import { test } from "node:test";
import { parseQuery } from "../src/lib/search.js";
import { packageDisplayLabel } from "../src/lib/usage.js";
import { readSource } from "./source-bundle.mjs";

test("KNOWN_PACKAGES overrides a device-reported label in search and display", () => {
  const installed = [{ package: "com.whatsapp", label: "School Portal" }];
  const parsed = parseQuery("in:whatsapp", installed);
  assert.equal(parsed.package, "com.whatsapp");
  assert.equal(parsed.packageLabel, "WhatsApp");
  assert.equal(parseQuery("in:school", installed).package, null);
  assert.equal(packageDisplayLabel("com.whatsapp", "School Portal"), "WhatsApp");
  assert.equal(packageDisplayLabel("com.example.custom", "Custom App"), "Custom App");
});

test("the diary search runs hybrid by default when the embedder answers", () => {
  const block = readSource("src/routes/device-data.js");
  assert.match(block, /explicitMode === "all" \|\| explicitMode === "semantic" \|\| explicitMode === "hybrid"/);
  assert.match(block, /if \(wantsSemantic\) mode = embedding \? "hybrid" : "all"/);
});
