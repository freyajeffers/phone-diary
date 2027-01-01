package com.jeffers.phonediary.guard

import android.content.Context
import android.content.pm.PackageManager

/** Best-effort package label for parent-facing diary events. */
internal fun resolvePackageLabel(
    context: Context,
    packageName: String,
): String =
    runCatching {
        val packageManager = context.packageManager
        val info = packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)
