// Known-answer test against RFC 8291 Appendix A.
//
// The RFC publishes every intermediate value for one message, so this pins the
// implementation to the spec rather than to itself. Run with plain Node:
//
//   node supabase/functions/_shared/webpush_test.mjs
//
// Node runs it directly because webpush.js is plain ESM with JSDoc types.

import assert from "node:assert/strict";
import { encryptWebPush, b64urlToBytes, bytesToB64url } from "./webpush.js";

// --- RFC 8291 Appendix A inputs -------------------------------------------
const PLAINTEXT = b64urlToBytes("V2hlbiBJIGdyb3cgdXAsIEkgd2FudCB0byBiZSBhIHdhdGVybWVsb24");
const UA_PUBLIC = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4";
const AS_PRIVATE = "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw";
const SALT = b64urlToBytes("DGv6ra1nlYgDCS1FRnbzlw");
const AUTH_SECRET = "BTBZMqHH6r4Tts7J_aSIgg";

const EXPECTED_CEK = "oIhVW04MRdy2XN9CiKLxTg";
const EXPECTED_NONCE = "4h_95klXJ5E_qnoN";
const EXPECTED_HEADER =
  "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIg" +
  "Dll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8";
const EXPECTED_CIPHERTEXT = "8pfeW0KbunFT06SuDKoJH9Ql87S1QUrdirN6GcG7sFz1y1sqLgVi1VhjVkHsUoEsbI_0LpXMuGvnzQ";

// The RFC prints as_public across wrapped lines, so a copy of it is easy to
// truncate. The published 86-octet header is not ambiguous: salt(16) ||
// rs(4) || idlen(1) || key(idlen). Recover the point from there.
const headerBytes = b64urlToBytes(EXPECTED_HEADER);
assert.equal(headerBytes.length, 86, "record header must be 86 octets");
assert.equal(headerBytes[20], 65, "idlen must be 65 (uncompressed P-256)");
const asPoint = headerBytes.slice(21, 86);
assert.equal(asPoint[0], 4, "as_public must start with the uncompressed-point tag");
assert.equal(b64urlToBytes(UA_PUBLIC).length, 65, "ua_public must be 65 octets");
assert.equal(SALT.length, 16, "salt must be 16 octets");
assert.equal(b64urlToBytes(AUTH_SECRET).length, 16, "auth_secret must be 16 octets");
const asPrivateJwk = {
  kty: "EC",
  crv: "P-256",
  d: AS_PRIVATE,
  x: bytesToB64url(asPoint.slice(1, 33)),
  y: bytesToB64url(asPoint.slice(33, 65)),
};

const result = await encryptWebPush({
  plaintext: PLAINTEXT,
  p256dh: UA_PUBLIC,
  auth: AUTH_SECRET,
  asPrivateJwk,
  salt: SALT,
});

console.log("plaintext :", new TextDecoder().decode(PLAINTEXT));
console.log("CEK       :", bytesToB64url(result.cek));
console.log("nonce     :", bytesToB64url(result.nonce));
console.log("header len:", result.header.length, "bytes");
console.log("body len  :", result.body.length, "bytes");

assert.equal(bytesToB64url(result.cek), EXPECTED_CEK, "CEK must match RFC 8291 Appendix A");
assert.equal(bytesToB64url(result.nonce), EXPECTED_NONCE, "nonce must match RFC 8291 Appendix A");
assert.equal(bytesToB64url(result.header), EXPECTED_HEADER, "86-octet header must match");
assert.equal(bytesToB64url(result.ciphertext), EXPECTED_CIPHERTEXT, "ciphertext must match");

// The two Appendix A values are encoded independently, so joining their base64
// text is not the same as encoding the joined bytes. Compare at byte level.
const expectedBody = new Uint8Array([
  ...b64urlToBytes(EXPECTED_HEADER),
  ...b64urlToBytes(EXPECTED_CIPHERTEXT),
]);
assert.equal(result.body.length, expectedBody.length, "body length must be 86 + ciphertext");
assert.deepEqual(Array.from(result.body), Array.from(expectedBody), "body = header || ciphertext");

console.log("\nRFC 8291 known-answer test: PASS");
