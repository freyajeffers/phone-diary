package com.jeffers.phonediary.notifications

import com.jeffers.phonediary.data.ManagedDevicePolicy

/**
 * The sentences a policy change becomes.
 *
 * Split from [PolicyChangeSummary] so the wording is one file a person can read in order:
 * the schedule first (bedtime, then Focus Mode), then the switches in the order a parent
 * usually changes them, then the limits. Every sentence names a time or an app, because
 * "the managed configuration changed" is a sentence for an IT department, and the reader
 * here is a child who wants to know whether tonight is different.
 *
 * Nothing in this file reads a document. It compares two already-parsed policies, so an
 * unparseable body cannot produce a sentence claiming a change that did not happen.
 */
object PolicyChangeWording {
    /** Bedtime first: it is the sentence a child notices that night. */
    fun bedtime(
        previous: ManagedDevicePolicy,
        next: ManagedDevicePolicy,
    ): String? =
        when {
            previous.bedtime == null && next.bedtime != null -> "Bedtime is now ${window(next.bedtime!!)}."
            previous.bedtime != null && next.bedtime == null -> "Bedtime was turned off."
            previous.bedtime != null && next.bedtime != null && previous.bedtime != next.bedtime ->
                "Bedtime moved to ${window(next.bedtime!!)}."
            else -> null
        }

    /** Focus Mode after bedtime: both are schedules, and a child meets them in that order. */
    fun focus(
        previous: ManagedDevicePolicy,
        next: ManagedDevicePolicy,
    ): String? =
        when {
            previous.focusSchedule == null && next.focusSchedule != null ->
                "Focus Mode is now ${window(next.focusSchedule!!)}."
            previous.focusSchedule != null && next.focusSchedule == null -> "Focus Mode's schedule was turned off."
            previous.focusSchedule != null &&
                next.focusSchedule != null &&
                previous.focusSchedule != next.focusSchedule ->
                "Focus Mode moved to ${window(next.focusSchedule!!)}."
            else -> null
        }

    /**
     * The switches, each one sentence, in the order a parent usually changes them.
     *
     * A lock is a boolean pair rather than a field name, so the three platform locks share
     * one shape and a fourth lock is one line, not one more function.
     */
    fun switches(
        previous: ManagedDevicePolicy,
        next: ManagedDevicePolicy,
    ): List<String> {
        val sentences = mutableListOf<String>()
        LOCK_SENTENCES.forEach { lock ->
            val before = lock.read(previous)
            val after = lock.read(next)
            if (before != after) sentences += if (after) lock.locked else lock.unlocked
        }
        if (previous.enforcementMode != next.enforcementMode) sentences += enforcement(next)
        if (previous.quarantine.enabled != next.quarantine.enabled) sentences += quarantine(next)
        if (previous.autoUpdate != next.autoUpdate) sentences += update(next)
        if (previous.privateDnsHost != next.privateDnsHost) sentences += privateDns(next)
        if (previous.vpnPackage != next.vpnPackage || previous.vpnLockdown != next.vpnLockdown) {
            sentences += vpn(next)
        }
        return sentences
    }

    /** A daily window as a child reads it, not as the document stores it. */
    fun window(day: ManagedDevicePolicy.DailyWindow): String = "${day.start} to ${day.end}"

    private fun enforcement(next: ManagedDevicePolicy): String =
        if (next.enforcementMode == ManagedDevicePolicy.EnforcementMode.OVERLAY) {
            "A reached limit now shows a screen instead of closing the app."
        } else {
            "A reached limit now closes the app."
        }

    private fun quarantine(next: ManagedDevicePolicy): String =
        if (next.quarantine.enabled) {
            "Newly installed apps now wait for a parent before they can be used."
        } else {
            "Newly installed apps no longer wait for approval."
        }

    private fun update(next: ManagedDevicePolicy): String =
        if (next.autoUpdate) "Phone Diary will keep itself up to date." else "Phone Diary will not update itself."

    private fun privateDns(next: ManagedDevicePolicy): String =
        if (next.privateDnsHost == null) "The private DNS setting was removed." else "The phone now uses private DNS."

    private fun vpn(next: ManagedDevicePolicy): String =
        if (next.vpnPackage == null) "The always-on VPN was removed." else "An always-on VPN is now required."

    /** One lock, its two sentences, and how to read it. */
    private class Lock(
        val locked: String,
        val unlocked: String,
        val read: (ManagedDevicePolicy) -> Boolean,
    )

    private val LOCK_SENTENCES =
        listOf(
            Lock(
                locked = "Debugging is now blocked on this phone.",
                unlocked = "Debugging is allowed again.",
                read = { policy -> policy.lockDebugging },
            ),
            Lock(
                locked = "A factory reset is now blocked.",
                unlocked = "A factory reset is allowed again.",
                read = { policy -> policy.lockFactoryReset },
            ),
            Lock(
                locked = "Tethering settings are now locked.",
                unlocked = "Tethering settings can be changed again.",
                read = { policy -> policy.lockTethering },
            ),
        )
}
