// @ts-check
import { existsSync, readdirSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import puppeteer from "puppeteer-core";

// Where the browser comes from.
//
// The accessibility layers need a real engine — axe measures contrast against painted
// pixels and Pa11y drives a page through Puppeteer — so the gate has to say which binary
// it used and refuse to run if there is none, rather than skipping quietly and reporting
// a green build that audited nothing.
//
// Deliberately absent from the candidates: `/usr/bin/chromium-browser` and
// `/snap/bin/chromium` on Ubuntu, which are snap wrappers. A snap can only write inside
// `~/snap/chromium`, and Puppeteer hands the browser a profile directory under the
// system temp dir, so it fails to launch with a permission error that reads like a broken
// test. A distro Chrome, the CI image's `google-chrome`, or a Playwright-downloaded
// Chrome for Testing all work.

const HOW_TO_FIX =
  "No Chrome or Chromium was found for the accessibility gate. Install Google Chrome " +
  "(the CI image ships it as /usr/bin/google-chrome) or point PD_CHROME at a Chrome or " +
  "Chromium binary. A snap wrapper will not work: its confinement cannot write the " +
  "profile directory Puppeteer passes it.";

/** @param {string} path */
const executable = (path) => existsSync(path);

/**
 * Playwright keeps its browsers under `~/.cache/ms-playwright/chromium-<build>/`. The
 * directory name embeds a build number, and on non-x86 hosts the binary sits in
 * `chrome-linux-arm64/` rather than `chrome-linux/`, so both are searched rather than
 * guessed. Newest build first: this is a fallback for developer machines, not a pin.
 *
 * @returns {string|null}
 */
function playwrightChrome() {
  const root = join(homedir(), ".cache", "ms-playwright");
  if (!existsSync(root)) return null;
  const builds = readdirSync(root)
    .filter((name) => /^chromium-\d+$/.test(name))
    .sort((a, b) => Number(b.split("-")[1]) - Number(a.split("-")[1]));
  for (const build of builds) {
    const buildDir = join(root, build);
    for (const platform of readdirSync(buildDir)) {
      if (!platform.startsWith("chrome-linux")) continue;
      const candidate = join(buildDir, platform, "chrome");
      if (executable(candidate)) return candidate;
    }
  }
  return null;
}

/**
 * Puppeteer downloads Chrome for Testing under `~/.cache/puppeteer/chrome/`.
 * This is a valid local browser, unlike the Ubuntu snap wrappers, and is
 * searched after the explicit system/Playwright candidates.
 *
 * @returns {string|null}
 */
function puppeteerChrome() {
  const root = join(homedir(), ".cache", "puppeteer", "chrome");
  if (!existsSync(root)) return null;
  const versions = readdirSync(root).sort().reverse();
  for (const version of versions) {
    const versionDir = join(root, version);
    for (const platform of readdirSync(versionDir)) {
      if (!platform.startsWith("linux") && !platform.startsWith("chrome-linux")) continue;
      const platformDir = join(versionDir, platform);
      const direct = join(platformDir, "chrome");
      if (executable(direct)) return direct;
      for (const nested of readdirSync(platformDir)) {
        if (!nested.startsWith("chrome-linux")) continue;
        const candidate = join(platformDir, nested, "chrome");
        if (executable(candidate)) return candidate;
      }
    }
  }
  return null;
}

/**
 * The browser this run will drive.
 *
 * `PD_CHROME`/`CHROME_PATH` win, and an override that names a path that is not there is a
 * failure rather than a fallback: someone who set it meant that browser, and silently
 * using another one is how a gate passes on the machine that has a browser and fails in
 * CI.
 *
 * @returns {string} an absolute path to a Chrome or Chromium binary
 * @throws {Error} when there is no browser, or the named one is not there
 */
export function findChrome() {
  const named = process.env.PD_CHROME || process.env.CHROME_PATH || "";
  if (named) {
    if (!executable(named)) throw new Error(`PD_CHROME/CHROME_PATH points at ${named}, which is not a file.`);
    return named;
  }
  const candidates = [
    "/usr/bin/google-chrome-stable",
    "/usr/bin/google-chrome",
    "/usr/bin/chromium",
    "/usr/bin/chromium-freeworld",
    "/opt/chromium/chrome",
  ];
  for (const candidate of candidates) {
    if (executable(candidate)) return candidate;
  }
  const playwright = playwrightChrome();
  if (playwright) return playwright;
  const puppeteer = puppeteerChrome();
  if (puppeteer) return puppeteer;
  throw new Error(HOW_TO_FIX);
}

/**
 * One browser for a whole test file.
 *
 * `--no-sandbox` is what lets this run inside a container or as a user without the
 * setuid sandbox; the pages audited here are this repository's own fixtures, served on
 * loopback, so there is nothing untrusted in the renderer to contain.
 */
export async function launchBrowser() {
  return puppeteer.launch({
    executablePath: findChrome(),
    headless: true,
    args: ["--no-sandbox", "--disable-dev-shm-usage", "--disable-gpu", "--hide-scrollbars"],
  });
}
