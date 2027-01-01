package com.jeffers.phonediary.update

import android.content.Context
import android.content.pm.PackageManager
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CustodyLatch
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import java.io.File

/**
 * The binary this phone last verified against a parent's pin and handed to Android.
 *
 * It exists because the question "is the running app the approved one" cannot be answered from
 * the policy alone: a pin names the *next* build, so between the approval and the install the
 * running app is legitimately different. Recording the pair *(versionCode, sha256)* at the moment
 * the archive passed the pin re-check gives the post-install check something exact to compare
 * against, instead of a policy field that was never meant to describe what is running.
 *
 * Preferences rather than the encrypted store: two values that are already public (the archive
 * digest in the signed policy, the version code in the APK), read by a Device Owner worker that
 * must not need the key vault unlocked.
 */
class ApprovedBinaryStore(
    context: Context,
) {
    private val preferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun record(
        versionCode: Long,
        sha256: String,
    ) {
        if (versionCode <= 0 || sha256.isBlank()) return
        preferences
            .edit()
            .putLong(KEY_VERSION_CODE, versionCode)
            .putString(KEY_SHA256, sha256.lowercase())
            .apply()
    }

    @Synchronized
    fun approved(): InstalledBinaryCheck.Approved? {
        val versionCode = preferences.getLong(KEY_VERSION_CODE, 0L)
        val sha256 = preferences.getString(KEY_SHA256, "").orEmpty()
        if (versionCode <= 0L || sha256.isBlank()) return null
        return InstalledBinaryCheck.Approved(versionCode, sha256)
    }

    private companion object {
        const val PREFERENCES_NAME = "phone_diary_approved_binary"
        const val KEY_VERSION_CODE = "version_code"
        const val KEY_SHA256 = "sha256"
    }
}

/**
 * Runs the post-install check and leaves a receipt (KB-W12-02D, RG-14).
 *
 * Called from `MY_PACKAGE_REPLACED`, which is the only moment the phone is told that what it is
 * running changed. A refusal is a receipt rather than a notification: the parent reads it in the
 * portal, and the phone keeps working — a binary swap is a fact to report, not a state to make
 * the child's phone unusable over.
 */
object InstalledBinaryReport {
    fun check(context: Context) {
        val policy = currentPolicy(context)
        if (!CustodyLatch.latched()) return
        val running =
            runningApkSha256(context) ?: return
        val installed = runningVersionCode(context)
        val approved = ApprovedBinaryStore(context).approved()
        val reason =
            InstalledBinaryCheck.verdict(
                latched = true,
                pin = policy.selfUpdatePin,
                runningVersionCode = installed,
                runningSha256 = running,
                approved = approved,
            ) ?: return
        val expected =
            approved?.sha256?.takeIf { it.isNotBlank() }
                ?: policy.selfUpdatePin?.apkSha256
        CaptureLog.forContext(context).record(
            reason,
            InstalledBinaryCheck.receipt(installed, running, expected),
        )
    }

    private fun currentPolicy(context: Context): ManagedDevicePolicy =
        PolicyStore(context)
            .load()
            ?.let { ManagedDevicePolicy.fromBody(it.body) }
            ?: ManagedDevicePolicy()

    private fun runningVersionCode(context: Context): Long =
        runCatching {
            context.packageManager
                .getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
                .longVersionCode
        }.getOrDefault(0L)

    /** The installed APK's own bytes, or null when the platform will not let us read them. */
    private fun runningApkSha256(context: Context): String? =
        runCatching {
            val source = File(context.applicationInfo.sourceDir)
            if (!source.isFile) return null
            FdroidUpdateVerifier.sha256Hex(source)
        }.getOrNull()
}
