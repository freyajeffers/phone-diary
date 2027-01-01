package com.jeffers.phonediary.guard

import android.content.Intent
import android.content.pm.PackageManager

/**
 * Which package is the phone's home screen, resolved the same way everywhere.
 *
 * Two surfaces need the answer and used to compute it differently: the accessibility guard
 * (which exempts the launcher from a pause) and the Device Owner reconciliation (which
 * exempts it from suspension). The guard discarded a `FallbackHome` answer that is really
 * Settings and fell back to the first acceptable HOME activity when `resolveActivity`
 * returned nothing; the Device Owner path did neither, so on an image where HOME resolves to
 * Settings it exempted the most useful app to block, and on one where the resolution came
 * back empty it had no launcher exemption at all and could suspend the home screen during a
 * pause.
 *
 * The rule lives here once, as a pure function over what the platform answered, so both
 * callers get the same answer and the rule can be tested without a device.
 */
object LauncherPackages {
    /** Never a launcher, even when an image installs its `FallbackHome` as one. */
    const val SETTINGS = "com.android.settings"

    /** A package name that may stand as the home screen: not blank, and not Settings. */
    fun acceptable(packageName: String?): String? = packageName?.takeIf { it.isNotBlank() && it != SETTINGS }

    /**
     * The home package, from the platform's two answers.
     *
     * The resolved activity first; when that is missing or unacceptable, the first acceptable
     * activity among everything that answers HOME. Never throws: a platform that refuses both
     * questions yields null, and callers treat that as "no launcher known" rather than as an
     * error.
     *
     * @param resolved what `resolveActivity(HOME)` answered, or null.
     * @param queryHomeActivities every activity that answers HOME, as package names.
     */
    fun resolve(
        resolved: String?,
        queryHomeActivities: () -> List<String>,
    ): String? =
        acceptable(resolved)
            ?: runCatching {
                queryHomeActivities().mapNotNull(::acceptable).firstOrNull()
            }.getOrNull()

    /** [resolve] against a real [PackageManager]. */
    fun resolve(packageManager: PackageManager): String? {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return resolve(
            resolved =
                runCatching {
                    packageManager
                        .resolveActivity(home, PackageManager.ResolveInfoFlags.of(0))
                        ?.activityInfo
                        ?.packageName
                }.getOrNull(),
            queryHomeActivities = {
                runCatching {
                    packageManager
                        .queryIntentActivities(home, PackageManager.ResolveInfoFlags.of(0))
                        .mapNotNull { it.activityInfo?.packageName }
                }.getOrDefault(emptyList())
            },
        )
    }
}
