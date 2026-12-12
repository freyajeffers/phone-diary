package com.jeffers.phonediary.apps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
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
            pm.queryIntentActivities(launcher, 0).forEach { resolved ->
                resolved.activityInfo?.packageName?.let { names.add(it) }
            }

            pm.getInstalledPackages(0).forEach { pkg ->
                if (!isSystem(pkg.applicationInfo) || pm.getLaunchIntentForPackage(pkg.packageName) != null) {
                    names.add(pkg.packageName)
                }
            }

            names.remove(context.packageName)

            names
                .mapNotNull { name ->
                    val info =
                        runCatching { pm.getApplicationInfo(name, 0) }.getOrNull()
                            ?: return@mapNotNull null
                    Entry(
                        packageName = name,
                        label =
                            runCatching {
                                pm.getApplicationLabel(info).toString()
                            }.getOrDefault(name),
                        versionName =
                            runCatching { pm.getPackageInfo(name, 0).versionName }
                                .getOrNull()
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

    /** The launcher package, resolved once — used to keep "Home" recognisable. */
    fun homePackage(context: Context): String? =
        runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            context.packageManager
                .resolveActivity(intent, 0)
                ?.activityInfo
                ?.packageName
        }.getOrNull()

    private fun isSystem(info: ApplicationInfo?): Boolean {
        val flags = info?.flags ?: 0
        return flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
            flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0
    }
}
