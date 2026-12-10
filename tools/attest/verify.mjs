#!/usr/bin/env node
// @ts-check
/**
 * Verify an Android key-attestation chain the way the portal does.
 *
 * This is the same code path `POST /attest` runs — it imports `portal/src/lib/attest.js`
 * rather than re-implementing it, so a chain an operator checks by hand and a chain the
 * server accepts can never disagree.
 *
 *   node verify.mjs --chain leaf.pem,intermediate.pem --challenge <base64url|hex> \
 *                   --signer <sha256> [--root pinned.pem] [--crl status.json] \
 *                   [--package com.jeffers.phonediary] [--now 2026-12-10T00:00:00Z]
 *
 * Exit status is 0 only when the verdict is `accepted`, so it can gate a deployment step.
 * `--demo` builds synthetic chains in memory and prints the accept/reject matrix; it needs
 * no files, no network and no device.
 *
 * --challenge   the challenge the key was created with. Without it a chain can be replayed
 *               forever, so there is no default: an operator verifying a real enrollment
 *               copies it out of the server's response, and a chain with no challenge is
 *               not evidence of anything.
 * --signer      SHA-256 of the APK signing certificate (hex, `AA:BB:..` or base64url).
 *               Repeatable. This is the value `tools/generate_device_owner_qr.py` prints.
 * --crl         a saved copy of https://android.googleapis.com/attestation/status. Without
 *               it the list is fetched over the network and its age is checked against its
 *               own `cache-control`.
 */

import { readFileSync } from "node:fs";

import {
  ATTESTATION_OID,
  PACKAGE_NAME,
  verifyKeyAttestation,
} from "../../portal/src/lib/attest.js";
import { fetchRevocationList, parseRevocationList } from "../../portal/src/lib/attest-crl.js";
import { buildAttestationChain, createCa, TEST_SIGNATURE_DIGEST } from "./synthetic-chain.mjs";

/** @param {string[]} argv */
function parseArgs(argv) {
  /** @type {Record<string, string | boolean | string[]>} */
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (!arg.startsWith("--")) continue;
    const key = arg.slice(2);
    const next = argv[i + 1];
    if (next && !next.startsWith("--")) {
      if (key === "signer") {
        const existing = args[key];
        args[key] = Array.isArray(existing) ? [...existing, next] : [next];
      } else {
        args[key] = next;
      }
      i++;
    } else {
      args[key] = true;
    }
  }
  return args;
}

/**
 * Challenges arrive as base64url from the portal; hex is accepted because that is how
 * one is usually copied out of a log or a DER dump.
 *
 * @param {string} value
 */
function decodeChallenge(value) {
  if (/^[0-9a-fA-F]+$/.test(value) && value.length % 2 === 0) {
    return Buffer.from(value, "hex");
  }
  return Buffer.from(value, "base64url");
}

/** @param {string} path */
function readPems(path) {
  const text = readFileSync(path, "utf8");
  const matches = text.match(/-----BEGIN CERTIFICATE-----[\s\S]*?-----END CERTIFICATE-----/g);
  if (!matches) throw new Error(`${path} contains no CERTIFICATE block`);
  return matches.map((block) => `${block}\n`);
}

/**
 * @param {Record<string, string | boolean | string[]>} args
 * @returns {{ok: true, entries: Set<string>, fetchedAt: number, maxAgeMs: number}
 *   | {ok: false, reason: string} | null}
 */
function readRevocation(args) {
  if (typeof args.crl === "string") {
    const parsed = parseRevocationList(JSON.parse(readFileSync(args.crl, "utf8")));
    if (!parsed.ok) throw new Error(`--crl ${args.crl}: ${parsed.reason}`);
    // A saved copy has no headers, so its lifetime is this run's lifetime. That is
    // honest for a hand verification and would not be for the server, which fetches.
    return { ok: true, entries: parsed.entries, fetchedAt: Date.now(), maxAgeMs: 60_000 };
  }
  return null;
}

function runDemo() {
  const challenge = Buffer.from("0123456789abcdef0123456789abcdef", "hex");
  const ca = createCa();
  const built = buildAttestationChain({ challenge, ca });
  const rogue = createCa({ commonName: "Rogue Root" });
  const forged = buildAttestationChain({ challenge, ca: rogue });
  const roots = [{ pem: ca.pem }];
  const revocation = { ok: true, entries: new Set(), fetchedAt: Date.now(), maxAgeMs: 60_000 };
  const signerDigests = [TEST_SIGNATURE_DIGEST.toString("hex")];

  const cases = [
    { label: "trusted chain", chain: built.chain, challenge, trustedRoots: roots },
    {
      label: "challenge the key was not created with",
      chain: built.chain,
      challenge: Buffer.alloc(32, 0x42),
      trustedRoots: roots,
    },
    { label: "untrusted/rogue root", chain: forged.chain, challenge, trustedRoots: roots },
    {
      label: "no attestation extension",
      chain: buildAttestationChain({ challenge, ca, withExtension: false }).chain,
      challenge,
      trustedRoots: roots,
    },
    {
      label: "another package",
      chain: buildAttestationChain({ challenge, ca, packageName: "com.example.repackaged" }).chain,
      challenge,
      trustedRoots: roots,
    },
    {
      label: "unlocked bootloader",
      chain: buildAttestationChain({ challenge, ca, deviceLocked: false, bootState: 2 }).chain,
      challenge,
      trustedRoots: roots,
    },
    {
      label: "software security level",
      chain: buildAttestationChain({ challenge, ca, securityLevel: 0 }).chain,
      challenge,
      trustedRoots: roots,
    },
    {
      label: "revoked certificate",
      chain: buildAttestationChain({ challenge, ca, leafSerial: 0x4d }).chain,
      challenge,
      trustedRoots: roots,
      revocation: { ok: true, entries: new Set(["4d"]), fetchedAt: Date.now(), maxAgeMs: 60_000 },
    },
  ];

  let ok = true;
  for (const entry of cases) {
    const verdict = verifyKeyAttestation({
      packageName: PACKAGE_NAME,
      signerDigests,
      revocation: entry.revocation ?? revocation,
      ...entry,
    });
    const wanted = entry.label === "trusted chain";
    if (verdict.accepted !== wanted) ok = false;
    console.log(
      JSON.stringify(
        {
          label: entry.label,
          accepted: verdict.accepted,
          reasons: verdict.reasons,
          security_level: verdict.security_level,
          verified_boot_state: verdict.verified_boot_state,
          package_name: verdict.package_name,
          key_fp: verdict.key_fp,
        },
        null,
        2,
      ),
    );
  }
  return ok ? 0 : 1;
}

/** @param {Record<string, string | boolean | string[]>} args */
async function run(args) {
  const chainArg = typeof args.chain === "string" ? args.chain : "";
  if (!chainArg) {
    console.error("usage: verify.mjs --chain <leaf.pem[,intermediate.pem...]> --challenge <value> [options]");
    console.error("       verify.mjs --demo");
    return 2;
  }
  if (typeof args.challenge !== "string") {
    console.error("--challenge is required: a chain that answers no challenge can be replayed,");
    console.error("so verifying it would report a false sense of proof. Use --demo for a self-test.");
    return 2;
  }
  if (!args.signer) {
    console.error("--signer is required: an attestation names a signing certificate, and without");
    console.error("the pinned digest this tool would accept any APK's chain.");
    return 2;
  }

  const chain = chainArg.split(",").flatMap((path) => readPems(path.trim()));
  const trustedRoots =
    typeof args.root === "string" ? readPems(args.root).map((pem) => ({ pem })) : undefined;
  const challenge = decodeChallenge(args.challenge);
  const signerDigests = Array.isArray(args.signer) ? args.signer : [String(args.signer)];

  /** @type {{ok: true, entries: Set<string>, fetchedAt: number, maxAgeMs: number}
   *   | {ok: false, reason: string} | null} */
  let revocation = readRevocation(args);
  if (!revocation) {
    const fetched = await fetchRevocationList();
    revocation = fetched;
    if (!fetched.ok) {
      console.error(`could not read Google's revocation list: ${fetched.reason}`);
      console.error("pass --crl <saved status.json> to verify offline");
    }
  }

  const now = typeof args.now === "string" ? Date.parse(args.now) : Date.now();
  const verdict = verifyKeyAttestation({
    chain,
    challenge,
    packageName: typeof args.package === "string" ? args.package : PACKAGE_NAME,
    trustedRoots,
    allowSoftware: args["allow-software"] === true,
    signerDigests,
    revocation,
    now,
  });

  console.log(JSON.stringify({ attestation_oid: ATTESTATION_OID, ...verdict }, null, 2));
  return verdict.accepted ? 0 : 1;
}

// The checklist gate runs `node --test tools/attest/*.mjs`, which imports every file in
// this folder as a test file. This one is a CLI, so under the runner it must do nothing:
// a usage refusal (exit 2) would be read as a failing test file. Its own cases live in
// verify.test.mjs, which drives it as a subprocess.
if (!process.env.NODE_TEST_CONTEXT) {
  const args = parseArgs(process.argv.slice(2));
  process.exitCode = args.demo === true ? runDemo() : await run(args);
}
