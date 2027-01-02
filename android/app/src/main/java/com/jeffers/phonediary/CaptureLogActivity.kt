package com.jeffers.phonediary

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.security.SecureWindow
import com.jeffers.phonediary.ui.AppSurface
import com.jeffers.phonediary.ui.LocaleTime

/** PIN-free, read-only receipt of metadata the phone has recorded. */
class CaptureLogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecureWindow.apply(this)
        setContent {
            AppSurface {
                val records = remember { CaptureLog.forContext(this@CaptureLogActivity).all() }
                Column(Modifier.fillMaxSize().padding(24.dp)) {
                    Text(stringResource(R.string.capture_log_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        stringResource(R.string.capture_log_intro),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                    )
                    LazyColumn {
                        items(records.take(30)) { record ->
                            val label = record.label.ifBlank { CaptureLog.word(record.type) }
                            val verb = CaptureLog.verb(record.type)
                            val detail = if (verb.isBlank()) label else "$verb $label"
                            Text(
                                stringResource(R.string.capture_log_row, LocaleTime.short(record.at), detail),
                                modifier = Modifier.padding(vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
