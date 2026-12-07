#!/usr/bin/env node
// @ts-check
/**
 * Verify an Android key-attestation chain the way the portal does.
 *
 * This is the same code path `POST /attest` runs — it imports `portal/src/lib/attest.js`
 * rather than re-implementing it, so a chain an operator checks by hand and a chain the
 * server accepts can never disagree.
 *
 *   node verify.mjs --chain leaf.pem,intermediate.pem [--root pinned.pem] \
 *                   [--challenge <base64url|hex>] [--package com.jeffers.phonediary]
 *
 * Exit status is 0 only when the verdict is `accepted`, so it can gate a deployment step.
 * `--demo` builds a synthetic chain in memory and prints the accept/reject matrix; it
 * needs no files and no device.
 */

import { readFileSync } from "node:fs";

import {
  ATTESTATION_OID,
  PACKAGE_NAME,
  verifyKeyAttestation,
} from "../../portal/src/lib/attest.js";
import { buildAttestationChain, createCa } from "./synthetic-chain.mjs";

/** @param {string[]} argv */
function parseArgs(argv) {
  /** @type {Record<string, string | boolean>} */
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (!arg.startsWith("--")) continue;
    const key = arg.slice(2);
    const next = argv[i + 1];
    if (next && !next.startsWith("--")) {
      args[key] = next;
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

function runDemo() {
  const challenge = Buffer.from("0123456789abcdef0123456789abcdef", "hex");
  const ca = createCa();
  const built = buildAttestationChain({ challenge, ca });
  const rogue = createCa({ commonName: "Rogue Root" });
  const forged = buildAttestationChain({ challenge, ca: rogue });
  const roots = [{ pem: ca.pem }];

  const cases = [
    {
      label: "trusted chain",
      verdict: verifyKeyAttestation({ chain: built.chain, challenge, trustedRoots: roots }),
    },
    {
      label: "challenge the key was not created with",
      verdict: verifyKeyAttestation({
        chain: built.chain,
        challenge: Buffer.alloc(32, 0x42),
        trustedRoots: roots,
      }),
    },
    {
      label: "untrusted/rogue root",
      verdict: verifyKeyAttestation({ chain: forged.chain, challenge, trustedRoots: roots }),
    },
    {
      label: "no attestation extension",
      verdict: verifyKeyAttestation({
        chain: buildAttestationChain({ challenge, ca, withExtension: false }).chain,
        challenge,
        trustedRoots: roots,
      }),
    },
    {
      label: "another package",
      verdict: verifyKeyAttestation({
        chain: buildAttestationChain({ challenge, ca, packageName: "com.example.repackaged" }).chain,
        challenge,
        trustedRoots: roots,
      }),
    },
  ];

  for (const entry of cases) {
    const { verdict } = entry;
    console.log(
      JSON.stringify(
        {
          label: entry.label,
          accepted: verdict.accepted,
          reasons: verdict.reasons,
          security_level: verdict.security_level,
          verified_boot_state: verdict.verified_boot_state,
          package_name: verdict.package_name,
        },
        null,
        2,
      ),
    );
  }

  return cases.every((entry) =>
    entry.label === "trusted chain" ? entry.verdict.accepted : !entry.verdict.accepted,
  )
    ? 0
    : 1;
}

/** @param {Record<string, string | boolean>} args */
function run(args) {
  const chainArg = typeof args.chain === "string" ? args.chain : "";
  if (!chainArg) {
    console.error("usage: verify.mjs --chain <leaf.pem[,intermediate.pem...]> [options]");
    console.error("       verify.mjs --demo");
    return 2;
  }

  const chain = chainArg.split(",").flatMap((path) => readPems(path.trim()));
  const trustedRoots =
    typeof args.root === "string" ? readPems(args.root).map((pem) => ({ pem })) : undefined;
  const challenge = typeof args.challenge === "string" ? decodeChallenge(args.challenge) : null;

  const verdict = verifyKeyAttestation({
    chain,
    challenge,
    packageName: typeof args.package === "string" ? args.package : PACKAGE_NAME,
    trustedRoots,
    allowSoftware: args["allow-software"] === true,
  });

  console.log(JSON.stringify({ attestation_oid: ATTESTATION_OID, ...verdict }, null, 2));
  return verdict.accepted ? 0 : 1;
}

const args = parseArgs(process.argv.slice(2));
process.exitCode = args.demo === true ? runDemo() : run(args);
