// @ts-check
// Public user guides and documentation routes (no authentication required).
// Authenticated Zero-Touch QR provisioning handlers live in `./docs-provisioning.js`
// and are re-exported below for caller compatibility.

import { t } from "../i18n/index.js";
import { fetchFdroidChangelogs, fetchGithubChangelogs } from "../lib/changelogs.js";
import { DEFAULT_FDROID_REPO_URL } from "../lib/fdroid-repo.js";
import {
  docsChangelogsPage,
  docsGettingStartedPage,
  docsIndexPage,
  docsPrivacyPage,
  layout,
} from "../views.js";
import { html } from "./page-frame.js";
import { loadSession } from "./session-cookie.js";

export {
  applyFdroidImportToForm,
  getDocsProvisioning,
  postDocsProvisioning,
} from "./docs-provisioning.js";

/** @param {any} c */
async function optionalSession(c) {
  try {
    return await loadSession(c);
  } catch {
    return null;
  }
}

/** @param {any} c */
export async function getDocsIndex(c) {
  const session = await optionalSession(c);
  return html(
    c,
    layout({
      title: t("docs.hubTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsIndexPage({ signedIn: Boolean(session) }),
    }),
  );
}

/** @param {any} c */
export async function getDocsGettingStarted(c) {
  const session = await optionalSession(c);
  return html(
    c,
    layout({
      title: t("docs.gsTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsGettingStartedPage({ signedIn: Boolean(session) }),
    }),
  );
}

/** @param {any} c */
export async function getDocsPrivacy(c) {
  const session = await optionalSession(c);
  return html(
    c,
    layout({
      title: t("docs.privTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsPrivacyPage({ signedIn: Boolean(session) }),
    }),
  );
}

/** @param {any} c */
export async function getDocsChangelogs(c) {
  const session = await optionalSession(c);
  const requestedRepo = String(c.req.query("repo") || DEFAULT_FDROID_REPO_URL);
  const [gh, fdroid] = await Promise.all([
    fetchGithubChangelogs(),
    fetchFdroidChangelogs({ repoUrl: requestedRepo }),
  ]);
  return html(
    c,
    layout({
      title: t("docs.clTitle"),
      email: session?.email ?? "",
      current: "docs",
      body: docsChangelogsPage({
        githubEntries: gh.entries,
        githubError: gh.error,
        fdroidRepoUrl: fdroid.repoUrl,
        fdroidEntries: fdroid.entries,
        fdroidError: fdroid.ok ? "" : fdroid.error,
      }),
    }),
  );
}
