#!/usr/bin/env node
// A stand-in for the phone, for tests and for a hands-on look at a bundle.
//
// The sneakernet format has two implementations — `portal/src/lib/sneakernet.js` and
// `android/.../SneakernetFormat.kt` — and only one of them can run on this machine. This
// script drives the portal's half so the end-to-end test can do what a phone does: write an
// events bundle, and open the policy bundle the portal handed out.
//
//   node tools/sneakernet-bundle.mjs events --family F --device D --passphrase P > out.pdsn
//   node tools/sneakernet-bundle.mjs open --passphrase P < in.pdsn
//
// `events` writes a bundle carrying one SCREEN_ON event; `--device` and `--family` are
// settable so the negative case (a bundle for another phone) can be proved as well.

import { readFileSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { openBundle, sealBundle } from "../portal/src/lib/sneakernet.js";

function flag(argv, name, fallback = "") {
  const at = argv.indexOf(`--${name}`);
  return at === -1 ? fallback : (argv[at + 1] ?? fallback);
}

function repeatPlaceholder() {
  return "s".repeat(64);
}

const [mode, ...rest] = process.argv.slice(2);
const passphrase = flag(rest, "passphrase");

if (!mode || !passphrase) {
  console.error("usage: sneakernet-bundle.mjs <events|open> --passphrase <phrase> [--family f] [--device d]");
  process.exit(2);
}

if (mode === "open") {
  const container = readFileSync(0);
  const body = JSON.parse((await openBundle({ container, passphrase })).toString("utf8"));
  console.log(JSON.stringify(body, null, 2));
} else if (mode === "events") {
  const body = {
    format: "phone-diary-sneakernet",
    version: 1,
    kind: "events",
    created_at: new Date().toISOString(),
    family_id: flag(rest, "family"),
    device_id: flag(rest, "device"),
    // The import RPC requires the K_device proof the phone carried the queue with
    // (KB-S0-1B1). This stand-in holds no device key, so it writes a shaped placeholder:
    // PostgreSQL cannot verify Ed25519 anyway, and the real signature is the phone's.
    signature: flag(rest, "signature", repeatPlaceholder()),
    events: [
      {
        event_id: flag(rest, "event-id", randomUUID()),
        event_type: flag(rest, "event-type", "SCREEN_ON"),
        schema_version: 1,
        observed_at: new Date().toISOString(),
        source: "sneakernet",
        payload: { package_name: "com.example.sneakernet" },
      },
    ],
  };
  process.stdout.write(await sealBundle({ plaintext: JSON.stringify(body), passphrase }));
} else {
  console.error(`unknown mode: ${mode}`);
  process.exit(2);
}
