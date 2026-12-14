// Split-custody Operation SAS and typed confirmation (KB-W12-02G).
//
// The six words are the cross-device check that a compromised portal cannot fake on both
// screens. These tests pin: the published vectors through the portal's helper, the offline
// card tool's `sas` output, the Markup of the co-sign page (words, consequence and the
// disabled button until the typed name matches), and the typed-confirmation phrase rule.

import assert from "node:assert/strict";
import test from "node:test";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

process.env.SUPABASE_ANON_KEY ||= "test-anon-key-for-the-custody-cases";
process.env.SUPABASE_URL ||= "http://127.0.0.1:54321";

const { cosignConfirmPhrase, cosignConsequence, operationSas } = await import("../src/lib/custody.js");
const { coSignPage, formErrorSentence, layout } = await import("../src/views.js");

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = join(HERE, "..", "..");
const VECTORS = JSON.parse(readFileSync(join(REPO, "tools", "signing", "operation-sas-vectors.json"), "utf8"));
const OFFLINE = join(REPO, "tools", "signing", "cosign-offline.mjs");

test("the portal helper derives the published six words for every vector", async () => {
  for (const vector of VECTORS.cases) {
    const labels = await operationSas(vector.operation, vector.canonical);
    assert.deepEqual(labels, vector.sas, `${vector.operation} must match the shared vectors`);
  }
});

test("an unusable canonical yields no words rather than invented ones", async () => {
  assert.deepEqual(await operationSas("delete_family", ""), []);
  assert.deepEqual(await operationSas("bad op", "{\"a\":1}"), []);
});

test("the offline card tool prints the same six words as the page", () => {
  const vector = VECTORS.cases[0];
  const dir = mkdtempSync(join(tmpdir(), "pd-sas-"));
  try {
    const file = join(dir, "canonical.txt");
    writeFileSync(file, vector.canonical);
    const out = execFileSync(process.execPath, [OFFLINE, "sas", "--op", vector.operation, "--file", file], {
      encoding: "utf8",
    });
    const labels = out
      .split("\n")
      .map((line) => line.trim())
      .filter((line) => /^\d{2,3} · [a-z]+$/.test(line));
    assert.deepEqual(labels, vector.sas);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the typed phrase is the household name for deletion and the phone's nickname for unenrolling", () => {
  assert.equal(cosignConfirmPhrase("delete_family", { name: "Winslow household" }, "Freya's phone"), "Winslow household");
  assert.equal(cosignConfirmPhrase("unenroll_device_owner", { name: "Winslow household" }, "Freya's phone"), "Freya's phone");
  // Policy publishing has the SAS and the consequence, not a typed phrase.
  assert.equal(cosignConfirmPhrase("publish_policy", { name: "Winslow household" }, "Freya's phone"), "");
  assert.match(cosignConsequence("delete_family"), /72 hours/);
  assert.match(cosignConsequence("unenroll_device_owner"), /Device Owner/);
});

test("the co-sign page shows the six words, the consequence, and keeps the key button off until it matches", () => {
  const family = { id: "fam1", name: "Winslow household" };
  const body = coSignPage({
    family,
    csrf: "csrf-token",
    action: "delete_family",
    title: "Co-sign the deletion",
    summary: "Deleting this household needs the other parent's key as well as the request.",
    challenge: "Y2hhbGxlbmdl",
    sha256: "a".repeat(64),
    offline: VECTORS.cases[0].canonical,
    keys: [{ parent_key_id: "k".repeat(64), scheme: "ed25519", label: "Kitchen card" }],
    returnPath: "/f/fam1",
    sas: VECTORS.cases[0].sas,
    confirmPhrase: "Winslow household",
    consequence: cosignConsequence("delete_family"),
    intent: {},
  });
  const html = layout({ title: "Phone Diary", body, email: "parent@example.com", familyId: family.id });
  assert.match(html, /id="cosign-sas-heading"/);
  for (const label of VECTORS.cases[0].sas) {
    assert.ok(html.includes(label), `missing SAS word ${label}`);
  }
  assert.match(html, /<strong>Winslow household<\/strong> to confirm/);
  assert.match(html, /name="cosign_confirm"/);
  assert.match(html, /schedule the whole household for deletion in 72 hours/);
  assert.match(html, /id="pd-cosign-button" disabled/);
  assert.match(html, /"confirmPhrase":"Winslow household"/);
});

test("a co-sign page without a typed phrase renders no confirmation gate", () => {
  const body = coSignPage({
    family: { id: "fam1", name: "Winslow household" },
    csrf: "csrf-token",
    action: "publish_policy",
    title: "Co-sign this policy",
    summary: "Publishing it needs the other parent's key as well as yours.",
    challenge: "Y2hhbGxlbmdl",
    sha256: "a".repeat(64),
    offline: "{\"rules\":{}}",
    keys: [],
    returnPath: "/f/fam1/policy",
    intent: {},
  });
  assert.ok(!body.includes('name="cosign_confirm"'), "no phrase means no input");
  assert.ok(!body.includes("disabled"));
});

test("the refusal sentence exists for a wrong typed name", () => {
  assert.match(formErrorSentence("confirm-cosign"), /nothing was signed/);
});
