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
 * `AttestationApplicationId ::= SEQUENCE { SET OF PackageInfo, SET OF OCTET STRING }`.
 *
 * @param {string} packageName
 * @param {number} versionCode
 */
export function attestationApplicationId(packageName, versionCode) {
  return derSequence(
    derSet(derSequence(derInteger(versionCode), derOctetString(packageName))),
    derSet(derOctetString(createHash("sha256").update(packageName).digest())),
  );
}

/**
 * Builds a `KeyDescription` the way keymaster would.
 *
 * @param {{
 *   challenge?: Buffer,
 *   securityLevel?: number,
 *   bootState?: number,
 *   deviceLocked?: boolean,
 *   packageName?: string,
 *   versionCode?: number,
 *   osVersion?: number,
 *   withApplicationId?: boolean,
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
  withApplicationId = true,
  keymasterVersion = 4,
} = {}) {
  const softwareEnforced = derSequence(
    ...(withApplicationId ? [derExplicit(600, derOctetString(attestationApplicationId(packageName, versionCode)))] : []),
  );

  const teeEnforced = derSequence(
    derExplicit(1, derSet(derInteger(2))), // purpose: SIGN
    derExplicit(2, derInteger(3)), // algorithm: EC
    derExplicit(3, derInteger(256)), // keySize
    derExplicit(5, derSet(derInteger(4))), // digest: SHA-256
    derExplicit(10, derInteger(1)), // ecCurve: P-256
    derExplicit(
      502,
      derSequence(
        derOctetString(Buffer.alloc(32, 0x11)), // verifiedBootKey
        derBoolean(deviceLocked),
        derEnumerated(bootState),
        derOctetString(Buffer.alloc(32, 0x22)), // verifiedBootHash
      ),
    ),
    derExplicit(503, derInteger(osVersion)),
    derExplicit(504, derInteger(202_401)), // osPatchLevel
    derExplicit(705, derOctetString("Pixel")), // rollbackResistance-adjacent, kept unknown on purpose
  );

  return derSequence(
    derInteger(3), // attestationVersion
    derEnumerated(securityLevel), // attestationSecurityLevel
    derInteger(keymasterVersion),
    derEnumerated(securityLevel), // keymasterSecurityLevel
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
  extensions = [],
}) {
  const allExtensions = [
    extension({
      critical: true,
      oid: OID.basicConstraints,
      value: isCa ? derSequence(derBoolean(true)) : derSequence(),
    }),
    extension({
      critical: true,
      oid: OID.keyUsage,
      value: derBitString(isCa ? Buffer.from([0x06]) : Buffer.from([0x80])),
    }),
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
 *   ca?: ReturnType<typeof createCa>,
 *   includeRoot?: boolean,
 *   leafNotAfter?: Date,
 *   intermediateCommonName?: string,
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
  ca = createCa(),
  includeRoot = true,
  leafNotAfter,
  intermediateCommonName = "Test Attestation Intermediate",
} = {}) {
  const intermediateKeys = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const intermediate = certificate({
    subject: intermediateCommonName,
    issuer: ca.commonName,
    serial: 2,
    publicKey: intermediateKeys.publicKey,
    signingKey: ca.privateKey,
    isCa: true,
  });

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
    });

  const leaf = certificate({
    subject: "Test Device Key",
    issuer: intermediateCommonName,
    serial: 3,
    publicKey: leafKeys.publicKey,
    signingKey: intermediateKeys.privateKey,
    notAfter: leafNotAfter,
    extensions: withExtension
      ? [extension({ critical: false, oid: OID.attestation, value })]
      : [],
  });

  const chain = [leaf.pem, intermediate.pem, ...(includeRoot ? [ca.pem] : [])];
  return { chain, leaf, intermediate, root: ca, ca, extensionValue: value, leafPublicKey: leafKeys.publicKey };
}
