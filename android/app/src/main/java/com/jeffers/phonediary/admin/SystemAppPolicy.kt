package com.jeffers.phonediary.admin

/** Pure target selection for configured system-app restoration. */
object SystemAppPolicy {
    fun enableTargets(
        configured: Set<String>,
        applicationId: String,
    ): Set<String> =
        configured
            .asSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && it != applicationId }
            .toSet()
}
