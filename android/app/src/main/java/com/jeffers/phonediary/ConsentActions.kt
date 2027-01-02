package com.jeffers.phonediary

/**
 * The forward-only action shown for a consent category.
 *
 * A category has exactly one forward step: grant the Android access, then opt in. An enabled
 * category has no *forward* action left, so this returns none — but that is not the same as
 * having no action at all: [localStopOffered] is the local, immediate stop added for
 * R10-ADV8-02, and it is deliberately a separate decision so neither rule can be satisfied by
 * accident of the other.
 */
internal fun consentActionLabels(
    serverEnabled: Boolean,
    optedIn: Boolean,
    capabilityState: String,
): List<String> {
    // An unavailable capability has no Android action the screen can fulfill. Keep the status
    // visible, but do not offer a button that can only fail or accidentally change consent.
    if (capabilityState == "unavailable") return emptyList()
    if (serverEnabled && optedIn && capabilityState == "granted") return emptyList()
    return listOf(if (capabilityState == "granted") "Enable collection" else "Allow in Android")
}

/**
 * Whether the screen offers to stop this category on the phone itself (R10-ADV8-02).
 *
 * Opting in is a decision the person holding the phone can take back without anyone's
 * permission: a signed policy is a parent's request, and consent that cannot be withdrawn is
 * not consent. The stop is local — it withdraws the opt-in this phone reads through
 * `CollectionGate`, so collection ends on the next event whether or not the server has been
 * told. The family's own record is theirs to change; that is a different control, on a
 * different device, and this screen does not pretend otherwise.
 *
 * Offered only where there is something to stop: on a category this phone opted in to.
 */
internal fun localStopOffered(optedIn: Boolean): Boolean = optedIn

/** The sentence a local stop answers with, so the screen and its tests agree. */
internal const val LOCAL_STOP_LABEL: String = "Stop on this phone"

/**
 * What a local stop means, in the words the screen shows.
 *
 * It says both halves plainly: collection on this phone has stopped, and the family's record
 * has not changed. A child who is told only the first half would believe her family had been
 * told; one told only the second would believe nothing had happened.
 */
internal const val LOCAL_STOP_NOTICE: String =
    "Collection of this category has stopped on this phone. Your family's record still shows it " +
        "as enabled until they change it in the portal."
