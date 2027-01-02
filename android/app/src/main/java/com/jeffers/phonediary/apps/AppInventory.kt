package com.jeffers.phonediary.apps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.security.MessageDigest

/**
 * The apps this phone has installed.
 *
 * Why the parent needs this: a daily limit is written against a package name, and
 * no parent knows that Instagram is com.instagram.android. The portal shows this
 * list as checkboxes instead.
 *
 * What this is not: an inventory of what anyone typed. Package name, display
 * label, version, and whether it ships with the system image. Nothing inside the
 * app is read, and no usage is inferred from it — usage comes from the platform's
 * own counters.
 */
object AppInventory {
    data class Entry(
        val packageName: String,
        val label: String,
        val versionName: String,
        val isSystem: Boolean,
        /** Suspended pending a parent's approval; set by the uploader, not by [collect]. */
        val quarantined: Boolean = false,
    )

    /**
     * Apps a parent could plausibly write a rule about: everything with a launcher
     * activity, plus anything installed outside the system image. System internals
     * with no icon would be hundreds of rows of noise.
     */
    fun collect(context: Context): List<Entry> {
        val pm = context.packageManager

        // Two sources, because they are filtered differently: `getInstalledPackages` is
        // subject to package visibility and returns whatever the manifest's `<queries>` was
        // granted, while `queryIntentActivities` asks the launcher question directly. A
        // package can appear in one and not the other, so the union is what a parent should
        // be choosing from. On the Waydroid image both resolve the same 13 packages — every
        // launchable app it has — so this is a correctness guard, not a fix for a measured
        // shortfall.
        return runCatching {
            val names = LinkedHashSet<String>()

            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0)).forEach { resolved ->
                resolved.activityInfo?.packageName?.let { names.add(it) }
            }

            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0)).forEach { pkg ->
                if (!isSystem(pkg.applicationInfo) || pm.getLaunchIntentForPackage(pkg.packageName) != null) {
                    names.add(pkg.packageName)
                }
            }

            names.remove(context.packageName)

            names
                .mapNotNull { name ->
                    val info =
                        runCatching {
                            pm.getApplicationInfo(name, PackageManager.ApplicationInfoFlags.of(0))
                        }.getOrNull()
                            ?: return@mapNotNull null
                    Entry(
                        packageName = name,
                        label =
                            runCatching {
                                pm.getApplicationLabel(info).toString()
                            }.getOrDefault(name),
                        versionName =
                            runCatching {
                                pm.getPackageInfo(name, PackageManager.PackageInfoFlags.of(0)).versionName
                            }.getOrNull()
                                .orEmpty(),
                        isSystem = isSystem(info),
                    )
                }.sortedBy { it.packageName }
        }.getOrDefault(emptyList())
    }

    /**
     * A fingerprint of the inventory, so an unchanged list is not re-uploaded on
     * every 15-minute cycle. Order is normalised by [collect].
     *
     * The label is part of it because the label is what a parent reads: an app can be
     * renamed (a locale change, a Play listing rename, or a package that renames itself
     * on update) with the package name, version and system flag all unchanged, and the
     * parent's list would have gone on showing the old name indefinitely. Everything the
     * upload sends is therefore in the hash.
     */
    fun fingerprint(entries: List<Entry>): String {
        val material =
            entries.joinToString("\n") {
                "${it.packageName}|${it.label}|${it.versionName}|${it.isSystem}|${it.quarantined}"
            }
        val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * The canonical digest of the batch this phone is about to report, byte for byte
     * what `public.canonical_device_app_batch_sha256` computes on the server.
     *
     * The server recomputes it from the list it received and refuses a proof whose
     * digest differs, so this is the half that makes the signature mean something:
     * it covers the device id and every field of every distinct package, sorted by
     * the canonical line (not by the order the phone happened to collect them).
     *
     * The field rendering is a wire format. Change it here and the server's
     * INVALID_RECORD_SIGNATURE is the only warning, so 19_app_inventory pins both
     * sides and AppInventoryDigestTest pins these bytes.
     */
    fun canonicalBatchSha256(
        deviceId: String,
        entries: List<Entry>,
    ): String {
        val lines =
            entries
                .filter { it.packageName.isNotEmpty() }
                .distinctBy { it.packageName }
                .map { entry ->
                    listOf(
                        "PD_DEVICE_APP_ROW_V1",
                        deviceId,
                        entry.packageName.takeCodePoints(200),
                        (entry.label.ifEmpty { entry.packageName }).takeCodePoints(120),
                        entry.versionName.takeCodePoints(60),
                        if (entry.isSystem) "1" else "0",
                        if (entry.quarantined) "1" else "0",
                    ).joinToString("|")
                }.sorted()
        val material = lines.joinToString("\n")
        return MessageDigest.getInstance("SHA-256").digest(material.toByteArray()).joinToString("") {
            "%02x".format(it)
        }
    }

    /**
     * The first [max] Unicode code points, matching PostgreSQL's `left(text, n)`.
     *
     * `String.take` counts UTF-16 code units, so a label one character over the
     * limit with a supplementary character (an emoji) at the edge would be cut
     * through the surrogate pair here while the server keeps it whole: the two
     * digests then disagree and the whole inventory is refused with
     * PROOF_MISMATCH. Counting code points keeps the client's canonical bytes
     * equal to the server's for every input.
     */
    private fun String.takeCodePoints(max: Int): String {
        if (max <= 0) return ""
        if (length <= max) return this
        val count = codePointCount(0, length)
        if (count <= max) return this
        return substring(0, offsetByCodePoints(0, max))
    }

    /** The launcher package, resolved once — used to keep "Home" recognisable. */
    fun homePackage(context: Context): String? =
        runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            context.packageManager
                .resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0))
                ?.activityInfo
                ?.packageName
        }.getOrNull()

    private fun isSystem(info: ApplicationInfo?): Boolean {
        val flags = info?.flags ?: 0
        return flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
            flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0
    }
}
