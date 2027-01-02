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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CaptureRecord
import com.jeffers.phonediary.security.SecureWindow
import com.jeffers.phonediary.ui.AppSurface
import com.jeffers.phonediary.ui.LocaleTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** PIN-free, read-only receipt of metadata the phone has recorded. */
class CaptureLogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecureWindow.apply(this)
        setContent {
            AppSurface {
                var records by remember { mutableStateOf<List<CaptureRecord>>(emptyList()) }
                LaunchedEffect(Unit) {
                    records =
                        withContext(Dispatchers.IO) {
                            runCatching { CaptureLog.forContext(applicationContext).all() }.getOrDefault(emptyList())
                        }
                }
                Column(Modifier.fillMaxSize().padding(24.dp)) {
                    Text("What this phone has recorded", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "This list shows categories and times only. It never shows message words, calls, or numbers.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                    )
                    LazyColumn {
                        items(records.take(30)) { record ->
                            val label = record.label.ifBlank { CaptureLog.word(record.type) }
                            val verb = CaptureLog.verb(record.type)
                            Text(
                                "${LocaleTime.short(record.at)}  ${if (verb.isBlank()) label else "$verb $label"}",
                                modifier = Modifier.padding(vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
