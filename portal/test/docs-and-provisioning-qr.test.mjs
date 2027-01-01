// @ts-check
import assert from "node:assert/strict";
import test from "node:test";
import {
  DEFAULT_FDROID_REPO_URL,
  fetchLatestFdroidApk,
  hexToBase64Url,
  parseFdroidIndexV1,
  parseFdroidIndexV2,
  validateFdroidRepoUrl,
} from "../src/lib/fdroid-repo.js";
import {
  ADMIN_COMPONENT,
  EXHAUSTIVE_PROVISIONING_KEYS,
  buildExhaustiveZeroTouchPayload,
  provisioningQrSvg,
} from "../src/lib/provision-qr.js";
import {
  MAX_CACHE_ENTRIES,
  changelogCacheSize,
  clearChangelogCache,
  fetchFdroidChangelogs,
  fetchGithubChangelogs,
  parseFdroidChangelogsV2,
  parseLocalChangelogMarkdown,
} from "../src/lib/changelogs.js";
import {
  docsChangelogsPage,
  docsGettingStartedPage,
  docsIndexPage,
  docsPrivacyPage,
  docsProvisioningPage,
  layout,
  signInPage,
} from "../src/views.js";
import { applyFdroidImportToForm } from "../src/routes/docs.js";

const SAMPLE_SHA256 = "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723";

test("hexToBase64Url encodes 64-char hex SHA-256 to unpadded base64url", () => {
  const b64u = hexToBase64Url(SAMPLE_SHA256);
  assert.equal(b64u.length, 43);
  assert.doesNotMatch(b64u, /[+/=]/);
  assert.equal(hexToBase64Url("not-hex"), "");
});

test("validateFdroidRepoUrl accepts default HTTPS repo and rejects SSRF/HTTP targets", () => {
  assert.equal(validateFdroidRepoUrl(DEFAULT_FDROID_REPO_URL), "https://fdroid.freyajeffers.rocks/repo");
  assert.equal(validateFdroidRepoUrl("https://fdroid.freyajeffers.rocks/repo/"), "https://fdroid.freyajeffers.rocks/repo");
  assert.equal(validateFdroidRepoUrl("http://fdroid.freyajeffers.rocks/repo"), null);
  assert.equal(validateFdroidRepoUrl("https://127.0.0.1/repo"), null);
  assert.equal(validateFdroidRepoUrl("https://localhost/repo"), null);
  assert.equal(validateFdroidRepoUrl("https://[::1]/repo"), null);
  assert.equal(validateFdroidRepoUrl("https://127.0.0.1/repo", { allowLoopback: true }), "https://127.0.0.1/repo");
  assert.equal(validateFdroidRepoUrl("https://192.168.1.5/repo"), null);
  assert.equal(validateFdroidRepoUrl("https://10.0.0.1/repo"), null);
  assert.equal(validateFdroidRepoUrl("https://169.254.169.254/latest/meta-data"), null);
  assert.equal(validateFdroidRepoUrl("https://user:pass@fdroid.example.com/repo"), null);
});

test("parseFdroidIndexV2 and parseFdroidIndexV1 pick the highest versionCode", () => {
  const v2 = {
    packages: {
      "com.jeffers.phonediary": {
        versions: {
          old: {
            file: { name: "/com.jeffers.phonediary_100.apk", sha256: "a".repeat(64), size: 1000 },
            manifest: { versionCode: 100, versionName: "0.63.0", signer: { sha256: [SAMPLE_SHA256] } },
          },
          latest: {
            file: { name: "/com.jeffers.phonediary_200.apk", sha256: "b".repeat(64), size: 2000 },
            manifest: { versionCode: 200, versionName: "0.64.0", signer: { sha256: [SAMPLE_SHA256] } },
          },
        },
      },
    },
  };
  const apkV2 = parseFdroidIndexV2(v2, DEFAULT_FDROID_REPO_URL);
  assert.ok(apkV2);
  assert.equal(apkV2.versionCode, 200);
  assert.equal(apkV2.versionName, "0.64.0");
  assert.equal(apkV2.downloadUrl, "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_200.apk");
  assert.equal(apkV2.signerChecksum, hexToBase64Url(SAMPLE_SHA256));
  assert.equal(apkV2.packageChecksum, hexToBase64Url("b".repeat(64)));

  const v1 = {
    packages: {
      "com.jeffers.phonediary": [
        { versionCode: 50, versionName: "0.50.0", apkName: "old.apk", hash: "c".repeat(64), signer: SAMPLE_SHA256 },
        { versionCode: 99, versionName: "0.99.0", apkName: "new.apk", hash: "d".repeat(64), signer: SAMPLE_SHA256 },
      ],
    },
  };
  const apkV1 = parseFdroidIndexV1(v1, DEFAULT_FDROID_REPO_URL);
  assert.ok(apkV1);
  assert.equal(apkV1.versionCode, 99);
  assert.equal(apkV1.downloadUrl, "https://fdroid.freyajeffers.rocks/repo/new.apk");
});

test("fetchLatestFdroidApk falls back from index-v2.json to index-v1.json", async () => {
  const calls = [];
  const mockFetch = async (url) => {
    calls.push(url);
    if (String(url).endsWith("index-v2.json")) {
      return { ok: false, status: 404, text: async () => "" };
    }
    return {
      ok: true,
      status: 200,
      text: async () =>
        JSON.stringify({
          packages: {
            "com.jeffers.phonediary": [
              { versionCode: 42, versionName: "0.64.0", apkName: "pd_42.apk", hash: "e".repeat(64), signer: SAMPLE_SHA256 },
            ],
          },
        }),
    };
  };
  const res = await fetchLatestFdroidApk({ fetchImpl: /** @type {any} */ (mockFetch) });
  assert.equal(res.ok, true);
  if (res.ok) {
    assert.equal(res.apk.versionCode, 42);
    assert.equal(res.apk.indexFormat, "v1");
  }
  assert.equal(calls.length, 2);
});

test("buildExhaustiveZeroTouchPayload supports all Android EXTRA_PROVISIONING_* fields and Phone Diary extras", () => {
  const sig = hexToBase64Url(SAMPLE_SHA256);
  const pkg = hexToBase64Url("1".repeat(64));
  const res = buildExhaustiveZeroTouchPayload({
    componentName: ADMIN_COMPONENT,
    downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_200.apk",
    signatureChecksum: sig,
    packageChecksum: pkg,
    minVersionCode: "200",
    leaveAllSystemAppsEnabled: true,
    skipEncryption: true,
    skipEducationScreens: true,
    keepScreenOn: true,
    useMobileData: true,
    locale: "en_US",
    timeZone: "America/Los_Angeles",
    wifiSsid: "HomeWifi",
    wifiSecurityType: "WPA",
    wifiPassword: "secret-password",
    wifiHidden: true,
    portalUrl: "https://portal.freyajeffers.rocks",
    supabaseUrl: "https://supabase.freyajeffers.rocks",
    token: "A".repeat(43),
    nickname: "Pixel 7a",
    customExtrasJson: '{"custom_flag": true}',
  });
  assert.equal(res.ok, true);
  if (res.ok) {
    const obj = res.object;
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.component], ADMIN_COMPONENT);
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.minVersionCode], 200);
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.leaveAllSystemAppsEnabled], true);
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.skipEncryption], true);
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.wifiSsid], "HomeWifi");
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.wifiSecurityType], "WPA");
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.locale], "en_US");
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.timeZone], "America/Los_Angeles");
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.adminExtras].nickname, "Pixel 7a");
    assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.adminExtras].custom_flag, true);
    assert.ok(res.byteLength > 0);
    const compact = buildExhaustiveZeroTouchPayload({
      componentName: ADMIN_COMPONENT,
      downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_200.apk",
      signatureChecksum: sig,
      leaveAllSystemAppsEnabled: true,
      wifiSsid: "HomeWifi",
      wifiSecurityType: "WPA",
      wifiPassword: "secret-password",
      locale: "en_US",
      timeZone: "America/Los_Angeles",
      portalUrl: "https://portal.freyajeffers.rocks",
      supabaseUrl: "https://supabase.freyajeffers.rocks",
      token: "A".repeat(43),
      nickname: "Pixel 7a",
    });
    assert.equal(compact.ok, true);
    if (compact.ok) {
      const svg = provisioningQrSvg(compact.payload);
      assert.match(svg, /^<svg /);
    }
  }
});

test("signInPage showcases the project with GitHub, docs, and demo links", () => {
  const html = signInPage({ csrf: "tok", passkeysAvailable: true });
  assert.ok(html.includes('href="https://github.com/freyajeffers/phone-diary"'));
  assert.match(html, /href="\/docs"/);
  assert.match(html, /href="\/demo"/);
  assert.match(html, /class="signin-features"/);
});

test("docs pages render without auth and unlock exhaustive QR generator when signed in", () => {
  const guestHtml = docsProvisioningPage({ signedIn: false });
  assert.match(guestHtml, /adb shell dpm set-device-owner/);
  assert.match(guestHtml, /href="\/sign-in"/);
  assert.doesNotMatch(guestHtml, /name="fdroid_repo_url"/);

  const authedHtml = docsProvisioningPage({
    signedIn: true,
    csrf: "csrf123",
    families: [{ id: "fam-1", name: "Jeffers" }],
  });
  assert.match(authedHtml, /name="fdroid_repo_url"/);
  assert.ok(authedHtml.includes('value="https://fdroid.freyajeffers.rocks/repo"'));
  assert.match(authedHtml, /name="leave_all_system_apps_enabled"/);
  assert.match(authedHtml, /name="wifi_ssid"/);

  assert.match(docsIndexPage(), /href="\/docs\/provisioning"/);
  assert.match(docsGettingStartedPage(), /href="\/docs\/provisioning"/);
  assert.match(docsPrivacyPage(), /verify\.html/);

  const guestFrame = layout({ title: "Sign in", body: "<h1>Sign in</h1>" });
  assert.match(guestFrame, /href="\/docs"/);
});

test("parseFdroidChangelogsV2 and parseLocalChangelogMarkdown parse GitHub and F-Droid changelogs", async () => {
  clearChangelogCache();
  const fdroidIdx = {
    packages: {
      "com.jeffers.phonediary": {
        versions: {
          a: {
            added: 1735516800000,
            file: { name: "/pd_10.apk", sha256: "a".repeat(64) },
            manifest: { versionCode: 10, versionName: "0.63.0" },
            whatsNew: { "en-US": "Older notes" },
          },
          b: {
            added: 1735603200000,
            file: { name: "/pd_20.apk", sha256: "b".repeat(64) },
            manifest: { versionCode: 20, versionName: "0.64.0" },
            whatsNew: { "en-US": "Newer F-Droid notes" },
          },
        },
      },
    },
  };
  const fdroidEntries = parseFdroidChangelogsV2(fdroidIdx, DEFAULT_FDROID_REPO_URL);
  assert.equal(fdroidEntries.length, 2);
  assert.equal(fdroidEntries[0].versionCode, 20);
  assert.equal(fdroidEntries[0].whatsNew, "Newer F-Droid notes");

  const localEntries = parseLocalChangelogMarkdown("## [0.64.0] - 2026-12-30\n- Added changelogs\n## [0.63.0] - 2026-12-20\n- Earlier\n");
  assert.equal(localEntries.length, 2);
  assert.equal(localEntries[0].tag, "v0.64.0");
  assert.match(localEntries[0].body, /Added changelogs/);

  const ghRes = await fetchGithubChangelogs({
    fetchImpl: /** @type {any} */ (async () => ({
      ok: true,
      json: async () => [{ tag_name: "v0.64.0", name: "v0.64.0", published_at: "2026-12-30T00:00:00Z", html_url: "https://github.com/freyajeffers/phone-diary/releases/tag/v0.64.0", body: "GH release body" }],
    })),
  });
  assert.equal(ghRes.source, "github-api");
  assert.equal(ghRes.entries[0].body, "GH release body");

  const fdRes = await fetchFdroidChangelogs({
    fetchImpl: /** @type {any} */ (async () => ({ ok: true, json: async () => fdroidIdx })),
  });
  assert.equal(fdRes.ok, true);
  assert.equal(fdRes.entries.length, 2);

  const html = docsChangelogsPage({ githubEntries: ghRes.entries, fdroidEntries: fdRes.entries });
  assert.match(html, /GH release body/);
  assert.match(html, /Newer F-Droid notes/);
  assert.match(html, /href="https:\/\/github\.com\/freyajeffers\/phone-diary\/releases"/);
});

test("fetchLatestFdroidApk blocks private DNS resolutions, disallowed redirects, and oversized streams", async () => {
  let fetchCalled = false;
  const dnsBlocked = await fetchLatestFdroidApk({
    repoUrl: "https://internal.example.com/repo",
    fetchImpl: /** @type {any} */ (async () => {
      fetchCalled = true;
      return { ok: true, status: 200, text: async () => "{}" };
    }),
    lookupImpl: async () => [{ address: "10.0.0.5" }],
  });
  assert.equal(dnsBlocked.ok, false);
  assert.equal(fetchCalled, false);

  const redirectBlocked = await fetchLatestFdroidApk({
    repoUrl: "https://fdroid.freyajeffers.rocks/repo",
    fetchImpl: /** @type {any} */ (async () => ({
      ok: false,
      status: 302,
      headers: new Headers({ location: "https://169.254.169.254/latest/meta-data" }),
    })),
    lookupImpl: async () => [{ address: "93.184.216.34" }],
  });
  assert.equal(redirectBlocked.ok, false);

  let canceled = false;
  const bigStream = new ReadableStream({
    pull(controller) {
      controller.enqueue(new Uint8Array(64));
    },
    cancel() {
      canceled = true;
    },
  });
  const oversized = await fetchLatestFdroidApk({
    repoUrl: "https://fdroid.freyajeffers.rocks/repo",
    maxBytes: 100,
    fetchImpl: /** @type {any} */ (async () => ({
      ok: true,
      status: 200,
      headers: new Headers(),
      body: bigStream,
    })),
    lookupImpl: async () => [{ address: "93.184.216.34" }],
  });
  assert.equal(oversized.ok, false);
  assert.equal(canceled, true);
});

test("buildExhaustiveZeroTouchPayload requires portalUrl, supabaseUrl, and nickname whenever token is set", () => {
  const sig = hexToBase64Url(SAMPLE_SHA256);
  const missingPortal = buildExhaustiveZeroTouchPayload({
    componentName: ADMIN_COMPONENT,
    downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_200.apk",
    signatureChecksum: sig,
    supabaseUrl: "https://supabase.freyajeffers.rocks",
    token: "A".repeat(43),
    nickname: "Pixel 7a",
  });
  assert.equal(missingPortal.ok, false);

  const missingNick = buildExhaustiveZeroTouchPayload({
    componentName: ADMIN_COMPONENT,
    downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_200.apk",
    signatureChecksum: sig,
    portalUrl: "https://portal.freyajeffers.rocks",
    supabaseUrl: "https://supabase.freyajeffers.rocks",
    token: "A".repeat(43),
  });
  assert.equal(missingNick.ok, false);
});

test("docsProvisioningPage renders QR output inside pair-qr container for forced-colors safety", () => {
  const rendered = docsProvisioningPage({
    signedIn: true,
    csrf: "csrf123",
    families: [{ id: "fam-1", name: "Jeffers" }],
    qrSvg: "<svg></svg>",
    payloadJson: "{}",
    byteLength: 2,
  });
  assert.match(rendered, /class="pair-qr provision-qr"/);
});

test("fetchFdroidChangelogs bounds in-memory cache entries", async () => {
  clearChangelogCache();
  const sampleIdx = {
    packages: {
      "com.jeffers.phonediary": {
        versions: {
          a: {
            added: 1735603200000,
            file: { name: "/pd_1.apk", sha256: "a".repeat(64) },
            manifest: { versionCode: 1, versionName: "0.1.0" },
            whatsNew: { "en-US": "Init" },
          },
        },
      },
    },
  };
  for (let i = 0; i < MAX_CACHE_ENTRIES + 5; i++) {
    await fetchFdroidChangelogs({
      repoUrl: `https://fdroid.freyajeffers.rocks/repo-${i}`,
      fetchImpl: /** @type {any} */ (async () => ({ ok: true, status: 200, text: async () => JSON.stringify(sampleIdx) })),
    });
  }
  assert.ok(changelogCacheSize() <= MAX_CACHE_ENTRIES);
});

test("buildExhaustiveZeroTouchPayload preserves leading and trailing whitespace in Wi-Fi SSID", () => {
  const res = buildExhaustiveZeroTouchPayload({
    packageName: "com.jeffers.phonediary",
    componentName: "com.jeffers.phonediary/.admin.PhoneDiaryAdmin",
    downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_100.apk",
    signatureChecksum: "dGVzdC1jaGVja3N1bS0xMjM0NTY3ODkwMTIzNDU2Nzg5MDEyMzQ1",
    wifiSsid: " HomeWifi ",
    wifiSecurityType: "WPA",
    wifiPassword: " secret ",
  });
  assert.equal(res.ok, true);
  const obj = JSON.parse(res.payload);
  assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.wifiSsid], " HomeWifi ");
  assert.equal(obj[EXHAUSTIVE_PROVISIONING_KEYS.wifiPassword], " secret ");
});

test("applyFdroidImportToForm rejects mismatched signer checksum when a server pin is configured", () => {
  const baseForm = {
    downloadUrl: "https://old.example/app.apk",
    signatureChecksum: "PINNED_SIGNER_DIGEST",
    packageChecksum: "",
    minVersionCode: "",
  };
  const mismatched = applyFdroidImportToForm(
    baseForm,
    {
      downloadUrl: "https://evil.example/app.apk",
      signerChecksum: "ATTACKER_SIGNER_DIGEST",
      packageChecksum: "PKG_SHA",
      versionCode: 99,
    },
    "PINNED_SIGNER_DIGEST",
  );
  assert.equal(mismatched.ok, false);
  assert.equal(baseForm.signatureChecksum, "PINNED_SIGNER_DIGEST");

  const matched = applyFdroidImportToForm(
    baseForm,
    {
      downloadUrl: "https://fdroid.freyajeffers.rocks/repo/app.apk",
      signerChecksum: "PINNED_SIGNER_DIGEST",
      packageChecksum: "PKG_SHA",
      versionCode: 99,
    },
    "PINNED_SIGNER_DIGEST",
  );
  assert.equal(matched.ok, true);
  if (matched.ok) {
    assert.equal(matched.form.signatureChecksum, "PINNED_SIGNER_DIGEST");
    assert.equal(matched.form.packageChecksum, "PKG_SHA");
    assert.equal(matched.form.minVersionCode, "99");
  }
});
