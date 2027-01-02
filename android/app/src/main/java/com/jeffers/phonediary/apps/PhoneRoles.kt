package com.jeffers.phonediary.apps

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * The roles the phone depends on, asked in one place.
 *
 * A quarantine that suspended the keyboard would be a phone nobody can type on; one that
 * suspended the home screen is a phone with nothing to press. Those three roles are read
 * here rather than inside the controller so the controller keeps a function budget that
 * leaves room for its own decisions.
 */
object PhoneRoles {
    fun home(context: Context): String? = AppInventory.homePackage(context)

    fun inputMethod(context: Context): String? =
        runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull()

    fun dialer(context: Context): String? =
        runCatching {
            context.packageManager
                .resolveActivity(Intent(Intent.ACTION_DIAL), PackageManager.ResolveInfoFlags.of(0))
                ?.activityInfo
                ?.packageName
        }.getOrNull()

    fun installed(
        context: Context,
        packageName: String,
    ): Boolean =
        runCatching {
            context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        }.isSuccess
}
