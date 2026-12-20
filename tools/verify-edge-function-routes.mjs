#!/usr/bin/env node
// Verify the Edge Function routing table has no segment-prefix collisions.

import { readdirSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const tablePath = fileURLToPath(new URL("../supabase/functions/routes.json", import.meta.url));

function normalisePrefix(value) {
  if (typeof value !== "string" || !value.startsWith("/")) {
    throw new Error(`route prefix must be an absolute path: ${String(value)}`);
  }
  const prefix = value.replace(/\/+$/, "");
  if (!prefix || prefix.includes("//") || /[?#]/.test(prefix)) {
    throw new Error(`invalid route prefix: ${value}`);
  }
  return prefix;
}

function overlaps(left, right) {
  // Route prefixes are string prefixes, not merely path-segment prefixes. This
  // deliberately rejects /notify alongside /notify-push as a shadowing pair.
  return left === right || left.startsWith(right) || right.startsWith(left);
}

export function verifyRoutes(table) {
  if (!table || table.version !== 1 || !Array.isArray(table.routes) || table.routes.length === 0) {
    throw new Error("routes.json must be version 1 and contain at least one route");
  }
  const base = normalisePrefix(table.gateway_base_path);
  const seenFunctions = new Set();
  const entries = [];
  for (const route of table.routes) {
    if (!route || typeof route.function !== "string" || seenFunctions.has(route.function)) {
      throw new Error(`duplicate or invalid function name: ${route?.function ?? "<missing>"}`);
    }
    seenFunctions.add(route.function);
    const prefix = normalisePrefix(route.prefix);
    if (!prefix.startsWith(`${base}/`)) {
      throw new Error(`route is outside gateway base path: ${route.function}=${prefix}`);
    }
    entries.push({ function: route.function, prefix });
    for (const alias of route.aliases ?? []) {
      throw new Error(`route aliases are not permitted without an explicit migration plan: ${alias}`);
    }
  }
  for (let i = 0; i < entries.length; i += 1) {
    for (let j = i + 1; j < entries.length; j += 1) {
      if (overlaps(entries[i].prefix, entries[j].prefix)) {
        throw new Error(
          `overlapping prefixes: ${entries[i].function}=${entries[i].prefix} and ` +
            `${entries[j].function}=${entries[j].prefix}`,
        );
      }
    }
  }
  return entries;
}

function loadTable() {
  const table = JSON.parse(readFileSync(tablePath, "utf8"));
  const functionsRoot = fileURLToPath(new URL("../supabase/functions/", import.meta.url));
  const discovered = readdirSync(functionsRoot, { withFileTypes: true })
    .filter((entry) => entry.isDirectory() && entry.name !== "_shared" && entry.name !== "vendor")
    .filter((entry) => readdirSync(`${functionsRoot}/${entry.name}`).includes("index.ts"))
    .map((entry) => entry.name)
    .sort();
  const registered = (table.routes ?? []).map((route) => route.function).sort();
  if (JSON.stringify(discovered) !== JSON.stringify(registered)) {
    throw new Error(`route registry does not enumerate Edge Functions: discovered=${discovered.join(",")} registered=${registered.join(",")}`);
  }
  return table;
}

function selfTest() {
  verifyRoutes({ version: 1, gateway_base_path: "/api", routes: [
    { function: "a", prefix: "/api/a", aliases: [] },
    { function: "b", prefix: "/api/b", aliases: [] },
  ] });
  try {
    verifyRoutes({ version: 1, gateway_base_path: "/api", routes: [
      { function: "a", prefix: "/api/notify", aliases: [] },
      { function: "b", prefix: "/api/notify-push", aliases: [] },
    ] });
    throw new Error("expected overlap to be rejected");
  } catch (error) {
    if (!String(error.message).includes("overlapping prefixes")) throw error;
  }
  console.log("PASS: route-prefix overlap negative control");
}

if (process.argv.includes("--self-test")) selfTest();
const entries = verifyRoutes(loadTable());
console.log(`PASS: ${entries.length} Edge Function route prefixes are pairwise non-overlapping`);
for (const entry of entries) console.log(`  ${entry.function}: ${entry.prefix}`);
