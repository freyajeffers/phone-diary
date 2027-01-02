package com.jeffers.phonediary.screens

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.DiaryExport
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.ExportRow
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.exportDeviceEventsPage
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.SectionHeading
import com.jeffers.phonediary.ui.SummaryBlock
import com.jeffers.phonediary.ui.summarySpeech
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
    unknownDateHeading: String = "Unknown date",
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
            heading = date?.format(formatter) ?: unknownDateHeading,
            rows = list,
        )
    }
}

internal fun formatDiaryEventType(eventType: String): String {
    val normalized = eventType.trim()
    if (normalized.isEmpty()) return ""
    val verb = CaptureLog.verb(normalized)
    if (verb.isNotEmpty()) return verb.lowercase(Locale.ROOT)
    val mappedWord = CaptureLog.word(normalized)
    if (mappedWord != "other activity") return CaptureLog.phrase(mappedWord, 1)
    return normalized
        .replace('_', ' ')
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")
}

private fun diaryHistoryPreview(row: ExportRow): String =
    row.text
        ?.trim()
        .orEmpty()
        .take(MAX_PREVIEW_TEXT)

internal fun diaryHistoryRowSpeech(
    row: ExportRow,
    timeText: String,
): String {
    val eventLabel = formatDiaryEventType(row.eventType)
    val subject =
        row.label?.takeIf { it.isNotBlank() }
            ?: row.packageName?.takeIf { it.isNotBlank() }
            ?: row.title?.takeIf { it.isNotBlank() }
            ?: eventLabel
    val preview = diaryHistoryPreview(row)
    return summarySpeech(
        timeText,
        subject,
        if (subject == eventLabel) "" else eventLabel,
        preview,
    )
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

    val unknownDateHeading = stringResource(R.string.diary_history_unknown_date)
    PdCard(title = stringResource(R.string.diary_history_title)) {
        Text(
            stringResource(R.string.diary_history_subtitle),
            style = MaterialTheme.typography.bodySmall,
        )
        PdActionFlow {
            PdSecondaryButton(
                label =
                    stringResource(
                        if (loaded) {
                            R.string.diary_history_refresh_action
                        } else {
                            R.string.diary_history_load_action
                        },
                    ),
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
                    label = stringResource(R.string.diary_history_load_earlier_action),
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
            PdCalloutBox(
                sentence = stringResource(R.string.diary_history_loading),
                tone = PdBadgeTone.Neutral,
                announce = true,
            )
        }
        error?.let { msg ->
            PdCalloutBox(
                sentence = msg,
                tone = PdBadgeTone.Bad,
                announce = true,
            )
        }
        if (loaded && rows.isEmpty() && !loading) {
            PdCalloutBox(
                sentence = stringResource(R.string.diary_history_empty_window),
                tone = PdBadgeTone.Neutral,
                announce = true,
            )
        }
        if (rows.isNotEmpty()) {
            val dayGroups =
                remember(rows, unknownDateHeading) {
                    groupDiaryHistoryByDay(rows, zoneId, unknownDateHeading)
                }
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
            ) {
                dayGroups.forEach { group ->
                    SectionHeading(
                        text = "${group.heading} (${group.rows.size})",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.padding(top = PhoneDiarySpacing.Xs),
                    )
                    HorizontalDivider()
                    group.rows.forEach { row ->
                        val eventLabel = formatDiaryEventType(row.eventType)
                        val subject =
                            row.label?.takeIf { it.isNotBlank() }
                                ?: row.packageName?.takeIf { it.isNotBlank() }
                                ?: row.title?.takeIf { it.isNotBlank() }
                                ?: eventLabel
                        val timeText = formatHistoryTime(row.observedAt, zoneId)
                        val preview = diaryHistoryPreview(row)
                        val headerLine =
                            if (eventLabel.isNotEmpty() && subject != eventLabel) {
                                "$timeText · $subject ($eventLabel)"
                            } else {
                                "$timeText · $subject"
                            }
                        SummaryBlock(
                            speech = diaryHistoryRowSpeech(row, timeText),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = headerLine,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (preview.isNotEmpty()) {
                                Text(
                                    text = preview,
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
