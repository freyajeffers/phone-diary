import assert from "node:assert/strict";
import test from "node:test";

import { prettifyPackage, topApps } from "../src/lib/usage.js";

test("buckets for the same app are summed before ranking", () => {
  const rows = [
    { package_name: "com.zhiliaoapp.musically", foreground_seconds: 600 },
    { package_name: "com.zhiliaoapp.musically", foreground_seconds: 900 },
    { package_name: "com.android.chrome", foreground_seconds: 1200 },
  ];
  const top = topApps(rows);
  assert.equal(top[0].package, "com.zhiliaoapp.musically");
  assert.equal(top[0].seconds, 1500);
  assert.equal(top[1].package, "com.android.chrome");
});

test("the answer a parent wants is not pushed off the line by noise", () => {
  const rows = [
    { package_name: "com.android.settings", foreground_seconds: 12 },
    { package_name: "com.zhiliaoapp.musically", foreground_seconds: 4320 },
  ];
  const top = topApps(rows);
  assert.deepEqual(top.map((t) => t.label), ["TikTok"]);
});

test("at most three apps, biggest first", () => {
  const rows = ["a", "b", "c", "d"].map((p, i) => ({
    package_name: `com.example.${p}`,
    foreground_seconds: (i + 1) * 120,
  }));
  const top = topApps(rows);
  assert.equal(top.length, 3);
  assert.deepEqual(top.map((t) => t.seconds), [480, 360, 240]);
});

test("a label the phone reported beats the built-in guess", () => {
  const rows = [{ package_name: "com.zhiliaoapp.musically", foreground_seconds: 900 }];
  assert.equal(topApps(rows, { labels: { "com.zhiliaoapp.musically": "TikTok (work)" } })[0].label, "TikTok (work)");
});

test("an unknown package is still readable", () => {
  assert.equal(prettifyPackage("com.acme.photo_editor"), "Photo editor");
  assert.equal(prettifyPackage("org.example.myapp"), "Myapp");
  assert.equal(prettifyPackage(""), "");
});

test("rows without a package, or without seconds, are skipped rather than counted", () => {
  const rows = [
    { foreground_seconds: 600 },
    { package_name: "com.android.chrome", foreground_seconds: 0 },
    { package_name: "com.android.chrome", foreground_seconds: -5 },
    { package_name: "com.android.chrome", foreground_seconds: 300 },
  ];
  assert.deepEqual(topApps(rows), [{ package: "com.android.chrome", label: "Chrome", seconds: 300 }]);
});

test("no usage at all is an empty list, not a crash", () => {
  assert.deepEqual(topApps([]), []);
  assert.deepEqual(topApps(undefined), []);
});

test("the collector and the platform are not what she was doing", () => {
  const rows = [
    { package_name: "com.jeffers.phonediary", foreground_seconds: 34800 },
    { package_name: "com.android.permissioncontroller", foreground_seconds: 24000 },
    { package_name: "com.android.settings", foreground_seconds: 31920 },
    { package_name: "com.zhiliaoapp.musically", foreground_seconds: 4320 },
  ];
  assert.deepEqual(topApps(rows).map((t) => t.label), ["TikTok"]);
});

test("excluding plumbing never leaves an empty card when a real app is present", () => {
  const rows = [
    { package_name: "com.jeffers.phonediary", foreground_seconds: 999 },
    { package_name: "com.android.chrome", foreground_seconds: 300 },
  ];
  assert.deepEqual(topApps(rows).map((t) => t.package), ["com.android.chrome"]);
});
