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
    )

    /**
     * Apps a parent could plausibly write a rule about: everything with a launcher
     * activity, plus anything installed outside the system image. System internals
     * with no icon would be hundreds of rows of noise.
     */
    fun collect(context: Context): List<Entry> {
        val pm = context.packageManager

        return runCatching {
            pm
                .getInstalledPackages(0)
                .asSequence()
                .filter { it.packageName != context.packageName }
                .filter { pkg ->
                    !isSystem(pkg.applicationInfo) || pm.getLaunchIntentForPackage(pkg.packageName) != null
                }.mapNotNull { pkg ->
                    val info = pkg.applicationInfo ?: return@mapNotNull null
                    Entry(
                        packageName = pkg.packageName,
                        label =
                            runCatching {
                                pm.getApplicationLabel(info).toString()
                            }.getOrDefault(pkg.packageName),
                        versionName = pkg.versionName.orEmpty(),
                        isSystem = isSystem(info),
                    )
                }.sortedBy { it.packageName }
                .toList()
        }.getOrDefault(emptyList())
    }

    /**
     * A fingerprint of the inventory, so an unchanged list is not re-uploaded on
     * every 15-minute cycle. Order is normalised by [collect].
     */
    fun fingerprint(entries: List<Entry>): String {
        val material =
            entries.joinToString("\n") {
                "${it.packageName}|${it.versionName}|${it.isSystem}"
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
