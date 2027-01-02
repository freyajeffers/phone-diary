package com.jeffers.phonediary.screens

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.DiaryExport
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.ExportRow
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.exportDeviceEventsPage
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

private const val HISTORY_WINDOW_DAYS = 7L
private const val HISTORY_PAGE_LIMIT = 500
private const val MAX_PAGES_PER_WINDOW = 20
private const val MAX_PREVIEW_TEXT = 160

internal data class DiaryDayGroup(
    val date: LocalDate?,
    val heading: String,
    val rows: List<ExportRow>,
)

internal fun groupDiaryHistoryByDay(
    rows: List<ExportRow>,
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<DiaryDayGroup> {
    if (rows.isEmpty()) return emptyList()
    val formatter = DateTimeFormatter.ofPattern("EEEE, MMM d, yyyy", Locale.getDefault())
    val sorted = rows.sortedByDescending { it.observedAt }
    val grouped = LinkedHashMap<LocalDate?, MutableList<ExportRow>>()
    for (row in sorted) {
        val localDate =
            runCatching { Instant.parse(row.observedAt).atZone(zoneId).toLocalDate() }.getOrNull()
        grouped.getOrPut(localDate) { mutableListOf() }.add(row)
    }
    return grouped.entries.map { (date, list) ->
        DiaryDayGroup(
            date = date,
            heading = date?.format(formatter) ?: "Unknown date",
            rows = list,
        )
    }
}

private fun formatHistoryTime(
    iso: String,
    zoneId: ZoneId,
): String {
    val formatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(Locale.getDefault())
    return runCatching { Instant.parse(iso).atZone(zoneId).format(formatter) }.getOrDefault(iso)
}

@Composable
internal fun DiaryHistoryCard(enrollment: Enrollment) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zoneId = remember { ZoneId.systemDefault() }
    var rows by remember { mutableStateOf<List<ExportRow>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var windowEnd by remember { mutableStateOf(Instant.now()) }
    var reachedBeginning by remember { mutableStateOf(false) }

    fun loadWindow(
        from: Instant,
        to: Instant,
        append: Boolean,
    ) {
        loading = true
        error = null
        scope.launch {
            val outcome =
                withContext(Dispatchers.IO) {
                    runCatching {
                        fetchDiaryHistoryWindow(
                            context = context,
                            enrollment = enrollment,
                            from = from,
                            to = to,
                        )
                    }
                }
            outcome.fold(
                onSuccess = { fetchedRows ->
                    val merged =
                        if (append) {
                            (rows + fetchedRows).distinctBy { row ->
                                row.eventId.ifBlank { "${row.observedAt}:${row.eventType}" }
                            }
                        } else {
                            fetchedRows.distinctBy { row ->
                                row.eventId.ifBlank { "${row.observedAt}:${row.eventType}" }
                            }
                        }
                    rows = merged
                    loaded = true
                    windowEnd = from
                    if (!from.isAfter(DiaryExport.ALL_DIARY_START)) {
                        reachedBeginning = true
                    }
                },
                onFailure = { err ->
                    error = ErrorText.forExport(err)
                },
            )
            loading = false
        }
    }

    PdCard(title = "Full diary history (by day)") {
        Text(
            stringResource(R.string.diary_history_intro),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm)) {
            PdSecondaryButton(
                label = if (loaded) "Refresh recent days" else "Load diary history",
                enabled = !loading,
                onClick = {
                    val now = Instant.now()
                    reachedBeginning = false
                    loadWindow(
                        from = now.minus(HISTORY_WINDOW_DAYS, ChronoUnit.DAYS),
                        to = now,
                        append = false,
                    )
                },
            )
            if (loaded && !reachedBeginning) {
                PdSecondaryButton(
                    label = "Load earlier days",
                    enabled = !loading,
                    onClick = {
                        val nextFrom =
                            maxOf(
                                windowEnd.minus(HISTORY_WINDOW_DAYS, ChronoUnit.DAYS),
                                DiaryExport.ALL_DIARY_START,
                            )
                        loadWindow(from = nextFrom, to = windowEnd, append = true)
                    },
                )
            }
        }
        if (loading) {
            Text(stringResource(R.string.diary_history_loading), style = MaterialTheme.typography.bodySmall)
        }
        error?.let { msg ->
            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        if (loaded && rows.isEmpty() && !loading) {
            Text(
                stringResource(R.string.diary_history_empty),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (rows.isNotEmpty()) {
            val dayGroups = remember(rows) { groupDiaryHistoryByDay(rows, zoneId) }
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
            ) {
                dayGroups.forEach { group ->
                    Text(
                        text = stringResource(R.string.diary_history_day_heading, group.heading, group.rows.size),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = PhoneDiarySpacing.Xs),
                    )
                    HorizontalDivider()
                    group.rows.forEach { row ->
                        val subject = row.label ?: row.packageName ?: row.title ?: row.eventType
                        val timeText = formatHistoryTime(row.observedAt, zoneId)
                        Text(
                            text = stringResource(R.string.diary_history_row_summary, timeText, subject, row.eventType),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        val preview = row.text?.trim().orEmpty()
                        if (preview.isNotEmpty()) {
                            Text(
                                text = preview.take(MAX_PREVIEW_TEXT),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun fetchDiaryHistoryWindow(
    context: Context,
    enrollment: Enrollment,
    from: Instant,
    to: Instant,
): List<ExportRow> {
    val api =
        PhoneDiaryApi(
            BuildConfig.SUPABASE_URL,
            BuildConfig.SUPABASE_ANON_KEY,
        )
    api.restoreSession(enrollment.toSession())
    api.persistSessionTo(DeviceStore(context))
    val collected = mutableListOf<ExportRow>()
    var afterObservedAt: String? = null
    var afterEventId: String? = null
    var pageIndex = 0
    var hasMore = true
    while (pageIndex < MAX_PAGES_PER_WINDOW && hasMore) {
        val pageRows =
            api.exportDeviceEventsPage(
                from = from,
                to = to,
                limit = HISTORY_PAGE_LIMIT,
                afterObservedAt = afterObservedAt,
                afterEventId = afterEventId,
            )
        collected.addAll(pageRows)
        val last = pageRows.lastOrNull()
        val nextObserved = last?.observedAt?.takeIf { it.isNotBlank() }
        val nextEventId = last?.eventId?.takeIf { it.isNotBlank() }
        val advanced =
            pageRows.size >= HISTORY_PAGE_LIMIT &&
                nextObserved != null &&
                nextEventId != null &&
                (nextObserved != afterObservedAt || nextEventId != afterEventId)
        if (advanced) {
            afterObservedAt = nextObserved
            afterEventId = nextEventId
            pageIndex++
        } else {
            hasMore = false
        }
    }
    return collected.toList()
}
