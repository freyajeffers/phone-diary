package com.jeffers.phonediary.media

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jeffers.phonediary.screens.SecureDialogWindow
import com.jeffers.phonediary.screens.secureDialogProperties
import java.util.concurrent.Executors

/**
 * A full-screen sheet that scans one QR square and hands back its text.
 *
 * What it is for: a parent shows a pairing, restore or recovery code on the portal, and
 * the person holding this phone points it at the screen instead of typing the code by
 * hand. Whether a square is acted on is the caller's decision: the restore sheet fills a
 * field and stops, while the setup sheet starts pairing on a good one.
 *
 * The camera is released when the sheet leaves composition ([DisposableEffect] unbinds
 * the provider), because a preview left running behind the setup screen is a camera light
 * nobody asked for. [onText] fires once per distinct square: [QrFrameReader] does not
 * repeat one that stays in view, and keeps looking after a square the caller refused.
 */
@Composable
fun QrScanSheet(
    onText: (String) -> Unit,
    onDismiss: () -> Unit,
    /** What a good square will do, when it is not only filling a field. */
    note: String = "The code fills the field. Nothing is paired or recovered until you press the button there.",
    /** Why the last square was refused; empty until one is. */
    error: String = "",
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    // One analysis thread owned by this sheet, shut down when it leaves composition: a
    // new executor per creation and no owner left the thread running behind the screen.
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { ProcessCameraProvider.getInstance(context).get().unbindAll() }
            runCatching { executor.shutdownNow() }
        }
    }
    var granted by
        remember {
            mutableStateOf(
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED,
            )
        }
    var asked by remember { mutableStateOf(false) }
    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            granted = allowed
            asked = true
        }

    // Asked on first show rather than from the caller: the permission belongs to the
    // camera being opened, and a denial has to leave the typed field in place.
    LaunchedEffect(Unit) {
        if (!granted) request.launch(Manifest.permission.CAMERA)
    }

    if (!granted && asked) {
        AlertDialog(
            onDismissRequest = onDismiss,
            properties = secureDialogProperties(),
            title = { Text("Camera access is off") },
            text = {
                Text(
                    "The app can't open the camera to scan a code. Allow camera access for " +
                        "Phone Diary in Settings, or type the code instead.",
                )
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Type the code instead") } },
        )
        SecureDialogWindow()
        return
    }
    if (!granted) return

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val maxOverlayHeight = maxHeight * OVERLAY_MAX_HEIGHT_FRACTION
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { viewContext ->
                val previewView = PreviewView(viewContext)
                val providerFuture = ProcessCameraProvider.getInstance(viewContext)
                providerFuture.addListener(
                    {
                        val provider = providerFuture.get()
                        val preview =
                            Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                        val analysis =
                            ImageAnalysis
                                .Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                                .also {
                                    it.setAnalyzer(
                                        executor,
                                        QrFrameReader { text -> previewView.post { onText(text) } },
                                    )
                                }
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis,
                        )
                    },
                    ContextCompat.getMainExecutor(viewContext),
                )
                previewView
            },
        )
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = MaterialTheme.shapes.medium,
        ) {
            Column(
                modifier =
                    Modifier
                        .heightIn(max = maxOverlayHeight)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Point the camera at the code on the parent's screen.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (error.isNotEmpty()) {
                    // The square was read but refused, so the sheet stays open: the camera
                    // is still pointed at the parent's screen, and the sentence says which
                    // part of it was wrong.
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                TextButton(onClick = onDismiss) { Text("Type the code instead") }
            }
        }
    }
}

/** Keep the instruction card bounded so the camera preview and dismiss button stay reachable. */
private const val OVERLAY_MAX_HEIGHT_FRACTION = 0.6f
