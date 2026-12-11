// @ts-check
/**
 * Builds Android-shaped attestation chains for tests and for `verify.mjs --demo`.
 *
 * Why a builder instead of a fixture directory: the interesting cases are not "a valid
 * chain" but "the same chain with the challenge changed", "the same chain issued by a
 * root we do not pin", "the extension missing", "the package name swapped". Generating
 * them means every rejection is caused by exactly one difference, and the tests read as
 * the list of things that must not be accepted.
 *
 * Node cannot mint certificates, so the DER is assembled here. That is also what makes
 * the KeyDescription realistic: the fields are written with the same explicit,
 * high-tag-number encoding Android's keymaster uses, including the nested DER inside
 * `attestationApplicationId`.
 *
 * Nothing in this file is production code. It is imported by
 * `portal/test/attest.test.mjs` and by `tools/attest/verify.mjs --demo`.
 */

import { createHash, generateKeyPairSync, sign } from "node:crypto";

// ---------------------------------------------------------------------------
// DER primitives
// ---------------------------------------------------------------------------

/**
 * @param {number} number tag number
 * @param {Buffer} content
 * @param {{cls?: number, constructed?: boolean}} options
 */
export function tlv(number, content, { cls = 0, constructed = false } = {}) {
  /** @type {number[]} */
  const tagBytes = [];
  if (number < 31) {
    tagBytes.push((cls << 6) | (constructed ? 0x20 : 0) | number);
  } else {
    tagBytes.push((cls << 6) | (constructed ? 0x20 : 0) | 0x1f);
    /** @type {number[]} */
    const stack = [number & 0x7f];
    let value = Math.floor(number / 128);
    while (value > 0) {
      stack.unshift((value & 0x7f) | 0x80);
      value = Math.floor(value / 128);
    }
    tagBytes.push(...stack);
  }

  const length = content.length;
  /** @type {number[]} */
  const lengthBytes = [];
  if (length < 0x80) {
    lengthBytes.push(length);
  } else {
    /** @type {number[]} */
    const stack = [];
    let value = length;
    while (value > 0) {
      stack.unshift(value & 0xff);
      value = Math.floor(value / 256);
    }
    lengthBytes.push(0x80 | stack.length, ...stack);
  }

  return Buffer.concat([Buffer.from([...tagBytes, ...lengthBytes]), content]);
}

/** @param {number} value */
export function derInteger(value) {
  /** @type {number[]} */
  const bytes = [];
  let remaining = value;
  do {
    bytes.unshift(remaining & 0xff);
    remaining = Math.floor(remaining / 256);
  } while (remaining > 0);
  if (bytes[0] & 0x80) bytes.unshift(0);
  return tlv(2, Buffer.from(bytes));
}

/** @param {number} value @param {{cls?: number, number: number}} options */
export function derEnumerated(value, options = {}) {
  return tlv(10, Buffer.from([value]), { cls: options.cls ?? 0 });
}

/** @param {Buffer | string} value */
export function derOctetString(value) {
  return tlv(4, Buffer.isBuffer(value) ? value : Buffer.from(value, "utf8"));
}

/** @param {string} value */
export function derUtf8(value) {
  return tlv(12, Buffer.from(value, "utf8"));
}

/** @param {boolean} value */
export function derBoolean(value) {
  return tlv(1, Buffer.from([value ? 0xff : 0x00]));
}

/** @param {Date} date */
export function derTime(date) {
  // UTCTime/GeneralizedTime are `YYMMDDHHMMSSZ` — no separators and no `T`.
  const iso = date.toISOString().replace(/[-:]/g, "").replace("T", "").replace(/\.\d+Z$/, "Z");
  // UTCTime only has two-digit years; anything outside 1950..2049 must use GeneralizedTime.
  const year = date.getUTCFullYear();
  if (year >= 1950 && year <= 2049) {
    return tlv(23, Buffer.from(iso.slice(2), "ascii"));
  }
  return tlv(24, Buffer.from(iso, "ascii"));
}

/** @param {Buffer} bytes */
export function derBitString(bytes) {
  return tlv(3, Buffer.concat([Buffer.from([0]), bytes]));
}

/** @param {number[]} parts */
export function derOid(parts) {
  /** @type {number[]} */
  const out = [parts[0] * 40 + parts[1]];
  for (const part of parts.slice(2)) {
    /** @type {number[]} */
    const stack = [part & 0x7f];
    let value = Math.floor(part / 128);
    while (value > 0) {
      stack.unshift((value & 0x7f) | 0x80);
      value = Math.floor(value / 128);
    }
    out.push(...stack);
  }
  return tlv(6, Buffer.from(out));
}

/** @param {Buffer[]} items */
export function derSequence(...items) {
  return tlv(16, Buffer.concat(items), { constructed: true });
}

/** @param {Buffer[]} items */
export function derSet(...items) {
  return tlv(17, Buffer.concat(items), { constructed: true });
}

/** @param {number} number @param {Buffer} content */
export function derExplicit(number, content) {
  return tlv(number, content, { cls: 2, constructed: true });
}

// ---------------------------------------------------------------------------
// KeyDescription
// ---------------------------------------------------------------------------

/** OIDs from the Keymaster schema this builder needs. */
const OID = {
  cn: [2, 5, 4, 3],
  basicConstraints: [2, 5, 29, 19],
  keyUsage: [2, 5, 29, 15],
  ecdsaWithSha256: [1, 2, 840, 10045, 4, 3, 2],
  attestation: [1, 3, 6, 1, 4, 1, 11129, 2, 1, 17],
};

/**
 * `AttestationApplicationId ::= SEQUENCE { SET OF PackageInfo, SET OF OCTET STRING }`,
 * where `PackageInfo ::= SEQUENCE { packageName OCTET STRING, version INTEGER }`.
 *
 * `packageName` comes first (R12-CR-01). The builder writes the same order the parser
 * reads, so a test that swaps them would be testing this file against itself — the AOSP
 * vectors under `tools/attest/vectors/` are what keep both halves honest.
 *
 * @param {string} packageName
 * @param {number} versionCode
 * @param {Buffer} signatureDigest SHA-256 of the APK signing certificate
 */
export function attestationApplicationId(packageName, versionCode, signatureDigest) {
  return derSequence(
    derSet(derSequence(derOctetString(packageName), derInteger(versionCode))),
    derSet(derOctetString(signatureDigest)),
  );
}

/** A fixed digest for synthetic chains; tests pin this value as the release signer. */
export const TEST_SIGNATURE_DIGEST = createHash("sha256")
  .update("phone-diary test signer")
  .digest();

/**
 * `RootOfTrust ::= SEQUENCE { verifiedBootKey OCTET STRING, deviceLocked BOOLEAN,
 * verifiedBootState ENUMERATED, verifiedBootHash OCTET STRING }`.
 *
 * @param {{deviceLocked?: boolean, bootState?: number}} [options]
 */
export function rootOfTrust({ deviceLocked = true, bootState = 0 } = {}) {
  return derSequence(
    derOctetString(Buffer.alloc(32, 0x11)), // verifiedBootKey
    derBoolean(deviceLocked),
    derEnumerated(bootState),
    derOctetString(Buffer.alloc(32, 0x22)), // verifiedBootHash
  );
}

/**
 * Builds a `KeyDescription` the way keymaster would, with the tags the AOSP schema names.
 *
 * @param {{
 *   challenge?: Buffer,
 *   securityLevel?: number,
 *   bootState?: number,
 *   deviceLocked?: boolean,
 *   packageName?: string,
 *   versionCode?: number,
 *   osVersion?: number,
 *   osPatchLevel?: number,
 *   withApplicationId?: boolean,
 *   withRootOfTrust?: boolean,
 *   rootOfTrustInSoftware?: boolean,
 *   signatureDigest?: Buffer,
 *   attestationVersion?: number,
 *   keymasterVersion?: number,
 * }} options
 */
export function keyDescription({
  challenge = Buffer.alloc(0),
  securityLevel = 1,
  bootState = 0,
  deviceLocked = true,
  packageName = "com.jeffers.phonediary",
  versionCode = 27,
  osVersion = 1_700_000_000,
  osPatchLevel = 202_401,
  withApplicationId = true,
  withRootOfTrust = true,
  rootOfTrustInSoftware = false,
  signatureDigest = TEST_SIGNATURE_DIGEST,
  attestationVersion = 300,
  keymasterVersion = 300,
} = {}) {
  const applicationId = derExplicit(
    709,
    derOctetString(attestationApplicationId(packageName, versionCode, signatureDigest)),
  );

  const softwareEnforced = derSequence(
    derExplicit(701, derInteger(1_700_000_000_000)), // creationDateTime
    ...(withApplicationId ? [applicationId] : []),
    ...(withRootOfTrust && rootOfTrustInSoftware
      ? [derExplicit(704, rootOfTrust({ deviceLocked, bootState }))]
      : []),
  );

  const teeEnforced = derSequence(
    derExplicit(1, derSet(derInteger(2))), // purpose: SIGN
    derExplicit(2, derInteger(3)), // algorithm: EC
    derExplicit(3, derInteger(256)), // keySize
    derExplicit(5, derSet(derInteger(4))), // digest: SHA-256
    derExplicit(10, derInteger(1)), // ecCurve: P-256
    derExplicit(503, tlv(5, Buffer.alloc(0))), // noAuthRequired (NULL)
    derExplicit(702, derInteger(0)), // origin: GENERATED
    ...(withRootOfTrust && !rootOfTrustInSoftware
      ? [derExplicit(704, rootOfTrust({ deviceLocked, bootState }))]
      : []),
    derExplicit(705, derInteger(osVersion)),
    derExplicit(706, derInteger(osPatchLevel)),
    derExplicit(710, derOctetString("TestBrand")), // attestationIdBrand
    derExplicit(718, derInteger(osPatchLevel)), // vendorPatchLevel
    derExplicit(719, derInteger(osPatchLevel)), // bootPatchLevel
  );

  return derSequence(
    derInteger(attestationVersion),
    derEnumerated(securityLevel),
    derInteger(keymasterVersion),
    derEnumerated(securityLevel),
    derOctetString(challenge),
    derOctetString(Buffer.alloc(0)), // uniqueId
    softwareEnforced,
    teeEnforced,
  );
}

// ---------------------------------------------------------------------------
// Certificates
// ---------------------------------------------------------------------------

/** @param {string} commonName */
function distinguishedName(commonName) {
  return derSequence(derSet(derSequence(derOid(OID.cn), derUtf8(commonName))));
}

/** @param {{critical: boolean, oid: number[], value: Buffer}} extension */
function extension({ critical, oid, value }) {
  return derSequence(
    derOid(oid),
    ...(critical ? [derBoolean(true)] : []),
    derOctetString(value),
  );
}

/**
 * @param {{
 *   subject: string,
 *   issuer?: string,
 *   serial?: number,
 *   publicKey: import("node:crypto").KeyObject,
 *   signingKey: import("node:crypto").KeyObject,
 *   notBefore?: Date,
 *   notAfter?: Date,
 *   isCa?: boolean,
 *   basicConstraints?: boolean,
 *   keyUsage?: boolean,
 *   extensions?: Buffer[],
 * }} options
 */
function certificate({
  subject,
  issuer,
  serial = 1,
  publicKey,
  signingKey,
  notBefore = new Date(Date.now() - 86_400_000),
  notAfter = new Date(Date.now() + 365 * 86_400_000),
  isCa = false,
  basicConstraints = true,
  keyUsage = true,
  extensions = [],
}) {
  const allExtensions = [
    ...(basicConstraints
      ? [
          extension({
            critical: true,
            oid: OID.basicConstraints,
            value: isCa ? derSequence(derBoolean(true)) : derSequence(),
          }),
        ]
      : []),
    ...(keyUsage
      ? [
          extension({
            critical: true,
            oid: OID.keyUsage,
            // digitalSignature for a leaf, keyCertSign for a CA.
            value: derBitString(isCa ? Buffer.from([0x06]) : Buffer.from([0x80])),
          }),
        ]
      : []),
    ...extensions,
  ];

  const tbs = derSequence(
    derExplicit(0, derInteger(2)), // version: v3
    derInteger(serial),
    derSequence(derOid(OID.ecdsaWithSha256)),
    distinguishedName(issuer ?? subject),
    derSequence(derTime(notBefore), derTime(notAfter)),
    distinguishedName(subject),
    publicKey.export({ type: "spki", format: "der" }),
    derExplicit(3, derSequence(...allExtensions)),
  );

  const signature = sign("sha256", tbs, signingKey);
  const der = derSequence(tbs, derSequence(derOid(OID.ecdsaWithSha256)), derBitString(signature));

  return {
    der,
    pem: `-----BEGIN CERTIFICATE-----\n${der
      .toString("base64")
      .match(/.{1,64}/g)
      ?.join("\n")}\n-----END CERTIFICATE-----\n`,
  };
}

/**
 * A CA that can sign an intermediate: the first half of a chain.
 *
 * @param {{commonName?: string, notBefore?: Date, notAfter?: Date}} options
 */
export function createCa({ commonName = "Test Attestation Root", notBefore, notAfter } = {}) {
  const { privateKey, publicKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const generated = certificate({
    subject: commonName,
    publicKey,
    signingKey: privateKey,
    isCa: true,
    serial: 1,
    notBefore,
    notAfter,
  });
  return { commonName, privateKey, publicKey, pem: generated.pem, der: generated.der, notBefore, notAfter };
}

/**
 * Builds leaf ← intermediate ← root, with the attestation extension on the leaf.
 *
 * @param {{
 *   challenge?: Buffer,
 *   securityLevel?: number,
 *   bootState?: number,
 *   deviceLocked?: boolean,
 *   packageName?: string,
 *   versionCode?: number,
 *   osVersion?: number,
 *   withExtension?: boolean,
 *   extensionValue?: Buffer,
 *   withApplicationId?: boolean,
 *   withRootOfTrust?: boolean,
 *   rootOfTrustInSoftware?: boolean,
 *   signatureDigest?: Buffer,
 *   attestationVersion?: number,
 *   ca?: ReturnType<typeof createCa>,
 *   includeRoot?: boolean,
 *   leafNotAfter?: Date,
 *   intermediateNotBefore?: Date,
 *   intermediateCommonName?: string,
 *   intermediateBasicConstraints?: boolean,
 *   intermediateKeyUsage?: boolean,
 *   intermediateDepth?: number,
 *   leafSerial?: number,
 * }} options
 */
export function buildAttestationChain({
  challenge = Buffer.alloc(0),
  securityLevel = 1,
  bootState = 0,
  deviceLocked = true,
  packageName = "com.jeffers.phonediary",
  versionCode = 27,
  osVersion = 1_700_000_000,
  withExtension = true,
  extensionValue,
  withApplicationId = true,
  withRootOfTrust = true,
  rootOfTrustInSoftware = false,
  signatureDigest = TEST_SIGNATURE_DIGEST,
  attestationVersion = 300,
  ca = createCa(),
  includeRoot = true,
  leafNotAfter,
  intermediateNotBefore,
  intermediateCommonName = "Test Attestation Intermediate",
  intermediateBasicConstraints = true,
  intermediateKeyUsage = true,
  intermediateDepth = 1,
  leafSerial = 3,
} = {}) {
  // A real chain is five certificates: leaf, the per-device attestation key, two batch
  // CAs, root. `intermediateDepth` lets a test build that shape.
  /** @type {string[]} */
  const intermediates = [];
  /** @type {import("node:crypto").KeyObject} */
  let issuerKey = ca.privateKey;
  let issuerName = ca.commonName;
  for (let depth = 1; depth <= Math.max(1, intermediateDepth); depth++) {
    const keys = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
    const name =
      depth === 1 ? intermediateCommonName : `${intermediateCommonName} ${depth}`;
    const built = certificate({
      subject: name,
      issuer: issuerName,
      serial: 100 + depth,
      publicKey: keys.publicKey,
      signingKey: issuerKey,
      isCa: true,
      notBefore: intermediateNotBefore,
      basicConstraints: depth === 1 ? intermediateBasicConstraints : true,
      keyUsage: depth === 1 ? intermediateKeyUsage : true,
    });
    intermediates.unshift(built.pem);
    issuerKey = keys.privateKey;
    issuerName = name;
  }

  const leafKeys = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const value =
    extensionValue ??
    keyDescription({
      challenge,
      securityLevel,
      bootState,
      deviceLocked,
      packageName,
      versionCode,
      osVersion,
      withApplicationId,
      withRootOfTrust,
      rootOfTrustInSoftware,
      signatureDigest,
      attestationVersion,
    });

  const leaf = certificate({
    subject: "Test Device Key",
    issuer: issuerName,
    serial: leafSerial,
    publicKey: leafKeys.publicKey,
    signingKey: issuerKey,
    notAfter: leafNotAfter,
    extensions: withExtension
      ? [extension({ critical: false, oid: OID.attestation, value })]
      : [],
  });

  const chain = [leaf.pem, ...intermediates, ...(includeRoot ? [ca.pem] : [])];
  return { chain, leaf, intermediate: { pem: intermediates[intermediates.length - 1] }, root: ca, ca, extensionValue: value, leafPublicKey: leafKeys.publicKey };
}
