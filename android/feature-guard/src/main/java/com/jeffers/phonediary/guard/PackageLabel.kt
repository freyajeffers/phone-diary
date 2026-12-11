package com.jeffers.phonediary.guard

import android.content.Context

/** Best-effort package label for parent-facing diary events. */
internal fun resolvePackageLabel(
    context: Context,
    packageName: String,
): String =
    runCatching {
        val packageManager = context.packageManager
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault(packageName)
