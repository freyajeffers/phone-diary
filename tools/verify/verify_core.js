/*
 * The verification core of the offline bundle verifier, in one classic script.
 *
 * This file is not served and it is not imported: `tools/verify/build_verify.py` copies it,
 * byte for byte, into `verify.html`. It is a classic script (no modules) on purpose — a
 * `type="module"` script on a `file://` URL is refused by Chrome's CORS rules, and a
 * verifier that has to be served by a web server is a verifier that needs the host it is
 * supposed to be independent of.
 *
 * Everything here is dependency-free and runs identically in a browser and in Node:
 *
 *   - RFC 8785 canonical JSON (`jcs`) — the same bytes `tools/witness/canonical.py` produces.
 *   - SHA-256, written out rather than taken from `crypto.subtle`, because `crypto.subtle`
 *     is absent in some non-secure contexts and a verifier that throws on the parent's old
 *     laptop is worse than useless. A second implementation also means the Python half is
 *     checked against something rather than against itself.
 *   - ECDSA P-256 verification over `BigInt`, for Sigstore's Signed Entry Timestamp. Same
 *     reasoning: no `crypto.subtle` dependency, and the arithmetic is short enough to read.
 *
 * What it proves is written down in `docs/16-witnessing-and-verification.md`; the short
 * version is that every number the court sheet prints is recomputed from the rows that were
 * verified, never read out of the bundle's own `summary`.
 */
(function (root) {
  "use strict";

  var MAX_SAFE_INTEGER = 9007199254740991;

  /* ------------------------------------------------------------------ canonical JSON */

  function jcsString(value) {
    var out = '"';
    for (var index = 0; index < value.length; index += 1) {
      var code = value.charCodeAt(index);
      var character = value[index];
      if (character === '"') out += '\\"';
      else if (character === "\\") out += "\\\\";
      else if (character === "\b") out += "\\b";
      else if (character === "\f") out += "\\f";
      else if (character === "\n") out += "\\n";
      else if (character === "\r") out += "\\r";
      else if (character === "\t") out += "\\t";
      else if (code < 0x20) out += "\\u" + code.toString(16).padStart(4, "0");
      else out += character;
    }
    return out + '"';
  }

  function jcsNumber(value) {
    if (!Number.isFinite(value)) throw new Error("NaN and infinities have no JSON spelling");
    if (value === 0) return "0"; // covers -0
    // An integer-valued number is formatted by `String`, which is ECMAScript's own
    // Number::toString and therefore what RFC 8785 pins. Values past 2^53 have already lost
    // precision by the time they arrive through JSON.parse, so `String` is the best available
    // spelling; the Python half refuses an authored integer that large, and this half cannot
    // tell the difference — so the fixture pins the values both can agree on.
    if (Number.isInteger(value)) return String(value);
    // `String(Number)` is ECMAScript's own Number::toString, which is what RFC 8785 pins.
    return String(value);
  }

  function jcs(value) {
    if (value === null || value === undefined) return "null";
    var type = typeof value;
    if (type === "boolean") return value ? "true" : "false";
    if (type === "string") return jcsString(value);
    if (type === "number") return jcsNumber(value);
    if (Array.isArray(value)) {
      var items = value.map(jcs);
      return "[" + items.join(",") + "]";
    }
    if (type === "object") {
      var keys = Object.keys(value).sort(function (left, right) {
        // RFC 8785 sorts by UTF-16 code units, which is exactly what `<` does on strings.
        return left < right ? -1 : left > right ? 1 : 0;
      });
      var pairs = keys.map(function (key) {
        return jcsString(key) + ":" + jcs(value[key]);
      });
      return "{" + pairs.join(",") + "}";
    }
    throw new Error(type + " has no canonical JSON spelling");
  }

  /* ------------------------------------------------------------------ sha-256 */

  var K256 = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
  ];

  function sha256Bytes(bytes) {
    var h = [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19];
    var length = bytes.length;
    var padding = (length % 64 < 56 ? 56 : 120) - (length % 64);
    var total = length + padding + 8;
    var buffer = new Uint8Array(total);
    buffer.set(bytes, 0);
    buffer[length] = 0x80;
    var bitLengthHigh = Math.floor(length / 0x20000000);
    var bitLengthLow = (length * 8) >>> 0;
    buffer[total - 8] = (bitLengthHigh >>> 24) & 0xff;
    buffer[total - 7] = (bitLengthHigh >>> 16) & 0xff;
    buffer[total - 6] = (bitLengthHigh >>> 8) & 0xff;
    buffer[total - 5] = bitLengthHigh & 0xff;
    buffer[total - 4] = (bitLengthLow >>> 24) & 0xff;
    buffer[total - 3] = (bitLengthLow >>> 16) & 0xff;
    buffer[total - 2] = (bitLengthLow >>> 8) & 0xff;
    buffer[total - 1] = bitLengthLow & 0xff;

    var w = new Array(64);
    for (var offset = 0; offset < total; offset += 64) {
      for (var i = 0; i < 16; i += 1) {
        var j = offset + i * 4;
        w[i] = ((buffer[j] << 24) | (buffer[j + 1] << 16) | (buffer[j + 2] << 8) | buffer[j + 3]) >>> 0;
      }
      for (var t = 16; t < 64; t += 1) {
        var s0 = rotr(w[t - 15], 7) ^ rotr(w[t - 15], 18) ^ (w[t - 15] >>> 3);
        var s1 = rotr(w[t - 2], 17) ^ rotr(w[t - 2], 19) ^ (w[t - 2] >>> 10);
        w[t] = (w[t - 16] + s0 + w[t - 7] + s1) >>> 0;
      }
      var a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
      for (var round = 0; round < 64; round += 1) {
        var S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
        var choose = (e & f) ^ (~e & g);
        var temp1 = (hh + S1 + choose + K256[round] + w[round]) >>> 0;
        var S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
        var majority = (a & b) ^ (a & c) ^ (b & c);
        var temp2 = (S0 + majority) >>> 0;
        hh = g; g = f; f = e; e = (d + temp1) >>> 0;
        d = c; c = b; b = a; a = (temp1 + temp2) >>> 0;
      }
      h[0] = (h[0] + a) >>> 0; h[1] = (h[1] + b) >>> 0; h[2] = (h[2] + c) >>> 0; h[3] = (h[3] + d) >>> 0;
      h[4] = (h[4] + e) >>> 0; h[5] = (h[5] + f) >>> 0; h[6] = (h[6] + g) >>> 0; h[7] = (h[7] + hh) >>> 0;
    }
    var out = "";
    for (var index = 0; index < 8; index += 1) out += h[index].toString(16).padStart(8, "0");
    return out;
  }

  function rotr(value, bits) {
    return ((value >>> bits) | (value << (32 - bits))) >>> 0;
  }

  function utf8Bytes(text) {
    if (typeof TextEncoder !== "undefined") return new TextEncoder().encode(text);
    var escaped = unescape(encodeURIComponent(text));
    var out = new Uint8Array(escaped.length);
    for (var i = 0; i < escaped.length; i += 1) out[i] = escaped.charCodeAt(i);
    return out;
  }

  function sha256Hex(text) {
    return sha256Bytes(utf8Bytes(text));
  }

  function canonicalSha256(value) {
    return sha256Hex(jcs(value));
  }

  // The server's merge-record digest (pd_merge_record_sha256). The shared event ids are
  // joined sorted with commas: jsonb's text output is a Postgres rendering, not a
  // portable one, so export and verifier agree on an explicit form.
  function svMergeRecordSha256(record) {
    var ids = (Array.isArray(record.duplicate_event_ids) ? record.duplicate_event_ids : [])
      .map(function (value) { return String(value); })
      .sort()
      .join(",");
    return sha256Hex(
      "pd_merge_record_v1|" +
        String(record.survivor_device_id) + "|" + String(record.absorbed_device_id) + "|" +
        Number(record.seq_offset || 0) + "|" + Number(record.absorbed_events || 0) + "|" +
        Number(record.duplicate_events || 0) + "|" + Number(record.checkpoint_seq || 0) + "|" +
        ids
    );
  }

  /* ------------------------------------------------------------------ base64, hex */

  function b64ToBytes(value) {
    var text = String(value).replace(/[\r\n\s]/g, "");
    if (typeof atob === "function") {
      var binary = atob(text);
      var out = new Uint8Array(binary.length);
      for (var i = 0; i < binary.length; i += 1) out[i] = binary.charCodeAt(i);
      return out;
    }
    var buffer = Buffer.from(text, "base64");
    return new Uint8Array(buffer);
  }

  function hexToBytes(hex) {
    var out = new Uint8Array(hex.length / 2);
    for (var i = 0; i < out.length; i += 1) out[i] = parseInt(hex.substr(i * 2, 2), 16);
    return out;
  }

  function isSha256Hex(value) {
    return typeof value === "string" && /^[0-9a-f]{64}$/.test(value);
  }

  var ZERO_HASH = new Array(65).join("0");

  /* ------------------------------------------------------------------ DER + P-256 */

  var P256 = {
    p: 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffffn,
    // a is p - 3, derived rather than pasted: a mistyped nibble here is invisible until a
    // signature that should verify does not, which is the worst way to find it.
    a: 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffffn - 3n,
    b: 0x5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604bn,
    n: 0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551n,
    gx: 0x6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296n,
    gy: 0x4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5n
  };

  function readTlv(bytes, offset) {
    if (offset + 2 > bytes.length) throw new Error("truncated DER");
    var tag = bytes[offset];
    var length = bytes[offset + 1];
    var cursor = offset + 2;
    if (length & 0x80) {
      var count = length & 0x7f;
      if (count === 0 || count > 3 || cursor + count > bytes.length) throw new Error("bad DER length");
      length = 0;
      for (var i = 0; i < count; i += 1) length = (length << 8) | bytes[cursor + i];
      cursor += count;
    }
    if (cursor + length > bytes.length) throw new Error("truncated DER value");
    return { tag: tag, value: bytes.subarray(cursor, cursor + length), next: cursor + length };
  }

  function bytesToBigInt(bytes) {
    var hex = "";
    for (var i = 0; i < bytes.length; i += 1) hex += bytes[i].toString(16).padStart(2, "0");
    return hex === "" ? 0n : BigInt("0x" + hex);
  }

  function mod(value, modulus) {
    var result = value % modulus;
    return result >= 0n ? result : result + modulus;
  }

  function modPow(base, exponent, modulus) {
    var result = 1n;
    var factor = mod(base, modulus);
    var power = exponent;
    while (power > 0n) {
      if (power & 1n) result = (result * factor) % modulus;
      factor = (factor * factor) % modulus;
      power >>= 1n;
    }
    return result;
  }

  function modInverse(value, modulus) {
    var old_r = mod(value, modulus), r = modulus;
    var old_s = 1n, s = 0n;
    while (r !== 0n) {
      var quotient = old_r / r;
      var next_r = old_r - quotient * r;
      old_r = r; r = next_r;
      var next_s = old_s - quotient * s;
      old_s = s; s = next_s;
    }
    if (old_r !== 1n) throw new Error("not invertible");
    return mod(old_s, modulus);
  }

  function pointAdd(left, right) {
    if (left === null) return right;
    if (right === null) return left;
    if (left.x === right.x && mod(left.y + right.y, P256.p) === 0n) return null;
    var slope;
    if (left.x === right.x && left.y === right.y) {
      slope = mod((3n * left.x * left.x + P256.a) * modInverse(2n * left.y, P256.p), P256.p);
    } else {
      slope = mod((right.y - left.y) * modInverse(right.x - left.x, P256.p), P256.p);
    }
    var x = mod(slope * slope - left.x - right.x, P256.p);
    return { x: x, y: mod(slope * (left.x - x) - left.y, P256.p) };
  }

  function pointMul(scalar, point) {
    var result = null;
    var addend = point;
    var k = scalar;
    while (k > 0n) {
      if (k & 1n) result = pointAdd(result, addend);
      addend = pointAdd(addend, addend);
      k >>= 1n;
    }
    return result;
  }

  function parseSpki(bytes) {
    var outer = readTlv(bytes, 0);
    if (outer.tag !== 0x30) throw new Error("SPKI is not a SEQUENCE");
    var algorithm = readTlv(outer.value, 0);
    if (algorithm.tag !== 0x30) throw new Error("AlgorithmIdentifier is not a SEQUENCE");
    var oid = readTlv(algorithm.value, 0);
    var oidHex = bytesToBigInt(oid.value).toString(16);
    if (oidHex !== "2a8648ce3d0201") throw new Error("not an EC public key");
    var curve = readTlv(algorithm.value, oid.next);
    if (bytesToBigInt(curve.value).toString(16) !== "2a8648ce3d030107") throw new Error("not P-256");
    var bits = readTlv(outer.value, algorithm.next);
    if (bits.tag !== 0x03 || bits.value[0] !== 0x00) throw new Error("bad BIT STRING");
    var point = bits.value.subarray(1);
    if (point.length !== 65 || point[0] !== 0x04) throw new Error("unsupported point encoding");
    var x = bytesToBigInt(point.subarray(1, 33));
    var y = bytesToBigInt(point.subarray(33, 65));
    var lhs = mod(y * y, P256.p);
    var rhs = mod(x * x * x + P256.a * x + P256.b, P256.p);
    if (lhs !== rhs) throw new Error("point is not on P-256");
    return { x: x, y: y };
  }

  function pemToBytes(pem) {
    var body = String(pem)
      .split("\n")
      .filter(function (line) {
        return line && line.indexOf("-----") !== 0;
      })
      .join("");
    return b64ToBytes(body);
  }

  function ecdsaVerify(publicKey, message, derSignature) {
    try {
      var sequence = readTlv(derSignature, 0);
      if (sequence.tag !== 0x30) return false;
      var r = readTlv(sequence.value, 0);
      var s = readTlv(sequence.value, r.next);
      if (r.tag !== 0x02 || s.tag !== 0x02) return false;
      var rValue = bytesToBigInt(r.value);
      var sValue = bytesToBigInt(s.value);
      if (rValue <= 0n || rValue >= P256.n || sValue <= 0n || sValue >= P256.n) return false;
      var digest = BigInt("0x" + sha256Bytes(message));
      var w = modInverse(sValue, P256.n);
      var u1 = mod(digest * w, P256.n);
      var u2 = mod(rValue * w, P256.n);
      var point = pointAdd(
        pointMul(u1, { x: P256.gx, y: P256.gy }),
        pointMul(u2, publicKey)
      );
      if (point === null) return false;
      return mod(point.x, P256.n) === rValue;
    } catch (error) {
      return false;
    }
  }

  /* ------------------------------------------------------------------ Rekor */

  var PINNED_LOGS = [
    {
      label: "sigstore-public-good",
      pem:
        "-----BEGIN PUBLIC KEY-----\n" +
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE2G2Y+2tabdTV5BcGiBIx0a9fAFwr\n" +
        "kBbmLSGtks4L3qX6yYY0zufBnhC8Ur/iy55GhWP/9A/bY2LhC30M9+RYtw==\n" +
        "-----END PUBLIC KEY-----\n"
    }
  ];

  function pinnedLogs(overrides) {
    var source = Array.isArray(overrides) && overrides.length ? overrides : PINNED_LOGS;
    return source.map(function (log) {
      if (log.logId) return log;
      return {
        label: log.label,
        pem: log.pem,
        // Rekor derives logID as sha256(SPKI DER); recomputed here so a mistyped constant
        // cannot pin the wrong log.
        logId: sha256Bytes(pemToBytes(log.pem))
      };
    });
  }

  function verifyEntrySet(entry, logs) {
    if (!entry || typeof entry !== "object") return { ok: false, reason: "rekor_entry_missing" };
    var logId = entry.logID;
    if (!isSha256Hex(logId)) return { ok: false, reason: "rekor_log_id_malformed" };
    var pinned = pinnedLogs(logs).filter(function (log) {
      return log.logId === logId;
    })[0];
    if (!pinned) return { ok: false, reason: "rekor_log_not_pinned" };
    var signatureB64 = entry.verification && entry.verification.signedEntryTimestamp;
    if (!signatureB64) return { ok: false, reason: "rekor_set_missing" };
    var payload = jcs({
      body: entry.body,
      integratedTime: entry.integratedTime,
      logID: entry.logID,
      logIndex: entry.logIndex
    });
    var verified = ecdsaVerify(parseSpki(pemToBytes(pinned.pem)), utf8Bytes(payload), b64ToBytes(signatureB64));
    return verified ? { ok: true, reason: "ok", logLabel: pinned.label } : { ok: false, reason: "rekor_set_invalid" };
  }

  function entryBody(entry) {
    var decoded = b64ToBytes(entry.body);
    var text;
    if (typeof TextDecoder !== "undefined") {
      text = new TextDecoder("utf-8").decode(decoded);
    } else {
      var binary = "";
      for (var i = 0; i < decoded.length; i += 1) binary += String.fromCharCode(decoded[i]);
      text = decodeURIComponent(escape(binary));
    }
    return JSON.parse(text);
  }

  function artifactDigest(entry) {
    var body = entryBody(entry);
    if (body.kind !== "hashedrekord") throw new Error("unsupported rekor kind " + body.kind);
    var value = body.spec && body.spec.data && body.spec.data.hash && body.spec.data.hash.value;
    if (!isSha256Hex(String(value).toLowerCase())) throw new Error("artifact digest malformed");
    return String(value).toLowerCase();
  }

  function largestPowerOfTwoBelow(value) {
    var power = 1;
    while (power * 2 < value) power *= 2;
    return power;
  }

  function inclusionRoot(leafBytes, index, size, proof) {
    if (index < 0 || size <= 0 || index >= size) return null;
    var hashes = proof.map(function (item) {
      return hexToBytes(item);
    });
    var cursor = { at: 0 };
    function rebuild(leafIndex, treeSize) {
      if (treeSize === 1) return leafHash(leafBytes);
      if (cursor.at >= hashes.length) return null;
      var split = largestPowerOfTwoBelow(treeSize);
      if (leafIndex < split) {
        var left = rebuild(leafIndex, split);
        if (!left || cursor.at >= hashes.length) return null;
        var right = hashes[cursor.at];
        cursor.at += 1;
        return nodeHash(left, right);
      }
      var rightSide = rebuild(leafIndex - split, treeSize - split);
      if (!rightSide || cursor.at >= hashes.length) return null;
      var leftSide = hashes[cursor.at];
      cursor.at += 1;
      return nodeHash(leftSide, rightSide);
    }
    var root = rebuild(index, size);
    if (!root) return null;
    return Array.from(root)
      .map(function (byte) {
        return byte.toString(16).padStart(2, "0");
      })
      .join("");
  }

  function nodeHash(left, right) {
    var combined = new Uint8Array(1 + left.length + right.length);
    combined[0] = 0x01;
    combined.set(left, 1);
    combined.set(right, 1 + left.length);
    return hexToBytes(sha256Bytes(combined));
  }

  function leafHash(bytes) {
    var combined = new Uint8Array(1 + bytes.length);
    combined[0] = 0x00;
    combined.set(bytes, 1);
    return hexToBytes(sha256Bytes(combined));
  }

  /* ------------------------------------------------------------------ bundle */

  /* ------------------------------------------------------------------ findings */

  // The same sentences the Python verifier prints, so a finding reads identically in a
  // terminal, in a browser and on a printed cover sheet. A code with no sentence is a code
  // nobody wrote a sentence for, and the test fails on it rather than rendering "undefined".
  var SENTENCES = {
    bundle_unreadable: "The file is not a verification bundle.",
    bundle_version_unsupported: "This verifier does not understand that bundle version.",
    empty_witness_checkpoints: "The bundle contains no witness checkpoints, so it proves nothing.",
    empty_devices: "The bundle names no devices.",
    device_unreadable: "A device entry cannot be read.",
    checkpoint_unreadable: "A checkpoint entry cannot be read.",
    checkpoint_digest_mismatch: "A checkpoint's contents do not hash to the digest it claims.",
    checkpoint_seq_mismatch: "A checkpoint's object and its index disagree.",
    checkpoint_gap: "A checkpoint is missing from the chain.",
    checkpoint_fork: "A checkpoint does not link to the one before it.",
    genesis_mismatch: "The first checkpoint does not point at sixty-four zeroes.",
    audit_fork: "The audit log history was rewritten or truncated.",
    truncated_chain: "The bundle starts part-way through the chain with nothing to floor it.",
    unexplained_truncation: "The bundle starts later than the out-of-band floor explains.",
    below_floor: "The bundle is older than the floor it was checked against.",
    unanchored_bundle: "No checkpoint in the bundle is anchored in the public transparency log.",
    stale_bundle: "The newest public timestamp is more than three hours old.",
    rekor_set_invalid: "A transparency-log proof does not verify against the pinned Sigstore key.",
    rekor_digest_mismatch: "A transparency-log entry is about a different checkpoint.",
    rekor_entry_unreadable: "A transparency-log entry cannot be read.",
    rekor_index_not_monotonic: "Transparency-log entries are not in log order.",
    rekor_anchor_unknown_checkpoint: "A transparency-log entry names a checkpoint the bundle does not contain.",
    proof_unreadable: "A sync proof entry cannot be read.",
    proof_without_rows: "A sync proof has no rows in the bundle.",
    proof_row_count_mismatch: "A sync proof's row count disagrees with its events.",
    proof_row_range_mismatch: "A sync proof's local_seq range disagrees with its events.",
    proof_rows_mismatch: "A sync proof's rows do not hash to the digest it claims.",
    local_seq_gap: "A device's event stream has a gap.",
    row_device_mismatch: "A row belongs to a different device than its proof.",
    batch_head_unwitnessed: "A checkpoint names a device position that no proof in the bundle covers.",
    batch_head_mismatch: "A device's rows do not hash to the value the witness recorded.",
    device_rollback: "A device's stream went backwards between checkpoints.",
    device_fork: "Two different batches claim the same position in a device's stream.",
    daily_count_mismatch: "The rows in the bundle disagree with the daily count the witness recorded.",
    merge_record_unreadable: "A merge record cannot be read.",
    merge_record_tampered: "A merge record's numbers do not hash to the digest it claims.",
    merge_device_unknown: "A merge record names a device the bundle does not list.",
    merge_alias_dangling: "A merge record's absorbed device is not a tombstone of its survivor.",
    merge_duplicate_count: "A merge record's duplicate count disagrees with the ids it lists."
  };

  function find(findings, code, detail) {
    findings.push({ code: code, detail: detail || "", sentence: SENTENCES[code] || "" });
  }

  function parseInstant(value) {
    if (typeof value !== "string" || !value) return null;
    var normalised = value.replace("Z", "+00:00");
    var parsed = Date.parse(normalised);
    return Number.isFinite(parsed) ? parsed : null;
  }

  function groupBy(items, key) {
    var out = {};
    items.forEach(function (item) {
      var bucket = String(item[key]);
      if (!out[bucket]) out[bucket] = [];
      out[bucket].push(item);
    });
    return out;
  }

  /**
   * Verify a bundle and derive every number a cover sheet may print.
   *
   * `options.now` is milliseconds since the epoch (defaults to the wall clock),
   * `options.minCheckpointSeq` is the out-of-band floor, `options.maxAgeMs` defaults to 3h.
   * Findings are the whole answer: an empty list means every rule passed.
   */
  function verifyBundle(bundle, options) {
    var settings = options || {};
    var now = typeof settings.now === "number" ? settings.now : Date.now();
    var maxAgeMs = typeof settings.maxAgeMs === "number" ? settings.maxAgeMs : 3 * 60 * 60 * 1000;
    var findings = [];
    var derived = {
      checkpoints: 0,
      devices: 0,
      proofs: 0,
      events: 0,
      first_observed_at: "",
      last_observed_at: "",
      lowest_checkpoint_seq: 0,
      highest_checkpoint_seq: 0,
      daily_event_counts: {},
      per_device_event_counts: {},
      evicted_events: 0,
      unanchored_clock_events: 0,
      anchored_checkpoints: 0,
      rekor_log_indexes: []
    };

    if (!bundle || typeof bundle !== "object") {
      find(findings, "bundle_unreadable");
      return { ok: false, findings: findings, derived: derived };
    }
    if (bundle.bundle_version !== 1) find(findings, "bundle_version_unsupported", String(bundle.bundle_version));

    var checkpoints = Array.isArray(bundle.witness_checkpoints) ? bundle.witness_checkpoints.slice() : [];
    var devices = Array.isArray(bundle.devices) ? bundle.devices : [];
    var proofs = Array.isArray(bundle.device_sync_proofs) ? bundle.device_sync_proofs : [];
    var events = Array.isArray(bundle.events) ? bundle.events : [];

    if (!checkpoints.length) find(findings, "empty_witness_checkpoints");
    if (!devices.length) find(findings, "empty_devices");

    var deviceDigests = {};
    devices.forEach(function (device, index) {
      if (!device || typeof device.device_id_sha256 !== "string") {
        find(findings, "device_unreadable", String(index));
        return;
      }
      deviceDigests[device.device_id_sha256] = device;
    });
    derived.devices = Object.keys(deviceDigests).length;

    /* -- checkpoints: digest, chain, audit monotonicity ------------------ */
    checkpoints.sort(function (left, right) {
      return (left.checkpoint_seq || 0) - (right.checkpoint_seq || 0);
    });
    var previous = null;
    var anchoredIndexes = [];
    var digests = {};
    checkpoints.forEach(function (record) {
      if (!record || typeof record !== "object" || !record.object) {
        find(findings, "checkpoint_unreadable");
        return;
      }
      var body = record.object;
      var computed = canonicalSha256(body);
      if (record.checkpoint_sha256 !== computed) {
        find(findings, "checkpoint_digest_mismatch", String(record.checkpoint_seq));
      }
      if (record.checkpoint_seq !== body.checkpoint_seq) {
        find(findings, "checkpoint_seq_mismatch", String(record.checkpoint_seq));
      }
      if (previous) {
        if (body.checkpoint_seq !== previous.body.checkpoint_seq + 1) {
          find(findings, "checkpoint_gap", previous.body.checkpoint_seq + " -> " + body.checkpoint_seq);
        }
        if (body.prev_checkpoint_sha256 !== previous.digest) {
          find(findings, "checkpoint_fork", String(body.checkpoint_seq));
        }
        if (body.audit_seq < previous.body.audit_seq) {
          find(findings, "audit_fork", "audit_seq went backwards");
        } else if (body.audit_seq === previous.body.audit_seq && body.audit_head_hash !== previous.body.audit_head_hash) {
          find(findings, "audit_fork", "audit head changed without growth");
        }
      } else if (body.checkpoint_seq === 1 && body.prev_checkpoint_sha256 !== ZERO_HASH) {
        find(findings, "genesis_mismatch", "first checkpoint does not point at 64 zeroes");
      }
      digests[Number(body.checkpoint_seq)] = computed;
      previous = { body: body, digest: computed };
    });

    // Anchors sit at the bundle level: an entry names the checkpoint's digest, so it can only
    // exist once that digest does. Inside the body it would be a hash of itself.
    (Array.isArray(bundle.rekor_anchors) ? bundle.rekor_anchors : []).forEach(function (anchor) {
      if (!anchor || typeof anchor !== "object" || !anchor.entry) {
        find(findings, "rekor_entry_unreadable", "anchor unreadable");
        return;
      }
      var sequence = anchor.checkpoint_seq;
      var verdict = verifyEntrySet(anchor.entry, settings.logs);
      if (!verdict.ok) {
        find(findings, "rekor_set_invalid", verdict.reason + " at " + sequence);
        return;
      }
      var anchored;
      try {
        anchored = artifactDigest(anchor.entry);
      } catch (error) {
        find(findings, "rekor_entry_unreadable", String(error.message));
        return;
      }
      var expected = Object.prototype.hasOwnProperty.call(digests, String(sequence)) ? digests[sequence] : null;
      if (expected === null) {
        find(findings, "rekor_anchor_unknown_checkpoint", String(sequence));
      } else if (anchored !== expected) {
        find(findings, "rekor_digest_mismatch", String(sequence));
      }
      if (typeof anchor.entry.logIndex === "number") anchoredIndexes.push(anchor.entry.logIndex);
      derived.anchored_checkpoints += 1;
    });

    if (anchoredIndexes.length > 1) {
      for (var index = 1; index < anchoredIndexes.length; index += 1) {
        if (!(anchoredIndexes[index] > anchoredIndexes[index - 1])) {
          find(findings, "rekor_index_not_monotonic", String(anchoredIndexes[index]));
          break;
        }
      }
    }
    derived.rekor_log_indexes = anchoredIndexes;
    derived.checkpoints = checkpoints.length;

    /* -- out-of-band floor and truncation ------------------------------- */
    var floor = typeof settings.minCheckpointSeq === "number" ? settings.minCheckpointSeq : null;
    if (checkpoints.length) {
      var highest = checkpoints[checkpoints.length - 1].checkpoint_seq;
      var lowest = checkpoints[0].checkpoint_seq;
      derived.highest_checkpoint_seq = highest;
      derived.lowest_checkpoint_seq = lowest;
      if (floor !== null && typeof highest === "number" && highest < floor) {
        find(findings, "below_floor", "highest " + highest + " < floor " + floor);
      }
      if (lowest > 1) {
        if (floor === null) {
          find(findings, "truncated_chain", "bundle starts at " + lowest + " with no out-of-band floor");
        } else if (lowest > floor + 1) {
          find(findings, "unexplained_truncation", "starts at " + lowest + " but floor is " + floor);
        }
      }
      // Staleness is measured from the transparency log's own clock, never from a field the
      // server wrote: `anchored_at` is under the control of the host being verified.
      var newestAnchored = null;
      (Array.isArray(bundle.rekor_anchors) ? bundle.rekor_anchors : []).forEach(function (anchor) {
        var entry = anchor && anchor.entry;
        if (entry && Number.isFinite(entry.integratedTime)) {
          newestAnchored = Math.max(newestAnchored === null ? 0 : newestAnchored, entry.integratedTime * 1000);
        }
      });
      if (newestAnchored === null) {
        find(findings, "unanchored_bundle");
      } else if (now - newestAnchored > maxAgeMs) {
        find(findings, "stale_bundle", Math.round((now - newestAnchored) / 3600000) + "h old");
      }
    }

    /* -- rows, proofs and the witnessed batch heads --------------------- */
    var rowsByProof = groupBy(events, "sync_proof_id");
    var proofByDevice = {};
    proofs.forEach(function (proof) {
      if (!proof || typeof proof !== "object") {
        find(findings, "proof_unreadable");
        return;
      }
      derived.proofs += 1;
      var rows = (rowsByProof[String(proof.proof_id)] || []).slice();
      rows.sort(function (left, right) {
        return (left.local_seq || 0) - (right.local_seq || 0);
      });
      if (!rows.length) {
        find(findings, "proof_without_rows", String(proof.proof_id));
        return;
      }
      if (rows.length !== proof.event_count) {
        find(findings, "proof_row_count_mismatch", String(proof.proof_id));
      }
      if (rows[0].local_seq !== proof.local_seq_from || rows[rows.length - 1].local_seq !== proof.local_seq_to) {
        find(findings, "proof_row_range_mismatch", String(proof.proof_id));
      }
      for (var step = 1; step < rows.length; step += 1) {
        if (rows[step].local_seq !== rows[step - 1].local_seq + 1) {
          find(findings, "local_seq_gap", String(proof.proof_id) + " at " + rows[step].local_seq);
          break;
        }
      }
      rows.forEach(function (row) {
        if (row.device_id_sha256 !== proof.device_id_sha256) {
          find(findings, "row_device_mismatch", String(proof.proof_id));
        }
      });
      var rowsDigest = canonicalSha256(rows);
      if (rowsDigest !== proof.rows_sha256) {
        find(findings, "proof_rows_mismatch", String(proof.proof_id));
      }
      if (!proofByDevice[proof.device_id_sha256]) proofByDevice[proof.device_id_sha256] = [];
      proofByDevice[proof.device_id_sha256].push({
        proof: proof,
        rowsDigest: rowsDigest,
        lastSeq: proof.local_seq_to
      });
    });

    var newestBody = checkpoints.length ? checkpoints[checkpoints.length - 1].object : null;
    if (newestBody && Array.isArray(newestBody.device_batch_heads)) {
      newestBody.device_batch_heads.forEach(function (head) {
        var candidates = (proofByDevice[head.device_id_sha256] || []).filter(function (item) {
          return item.lastSeq === head.last_sync_seq;
        });
        if (!candidates.length) {
          find(findings, "batch_head_unwitnessed", String(head.device_id_sha256).slice(0, 12) + "…");
          return;
        }
        var matched = candidates.some(function (item) {
          return item.rowsDigest === head.last_batch_sha256;
        });
        if (!matched) {
          find(findings, "batch_head_mismatch", String(head.device_id_sha256).slice(0, 12) + "…");
        }
      });
    }

    /* -- per-device progression across checkpoints ---------------------- */
    var lastHeads = {};
    checkpoints.forEach(function (record) {
      var heads = record.object && record.object.device_batch_heads;
      if (!Array.isArray(heads)) return;
      heads.forEach(function (head) {
        var known = lastHeads[head.device_id_sha256];
        if (known) {
          if (head.last_sync_seq < known.last_sync_seq) {
            find(findings, "device_rollback", String(head.device_id_sha256).slice(0, 12) + "…");
          } else if (
            head.last_sync_seq === known.last_sync_seq &&
            head.last_batch_sha256 !== known.last_batch_sha256
          ) {
            find(findings, "device_fork", String(head.device_id_sha256).slice(0, 12) + "…");
          }
        }
        lastHeads[head.device_id_sha256] = head;
      });
    });

    /* -- daily counts, derived from rows and compared with the witness --- */
    var derivedDaily = {};
    events.forEach(function (event) {
      derived.events += 1;
      var day = typeof event.observed_at === "string" ? event.observed_at.slice(0, 10) : "";
      if (day) derivedDaily[day] = (derivedDaily[day] || 0) + 1;
      derived.per_device_event_counts[event.device_id_sha256] =
        (derived.per_device_event_counts[event.device_id_sha256] || 0) + 1;
      if (event.evicted === true) derived.evicted_events += 1;
      if (event.clock_state && event.clock_state !== "trusted") derived.unanchored_clock_events += 1;
      var observed = parseInstant(event.observed_at);
      if (observed !== null) {
        if (!derived.first_observed_at || observed < Date.parse(derived.first_observed_at)) {
          derived.first_observed_at = new Date(observed).toISOString().replace(".000Z", "Z");
        }
        if (!derived.last_observed_at || observed > Date.parse(derived.last_observed_at)) {
          derived.last_observed_at = new Date(observed).toISOString().replace(".000Z", "Z");
        }
      }
    });
    derived.daily_event_counts = derivedDaily;

    var witnessed = {};
    checkpoints.forEach(function (record) {
      var counts = record.object && record.object.daily_counts;
      if (!Array.isArray(counts)) return;
      counts.forEach(function (entry) {
        if (!entry || typeof entry.day !== "string") return;
        witnessed[entry.day] = entry.events;
      });
    });
    // Only whole days are compared: a bundle exported mid-day legitimately holds fewer rows
    // for today than the checkpoint that counts it, and a verifier that flagged that would
    // be wrong every afternoon.
    var exportDay = typeof bundle.exported_at === "string" ? bundle.exported_at.slice(0, 10) : "";
    Object.keys(witnessed).forEach(function (day) {
      if (exportDay && day >= exportDay) return;
      if ((derivedDaily[day] || 0) !== witnessed[day]) {
        find(
          findings,
          "daily_count_mismatch",
          day + ": rows " + (derivedDaily[day] || 0) + " vs witness " + witnessed[day]
        );
      }
    });

    // Merged phone entities: the record's digest is the server's own formula over its
    // numbers, so an edited offset or count stops matching. What a reader can still check
    // is that the absorbed row is a tombstone naming its survivor: a merge that points
    // nowhere is not a merge.
    (Array.isArray(bundle.merge_records) ? bundle.merge_records : []).forEach(function (record) {
      if (!record || typeof record !== "object" || Array.isArray(record)) {
        find(findings, "merge_record_unreadable");
        return;
      }
      if (record.record_sha256 !== svMergeRecordSha256(record)) {
        find(findings, "merge_record_tampered", String(record.id));
        return;
      }
      var aliases = bundle.merge_device_aliases || {};
      var survivorKey = aliases[String(record.survivor_device_id)];
      var absorbedKey = aliases[String(record.absorbed_device_id)];
      var survivor = survivorKey === undefined ? null : deviceDigests[survivorKey];
      var absorbed = absorbedKey === undefined ? null : deviceDigests[absorbedKey];
      if (!survivor || !absorbed) {
        find(findings, "merge_device_unknown", String(record.id));
        return;
      }
      if (
        absorbed.tombstone_kind !== "merged" ||
        String(absorbed.merged_into_device_id) !== String(survivorKey)
      ) {
        find(findings, "merge_alias_dangling", String(record.id));
        return;
      }
      var ids = Array.isArray(record.duplicate_event_ids) ? record.duplicate_event_ids : [];
      if (Number(record.duplicate_events || 0) !== ids.length) {
        find(findings, "merge_duplicate_count", String(record.id));
      }
    });

    return { ok: findings.length === 0, findings: findings, derived: derived };
  }

  root.PDVerify = {
    SENTENCES: SENTENCES,
    jcs: jcs,
    sha256Hex: sha256Hex,
    canonicalSha256: canonicalSha256,
    ecdsaVerifyP256: ecdsaVerify,
    parseSpki: parseSpki,
    pemToBytes: pemToBytes,
    b64ToBytes: b64ToBytes,
    verifyEntrySet: verifyEntrySet,
    artifactDigest: artifactDigest,
    inclusionRoot: inclusionRoot,
    leafHash: leafHash,
    pinnedLogs: pinnedLogs,
    verifyBundle: verifyBundle,
    ZERO_HASH: ZERO_HASH
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
