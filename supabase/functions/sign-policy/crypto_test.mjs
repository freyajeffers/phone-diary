import assert from "node:assert/strict";
import test from "node:test";
import { webcrypto } from "node:crypto";

import { signCanonical, verifyCanonical } from "./crypto.mjs";

const toBase64 = (bytes) => Buffer.from(bytes).toString("base64");

test("the signing boundary accepts the genuine canonical bytes only", async () => {
  const pair = await webcrypto.subtle.generateKey(
    { name: "Ed25519" },
    true,
    ["sign", "verify"],
  );
  const pkcs8 = toBase64(await webcrypto.subtle.exportKey("pkcs8", pair.privateKey));
  const spki = toBase64(await webcrypto.subtle.exportKey("spki", pair.publicKey));
  const canonical = '{"command_id":"c1","device_id":"d1"}';
  const signature = await signCanonical(pkcs8, canonical, webcrypto.subtle);

  assert.equal(await verifyCanonical(spki, canonical, signature, webcrypto.subtle), true);
  assert.equal(await verifyCanonical(spki, `${canonical} `, signature, webcrypto.subtle), false);
});

test("a valid signature from another key is rejected", async () => {
  const first = await webcrypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const second = await webcrypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const pkcs8 = toBase64(await webcrypto.subtle.exportKey("pkcs8", second.privateKey));
  const spki = toBase64(await webcrypto.subtle.exportKey("spki", first.publicKey));
  const signature = await signCanonical(pkcs8, "canonical", webcrypto.subtle);

  assert.equal(await verifyCanonical(spki, "canonical", signature, webcrypto.subtle), false);
});

test("the signing key is imported once per isolate, not once per request (R5-04)", async () => {
  const pair = await webcrypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const pkcs8 = toBase64(await webcrypto.subtle.exportKey("pkcs8", pair.privateKey));
  let imports = 0;
  const counting = {
    importKey(...args) {
      imports += 1;
      return webcrypto.subtle.importKey(...args);
    },
    sign(...args) {
      return webcrypto.subtle.sign(...args);
    },
  };

  const first = await signCanonical(pkcs8, "canonical-1", counting);
  const second = await signCanonical(pkcs8, "canonical-2", counting);
  assert.equal(imports, 1);
  assert.notEqual(first, second, "the two texts still get their own signatures");

  // A different subtle implementation is a different cache, not a stolen key handle.
  let otherImports = 0;
  const other = {
    importKey(...args) {
      otherImports += 1;
      return webcrypto.subtle.importKey(...args);
    },
    sign(...args) {
      return webcrypto.subtle.sign(...args);
    },
  };
  await signCanonical(pkcs8, "canonical-3", other);
  assert.equal(otherImports, 1);
});
