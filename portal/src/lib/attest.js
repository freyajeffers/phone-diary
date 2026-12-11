// @ts-check
/**
 * Server-side verification of Android key attestation (§19.3, §19.8).
 *
 * A phone that wants to prove it is not an emulator, a repackaged APK or a rooted
 * handset sends the X.509 chain Android's keymaster produced when it generated a key
 * with an attestation challenge. This module answers one question about that chain:
 * *did an Android keymaster, at a known security level, attest this challenge for this
 * package?* — and nothing else.
 *
 * Everything here is pure: buffers in, verdict out. The HTTP route owns rate limiting
 * and the short-lived token; the CLI in `tools/attest/verify.mjs` is the same code with
 * files instead of a request, so what an operator runs by hand is what the server runs.
 *
 * The parser is deliberately hand-written. Node parses certificates but not the
 * attestation extension, and the extension is the whole point: `node-forge` or an ASN.1
 * package would add a dependency to read eight fields. The tags are fixed by the
 * Keymaster schema, so a reader that knows exactly which tags it wants is smaller than
 * the library it replaces, and a malformed chain fails at a bounds check rather than in
 * a third-party parser.
 *
 * Failure philosophy (§19.3, R12-CR-01): a chain that verifies cryptographically but
 * whose extension cannot be decoded is *refused*. It used to be accepted with
 * `security_level = 'unknown'`, which meant a real Android chain — whose tags this
 * module read with fabricated numbers — was refused for length, and a fabricated
 * extension was accepted for nothing. Evidence that cannot be read is not evidence.
 */

import { createHash, createHmac, timingSafeEqual, X509Certificate } from "node:crypto";

import { FACTORY_ATTESTATION_ROOT, GOOGLE_ATTESTATION_ROOTS } from "./attest-roots.js";

/** The attestation extension, `KeyDescription`, on the leaf certificate. */
export const ATTESTATION_OID = "1.3.6.1.4.1.11129.2.1.17";

/** The provisioning-information extension RKP chains carry one certificate above the leaf. */
export const PROVISIONING_INFO_OID = "1.3.6.1.4.1.11129.2.1.30";

/** Android's package name for this app; an attestation for anything else is not ours. */
export const PACKAGE_NAME = "com.jeffers.phonediary";

/**
 * A chain longer than this is not an Android attestation chain.
 *
 * A real one is five certificates: the leaf, the per-device attestation key that signs
 * it, Google's two batch CAs, and the root. The old limit of four refused every chain a
 * real phone produces — which is how the fabricated tag numbers below went unnoticed.
 */
const MAX_CHAIN_LENGTH = 8;

/** Keymaster security levels, in the order the schema defines them. */
const SECURITY_LEVELS = ["software", "tee", "strongbox"];

/** `RootOfTrust.verifiedBootState`. */
const BOOT_STATES = ["verified", "self_signed", "unverified", "failed"];

/** Reasons a chain is refused. Presence of any of these makes `accepted` false. */
export const BLOCKING_REASONS = new Set([
  "chain_empty",
  "chain_too_long",
  "chain_unparsable",
  "signature_invalid",
  "not_issued_by_parent",
  "expired",
  "root_not_pinned",
  "chain_not_ca",
  "chain_usage_not_cert_sign",
  "chain_unreadable",
  "crl_unavailable",
  "crl_stale",
  "cert_revoked",
  "extension_missing",
  "extension_unreadable",
  "challenge_mismatch",
  "challenge_missing",
  "package_mismatch",
  "signer_pins_missing",
  "signer_not_pinned",
  "security_level_software",
  "security_level_unknown",
  "attestation_version_unsupported",
  "root_of_trust_missing",
  "root_of_trust_software",
  "device_unlocked",
  "boot_not_verified",
]);

// ---------------------------------------------------------------------------
// DER
// ---------------------------------------------------------------------------

/**
 * Reads one tag-length-value at `offset`.
 *
 * Only definite lengths are accepted: DER forbids the indefinite form, so a buffer that
 * uses it is not a certificate and there is nothing to interpret.
 *
 * The high-tag-number form is not exotic here — it is the norm. `AuthorizationList`
 * members are tagged 1..710, and any tag above 30 is encoded as `0x1f` followed by the
 * number in base 128, so `[502] rootOfTrust` arrives as `bf 83 76`. A reader that
 * assumed one-byte tags would misread every field that matters.
 *
 * @param {Buffer} buf
 * @param {number} offset
 * @returns {{tag: number, cls: number, constructed: boolean, number: number,
 *   start: number, end: number, header: number}}
 */
function derRead(buf, offset) {
  if (offset < 0 || offset + 2 > buf.length) throw new Error("DER: truncated header");
  const first = buf[offset];
  const cls = first >> 6;
  const constructed = (first & 0x20) !== 0;
  let number = first & 0x1f;
  let cursor = offset + 1;

  if (number === 0x1f) {
    number = 0;
    let byte = 0;
    let count = 0;
    do {
      if (cursor >= buf.length) throw new Error("DER: truncated tag number");
      byte = buf[cursor++];
      number = number * 128 + (byte & 0x7f);
      count += 1;
    } while ((byte & 0x80) !== 0 && count < 4);
  }

  let length = buf[cursor++];
  if (length === undefined) throw new Error("DER: truncated length");
  if (length === 0x80) throw new Error("DER: indefinite length");
  if (length & 0x80) {
    const count = length & 0x7f;
    if (count > 4) throw new Error("DER: length field is too long");
    length = 0;
    for (let i = 0; i < count; i++) {
      const byte = buf[cursor++];
      if (byte === undefined) throw new Error("DER: truncated length");
      length = length * 256 + byte;
    }
  }
  const start = cursor;
  const end = start + length;
  if (end > buf.length) throw new Error("DER: value runs past the buffer");
  return {
    tag: first,
    cls,
    constructed,
    number,
    start,
    end,
    header: start - offset,
  };
}

/**
 * Every direct child of a constructed value, in order.
 *
 * @param {Buffer} buf
 * @param {{start: number, end: number}} parent
 * @returns {Array<{tag: number, cls: number, constructed: boolean, number: number,
 *   start: number, end: number, header: number}>}
 */
function derChildren(buf, parent) {
  const out = [];
  let offset = parent.start;
  while (offset < parent.end) {
    const node = derRead(buf, offset);
    if (node.end > parent.end) throw new Error("DER: child runs past its parent");
    out.push(node);
    offset = node.end;
  }
  return out;
}

/**
 * @param {{tag: number, number: number}} node
 * @param {number} expected
 */
function expectTag(node, expected) {
  if (node.tag !== expected) {
    throw new Error(`DER: expected tag 0x${expected.toString(16)}, found 0x${node.tag.toString(16)}`);
  }
}

/** @param {Buffer} buf @param {{start: number, end: number}} node */
function derInteger(buf, node) {
  expectTag(node, 0x02);
  let value = 0;
  for (let i = node.start; i < node.end; i++) value = value * 256 + buf[i];
  return value;
}

/** @param {Buffer} buf @param {{start: number, end: number}} node */
function derEnumerated(buf, node) {
  expectTag(node, 0x0a);
  let value = 0;
  for (let i = node.start; i < node.end; i++) value = value * 256 + buf[i];
  return value;
}

/** @param {Buffer} buf @param {{start: number, end: number}} node */
function derOctets(buf, node) {
  expectTag(node, 0x04);
  return buf.subarray(node.start, node.end);
}

/** @param {Buffer} buf @param {{start: number, end: number}} node */
function derBoolean(buf, node) {
  expectTag(node, 0x01);
  return buf[node.start] !== 0;
}

/**
 * OID value bytes to dotted form (`1.3.6.1.4.1.11129.2.1.17`).
 *
 * @param {Buffer} buf
 * @param {{start: number, end: number}} node
 */
function derOid(buf, node) {
  expectTag(node, 0x06);
  const parts = [];
  let value = 0;
  for (let i = node.start; i < node.end; i++) {
    value = value * 128 + (buf[i] & 0x7f);
    if ((buf[i] & 0x80) === 0) {
      if (parts.length === 0) {
        parts.push(Math.floor(value / 40), value % 40);
      } else {
        parts.push(value);
      }
      value = 0;
    }
  }
  return parts.join(".");
}

// ---------------------------------------------------------------------------
// KeyDescription
// ---------------------------------------------------------------------------

/**
 * Tags of `AuthorizationList` that carry a single integer.
 *
 * The numbers are the Keymaster/KeyMint `Tag` values (AOSP
 * `hardware/interfaces/security/keymint/aidl/.../Tag.aidl`, published in the ASN.1 schema
 * at source.android.com/docs/security/features/keystore/attestation). They are explicit
 * context tags: `[704]` rootOfTrust arrives as `bf 85 40`. An earlier version of this
 * table used invented numbers — `[502]` for rootOfTrust, `[503]` for osVersion, `[600]`
 * for attestationApplicationId, `[9]` for ecCurve — so every real chain threw on the
 * first `[503] noAuthRequired` NULL it met and the caller fell through to "accepted".
 */
const INTEGER_FIELDS = new Map([
  [2, "algorithm"],
  [3, "keySize"],
  [8, "minMacLength"],
  [10, "ecCurve"],
  [11, "mlDsaVariant"],
  [200, "rsaPublicExponent"],
  [400, "activeDateTime"],
  [401, "originationExpireDateTime"],
  [402, "usageExpireDateTime"],
  [405, "usageCountLimit"],
  [504, "userAuthType"],
  [505, "authTimeout"],
  [701, "creationDateTime"],
  [702, "origin"],
  [705, "osVersion"],
  [706, "osPatchLevel"],
  [718, "vendorPatchLevel"],
  [719, "bootPatchLevel"],
]);

/** Tags of `AuthorizationList` that carry a SET OF INTEGER (or a lone INTEGER). */
const SET_FIELDS = new Map([
  [1, "purpose"],
  [4, "blockMode"],
  [5, "digest"],
  [6, "padding"],
  [203, "mgfDigest"],
  [502, "userSecureId"],
]);

/** Presence-only tags: their value is NULL, and their meaning is the tag itself. */
const FLAG_FIELDS = new Map([
  [7, "callerNonce"],
  [303, "rollbackResistance"],
  [305, "earlyBootOnly"],
  [503, "noAuthRequired"],
  [506, "allowWhileOnBody"],
  [507, "trustedUserPresenceRequired"],
  [508, "trustedConfirmationRequired"],
  [509, "unlockedDeviceRequired"],
  [720, "deviceUniqueAttestation"],
]);

/**
 * The attestation IDs a device can include; they identify hardware, not the user.
 *
 * `attestationIdBrand` is `[710]`, not `[601]`: 601 is `applicationId`, the value a key
 * was bound to when it was generated, and reading it as a brand name would put a package
 * name in a field that is supposed to name a manufacturer.
 */
const TEXT_FIELDS = new Map([
  [710, "attestationIdBrand"],
  [711, "attestationIdDevice"],
  [712, "attestationIdProduct"],
  [713, "attestationIdSerial"],
  [714, "attestationIdImei"],
  [715, "attestationIdMeid"],
  [716, "attestationIdManufacturer"],
  [717, "attestationIdModel"],
  [723, "attestationIdSecondImei"],
  [724, "moduleHash"],
]);

/**
 * `AuthorizationList ::= SEQUENCE { [tag] EXPLICIT value, ... }`.
 *
 * Unknown tags are kept as raw bytes rather than refused: the schema grows, and a future
 * tag must not make an otherwise valid attestation unreadable.
 *
 * @param {Buffer} buf
 * @param {{start: number, end: number}} node
 */
function parseAuthorizationList(buf, node) {
  /** @type {Record<string, unknown>} */
  const fields = {};
  /** @type {number[]} */
  const unknown = [];

  for (const entry of derChildren(buf, node)) {
    if (entry.cls !== 2) {
      unknown.push(entry.number);
      continue;
    }
    const [valueNode] = derChildren(buf, entry);

    const integerField = INTEGER_FIELDS.get(entry.number);
    if (integerField) {
      fields[integerField] = derInteger(buf, valueNode);
      continue;
    }

    const setField = SET_FIELDS.get(entry.number);
    if (setField) {
      // `[1] EXPLICIT SET OF INTEGER`. A conforming encoder always has the SET wrapper;
      // an integer placed directly under the tag is read as a one-element set rather
      // than refused, because losing the purpose list would lose the key's whole point.
      const integers =
        valueNode.tag === 0x31
          ? derChildren(buf, valueNode).filter((child) => child.tag === 0x02)
          : [valueNode];
      fields[setField] = integers.map((child) => derInteger(buf, child));
      continue;
    }

    const flagField = FLAG_FIELDS.get(entry.number);
    if (flagField) {
      fields[flagField] = true;
      continue;
    }

    const textField = TEXT_FIELDS.get(entry.number);
    if (textField) {
      fields[textField] = derOctets(buf, valueNode).toString("utf8");
      continue;
    }

    switch (entry.number) {
      case 704:
        fields.rootOfTrust = parseRootOfTrust(buf, valueNode);
        break;
      case 709:
        fields.attestationApplicationId = parseApplicationId(derOctets(buf, valueNode));
        break;
      default:
        unknown.push(entry.number);
    }
  }

  return { fields, unknown };
}

/**
 * `RootOfTrust ::= SEQUENCE { verifiedBootKey OCTET STRING, deviceLocked BOOLEAN,
 * verifiedBootState ENUMERATED, verifiedBootHash OCTET STRING OPTIONAL }`.
 *
 * @param {Buffer} buf
 * @param {{start: number, end: number}} node
 */
function parseRootOfTrust(buf, node) {
  expectTag(node, 0x30);
  const parts = derChildren(buf, node);
  return {
    verifiedBootKey: parts[0] ? derOctets(buf, parts[0]).toString("base64") : null,
    deviceLocked: parts[1] ? derBoolean(buf, parts[1]) : null,
    verifiedBootState: parts[2] ? BOOT_STATES[derEnumerated(buf, parts[2])] ?? "unknown" : "unknown",
    verifiedBootHash: parts[3] ? derOctets(buf, parts[3]).toString("base64") : null,
  };
}

/**
 * `AttestationApplicationId ::= SEQUENCE { SET OF PackageInfo, SET OF OCTET STRING }`,
 * where `PackageInfo ::= SEQUENCE { packageName OCTET STRING, version INTEGER }`.
 *
 * The value is itself DER inside an OCTET STRING — the one place in this format where a
 * buffer holds another buffer's worth of ASN.1.
 *
 * Field order matters and is the reverse of what this module used to assume: the package
 * name comes first. Reading it backwards gave a version of `0` for a package named after
 * four bytes of DER, which is why `package_mismatch` never fired on a real chain.
 *
 * @param {Buffer} der the decoded OCTET STRING contents
 */
function parseApplicationId(der) {
  const seq = derRead(der, 0);
  expectTag(seq, 0x30);
  const [packageSet, digestSet] = derChildren(der, seq);

  const packages = packageSet
    ? derChildren(der, packageSet).map((info) => {
        const parts = derChildren(der, info);
        return {
          packageName: parts[0] ? derOctets(der, parts[0]).toString("utf8") : null,
          version: parts[1] ? derInteger(der, parts[1]) : null,
        };
      })
    : [];

  const digests = digestSet
    ? derChildren(der, digestSet)
        .filter((child) => child.tag === 0x04)
        .map((child) => derOctets(der, child).toString("hex"))
    : [];

  return {
    packages,
    signatureDigests: digests,
    packageName: packages[0]?.packageName ?? null,
    versionCode: packages[0]?.version ?? null,
  };
}

/**
 * Decodes a `KeyDescription` DER buffer.
 *
 * @param {Buffer} der
 * @returns {{ok: true, value: {
 *   attestationVersion: number,
 *   attestationSecurityLevel: string,
 *   keymasterVersion: number,
 *   keymasterSecurityLevel: string,
 *   challenge: Buffer,
 *   uniqueId: string,
 *   softwareEnforced: Record<string, unknown>,
 *   teeEnforced: Record<string, unknown>,
 * }} | {ok: false, reason: string}}
 */
export function parseKeyDescription(der) {
  try {
    const root = derRead(der, 0);
    expectTag(root, 0x30);
    const parts = derChildren(der, root);
    if (parts.length < 8) return { ok: false, reason: "truncated KeyDescription" };

    const software = parts[6];
    const tee = parts[7];
    expectTag(software, 0x30);
    expectTag(tee, 0x30);

    const softwareFields = parseAuthorizationList(der, software);
    const teeFields = parseAuthorizationList(der, tee);

    return {
      ok: true,
      value: {
        attestationVersion: derInteger(der, parts[0]),
        attestationSecurityLevel:
          SECURITY_LEVELS[derEnumerated(der, parts[1])] ?? "unknown",
        keymasterVersion: derInteger(der, parts[2]),
        keymasterSecurityLevel: SECURITY_LEVELS[derEnumerated(der, parts[3])] ?? "unknown",
        challenge: Buffer.from(derOctets(der, parts[4])),
        uniqueId: derOctets(der, parts[5]).toString("base64"),
        softwareEnforced: softwareFields.fields,
        teeEnforced: teeFields.fields,
      },
    };
  } catch (error) {
    return { ok: false, reason: /** @type {Error} */ (error).message };
  }
}

// ---------------------------------------------------------------------------
// Chain walking
// ---------------------------------------------------------------------------

/**
 * Every extension on a raw certificate, keyed by dotted OID.
 *
 * Walks `Certificate → TBSCertificate → [3] extensions` instead of searching the DER for
 * an OID. A byte search would also match an OID that appeared in a subject or an
 * unrelated extension, and would then read whatever followed as the extension value.
 *
 * @param {Buffer} certDer
 * @returns {Map<string, {critical: boolean, value: Buffer}>}
 */
function certificateExtensions(certDer) {
  const certificate = derRead(certDer, 0);
  expectTag(certificate, 0x30);
  const [tbs] = derChildren(certDer, certificate);
  expectTag(tbs, 0x30);

  /** @type {Map<string, {critical: boolean, value: Buffer}>} */
  const extensions = new Map();
  for (const child of derChildren(certDer, tbs)) {
    // [3] EXPLICIT Extensions
    if (child.cls !== 2 || child.number !== 3) continue;
    const [list] = derChildren(certDer, child);
    expectTag(list, 0x30);
    for (const extension of derChildren(certDer, list)) {
      const parts = derChildren(certDer, extension);
      const oid = derOid(certDer, parts[0]);
      const value = parts[parts.length - 1];
      extensions.set(oid, {
        critical: parts.length === 3 ? derBoolean(certDer, parts[1]) : false,
        value: Buffer.from(derOctets(certDer, value)),
      });
    }
  }
  return extensions;
}

/**
 * The attestation extension's value, from a raw certificate.
 *
 * @param {Buffer} certDer
 * @returns {{present: false} | {present: true, value: Buffer} | {present: 'unreadable', reason: string}}
 */
export function extractAttestationExtension(certDer) {
  try {
    const extension = certificateExtensions(certDer).get(ATTESTATION_OID);
    return extension ? { present: true, value: extension.value } : { present: false };
  } catch (error) {
    return { present: "unreadable", reason: /** @type {Error} */ (error).message };
  }
}

/**
 * `BasicConstraints ::= SEQUENCE { cA BOOLEAN DEFAULT FALSE, pathLenConstraint INTEGER OPTIONAL }`.
 *
 * Absent means "not a CA": a certificate without the extension cannot sign another.
 *
 * @param {Buffer} der
 */
function basicConstraintsIsCa(der) {
  const seq = derRead(der, 0);
  expectTag(seq, 0x30);
  for (const part of derChildren(der, seq)) {
    if (part.tag === 0x01) return derBoolean(der, part);
  }
  return false;
}

/**
 * Whether bit `index` of a `KeyUsage` BIT STRING is set.
 *
 * BIT STRING content is `unusedBits` followed by the bits, most significant first:
 * keyCertSign is bit 5, so it is `0x04` in the second content byte.
 *
 * @param {Buffer} der
 * @param {number} index
 */
function keyUsageHasBit(der, index) {
  const bits = derRead(der, 0);
  expectTag(bits, 0x03);
  const content = der.subarray(bits.start, bits.end);
  const byte = content[1 + Math.floor(index / 8)];
  if (byte === undefined) return false;
  return (byte & (0x80 >> index % 8)) !== 0;
}

/**
 * The certificate's serial number as the CRL spells it: lowercase hexadecimal with
 * leading zeros stripped.
 *
 * @param {Buffer} certDer
 */
function certificateSerialHex(certDer) {
  const certificate = derRead(certDer, 0);
  expectTag(certificate, 0x30);
  const [tbs] = derChildren(certDer, certificate);
  expectTag(tbs, 0x30);

  /** @type {Buffer | null} */
  let serial = null;
  for (const child of derChildren(certDer, tbs)) {
    // [0] EXPLICIT version comes first and is not the serial.
    if (child.cls === 2 && child.number === 0) continue;
    if (child.tag !== 0x02) continue;
    serial = certDer.subarray(child.start, child.end);
    break;
  }
  if (serial === null) throw new Error("DER: certificate has no serial number");

  const hex = serial.toString("hex").replace(/^0+/, "");
  return hex === "" ? "0" : hex;
}

/** @param {X509Certificate} cert */
function spkiDigest(cert) {
  return createHash("sha256")
    .update(cert.publicKey.export({ type: "spki", format: "der" }))
    .digest("hex");
}

/**
 * Verifies that every certificate in the chain was issued and signed by the next one,
 * that every issuer is allowed to issue, that nothing has been revoked, and that the top
 * of the chain is one of the pinned anchors.
 *
 * The CA rules are not decoration (R12-CR-03): without them a chain of any certificates
 * that happen to sign each other is an attestation, and the only thing standing between
 * an attacker and a "TEE" verdict is whether they bothered to set BasicConstraints.
 *
 * @param {X509Certificate[]} chain leaf first
 * @param {{pem: string, spki_sha256?: string}[]} roots
 * @param {number} nowMs
 * @param {{ok: true, entries: Set<string>, fetchedAt: number, maxAgeMs: number}
 *   | {ok: false, reason: string} | null} revocation
 */
function walkChain(chain, roots, nowMs, revocation) {
  /** @type {string[]} */
  const reasons = [];
  /** @type {X509Certificate[]} */
  let anchors;
  try {
    anchors = roots.map((root) => new X509Certificate(root.pem));
  } catch {
    return { reasons: ["root_not_pinned"], anchored: false, factoryRoot: false };
  }

  for (let i = 0; i + 1 < chain.length; i++) {
    const child = chain[i];
    const parent = chain[i + 1];
    if (!child.checkIssued(parent)) {
      reasons.push("not_issued_by_parent");
      continue;
    }
    let valid = false;
    try {
      valid = child.verify(parent.publicKey);
    } catch {
      valid = false;
    }
    if (!valid) reasons.push("signature_invalid");
  }

  // Every issuer must be a CA and must be allowed to sign certificates.
  for (let i = 1; i < chain.length; i++) {
    let extensions;
    try {
      extensions = certificateExtensions(chain[i].raw);
    } catch {
      reasons.push("chain_unreadable");
      continue;
    }
    const constraints = extensions.get("2.5.29.19");
    if (!constraints) {
      reasons.push("chain_not_ca");
    } else {
      try {
        if (!basicConstraintsIsCa(constraints.value)) reasons.push("chain_not_ca");
      } catch {
        reasons.push("chain_unreadable");
      }
    }
    const usage = extensions.get("2.5.29.15");
    if (!usage) {
      reasons.push("chain_usage_not_cert_sign");
    } else {
      try {
        if (!keyUsageHasBit(usage.value, 5)) reasons.push("chain_usage_not_cert_sign");
      } catch {
        reasons.push("chain_unreadable");
      }
    }
  }

  const top = chain[chain.length - 1];
  const topDigest = spkiDigest(top);
  let anchor = anchors.find((candidate) => spkiDigest(candidate) === topDigest) ?? null;
  if (!anchor) {
    // The chain may legally omit the root. Then the last certificate must itself be
    // issued and signed by a pinned anchor.
    anchor =
      anchors.find((candidate) => {
        if (!top.checkIssued(candidate)) return false;
        try {
          return top.verify(candidate.publicKey);
        } catch {
          return false;
        }
      }) ?? null;
  }
  if (!anchor) reasons.push("root_not_pinned");

  // Google's guidance: devices launched before 2021 hold factory attestation keys whose
  // certificates have expired, and those keys stay trustworthy unless revoked. RKP keys
  // are short-lived on purpose, so their validity is still enforced.
  const factoryRoot =
    anchor !== null &&
    FACTORY_ATTESTATION_ROOT.spki_sha256 === spkiDigest(anchor);
  if (!factoryRoot) {
    for (const cert of chain) {
      const from = Date.parse(cert.validFrom);
      const to = Date.parse(cert.validTo);
      if (!(nowMs >= from && nowMs <= to)) reasons.push("expired");
    }
  }

  if (!revocation || revocation.ok === false) {
    // No list, or a refresh that failed: "not revoked" is not something an unreachable
    // list can say.
    reasons.push("crl_unavailable");
  } else if (!(nowMs - revocation.fetchedAt <= revocation.maxAgeMs)) {
    reasons.push("crl_stale");
  } else {
    for (const cert of chain) {
      let serial;
      try {
        serial = certificateSerialHex(cert.raw);
      } catch {
        reasons.push("chain_unreadable");
        continue;
      }
      if (revocation.entries.has(serial) || revocation.entries.has(cert.serialNumber.toLowerCase())) {
        reasons.push("cert_revoked");
      }
    }
  }

  return { reasons, anchored: anchor !== null, factoryRoot };
}

// ---------------------------------------------------------------------------
// The verdict
// ---------------------------------------------------------------------------

/**
 * @typedef {object} AttestationVerdict
 * @property {boolean} accepted
 * @property {string[]} reasons
 * @property {string} security_level
 * @property {string} verified_boot_state
 * @property {boolean | null} device_locked
 * @property {number | null} os_version
 * @property {number | null} os_patch_level
 * @property {number | null} attestation_version
 * @property {string | null} package_name
 * @property {number | null} app_version
 * @property {string | null} key_fp  SHA-256 of the attested key's SubjectPublicKeyInfo
 * @property {boolean} challenge_matches
 * @property {{length: number, anchored: boolean, factory_root: boolean,
 *   signatures_valid: boolean, within_validity: boolean, issued_by_cas: boolean,
 *   revoked: boolean}} chain
 */

/**
 * Normalises a digest to lowercase hex, accepting the `AA:BB:..` form `apksigner` prints
 * and the base64url form the zero-touch QR carries.
 *
 * @param {string} value
 */
export function normaliseDigest(value) {
  const trimmed = value.trim();
  const hex = trimmed.replace(/:/g, "");
  if (/^[0-9a-fA-F]{64}$/.test(hex)) return hex.toLowerCase();
  if (/^[A-Za-z0-9_-]{43}$/.test(trimmed)) {
    const decoded = Buffer.from(trimmed, "base64url");
    if (decoded.length === 32) return decoded.toString("hex");
  }
  return null;
}

/**
 * Verifies a device attestation chain.
 *
 * Fail-closed on every field the verdict depends on (R12-CR-01..03): an unreadable
 * extension, a missing package name, an unpinned signer, a software security level, an
 * unlocked or unverified boot, a revoked certificate, or no revocation data at all are
 * all refusals. A phone that cannot produce a chain still enrolls — it just enrolls
 * *unattested*, which is a different answer from "attested, trust me".
 *
 * @param {{
 *   chain: string[],
 *   challenge?: string | Buffer | null,
 *   packageName?: string,
 *   trustedRoots?: {pem: string}[],
 *   now?: number,
 *   allowSoftware?: boolean,
 *   signerDigests?: string[],
 *   revocation?: {ok: true, entries: Set<string>, fetchedAt: number, maxAgeMs: number}
 *     | {ok: false, reason: string} | null,
 * }} options
 */
export function verifyKeyAttestation({
  chain,
  challenge = null,
  packageName = PACKAGE_NAME,
  trustedRoots = GOOGLE_ATTESTATION_ROOTS,
  now = Date.now(),
  allowSoftware = false,
  signerDigests = [],
  revocation = null,
}) {
  /** @type {AttestationVerdict} */
  const result = {
    accepted: false,
    reasons: /** @type {string[]} */ ([]),
    security_level: "unknown",
    verified_boot_state: "unknown",
    device_locked: null,
    os_version: null,
    os_patch_level: null,
    attestation_version: null,
    package_name: null,
    app_version: null,
    key_fp: null,
    challenge_matches: false,
    chain: {
      length: 0,
      anchored: false,
      factory_root: false,
      signatures_valid: false,
      within_validity: false,
      issued_by_cas: false,
      revoked: false,
    },
  };

  if (!Array.isArray(chain) || chain.length === 0) {
    result.reasons.push("chain_empty");
    return result;
  }
  if (chain.length > MAX_CHAIN_LENGTH) {
    result.reasons.push("chain_too_long");
    return result;
  }

  /** @type {X509Certificate[]} */
  let certs;
  try {
    certs = chain.map((pem) => new X509Certificate(pem));
  } catch {
    result.reasons.push("chain_unparsable");
    return result;
  }
  result.chain.length = certs.length;

  const walked = walkChain(certs, trustedRoots, now, revocation);
  result.reasons.push(...walked.reasons);
  result.chain.anchored = walked.anchored;
  result.chain.factory_root = walked.factoryRoot;
  result.chain.signatures_valid = !walked.reasons.includes("signature_invalid");
  result.chain.within_validity = !walked.reasons.includes("expired");
  result.chain.issued_by_cas =
    !walked.reasons.includes("chain_not_ca") &&
    !walked.reasons.includes("chain_usage_not_cert_sign");
  result.chain.revoked = walked.reasons.includes("cert_revoked");

  const leaf = certs[0];
  result.key_fp = spkiDigest(leaf);

  const extension = extractAttestationExtension(leaf.raw);
  if (extension.present === false) {
    result.reasons.push("extension_missing");
    return finalize(result, allowSoftware);
  }
  if (extension.present === "unreadable") {
    result.reasons.push("extension_unreadable");
    return finalize(result, allowSoftware);
  }

  const described = parseKeyDescription(extension.value);
  if (!described.ok) {
    result.reasons.push("extension_unreadable");
    return finalize(result, allowSoftware);
  }

  const keyDescription = described.value;
  result.security_level = keyDescription.attestationSecurityLevel;
  result.attestation_version = keyDescription.attestationVersion;
  // An enum value the schema does not define is not a security level.
  if (result.security_level === "unknown") result.reasons.push("security_level_unknown");

  // Version 1 (Android 7) has no rootOfTrust, so it cannot answer the boot question at
  // all. Saying so is more useful than an empty verdict.
  if (!(keyDescription.attestationVersion >= 2)) {
    result.reasons.push("attestation_version_unsupported");
  }

  // The TEE list is authoritative. A rootOfTrust in the software list is the phone saying
  // "trust my boot state because my own app says so", which proves nothing.
  if (keyDescription.softwareEnforced.rootOfTrust) {
    result.reasons.push("root_of_trust_software");
  }
  const rootOfTrust = /** @type {ReturnType<typeof parseRootOfTrust> | null} */ (
    keyDescription.teeEnforced.rootOfTrust ?? null
  );
  if (!rootOfTrust) {
    result.reasons.push("root_of_trust_missing");
  } else {
    result.verified_boot_state = rootOfTrust.verifiedBootState;
    result.device_locked = rootOfTrust.deviceLocked;
    if (rootOfTrust.deviceLocked !== true) result.reasons.push("device_unlocked");
    if (rootOfTrust.verifiedBootState !== "verified") result.reasons.push("boot_not_verified");
  }

  const osVersion = keyDescription.teeEnforced.osVersion ?? null;
  result.os_version = typeof osVersion === "number" ? osVersion : null;
  const osPatchLevel = keyDescription.teeEnforced.osPatchLevel ?? null;
  result.os_patch_level = typeof osPatchLevel === "number" ? osPatchLevel : null;

  const applicationId = /** @type {ReturnType<typeof parseApplicationId> | null} */ (
    keyDescription.softwareEnforced.attestationApplicationId ??
      keyDescription.teeEnforced.attestationApplicationId ??
      null
  );
  if (applicationId) {
    result.package_name = applicationId.packageName;
    result.app_version = applicationId.versionCode;
  }

  // A null package name is a refusal: "we could not tell whose app this is" cannot mean
  // "probably ours".
  if (packageName && result.package_name !== packageName) {
    result.reasons.push("package_mismatch");
  }

  const pins = signerDigests
    .map((digest) => normaliseDigest(digest))
    .filter((digest) => digest !== null);
  if (pins.length === 0) {
    result.reasons.push("signer_pins_missing");
  } else {
    const attested = (applicationId?.signatureDigests ?? []).map((digest) =>
      digest.toLowerCase(),
    );
    if (!attested.some((digest) => pins.includes(digest))) {
      result.reasons.push("signer_not_pinned");
    }
  }

  if (challenge === null || challenge === undefined || challenge === "") {
    result.reasons.push("challenge_missing");
  } else {
    const expected =
      typeof challenge === "string" ? Buffer.from(challenge, "base64url") : challenge;
    result.challenge_matches =
      expected.length === keyDescription.challenge.length &&
      timingSafeEqual(expected, keyDescription.challenge);
    if (!result.challenge_matches) result.reasons.push("challenge_mismatch");
  }

  return finalize(result, allowSoftware);
}

/**
 * Applies the "software is a refusal unless a caller explicitly opted in" rule and
 * derives `accepted`.
 *
 * @param {ReturnType<typeof verifyKeyAttestation>} result
 * @param {boolean} allowSoftware
 */
function finalize(result, allowSoftware) {
  if (result.security_level === "software" && !allowSoftware) {
    result.reasons.push("security_level_software");
  }
  // One entry per reason: a chain of three expired certificates is one problem, and a
  // caller mapping reasons to a sentence should not have to de-duplicate.
  result.reasons = [...new Set(result.reasons)];
  result.accepted = !result.reasons.some((reason) => BLOCKING_REASONS.has(reason));
  return result;
}

// ---------------------------------------------------------------------------
// Tokens
// ---------------------------------------------------------------------------

/** Token prefixes: the kind is in the string so a challenge cannot be used as a verdict. */
export const TOKEN_KINDS = {
  challenge: "pdc1",
  attestation: "pda1",
};

/** The only characters a base64url segment may contain. */
const B64URL = /^[A-Za-z0-9_-]+$/;

/**
 * base64url without padding, the only alphabet a token may contain.
 *
 * @param {Buffer | string} value
 */
function b64url(value) {
  return Buffer.from(value).toString("base64url");
}

/**
 * Seals a payload: `kind.base64url(json).base64url(hmac-sha256)`.
 *
 * The MAC covers the kind and the encoded payload exactly as sent, so verification never
 * re-serialises JSON — a reordered key would otherwise change the MAC.
 *
 * @param {keyof typeof TOKEN_KINDS} kind
 * @param {Record<string, unknown>} payload
 * @param {string} secret
 */
export function sealToken(kind, payload, secret) {
  const prefix = TOKEN_KINDS[kind];
  const body = `${prefix}.${b64url(JSON.stringify(payload))}`;
  const mac = createHmac("sha256", secret).update(body).digest("base64url");
  return `${body}.${mac}`;
}

/**
 * Opens a sealed token.
 *
 * @param {string} token
 * @param {string} secret
 * @param {{kind?: keyof typeof TOKEN_KINDS, now?: number}} options
 * @returns {{ok: true, payload: Record<string, unknown>} | {ok: false, reason: string}}
 */
export function openToken(token, secret, { kind, now = Date.now() } = {}) {
  if (typeof token !== "string") return { ok: false, reason: "malformed" };
  const parts = token.split(".");
  if (parts.length !== 3) return { ok: false, reason: "malformed" };

  const prefix = parts[0];
  const expected = kind ? TOKEN_KINDS[kind] : null;
  if (expected && prefix !== expected) return { ok: false, reason: "wrong_kind" };
  if (!Object.values(TOKEN_KINDS).includes(prefix)) return { ok: false, reason: "malformed" };
  // base64url decodes leniently, dropping characters it does not recognise — so
  // `@@@` would arrive as an empty buffer and read as a wrong MAC rather than as the
  // malformed token it is. Reject the alphabet before decoding.
  if (!B64URL.test(parts[1]) || !B64URL.test(parts[2])) return { ok: false, reason: "malformed" };

  const body = `${parts[0]}.${parts[1]}`;
  const mac = createHmac("sha256", secret).update(body).digest();
  let given;
  try {
    given = Buffer.from(parts[2], "base64url");
  } catch {
    return { ok: false, reason: "malformed" };
  }
  if (given.length !== mac.length || !timingSafeEqual(given, mac)) {
    return { ok: false, reason: "bad_signature" };
  }

  let payload;
  try {
    payload = JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8"));
  } catch {
    return { ok: false, reason: "malformed" };
  }
  if (!payload || typeof payload !== "object") return { ok: false, reason: "malformed" };
  if (typeof payload.exp !== "number") return { ok: false, reason: "malformed" };
  if (payload.exp * 1000 <= now) return { ok: false, reason: "expired" };

  return { ok: true, payload };
}

/**
 * A fresh challenge and the token that carries it.
 *
 * The phone cannot invent the challenge: it creates the attestation key with this value,
 * so a chain captured from another phone cannot answer a challenge issued here. Ten
 * minutes is long enough for an enrollment over a slow connection and short enough that
 * a captured challenge is not useful later.
 *
 * The token carries a random `j` as well as the challenge. That identifier is what the
 * host burns on first use (R12-CR-03): without it, a captured `challenge_token` can be
 * replayed for the whole ten minutes, because verifying the MAC says only that this
 * server minted the token — not that nobody has spent it yet.
 *
 * @param {string} secret
 * @param {{bytes?: number, ttlSeconds?: number, now?: number}} options
 */
export function issueChallenge(secret, { bytes = 32, ttlSeconds = 600, now = Date.now() } = {}) {
  const challenge = Buffer.from(
    /** @type {Uint8Array} */ (globalThis.crypto.getRandomValues(new Uint8Array(bytes))),
  );
  const exp = Math.floor(now / 1000) + ttlSeconds;
  const token = sealToken(
    "challenge",
    { c: challenge.toString("base64url"), exp, j: newTokenId() },
    secret,
  );
  return {
    challenge: challenge.toString("base64url"),
    challenge_token: token,
    expires_at: new Date(exp * 1000).toISOString(),
  };
}

/**
 * A random identifier for a single-use token.
 *
 * 128 bits in base64url: unguessable, and short enough for a text column.
 */
export function newTokenId(bytes = 16) {
  return Buffer.from(
    /** @type {Uint8Array} */ (globalThis.crypto.getRandomValues(new Uint8Array(bytes))),
  ).toString("base64url");
}
