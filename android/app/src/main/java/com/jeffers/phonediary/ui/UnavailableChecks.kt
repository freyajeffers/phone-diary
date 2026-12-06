package com.jeffers.phonediary.ui

/** How many unreadable checks the status screen names before summarising the rest. */
internal const val UNAVAILABLE_CHECK_LIMIT = 10

/**
 * Bounds the list of checks that could not be read.
 *
 * A phone with a large inventory can fail dozens of reads — the 0.6.3 acceptance run listed
 * sixty-nine `suspended:<package>` entries — and a paragraph that long is unreadable on a
 * phone screen. The first [limit] are named, then how many are left and which classes (the
 * text before ':') they belong to, so a count can never hide what kind of read failed.
 */
internal fun unavailableChecksLabel(
    errors: List<String>,
    limit: Int = UNAVAILABLE_CHECK_LIMIT,
): String {
    if (errors.isEmpty()) return "unknown"
    val named = errors.take(limit).joinToString()
    if (errors.size <= limit) return named
    val classes =
        errors
            .map { error -> error.substringBefore(':') }
            .distinct()
            .sorted()
            .joinToString()
    return "$named … and ${errors.size - limit} more (${errors.size} checks: $classes)"
}
