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
  MAX_ITERATIONS,
  MIN_ITERATIONS,
  SNEAKERNET_ITERATIONS,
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

test("the portal opens the container the phone wrote", async () => {
  const container = Buffer.from(vectors.container_base64, "base64");
  const opened = await openBundle({ container, passphrase: vectors.passphrase });
  assert.equal(opened.toString("utf8"), vectors.plaintext);
});

test("the portal writes the same bytes the phone wrote", async () => {
  const container = await sealBundle({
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

test("a wrong passphrase does not open the file", async () => {
  const container = Buffer.from(vectors.container_base64, "base64");
  await assert.rejects(
    () => openBundle({ container, passphrase: "not the right passphrase" }),
    WrongPassphraseError,
  );
});

test("a declared cost this side will not pay is refused before any key is derived", async () => {
  // The count is in the file, so a file can ask for four billion iterations. Deriving
  // first and checking afterwards would already have spent the hours; the check is in
  // `inspectBundle`, which reads the header and nothing else.
  for (const [iterations, why] of [
    [1, "a count that is no cost at all"],
    [MIN_ITERATIONS - 1, "just under the floor"],
    [MAX_ITERATIONS + 1, "past the ceiling"],
    [0xffff_ffff, "the largest a four-byte field can hold"],
  ]) {
    const container = Buffer.from(vectors.container_base64, "base64");
    container.writeUInt32BE(iterations >>> 0, 6);
    assert.throws(() => inspectBundle(container), NotBundleError, why);
    // `openBundle` refuses through the same header read, so nothing is derived.
    await assert.rejects(() => openBundle({ container, passphrase: vectors.passphrase }), NotBundleError, why);
  }
});

test("a header tampered within the accepted range fails closed instead of weakening the key", async () => {
  // The declared count is part of the associated data, so a file whose count was edited
  // does not open under either count. This is the attack the AAD exists for.
  const container = Buffer.from(vectors.container_base64, "base64");
  container.writeUInt32BE(MIN_ITERATIONS + 50_000, 6);
  await assert.rejects(
    () => openBundle({ container, passphrase: vectors.passphrase }),
    WrongPassphraseError,
  );
});

test("a tampered body does not open", async () => {
  const container = Buffer.from(vectors.container_base64, "base64");
  container[container.length - 1] ^= 0x01;
  await assert.rejects(
    () => openBundle({ container, passphrase: vectors.passphrase }),
    WrongPassphraseError,
  );
});

test("a file that is not a bundle is refused by name", () => {
  assert.throws(
    () => inspectBundle(Buffer.from("PDBK-not-a-sneakernet-bundle", "ascii")),
    NotBundleError,
  );
  assert.throws(() => inspectBundle(Buffer.from("PDS", "ascii")), NotBundleError);
});

test("the cost this side writes is the clamped one, and the file says so", async () => {
  assert.equal(SNEAKERNET_ITERATIONS, 600_000);
  for (const [asked, written] of [
    [1, MIN_ITERATIONS],
    [0, MIN_ITERATIONS],
    [0xffff_ffff, MAX_ITERATIONS],
    [SNEAKERNET_ITERATIONS, SNEAKERNET_ITERATIONS],
  ]) {
    const container = await sealBundle({
      plaintext: "hello",
      passphrase: "correct horse battery",
      iterations: asked,
    });
    assert.equal(inspectBundle(container).iterations, written, `asked ${asked}`);
    // And what was written is what opens.
    assert.equal(
      (await openBundle({ container, passphrase: "correct horse battery" })).toString("utf8"),
      "hello",
    );
  }
});

test("two seals of the same sentence do not produce the same file", async () => {
  const first = await sealBundle({ plaintext: "hello", passphrase: "correct horse battery" });
  const second = await sealBundle({ plaintext: "hello", passphrase: "correct horse battery" });
  assert.notEqual(first.toString("base64"), second.toString("base64"));
  assert.equal(
    (await openBundle({ container: second, passphrase: "correct horse battery" })).toString("utf8"),
    "hello",
  );
});

test("a short passphrase is refused rather than accepted quietly", async () => {
  await assert.rejects(() => sealBundle({ plaintext: "hello", passphrase: "short" }));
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

test("a v2 policy bundle carries the bytes its signature covers, and a v1 one does not", () => {
  // After the cutover the signature covers `signed_payload`, not `canonical`. A bundle that
  // carried the signature without it could never be verified by the phone.
  const policy = {
    revision: 7,
    canonical: '{"rules":{}}',
    sha256: "abc",
    key_id: "local-dev-1",
    signing_key: "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----\n",
    signature: "c2ln",
  };
  const v2 = JSON.parse(
    policyBundleBody({
      policy,
      familyId: "family-1",
      deviceId: "device-1",
      createdAt: "now",
      envelopeVersion: 2,
      signedPayload: "UERfUE9MSUNZX1YxAA==",
    }),
  );
  assert.equal(v2.policy.envelope_version, 2);
  assert.equal(v2.policy.signed_payload, "UERfUE9MSUNZX1YxAA==");

  // v1 stays the six-field document: an older phone must not see fields it cannot read,
  // and the phone's own default is v1.
  const v1 = JSON.parse(
    policyBundleBody({ policy, familyId: "family-1", deviceId: "device-1", createdAt: "now" }),
  );
  assert.equal("envelope_version" in v1.policy, false);
  assert.equal("signed_payload" in v1.policy, false);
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
