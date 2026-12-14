// @ts-check
// The Operation SAS: six words two people compare across two devices before a
// destructive action is co-signed (W12-02G, R9-PT-06).
//
// Why this exists
// ---------------
// A WebAuthn prompt does not display the challenge. A parent asked to co-sign an
// unenrollment or a household deletion sees only "use your passkey" — so a compromised
// portal could show her the real policy on screen and have her sign a different canonical
// underneath. The defence is a value derived from the exact bytes being signed that is
// read aloud / compared on the *other* device (the child's phone, the second parent's
// browser, an offline machine). If the portal lied about the bytes, the words disagree.
//
// Why six words, and why a slow KDF
// ---------------------------------
// Three words from a small list is ~24 bits, which is grindable offline in minutes:
// an attacker searching for a canonical whose words match the pair the parent was told
// to expect could find one. Six words from a 256-word list is exactly 48 bits, and the
// mapping from the 48-bit challenge digest to those words is PBKDF2-HMAC-SHA256 with
// 200,000 iterations, so each guess costs a slow derivation rather than a hash.
//
// What it is keyed on
// -------------------
// The domain-separated challenge of Packet 16/R9-CR-07:
//
//   text    = "PD_COSIGN_V1|" + operation + "|" + canonical_sha256
//   digest  = sha256(text)                      (the challenge digest)
//   sas     = PBKDF2-SHA256(digest_hex, salt="PD_COSIGN_SAS_V1", 200_000 iters, 6 bytes)
//
// Each byte selects one word from the 256-word list and is printed as its zero-padded
// number and the word ("14 · amber"). The number makes the list readable over a phone or
// to a person with dyslexia; the word disambiguates the number; neither is locale-
// dependent (no digits shaped differently, no punctuation that means something elsewhere).
//
// This file is the one implementation. The portal imports it directly, the offline card
// tool `tools/signing/cosign-offline.mjs` imports it, and `tools/verify-standalone/verify.html`
// carries a WebCrypto copy held to these same vectors (`tools/signing/operation-sas-vectors.json`).
// It uses only `globalThis.crypto.subtle` and TypedArrays, so it runs in Deno, Node and a browser.

export const COSIGN_DOMAIN_PREFIX = "PD_COSIGN_V1|";
export const SAS_SALT = "PD_COSIGN_SAS_V1";
export const SAS_ITERATIONS = 200000;
export const SAS_WORD_COUNT = 6;
export const SAS_BITS = SAS_WORD_COUNT * 8;

/** 256 short, concrete, unambiguous English words. Index = byte value (0..255). */
export const SAS_WORDS = Object.freeze([
  "apple", "apron", "arrow", "atlas", "autumn", "basket", "beacon", "bench", "cedar", "berry", "birch", "bishop", "bottle", "branch", "amber", "bread",
  "brick", "bridge", "brook", "bucket", "butter", "cabin", "camel", "candle", "canyon", "carbon", "carpet", "castle", "cattle", "cellar", "chalk", "cherry",
  "church", "cinder", "circle", "cliff", "cloth", "clover", "cobalt", "coffee", "comet", "copper", "coral", "cotton", "crane", "crater", "crown", "crystal",
  "daisy", "delta", "desert", "diamond", "dinner", "doctor", "dolphin", "donkey", "dragon", "drawer", "drum", "dune", "eagle", "early", "earth", "ember",
  "engine", "evening", "fabric", "family", "farmer", "feather", "fence", "fern", "field", "figure", "finger", "fire", "fjord", "flame", "flint", "forest",
  "forge", "fossil", "fountain", "fox", "frog", "garden", "garlic", "geyser", "giant", "ginger", "glacier", "glass", "falcon", "globe", "glove", "grain",
  "grape", "gravel", "grove", "guitar", "hammer", "harbor", "harvest", "hawk", "hazel", "heart", "heather", "helmet", "heron", "hill", "hollow", "honey",
  "horn", "horse", "hotel", "humble", "hunter", "island", "ivory", "jacket", "jasmine", "jelly", "jewel", "journal", "jungle", "kettle", "kidney", "kitchen",
  "kite", "kitten", "koala", "ladder", "lagoon", "lake", "lantern", "latch", "laurel", "lavender", "leaf", "lemon", "lentil", "letter", "lever", "lilac",
  "lily", "linen", "lion", "lizard", "lobster", "locker", "locket", "lotus", "lumber", "lunar", "magnet", "mango", "maple", "marble", "market", "meadow",
  "melon", "mentor", "metal", "meteor", "mill", "miner", "mirror", "mitten", "model", "monarch", "monkey", "mortar", "mosaic", "moss", "motor", "mountain",
  "mouse", "muffin", "mug", "museum", "mustard", "nail", "narwhal", "nest", "nickel", "noodle", "north", "nutmeg", "oak", "oasis", "ocean", "olive",
  "onion", "opal", "orange", "orbit", "orchard", "otter", "owl", "oyster", "paddle", "palace", "palm", "panda", "panel", "paper", "parcel", "parrot",
  "pastel", "peach", "pearl", "pebble", "pelican", "pencil", "pepper", "perch", "petal", "pigeon", "pillow", "pine", "planet", "plum", "pocket", "polar",
  "pond", "poplar", "poppy", "porch", "potter", "prairie", "prism", "pumpkin", "puzzle", "quartz", "quill", "rabbit", "radar", "raft", "ranger", "raven",
  "ribbon", "ridge", "river", "robin", "rocket", "root", "rose", "ruby", "saddle", "salmon", "sandal", "sapphire", "satin", "scarf", "scissors", "seal",
]);

const SHA256_HEX = /^[0-9a-f]{64}$/;
const OPERATION = /^[A-Za-z][A-Za-z0-9_]{0,63}$/;

/** @param {Uint8Array|ArrayBuffer} bytes @returns {string} */
function toHex(bytes) {
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let out = "";
  for (let index = 0; index < view.length; index += 1) out += view[index].toString(16).padStart(2, "0");
  return out;
}

/** @param {string} text @returns {Promise<string>} */
export async function sha256Hex(text) {
  const digest = await globalThis.crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return toHex(digest);
}

/**
 * `PD_COSIGN_V1|<operation>|<canonical_sha256>` — the one spelling of the co-sign
 * domain. Refuses an operation outside the vocabulary and a digest that is not a
 * lower-case SHA-256, because a challenge that silently accepted rubbish would be a
 * challenge that could collide with another action.
 *
 * @param {{operation: string, canonicalSha256: string}} input
 * @returns {{ok: true, text: string} | {ok: false, error: string}}
 */
export function cosignChallengeText({ operation, canonicalSha256 }) {
  const op = String(operation ?? "");
  const sha = String(canonicalSha256 ?? "");
  if (!OPERATION.test(op)) return { ok: false, error: "invalid_operation" };
  if (!SHA256_HEX.test(sha)) return { ok: false, error: "invalid_canonical_sha256" };
  return { ok: true, text: `${COSIGN_DOMAIN_PREFIX}${op}|${sha}` };
}

/**
 * The challenge digest: `sha256("PD_COSIGN_V1|" || operation || "|" || canonical_sha256)`.
 *
 * @param {{operation: string, canonicalSha256: string}} input
 * @returns {Promise<{ok: true, text: string, digestHex: string} | {ok: false, error: string}>}
 */
export async function operationChallenge({ operation, canonicalSha256 }) {
  const text = cosignChallengeText({ operation, canonicalSha256 });
  if (!text.ok) return text;
  const digestHex = await sha256Hex(text.text);
  return { ok: true, text: text.text, digestHex };
}

/**
 * Six `{ index, number, word, label }` entries derived slowly from a challenge digest.
 *
 * @param {{challengeHex: string, iterations?: number}} input
 * @returns {Promise<{ok: true, words: Array<{index: number, number: string, word: string, label: string}>} | {ok: false, error: string}>}
 */
export async function sasFromChallenge({ challengeHex, iterations = SAS_ITERATIONS }) {
  const hex = String(challengeHex ?? "").toLowerCase();
  if (!SHA256_HEX.test(hex)) return { ok: false, error: "invalid_challenge_digest" };
  if (!Number.isInteger(iterations) || iterations < SAS_ITERATIONS) {
    return { ok: false, error: "iterations_below_floor" };
  }
  const base = await globalThis.crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(hex),
    "PBKDF2",
    false,
    ["deriveBits"],
  );
  const bits = await globalThis.crypto.subtle.deriveBits(
    { name: "PBKDF2", salt: new TextEncoder().encode(SAS_SALT), iterations, hash: "SHA-256" },
    base,
    SAS_BITS,
  );
  const bytes = new Uint8Array(bits);
  const words = Array.from(bytes, (byte) => {
    const word = SAS_WORDS[byte];
    const number = String(byte).padStart(2, "0");
    return { index: byte, number, word, label: `${number} · ${word}` };
  });
  return { ok: true, words };
}

/**
 * The whole chain from a canonical body: sha256(canonical) → domain challenge digest →
 * six words. This is the function a co-sign page and the offline tool call.
 *
 * @param {{operation: string, canonical: string, iterations?: number}} input
 * @returns {Promise<{ok: true, challengeText: string, challengeHex: string, canonicalSha256: string,
 *            words: Array<{index: number, number: string, word: string, label: string}>}
 *          | {ok: false, error: string}>}
 */
export async function sasForCanonical({ operation, canonical, iterations = SAS_ITERATIONS }) {
  if (typeof canonical !== "string" || canonical.length === 0) {
    return { ok: false, error: "canonical_missing" };
  }
  const canonicalSha256 = await sha256Hex(canonical);
  const challenge = await operationChallenge({ operation, canonicalSha256 });
  if (!challenge.ok) return challenge;
  const sas = await sasFromChallenge({ challengeHex: challenge.digestHex, iterations });
  if (!sas.ok) return sas;
  return {
    ok: true,
    challengeText: challenge.text,
    challengeHex: challenge.digestHex,
    canonicalSha256,
    words: sas.words,
  };
}

/** @param {{label: string}} word */
export function sasLabel(word) {
  return String(word?.label ?? "");
}
