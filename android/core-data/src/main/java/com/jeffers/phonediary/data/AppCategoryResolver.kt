package com.jeffers.phonediary.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build

/**
 * Maps Android's [ApplicationInfo.category] into the canonical category identifiers
 * carried by `rules.categories` in the signed policy.
 *
 * The canonical set (`games`, `social`, `video`, `audio`, `image`, `news`, `maps`,
 * `productivity`, `other`) matches `contracts/policy.schema.json` and the Parent Portal
 * so shared category budgets never disagree about which bucket an app belongs to.
 */
object AppCategoryResolver {
    const val GAMES = "games"
    const val SOCIAL = "social"
    const val VIDEO = "video"
    const val AUDIO = "audio"
    const val IMAGE = "image"
    const val NEWS = "news"
    const val MAPS = "maps"
    const val PRODUCTIVITY = "productivity"
    const val OTHER = "other"

    val ALLOWED: Set<String> =
        setOf(
            GAMES,
            SOCIAL,
            VIDEO,
            AUDIO,
            IMAGE,
            NEWS,
            MAPS,
            PRODUCTIVITY,
            OTHER,
        )

    fun fromApplicationCategory(category: Int): String =
        when (category) {
            ApplicationInfo.CATEGORY_GAME -> GAMES
            ApplicationInfo.CATEGORY_SOCIAL -> SOCIAL
            ApplicationInfo.CATEGORY_VIDEO -> VIDEO
            ApplicationInfo.CATEGORY_AUDIO -> AUDIO
            ApplicationInfo.CATEGORY_IMAGE -> IMAGE
            ApplicationInfo.CATEGORY_NEWS -> NEWS
            ApplicationInfo.CATEGORY_MAPS -> MAPS
            ApplicationInfo.CATEGORY_PRODUCTIVITY -> PRODUCTIVITY
            else -> OTHER
        }

    fun resolve(
        context: Context,
        packageName: String,
    ): String = resolve(context.packageManager, packageName)

    fun resolve(
        packageManager: PackageManager,
        packageName: String,
    ): String =
        runCatching {
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getApplicationInfo(
                        packageName,
                        PackageManager.ApplicationInfoFlags.of(0),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getApplicationInfo(packageName, 0)
                }
            fromApplicationCategory(info.category)
        }.getOrDefault(OTHER)
}
