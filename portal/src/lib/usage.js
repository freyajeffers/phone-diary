/**
 * "How long has she been on that TikTok thing" is the question the family page existed
 * to answer, and it was one page deep: `usageForDate` returns a row per package, the
 * overview summed them into a total, and the breakdown was discarded. This turns those
 * rows back into a short, readable list.
 */

// Bundle ids that carry no label of their own are unreadable on a page for a parent
// ("com.zhiliaoapp.musically"), and a device report often has no label either, because
// package visibility hides most apps from the phone side.
const KNOWN = new Map([
  ["com.zhiliaoapp.musically", "TikTok"],
  ["com.ss.android.ugc.trill", "TikTok"],
  ["com.google.android.youtube", "YouTube"],
  ["com.android.chrome", "Chrome"],
  ["com.instagram.android", "Instagram"],
  ["com.whatsapp", "WhatsApp"],
  ["org.telegram.messenger", "Telegram"],
  ["com.snapchat.android", "Snapchat"],
  ["com.android.settings", "Settings"],
  ["org.lineageos.jelly", "Browser"],
  ["com.android.documentsui", "Files"],
  ["com.jeffers.notimindlite", "NotiMind Lite"],
]);

/** @param {string} pkg */
export function prettifyPackage(pkg) {
  if (KNOWN.has(pkg)) return KNOWN.get(pkg);
  const tail = String(pkg).split(".").filter(Boolean).pop() ?? String(pkg);
  const spaced = tail.replace(/[_-]+/g, " ").trim();
  return spaced ? spaced.charAt(0).toUpperCase() + spaced.slice(1) : String(pkg);
}

// Things that report usage but are not "what she was doing": this app collecting on the
// phone it runs on, and the platform plumbing underneath every screen. Seen on real
// data — one phone's top three were "Phone Diary 9h 43m · Settings 8h 52m ·
// PermissionController 6h 40m", which answers none of the question the line exists for.
const PLUMBING = new Set([
  "com.jeffers.phonediary",
  "com.android.permissioncontroller",
  "com.google.android.permissioncontroller",
  "com.android.systemui",
  "com.android.settings",
  "com.android.providers.settings",
  "com.android.launcher3",
  "com.google.android.apps.nexuslauncher",
  "com.android.internal.systemui.navbar.gestural",
]);

/**
 * The most-used apps for one day, biggest first.
 *
 * Rows with the same package are summed before sorting (a day can hold several buckets
 * per package), and anything under a minute is dropped: "Maps 3s" is noise that pushes
 * the answer a parent wants off the line.
 *
 * @param {Array<{package_name?: string, foreground_seconds?: number}>} rows
 * @param {{labels?: Record<string, string>, limit?: number, minSeconds?: number}} [opts]
 */
export function topApps(rows, { labels = {}, limit = 3, minSeconds = 60 } = {}) {
  const byPackage = new Map();
  for (const row of rows ?? []) {
    const pkg = row?.package_name;
    if (!pkg || PLUMBING.has(pkg)) continue;
    const seconds = Number(row.foreground_seconds) || 0;
    if (seconds <= 0) continue;
    byPackage.set(pkg, (byPackage.get(pkg) ?? 0) + seconds);
  }

  return [...byPackage.entries()]
    .filter(([, seconds]) => seconds >= minSeconds)
    .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
    .slice(0, limit)
    .map(([pkg, seconds]) => ({
      package: pkg,
      // A label the phone reported wins: it is what the child sees on their home screen.
      label: labels[pkg] || prettifyPackage(pkg),
      seconds,
    }));
}
