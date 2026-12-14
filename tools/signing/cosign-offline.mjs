#!/usr/bin/env node
// @ts-check
/**
 * The air-gapped half of split custody: an Ed25519 recovery key card.
 *
 * A household in split custody needs two parents' keys for a policy, an offboarding or a
 * deletion, and one of those keys may live on paper in a drawer. This tool is what makes
 * that key usable without a browser, without the portal, and without a network:
 *
 *   node tools/signing/cosign-offline.mjs keygen --card kitchen-drawer
 *   node tools/signing/cosign-offline.mjs sign   --key kitchen-drawer.key --file action.txt
 *   node tools/signing/cosign-offline.mjs verify --key kitchen-drawer.pub --file action.txt \
 *        --signature <base64url>
 *
 * Three rules, and each of them is a decision rather than a style:
 *
 *   1. **The bytes are the message.** `sign` signs the file exactly as it is — no trimming,
 *      no newline added, no JSON re-serialisation. The canonical a portal shows is the text
 *      the server will hash, and a tool that "tidies" it would produce signatures that
 *      never verify and a parent who cannot tell whether the fault is hers.
 *   2. **The private key is a file with one reader.** `keygen` writes it mode 0400 and
 *      refuses to overwrite, because a key card that has been overwritten is a key that
 *      cannot sign the next deletion. Nothing here sends it anywhere.
 *   3. **The public key is a card, not a blob.** `keygen` prints the exact PEM the custody
 *      page asks for, between markers, so it can be copied by hand from a printed sheet
 *      onto a machine that has never seen the private half.
 *
 * Node's standard library only: this runs on the offline machine, which should not need a
 * package manager to restore a household's ability to act.
 */

import { createHash, createPrivateKey, createPublicKey, generateKeyPairSync, sign, verify } from "node:crypto";
import { chmodSync, existsSync, readFileSync, writeFileSync } from "node:fs";
import { sasForCanonical } from "../../supabase/functions/sign-policy/operation-sas.mjs";

const USAGE = `Usage:
  cosign-offline.mjs keygen [--name <card name>] [--dir <directory>]
  cosign-offline.mjs sign   --key <private key file> --file <canonical file> [--op <operation>]
  cosign-offline.mjs verify --key <public key file>  --file <canonical file> --signature <base64url> [--op <operation>]
  cosign-offline.mjs sas    --op <operation> --file <canonical file>

The signature is base64url over the file's exact bytes. Paste it into the portal's
"Sign with an offline key card" form; the server verifies it against the key the
household registered, never against one the request supplied.

The six-word Operation SAS ("sas", and beside a signature when --op is given) is derived
from the same bytes with PBKDF2-HMAC-SHA256 (200,000 iterations). Compare it with the
words the co-sign page shows before you paste the signature: if any word differs, the
page is not showing you the bytes this card is signing.`;

/**
 * Command-line options, as `--name value` pairs.
 *
 * @param {string[]} argv
 * @returns {{command: string, options: Record<string, string>}}
 */
function parseArgs(argv) {
  const [command = "", ...rest] = argv;
  /** @type {Record<string, string>} */
  const options = {};
  for (let index = 0; index < rest.length; index += 1) {
    const token = rest[index];
    if (!token.startsWith("--")) continue;
    const name = token.slice(2);
    const next = rest[index + 1];
    if (next === undefined || next.startsWith("--")) {
      options[name] = "";
    } else {
      options[name] = next;
      index += 1;
    }
  }
  return { command, options };
}

/**
 * base64url without padding — what a WebAuthn challenge and the portal's form field use.
 *
 * @param {Buffer | Uint8Array} bytes
 * @returns {string}
 */
function toBase64Url(bytes) {
  return Buffer.from(bytes).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/**
 * @param {string} text
 * @returns {Buffer}
 */
function fromBase64Url(text) {
  const normal = text.replace(/-/g, "+").replace(/_/g, "/").replace(/\s+/g, "");
  return Buffer.from(normal, "base64");
}

/**
 * A key file name from the card's name, restricted to what a shell and a printer can both
 * be trusted with.
 *
 * @param {string} name
 * @returns {string}
 */
function slug(name) {
  const cleaned = String(name ?? "").trim().toLowerCase().replace(/[^a-z0-9._-]+/g, "-").replace(/^[-.]+|[-.]+$/g, "");
  return cleaned === "" ? "parent-card" : cleaned.slice(0, 48);
}

/**
 * @param {string} command
 * @param {Record<string, string>} options
 * @returns {number}
 */
function keygen(command, options) {
  const name = slug(options.name ?? "parent-card");
  const dir = options.dir ?? ".";
  const privatePath = `${dir}/${name}.key`;
  const publicPath = `${dir}/${name}.pub`;

  for (const path of [privatePath, publicPath]) {
    if (existsSync(path)) {
      // Overwriting a key that a household has registered would leave every signature it
      // ever made unverifiable and the parent holding a card that is no longer hers.
      process.stderr.write(`refusing to overwrite ${path}: a key card cannot be reissued over itself\n`);
      return 1;
    }
  }

  const { privateKey, publicKey } = generateKeyPairSync("ed25519");
  const privatePem = privateKey.export({ type: "pkcs8", format: "pem" }).toString();
  const publicPem = publicKey.export({ type: "spki", format: "pem" }).toString();

  writeFileSync(privatePath, privatePem, { mode: 0o400 });
  chmodSync(privatePath, 0o400);
  writeFileSync(publicPath, publicPem, { mode: 0o444 });

  process.stdout.write(`Private key written to ${privatePath} (mode 0400). Keep it off this machine.\n\n`);
  process.stdout.write("Print this card and store it where the household keeps important paper.\n");
  process.stdout.write("The portal's custody page asks for the block between the markers.\n\n");
  process.stdout.write(`${publicPem}\n`);
  process.stdout.write(`Public key also written to ${publicPath}.\n`);
  return 0;
}

/**
 * @param {string} command
 * @param {Record<string, string>} options
 * @returns {Promise<number>}
 */
async function signFile(command, options) {
  const keyPath = options.key;
  const filePath = options.file;
  if (!keyPath || !filePath) {
    process.stderr.write(`${USAGE}\n`);
    return 2;
  }

  const key = createPrivateKey(readFileSync(keyPath));
  // The exact bytes: `readFileSync` without an encoding is a Buffer, and the signature is
  // over those bytes and nothing else.
  const message = readFileSync(filePath);
  const signature = sign(null, message, key);

  process.stdout.write(`${toBase64Url(signature)}\n`);
  const digest = createHash("sha256").update(message).digest("hex");
  process.stderr.write(
    `Signed ${message.length} bytes from ${filePath}.\n`
    + `Its sha256 is ${digest} — compare that with the value the portal shows before you paste.\n`,
  );
  if (options.op) await printSas(options.op, message, process.stderr);
  return 0;
}

/**
 * @param {string} command
 * @param {Record<string, string>} options
 * @returns {number}
 */
function verifyFile(command, options) {
  const keyPath = options.key;
  const filePath = options.file;
  const signature = options.signature;
  if (!keyPath || !filePath || !signature) {
    process.stderr.write(`${USAGE}\n`);
    return 2;
  }

  const key = createPublicKey(readFileSync(keyPath));
  const message = readFileSync(filePath);
  const ok = verify(null, message, key, fromBase64Url(signature));
  process.stdout.write(ok ? "signature valid\n" : "signature INVALID\n");
  return ok ? 0 : 1;
}

/**
 * Print the six Operation SAS words for these exact bytes, on stderr so a script that
 * captures the signature on stdout sees only the signature.
 *
 * @param {string} operation
 * @param {Buffer} message the canonical bytes, exactly as read from the file
 * @param {{write: (text: string) => unknown}} stream
 * @returns {Promise<boolean>}
 */
async function printSas(operation, message, stream) {
  const derived = await sasForCanonical({ operation, canonical: message.toString("utf8") });
  if (!derived.ok) {
    stream.write(`Could not derive the Operation SAS (${derived.error}).\n`);
    return false;
  }
  stream.write(`Operation SAS for ${operation}:\n`);
  for (const word of derived.words) stream.write(`  ${word.label}\n`);
  return true;
}

/**
 * `sas --op <operation> --file <canonical>`: the six words for a canonical a parent
 * already has on paper or in the offline verifier.
 *
 * @param {string} command
 * @param {Record<string, string>} options
 * @returns {Promise<number>}
 */
async function sasCommand(command, options) {
  if (!options.op || !options.file) {
    process.stderr.write(`${USAGE}\n`);
    return 2;
  }
  const message = readFileSync(options.file);
  const ok = await printSas(options.op, message, process.stdout);
  return ok ? 0 : 1;
}

const { command, options } = parseArgs(process.argv.slice(2));
if (command === "keygen") process.exit(keygen(command, options));
else if (command === "sign") process.exit(await signFile(command, options));
else if (command === "verify") process.exit(verifyFile(command, options));
else if (command === "sas") process.exit(await sasCommand(command, options));
else {
  process.stderr.write(`${USAGE}\n`);
  process.exit(2);
}
