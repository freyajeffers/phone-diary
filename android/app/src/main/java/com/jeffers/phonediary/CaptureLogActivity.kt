package com.jeffers.phonediary

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.security.SecureWindow
import com.jeffers.phonediary.ui.AppSurface
import com.jeffers.phonediary.ui.LocaleTime
import com.jeffers.phonediary.ui.PdEmptyState
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import com.jeffers.phonediary.ui.SectionHeading
import com.jeffers.phonediary.ui.rememberPhoneDiaryThemeMode

/** PIN-free, read-only receipt of metadata the phone has recorded. */
class CaptureLogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        SecureWindow.apply(this)
        setContent {
            val themeMode = rememberPhoneDiaryThemeMode()
            PhoneDiaryTheme(mode = themeMode) {
                AppSurface {
                    val records = remember { CaptureLog.forContext(this@CaptureLogActivity).all() }
                    Column(Modifier.fillMaxSize().padding(PhoneDiarySpacing.Xl)) {
                        SectionHeading(
                            text = stringResource(R.string.capture_log_title),
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            text = stringResource(R.string.capture_log_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = PhoneDiarySpacing.Sm, bottom = PhoneDiarySpacing.Lg),
                        )
                        if (records.isEmpty()) {
                            PdEmptyState(
                                illustration = com.jeffers.phonediary.ui.R.drawable.ill_pd_quiet_day,
                                title = stringResource(R.string.capture_log_empty_title),
                                body = stringResource(R.string.capture_log_empty_body),
                            )
                        } else {
                            LazyColumn {
                                items(records.take(30)) { record ->
                                    val label = record.label.ifBlank { CaptureLog.word(record.type) }
                                    val verb = CaptureLog.verb(record.type)
                                    Text(
                                        text =
                                            "${LocaleTime.short(record.at)}  " +
                                                if (verb.isBlank()) label else "$verb $label",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(vertical = PhoneDiarySpacing.Xs),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
