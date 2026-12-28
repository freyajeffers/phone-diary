package com.jeffers.phonediary.data

/**
 * The apps this phone must never take away.
 *
 * A parent's policy can hide or suspend almost anything, and that is the point of a managed
 * phone. It cannot take away the way out of the house: a call to the emergency services, a
 * text to a crisis line, the in-call screen while one is happening. Every "hide this app"
 * and "suspend this app" path asks this object first, and this object is not policy-driven —
 * no signed document, no server row, and no portal bug can put a name in here or take one
 * out (R10-ADV8-01, R10-ADV8-07).
 *
 * The list is a fixed superset rather than "whatever resolves on this device" because a
 * resolution can come back empty: package visibility, a TelecomManager that refuses, an OEM
 * that draws its in-call screen in a package nobody can query. Resolution is *added* to this
 * list, never substituted for it.
 */
object EmergencySafetyFloor {
    /**
     * Ours is a US-California household, so the crisis line names matter: 988 (Suicide &
     * Crisis Lifeline), 741741 (Crisis Text Line), and Text-to-911 all run through the
     * default messaging app, and an emergency call runs through the dialer and the in-call
     * screen. Blocking any of those packages blocks the number behind it.
     */
    val EMERGENCY_PACKAGES: Set<String> =
        setOf(
            // Dialer, telephony and the in-call screen, AOSP spelling.
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.emergency",
            "com.android.incallui",
            // OEM spellings. The resolved set normally covers these, but resolution needs
            // package visibility and a TelecomManager that answers; a fallback missing a
            // Samsung name leaves that image blocking its own Phone app.
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.samsung.android.phone",
            "com.motorola.dialer",
            "com.motorola.incallui",
            "com.miui.incall",
            "com.android.mms",
            // Emergency information and the lock-screen emergency dialer live in System UI.
            "com.android.systemui",
            // Default messaging apps: Text-to-911, 988 and 741741.
            "com.android.messaging",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms.service",
            // Storage Access Framework document picker: required for graduation archive
            // export, diary/proof self-export, and Sneakernet offline bundle sync.
            "com.android.documentsui",
            "com.google.android.documentsui",
        )

    /** True when [packageName] is one of the ways out. */
    fun isUnblockable(packageName: String): Boolean = packageName.isNotBlank() && packageName in EMERGENCY_PACKAGES

    /**
     * The floor plus whatever this device resolved for itself (its dialer, its in-call
     * screen). Additive on purpose: a resolver that comes back empty must not shrink the
     * floor to nothing.
     */
    fun unblockablePackages(resolved: Set<String> = emptySet()): Set<String> = EMERGENCY_PACKAGES + resolved

    /** The names in [packages] that a policy must not be allowed to hide or suspend. */
    fun refused(packages: Iterable<String>): Set<String> = packages.filter(::isUnblockable).toSet()

    /** Refusal against the complete floor, including packages resolved on this OEM image. */
    fun refused(
        packages: Iterable<String>,
        unblockable: Set<String>,
    ): Set<String> = packages.filter { it.isNotBlank() && it in unblockable }.toSet()

    /** The names in [packages] a policy may act on: the floor, minus nothing. */
    fun permitted(packages: Iterable<String>): Set<String> {
        val allowed = packages.filterNot(::isUnblockable).filter(String::isNotBlank)
        return allowed.toSet()
    }

    /** Policy targets that remain after the fixed and device-resolved safety floor. */
    fun permitted(
        packages: Iterable<String>,
        unblockable: Set<String>,
    ): Set<String> = packages.filter { it.isNotBlank() && it !in unblockable }.toSet()
}
