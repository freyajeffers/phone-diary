package com.jeffers.phonediary.guard

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import com.jeffers.phonediary.data.PauseScope

/**
 * The packages a pause must leave reachable because they are how this phone places or
 * answers a call.
 *
 * [PauseScope.EMERGENCY_PACKAGES] is a fixed list of AOSP and Google names. A Samsung
 * handset answers `ACTION_DIAL` with `com.samsung.android.dialer` and draws the in-call
 * screen in `com.samsung.android.incallui`; neither name appears in that list, so on that
 * image `scope: all` took the Phone app away. Asking this device what its dialer is — the
 * telecom default, every `ACTION_DIAL` handler, and the in-call screen (T41) — is what makes
 * "everything is paused" mean "except a phone call" on an OEM build. The fixed list stays as
 * the fallback for a resolution that comes back empty.
 *
 * Resolution is deliberately a connect-time cost, not a per-window one: the dialer does not
 * change while the guard is running, and the guard sees a window change on every tap.
 */
object DialerPackages {
    /** Registered by every app that can draw the in-call screen. */
    const val IN_CALL_SERVICE_ACTION = "android.telecom.InCallService"

    /**
     * @return the telecom default dialer, every activity that answers `ACTION_DIAL`, and the
     *   system's in-call screen, as this device reports them. Never throws: a device that
     *   cannot answer yields an empty set, and the fixed allowlist still applies.
     */
    fun resolve(context: Context): Set<String> {
        val systemPackages = systemPackages(context.packageManager)
        val defaultDialer = defaultDialerPackage(context)
        return merge(
            telecomDialer = defaultDialer,
            dialHandlers = dialHandlers(context.packageManager),
            inCallUi = inCallUiPackages(context.packageManager),
            systemPackages = systemPackages,
        )
    }

    /** Emergency-call handlers follow the same system/default rule as normal dial handlers. */
    fun resolveEmergency(context: Context): Set<String> {
        val defaultDialer = defaultDialerPackage(context)
        val systemPackages = systemPackages(context.packageManager)
        return admittedHandlers(
            telecomDialer = defaultDialer,
            dialHandlers =
                runCatching {
                    context.packageManager
                        .queryIntentActivities(
                            Intent("android.intent.action.CALL_EMERGENCY"),
                            PackageManager.ResolveInfoFlags.of(0),
                        ).mapNotNull { it.activityInfo?.packageName }
                }.getOrDefault(emptyList()),
            systemPackages = systemPackages,
        )
    }

    /**
     * The rule itself, with the PackageManager taken out so it can be tested without a
     * device. A null or blank name is not a package and must never become an exemption.
     *
     * `ACTION_DIAL` is answered by any app that declares it, so an unfiltered query lets a
     * co-installed game add a handler and exempt itself from the pause, from
     * `setPackagesSuspended()` and from LockTask (R10-A4-01). Only the telecom default dialer
     * and handlers that are system apps are exempt; anything else keeps its bound.
     */
    fun merge(
        telecomDialer: String?,
        dialHandlers: Collection<String>,
        inCallUi: Collection<String>,
        systemPackages: Set<String> = emptySet(),
    ): Set<String> =
        (setOfNotNull(telecomDialer) + admittedHandlers(telecomDialer, dialHandlers, systemPackages) + inCallUi)
            .filter { it.isNotBlank() }
            .toSet()

    /** The dial handlers this device may answer a call with. */
    fun admittedHandlers(
        telecomDialer: String?,
        dialHandlers: Collection<String>,
        systemPackages: Set<String>,
    ): Set<String> = dialHandlers.filter { it == telecomDialer || it in systemPackages }.toSet()

    /**
     * The in-call screen is a package of its own on some images, and blocking it would put
     * the block screen on top of a live call.
     *
     * Not every `InCallService` is a call screen, though: assistants, search apps, and
     * wearable companions register one as well, and exempting those would hand a child a
     * permanent hole in `scope: all` — Google's search app registers one and is launchable on
     * both test images. A call screen is a system app that no launcher icon starts.
     */
    fun selectInCallUi(
        candidates: Collection<String>,
        systemPackages: Set<String>,
        launchablePackages: Set<String>,
    ): Set<String> = candidates.filter { it in systemPackages && it !in launchablePackages }.toSet()

    private fun defaultDialerPackage(context: Context): String? =
        runCatching {
            context
                .getSystemService(TelecomManager::class.java)
                ?.defaultDialerPackage
        }.getOrNull()

    private fun dialHandlers(packageManager: PackageManager): List<String> =
        runCatching {
            packageManager
                .queryIntentActivities(Intent(Intent.ACTION_DIAL), PackageManager.ResolveInfoFlags.of(0))
                .mapNotNull { it.activityInfo?.packageName }
        }.getOrDefault(emptyList())

    /** Every system-installed package, which is the bar a dial handler has to clear. */
    private fun systemPackages(packageManager: PackageManager): Set<String> =
        runCatching {
            packageManager
                .getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 }
                .map { it.packageName }
                .toSet()
        }.getOrDefault(emptySet())

    private fun inCallUiPackages(packageManager: PackageManager): Set<String> {
        val services =
            runCatching {
                packageManager.queryIntentServices(
                    Intent(IN_CALL_SERVICE_ACTION),
                    PackageManager.ResolveInfoFlags.of(0),
                )
            }.getOrDefault(emptyList())
        if (services.isEmpty()) return emptySet()

        val candidates = services.mapNotNull { it.serviceInfo?.packageName }.toSet()
        val systemPackages =
            services
                .mapNotNull { it.serviceInfo?.applicationInfo }
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 }
                .map { it.packageName }
                .toSet()
        val launchablePackages = candidates.filter { packageManager.getLaunchIntentForPackage(it) != null }.toSet()
        return selectInCallUi(candidates, systemPackages, launchablePackages)
    }
}
