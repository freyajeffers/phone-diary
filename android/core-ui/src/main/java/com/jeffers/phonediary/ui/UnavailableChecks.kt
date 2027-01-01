package com.jeffers.phonediary.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/** How many unreadable checks the status screen names before summarising the rest. */
const val UNAVAILABLE_CHECK_LIMIT = 10

/**
 * Structured representation of unreadable device-owner status checks so pure JVM logic stays
 * decoupled from Android string resource formatting.
 */
sealed interface UnavailableChecksSummary {
    data object Unknown : UnavailableChecksSummary

    data class Complete(
        val named: String,
    ) : UnavailableChecksSummary

    data class Truncated(
        val named: String,
        val remainingCount: Int,
        val totalCount: Int,
        val classes: String,
    ) : UnavailableChecksSummary
}

/**
 * Bounds the list of checks that could not be read.
 *
 * A phone with a large inventory can fail dozens of reads — the 0.6.3 acceptance run listed
 * sixty-nine `suspended:<package>` entries — and a paragraph that long is unreadable on a
 * phone screen. The first [limit] are named, then how many are left and which classes (the
 * text before ':') they belong to, so a count can never hide what kind of read failed.
 */
fun summarizeUnavailableChecks(
    errors: List<String>,
    limit: Int = UNAVAILABLE_CHECK_LIMIT,
): UnavailableChecksSummary {
    if (errors.isEmpty()) return UnavailableChecksSummary.Unknown
    val named = errors.take(limit).joinToString()
    if (errors.size <= limit) return UnavailableChecksSummary.Complete(named)
    val classes =
        errors
            .map { error -> error.substringBefore(':') }
            .distinct()
            .sorted()
            .joinToString()
    return UnavailableChecksSummary.Truncated(
        named = named,
        remainingCount = errors.size - limit,
        totalCount = errors.size,
        classes = classes,
    )
}

/** Pure English formatting for JVM callers and tests. */
fun unavailableChecksLabel(
    errors: List<String>,
    limit: Int = UNAVAILABLE_CHECK_LIMIT,
): String =
    when (val summary = summarizeUnavailableChecks(errors, limit)) {
        UnavailableChecksSummary.Unknown -> "unknown"
        is UnavailableChecksSummary.Complete -> summary.named
        is UnavailableChecksSummary.Truncated ->
            "${summary.named} … and ${summary.remainingCount} more (${summary.totalCount} checks: ${summary.classes})"
    }

/** Localized summary of unreadable checks for Compose UI callers. */
@Composable
fun unavailableChecksText(
    errors: List<String>,
    limit: Int = UNAVAILABLE_CHECK_LIMIT,
): String =
    when (val summary = summarizeUnavailableChecks(errors, limit)) {
        UnavailableChecksSummary.Unknown -> stringResource(R.string.unavailable_checks_unknown)
        is UnavailableChecksSummary.Complete -> summary.named
        is UnavailableChecksSummary.Truncated ->
            stringResource(
                R.string.unavailable_checks_truncated,
                summary.named,
                summary.remainingCount,
                summary.totalCount,
                summary.classes,
            )
    }
