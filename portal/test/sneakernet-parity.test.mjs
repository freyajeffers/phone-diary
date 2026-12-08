import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import {
  BUNDLE_FORMAT,
  KIND_EVENTS,
  MAX_BYTES,
  MIN_PASSPHRASE_LENGTH,
  NotBundleError,
  WrongPassphraseError,
  headerBytes,
  importableEvents,
  inspectBundle,
  openBundle,
  policyBundleBody,
  readBundle,
  sealBundle,
} from "../src/lib/sneakernet.js";

// One file of vectors, read by SneakernetFormatTest.kt as well. A bundle written on the
// phone has to open on the portal and the other way round, so both sides are held to the
// same passphrase, salt, iv and container bytes rather than to each other's opinions.
const vectors = JSON.parse(
  readFileSync(
    new URL("../../android/app/src/test/resources/sneakernet-parity-vectors.json", import.meta.url),
    "utf8",
  ),
);

const SALT = Buffer.from(vectors.salt_hex, "hex");
const IV = Buffer.from(vectors.iv_hex, "hex");

test("the portal opens the container the phone wrote", () => {
  const container = Buffer.from(vectors.container_base64, "base64");
  const opened = openBundle({ container, passphrase: vectors.passphrase });
  assert.equal(opened.toString("utf8"), vectors.plaintext);
});

test("the portal writes the same bytes the phone wrote", () => {
  const container = sealBundle({
    plaintext: vectors.plaintext,
    passphrase: vectors.passphrase,
    salt: SALT,
    iv: IV,
    iterations: vectors.iterations,
  });
  assert.equal(container.toString("base64"), vectors.container_base64);
});

test("the header names the algorithm the file was written with", () => {
  const container = Buffer.from(vectors.container_base64, "base64");
  const header = inspectBundle(container);
  assert.equal(header.version, 1);
  assert.equal(header.mode, 1);
  assert.equal(header.iterations, vectors.iterations);
  assert.deepEqual(header.salt, SALT);
  assert.deepEqual(header.iv, IV);
  assert.equal(headerBytes(vectors.iterations, SALT, IV).length, vectors.header_bytes);
});

test("a wrong passphrase does not open the file", () => {
  const container = Buffer.from(vectors.container_base64, "base64");
  assert.throws(
    () => openBundle({ container, passphrase: "not the right passphrase" }),
    WrongPassphraseError,
  );
});

test("a tampered header fails closed instead of weakening the key", () => {
  // Lowering the declared iteration count is the attack the associated data exists for:
  // without it the file would open under a much cheaper key.
  const container = Buffer.from(vectors.container_base64, "base64");
  container[9] = 1;
  assert.throws(() => openBundle({ container, passphrase: vectors.passphrase }), WrongPassphraseError);
});

test("a tampered body does not open", () => {
  const container = Buffer.from(vectors.container_base64, "base64");
  container[container.length - 1] ^= 0x01;
  assert.throws(() => openBundle({ container, passphrase: vectors.passphrase }), WrongPassphraseError);
});

test("a file that is not a bundle is refused by name", () => {
  assert.throws(
    () => inspectBundle(Buffer.from("PDBK-not-a-sneakernet-bundle", "ascii")),
    NotBundleError,
  );
  assert.throws(() => inspectBundle(Buffer.from("PDS", "ascii")), NotBundleError);
});

test("two seals of the same sentence do not produce the same file", () => {
  const first = sealBundle({ plaintext: "hello", passphrase: "correct horse battery" });
  const second = sealBundle({ plaintext: "hello", passphrase: "correct horse battery" });
  assert.notEqual(first.toString("base64"), second.toString("base64"));
  assert.equal(openBundle({ container: second, passphrase: "correct horse battery" }).toString("utf8"), "hello");
});

test("a short passphrase is refused rather than accepted quietly", () => {
  assert.throws(() => sealBundle({ plaintext: "hello", passphrase: "short" }));
  assert.equal(MIN_PASSPHRASE_LENGTH, 12);
});

test("a policy bundle carries the six fields a phone verifies", () => {
  const body = JSON.parse(
    policyBundleBody({
      policy: {
        revision: 7,
        canonical: '{"rules":{}}',
        sha256: "abc",
        key_id: "local-dev-1",
        signing_key: "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----\n",
        signature: "c2ln",
      },
      familyId: "family-1",
      deviceId: "device-1",
      createdAt: "2026-12-07T18:00:00Z",
    }),
  );

  assert.equal(body.format, BUNDLE_FORMAT);
  assert.equal(body.kind, "policy");
  assert.equal(body.family_id, "family-1");
  assert.equal(body.device_id, "device-1");
  assert.deepEqual(Object.keys(body.policy).sort(), [
    "canonical",
    "key_id",
    "revision",
    "sha256",
    "signature",
    "signing_key",
  ]);
});

test("a document that is not a bundle is refused, whatever it parses as", () => {
  assert.throws(() => readBundle('{"format":"something-else","kind":"events"}'), NotBundleError);
  assert.throws(() => readBundle("not json at all"), NotBundleError);
  assert.throws(
    () => readBundle(`{"format":"${BUNDLE_FORMAT}","version":1,"kind":"events","events":[]}`),
    NotBundleError,
  );
  assert.throws(
    () => readBundle(`{"format":"${BUNDLE_FORMAT}","version":1,"kind":"selfie"}`),
    NotBundleError,
  );
  assert.throws(
    () => readBundle(`{"format":"${BUNDLE_FORMAT}","version":99,"kind":"events","events":[{}]}`),
    NotBundleError,
  );
});

test("an events bundle is shaped into the batch the import RPC accepts", () => {
  const body = readBundle(
    JSON.stringify({
      format: BUNDLE_FORMAT,
      version: 1,
      kind: KIND_EVENTS,
      created_at: "now",
      family_id: "f",
      device_id: "d",
      events: [
        {
          event_id: "00000000-0000-0000-0000-000000000001",
          event_type: "SCREEN_ON",
          observed_at: "2026-12-06T10:00:00Z",
          // A file can carry anything; only the columns the ingest function reads survive.
          extra_field_an_attacker_added: "ignored",
        },
      ],
    }),
  );
  const rows = importableEvents(body.events);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].event_id, "00000000-0000-0000-0000-000000000001");
  assert.equal(rows[0].schema_version, 1);
  assert.equal(rows[0].source, "sneakernet");
  assert.equal("extra_field_an_attacker_added" in rows[0], false);
});

test("the ceiling is a real ceiling", () => {
  assert.equal(MAX_BYTES, 4 * 1024 * 1024);
});
