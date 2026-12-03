package com.jeffers.phonediary

/**
 * Returns the forward-only action shown for a consent category.
 *
 * An enabled category has no local action that can revoke consent. A missing
 * native grant is remediated in Android settings; a granted native capability
 * still requires the explicit collection opt-in.
 */
internal fun consentActionLabels(
    serverEnabled: Boolean,
    optedIn: Boolean,
    capabilityState: String,
): List<String> {
    if (serverEnabled && optedIn && capabilityState == "granted") return emptyList()
    return listOf(if (capabilityState == "granted") "Enable collection" else "Allow in Android")
}
