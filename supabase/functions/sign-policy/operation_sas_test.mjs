// Tests for the six-word Operation SAS (`W12-02G`, `R9-PT-06`).
//
// The vectors in `tools/signing/operation-sas-vectors.json` were produced once by this
// implementation and are the contract every other surface is held to: the portal's
// co-sign page, the offline card tool and `tools/verify-standalone/verify.html` must
// print the same six words for the same canonical. A change to the wordlist, the salt,
// the iteration count or the domain prefix fails here and in the browser test together.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import {
  COSIGN_DOMAIN_PREFIX,
  SAS_ITERATIONS,
  SAS_SALT,
  SAS_WORD_COUNT,
  SAS_WORDS,
  cosignChallengeText,
  operationChallenge,
  sasForCanonical,
  sasFromChallenge,
} from "./operation-sas.mjs";

const VECTORS = JSON.parse(
  readFileSync(new URL("../../../tools/signing/operation-sas-vectors.json", import.meta.url), "utf8"),
);

test("the wordlist is exactly 256 distinct, lower-case, unambiguous words", () => {
  assert.equal(SAS_WORDS.length, 256);
  assert.equal(new Set(SAS_WORDS).size, 256);
  for (const word of SAS_WORDS) {
    assert.match(word, /^[a-z]{3,8}$/, `word ${JSON.stringify(word)} is not a short plain word`);
  }
});

test("the domain-separated challenge is PD_COSIGN_V1|<op>|<canonical_sha256>", () => {
  const sha = "a".repeat(64);
  const challenge = cosignChallengeText({ operation: "delete_family", canonicalSha256: sha });
  assert.equal(challenge.ok, true);
  assert.equal(challenge.text, `${COSIGN_DOMAIN_PREFIX}delete_family|${sha}`);
});

test("an unknown operation or a non-digest is refused rather than hashed", () => {
  assert.deepEqual(cosignChallengeText({ operation: "bad op", canonicalSha256: "a".repeat(64) }), {
    ok: false,
    error: "invalid_operation",
  });
  assert.deepEqual(cosignChallengeText({ operation: "delete_family", canonicalSha256: "nothex" }), {
    ok: false,
    error: "invalid_canonical_sha256",
  });
  assert.deepEqual(cosignChallengeText({ operation: "", canonicalSha256: "a".repeat(64) }), {
    ok: false,
    error: "invalid_operation",
  });
});

test("the challenge digest is sha256 of the domain-separated text, not of the canonical", async () => {
  const canonical = VECTORS.cases[0].canonical;
  const canonicalSha = VECTORS.cases[0].canonical_sha256;
  const outcome = await operationChallenge({ operation: "delete_family", canonicalSha256: canonicalSha });
  assert.equal(outcome.ok, true);
  assert.notEqual(outcome.digestHex, canonicalSha, "the challenge must be domain-separated");
  assert.equal(outcome.digestHex, VECTORS.cases[0].challenge_sha256);
  assert.equal(outcome.text, VECTORS.cases[0].challenge_text);
  assert.equal(canonical.length > 0, true);
});

test("every published vector reproduces the six numbered words", async () => {
  for (const vector of VECTORS.cases) {
    const derived = await sasForCanonical({
      operation: vector.operation,
      canonical: vector.canonical,
    });
    assert.equal(derived.ok, true, `${vector.operation}: ${derived.error}`);
    assert.equal(derived.canonicalSha256, vector.canonical_sha256);
    assert.equal(derived.challengeHex, vector.challenge_sha256);
    assert.deepEqual(
      derived.words.map((word) => word.label),
      vector.sas,
      `${vector.operation} must print the same six words everywhere`,
    );
    assert.deepEqual(
      derived.words.map((word) => word.index),
      vector.indices,
    );
    for (const word of derived.words) {
      assert.match(word.label, /^[0-9]{2,3} · [a-z]{3,8}$/);
    }
  }
});

test("six words from 256 values is 48 bits of match code", () => {
  assert.equal(SAS_WORD_COUNT, 6);
  assert.equal(SAS_WORDS.length, 256);
  assert.equal(SAS_WORD_COUNT * Math.log2(SAS_WORDS.length), 48);
});

test("the KDF is slow by construction and refuses a request to make it faster", async () => {
  assert.ok(SAS_ITERATIONS >= 200000, "the PBKDF2 floor is 200,000 iterations");
  assert.equal(SAS_SALT, "PD_COSIGN_SAS_V1");
  const weak = await sasFromChallenge({ challengeHex: "b".repeat(64), iterations: 1000 });
  assert.deepEqual(weak, { ok: false, error: "iterations_below_floor" });
  assert.deepEqual(await sasFromChallenge({ challengeHex: "nothex" }), {
    ok: false,
    error: "invalid_challenge_digest",
  });
});

test("a different operation or a different body gives different words", async () => {
  const vector = VECTORS.cases[0];
  const otherOp = await sasForCanonical({
    operation: "reset_device",
    canonical: vector.canonical,
  });
  assert.equal(otherOp.ok, true);
  assert.notDeepEqual(
    otherOp.words.map((word) => word.label),
    vector.sas,
    "the operation is part of the challenge, so swapping it must change the words",
  );
  const otherBody = await sasForCanonical({
    operation: vector.operation,
    canonical: `${vector.canonical.slice(0, -1)}x}`,
  });
  assert.equal(otherBody.ok, true);
  assert.notDeepEqual(
    otherBody.words.map((word) => word.label),
    vector.sas,
    "one changed byte must change the words",
  );
});

test("a missing canonical is refused, not derives the empty string", async () => {
  assert.deepEqual(await sasForCanonical({ operation: "delete_family", canonical: "" }), {
    ok: false,
    error: "canonical_missing",
  });
});
