/**
 * "How long has she been on that TikTok thing" is the question the family page existed
 * to answer, and it was one page deep: `usageForDate` returns a row per package, the
 * overview summed them into a total, and the breakdown was discarded. This turns those
 * rows back into a short, readable list.
 */

// Bundle ids that carry no label of their own are unreadable on a page for a parent
// ("com.zhiliaoapp.musically"), and a device report often has no label either, because
// package visibility hides most apps from the phone side.
//
// Every entry below was checked against the app's Play Store page (or, for the system
// packages that ship on the phone and have no listing, against the package this project
// has actually seen report usage); a guess that maps a bundle id to the wrong app is
// worse than falling through to the readable-tail guess in prettifyPackage().
//
// Grouped the way a parent would read the line — what she was watching, who she was
// talking to, what she was playing — so the next entry goes next to its neighbours.
//
// Exported as the list it is, not just the Map it becomes: a bundle id typed twice into a
// hundred-line literal silently wins as whichever entry came last, and a test that can see
// the pairs is the only cheap way to notice.
export const KNOWN_PACKAGES = Object.freeze([
  // Video, music, and streaming.
  ["com.google.android.youtube", "YouTube"],
  ["com.google.android.apps.youtube.kids", "YouTube Kids"],
  ["com.google.android.apps.youtube.music", "YouTube Music"],
  ["com.google.android.apps.youtube.creator", "YouTube Studio"],
  ["com.google.android.apps.photos", "Google Photos"],
  ["com.google.android.videos", "Google TV"],
  ["com.google.android.apps.chromecast.app", "Google Home"],
  ["com.google.android.apps.books", "Google Play Books"],
  ["com.amazon.kindle", "Kindle"],
  ["com.audible.application", "Audible"],
  ["com.spotify.music", "Spotify"],
  ["com.netflix.mediaclient", "Netflix"],
  ["com.amazon.avod.thirdpartyclient", "Prime Video"],
  ["com.disney.disneyplus", "Disney+"],
  ["tv.twitch.android.app", "Twitch"],
  ["com.crunchyroll.crunchyroid", "Crunchyroll"],
  ["com.plexapp.android", "Plex"],
  ["org.videolan.vlc", "VLC"],
  ["com.mxtech.videoplayer.ad", "MX Player"],

  // Messaging and social.
  ["com.whatsapp", "WhatsApp"],
  ["com.whatsapp.w4b", "WhatsApp Business"],
  ["org.telegram.messenger", "Telegram"],
  ["org.thoughtcrime.securesms", "Signal"],
  ["com.discord", "Discord"],
  ["com.facebook.orca", "Messenger"],
  ["com.facebook.katana", "Facebook"],
  ["com.facebook.lite", "Facebook Lite"],
  ["com.instagram.android", "Instagram"],
  ["com.snapchat.android", "Snapchat"],
  ["com.zhiliaoapp.musically", "TikTok"],
  ["com.ss.android.ugc.trill", "TikTok"],
  ["com.twitter.android", "X"],
  ["com.reddit.frontpage", "Reddit"],
  ["com.linkedin.android", "LinkedIn"],
  ["com.pinterest", "Pinterest"],
  ["com.microsoft.teams", "Microsoft Teams"],
  ["com.Slack", "Slack"],
  ["com.viber.voip", "Viber"],
  ["com.kakao.talk", "KakaoTalk"],
  ["jp.naver.line.android", "LINE"],
  ["com.tencent.mm", "WeChat"],
  ["com.google.android.gm", "Gmail"],
  ["com.google.android.apps.messaging", "Messages"],
  ["com.samsung.android.messaging", "Samsung Messages"],
  ["com.google.android.apps.tachyon", "Google Meet"],

  // Browsers.
  ["com.android.chrome", "Chrome"],
  ["org.mozilla.firefox", "Firefox"],
  ["com.brave.browser", "Brave"],
  ["com.microsoft.emmx", "Microsoft Edge"],
  ["com.opera.browser", "Opera"],
  ["com.duckduckgo.mobile.android", "DuckDuckGo"],
  ["com.ecosia.android", "Ecosia"],
  ["com.sec.android.app.sbrowser", "Samsung Internet"],
  ["org.lineageos.jelly", "Browser"],

  // Games.
  ["com.mojang.minecraftpe", "Minecraft"],
  ["com.roblox.client", "Roblox"],
  ["com.valvesoftware.android.steam.community", "Steam"],
  ["com.supercell.clashofclans", "Clash of Clans"],
  ["com.supercell.clashroyale", "Clash Royale"],
  ["com.supercell.brawlstars", "Brawl Stars"],
  ["com.innersloth.spacemafia", "Among Us"],
  ["com.king.candycrushsaga", "Candy Crush Saga"],
  ["com.outfit7.mytalkingtomfree", "My Talking Tom"],
  ["com.rovio.baba", "Angry Birds 2"],
  ["com.tencent.ig", "PUBG Mobile"],
  ["com.dts.freefireth", "Free Fire"],
  ["com.ea.gp.fifamobile", "EA SPORTS FC Mobile"],
  ["com.epicgames.fortnite", "Fortnite"],

  // School and everyday tools.
  ["com.google.android.apps.classroom", "Google Classroom"],
  ["org.khanacademy.android", "Khan Academy"],
  ["com.duolingo", "Duolingo"],
  ["com.google.android.apps.docs", "Google Drive"],
  ["com.google.android.apps.docs.editors.docs", "Google Docs"],
  ["com.google.android.apps.docs.editors.sheets", "Google Sheets"],
  ["com.google.android.apps.docs.editors.slides", "Google Slides"],
  ["com.google.android.keep", "Google Keep"],
  ["com.google.android.calendar", "Google Calendar"],
  ["com.google.android.contacts", "Contacts"],
  ["com.google.android.apps.maps", "Google Maps"],
  ["com.waze", "Waze"],
  ["com.google.android.apps.translate", "Google Translate"],
  ["com.google.android.apps.nbu.files", "Files by Google"],
  ["com.android.documentsui", "Files"],
  ["com.google.android.calculator", "Calculator"],
  ["com.google.android.deskclock", "Clock"],
  ["com.google.android.apps.wellbeing", "Digital Wellbeing"],
  ["com.google.android.apps.fitness", "Google Fit"],
  ["com.fitbit.FitbitMobile", "Fitbit"],
  ["com.amazon.mShop.android.shopping", "Amazon Shopping"],
  ["com.ebay.mobile", "eBay"],
  ["com.etsy.android", "Etsy"],

  // The shell around everything else: calls, camera, home screen, settings.
  ["com.google.android.dialer", "Phone"],
  ["com.samsung.android.dialer", "Phone"],
  ["com.google.android.GoogleCamera", "Camera"],
  ["com.sec.android.app.camera", "Camera"],
  ["com.sec.android.gallery3d", "Gallery"],
  ["com.android.settings", "Settings"],
  ["com.android.vending", "Play Store"],
  ["com.sec.android.app.launcher", "Home screen"],
  ["com.teslacoilsw.launcher", "Nova Launcher"],
  ["com.microsoft.launcher", "Microsoft Launcher"],

  // This project's own collector is filtered out of the ranking, but the label is still
  // here for pages that list a package the parent picked by hand.
  ["com.jeffers.phonediary", "Phone Diary"],
  ["com.jeffers.notimindlite", "NotiMind Lite"],
]);

const KNOWN = new Map(KNOWN_PACKAGES);

/**
 * A package's trusted label, or null when this bundle id is not one we know.
 * R7-02: the device's `device_apps.label` is a field a device-signed snapshot can change,
 * so a known package's name comes from this compiled table and never from the DB row.
 * @param {string | null | undefined} pkg
 */
export function knownLabel(pkg) {
  return KNOWN.get(String(pkg ?? "")) ?? null;
}

/**
 * The name a parent reads for one app: known bundle first, then the reported label,
 * then the readable tail of the package id. One function so search, policy and stats
 * cannot disagree about what "in:chat" resolves to.
 * @param {string | null | undefined} pkg
 * @param {string | null | undefined} [reported]
 */
export function packageDisplayLabel(pkg, reported) {
  const known = knownLabel(pkg);
  if (known) return known;
  const label = reported === null || reported === undefined ? "" : String(reported).trim();
  if (label) return label;
  return prettifyPackage(pkg);
}

// Reverse-DNS prefixes are the app's address, not its name: "com.", "org.", "net.",
// "io." and "android." say where the developer registered, and none of it belongs in a
// label a parent reads. Stripped explicitly rather than left to "take the last segment",
// which only works by accident of the vendor always being first.
const REVERSE_DNS = /^(?:com|org|net|io|android)\./i;

// Segments that describe how an app was packaged rather than what it is called:
// "com.sec.android.app.sbrowser" and "com.example.mobile" name a browser and an app, not
// "Sbrowser" and "Mobile". Samsung really ships that first id, so stepping back over one
// of these is not hypothetical.
const PACKAGING = new Set(["com", "org", "net", "io", "android", "app", "apps", "mobile", "client", "main"]);

/** @param {string} segment */
function isName(segment) {
  return segment.length > 1 && !PACKAGING.has(segment.toLowerCase()) && !/^\d+$/.test(segment);
}

/**
 * The bundle id with its address removed — "photo_editor", not "com.acme.photo_editor".
 *
 * Walks back from the end because the app's own name is the last meaningful segment, and
 * packaging noise sits after it. A package that is nothing but packaging ("com.example")
 * still resolves to the vendor's own word rather than to nothing.
 *
 * @param {string} pkg
 */
function nameSegment(pkg) {
  const stripped = pkg.replace(REVERSE_DNS, "");
  const segments = (stripped || pkg).split(".").filter(Boolean);
  if (segments.length === 0) return pkg;
  for (let index = segments.length - 1; index >= 0; index -= 1) {
    if (isName(segments[index])) return segments[index];
  }
  return segments[segments.length - 1];
}

/** @param {string} pkg */
export function prettifyPackage(pkg) {
  const bundle = pkg === null || pkg === undefined ? "" : String(pkg);
  if (KNOWN.has(bundle)) return KNOWN.get(bundle);
  const tail = nameSegment(bundle);
  const spaced = tail.replace(/[_-]+/g, " ").replace(/\s+/g, " ").trim();
  return spaced ? spaced.charAt(0).toUpperCase() + spaced.slice(1) : bundle;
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
