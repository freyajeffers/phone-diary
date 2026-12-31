// @ts-check
import { spawn } from "node:child_process";

const base = String(process.env.A11Y_BASE_URL ?? "").replace(/\/+$/, "");
const appBase = String(process.env.A11Y_APP_BASE_URL ?? "").replace(/\/+$/, "");
if (!base || !appBase) {
  throw new Error("A11Y_BASE_URL and A11Y_APP_BASE_URL are required for the Compose accessibility runner");
}

const health = await fetch(`${base}/health`).catch(() => null);
if (!health || !health.ok) {
  throw new Error(`Portal a11y fixture service is not healthy at ${base}/health`);
}
const appHealth = await fetch(`${appBase}/sign-in`).catch(() => null);
if (!appHealth || !appHealth.ok) {
  throw new Error(`Portal app service is not healthy at ${appBase}/sign-in`);
}
console.log(`Compose a11y fixture target is healthy: ${base}`);
console.log(`Compose Portal app target is healthy: ${appBase}/sign-in`);

/** @param {string} label @param {string[]} args */
function run(label, args) {
  return new Promise((resolve) => {
    const child = spawn(process.execPath, args, {
      env: { ...process.env, A11Y_BASE_URL: base },
      stdio: "inherit",
    });
    child.once("error", (error) => {
      console.error(`${label} could not start`, error);
      resolve(1);
    });
    child.once("close", (code) => {
      const status = code === 0 ? 0 : 1;
      console.log(`${label}: ${status === 0 ? "PASS" : "FAIL"}`);
      resolve(status);
    });
  });
}

const axeStatus = await run("Compose axe", ["--test", "test/a11y/axe.test.mjs"]);
if (axeStatus !== 0) process.exitCode = axeStatus;

const pa11yStatus = await run("Compose Pa11y", ["test/a11y/run-pa11y.mjs"]);
if (pa11yStatus !== 0) process.exitCode = pa11yStatus;

if (!process.exitCode) console.log("COMPOSE A11Y: PASS (axe + Pa11y)");
