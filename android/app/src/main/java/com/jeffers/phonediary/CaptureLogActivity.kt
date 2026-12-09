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
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.ui.AppSurface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** PIN-free, read-only receipt of metadata the phone has recorded. */
class CaptureLogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AppSurface {
                val records = remember { CaptureLog.forContext(this@CaptureLogActivity).all() }
                val format = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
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
                                "${format.format(Date(record.at))}  ${if (verb.isBlank()) label else "$verb $label"}",
                                modifier = Modifier.padding(vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
