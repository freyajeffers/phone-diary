package com.jeffers.phonediary.screens

// The Diary page's audit: every row this phone keeps, checked, in words a person can read.
//
// The receipt above it answers "what has been recorded". This answers the harder question a
// child is entitled to ask about their own phone -- "how do I know that is all of it, and that
// nobody edited it" -- and it answers by showing the arithmetic rather than a badge:
//
//  * a summary at the top, in one sentence ("412 events, 412 intact, 0 broken, chain
//    continuous from #1 to #412"), with a glyph and a word for each state so nothing is said
//    by colour alone;
//  * one row per stored row of every table, each with a plain sentence, a filter, and a
//    "Show details" that expands to every column and every payload key, verbatim, unknown
//    keys included;
//  * a "Verify everything" action that re-reads the database and re-runs every check;
//  * an export of the whole report as JSON and as text, so a person can hand it to someone
//    outside the family and that someone can redo the checks without this app.
//
// Nothing leaves the phone except that export, which the child starts. The audit itself is a
// read of the local encrypted store and makes no network call.

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorTextUserErrorMapper
import com.jeffers.phonediary.ui.AsyncStateContainer
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.UiAsyncState
import com.jeffers.phonediary.ui.UserErrorMapper
import kotlinx.coroutines.launch

private const val AUDIT_LOAD_FAILURE = "The audit could not read this phone's diary. Try again in a moment."

@Composable
internal fun DiaryAuditCard(
    enrollment: Enrollment,
    modifier: Modifier = Modifier,
    errorMapper: UserErrorMapper = ErrorTextUserErrorMapper,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<UiAsyncState<DiaryAudit.Report>>(UiAsyncState.Loading) }
    var filter by remember { mutableStateOf(DiaryAudit.Filter.EVERYTHING) }
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }

    suspend fun run() {
        state = UiAsyncState.Loading
        state =
            readAudit(context, enrollment).fold(
                onSuccess = { UiAsyncState.Content(it) },
                onFailure = { error ->
                    UiAsyncState.Error(
                        message = errorMapper.message(error, AUDIT_LOAD_FAILURE),
                        tone = PdBadgeTone.Bad,
                    )
                },
            )
    }

    LaunchedEffect(enrollment.deviceId) { run() }

    PdCard(title = "What this phone is keeping -- checked", modifier = modifier) {
        val running = state.isLoading
        AuditIntro(
            running = running,
            onVerify = { scope.launch { run() } },
            canVerify = !running,
        )
        AsyncStateContainer(
            state = state,
            loadingLabel = "Checking this phone's diary",
            onRetry = { scope.launch { run() } },
        ) { report ->
            AuditSummary(report)
            AuditFilters(
                selected = filter,
                counts = { chosen -> report.filtered(chosen).size },
                onSelect = { filter = it },
            )
            AuditRows(
                rows = report.filtered(filter),
                expanded = expanded,
                onToggle = { key -> expanded = if (key in expanded) expanded - key else expanded + key },
            )
            AuditExport(report, enrollment, errorMapper = errorMapper)
        }
    }
}
