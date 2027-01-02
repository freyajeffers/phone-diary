package com.jeffers.phonediary.guard

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.admin.DeviceOwnerScheduleReceiver
import com.jeffers.phonediary.apps.AppEventReceiver
import com.jeffers.phonediary.apps.NewAppReceiver
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.location.PlaceGeofenceReceiver
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies that guard work, policy-heavy watchdogs/reconcilers, broadcast receivers,
 * notification collection, and migrated UI callers execute storage access off the Android
 * main thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuardBackgroundExecutorTest {
    @Test
    fun `AppGuardService owns a dedicated pd-guard-worker executor and shuts it down cleanly`() {
        val src = codeOnly(mainSource("java/com/jeffers/phonediary/guard/AppGuardService.kt"))

        assertTrue(
            "AppGuardService must name its worker thread pd-guard-worker",
            src.contains("pd-guard-worker"),
        )
        assertTrue(
            "AppGuardService must serialize guard state on guardExecutor",
            src.contains("guardExecutor.execute"),
        )
        assertTrue(
            "AppGuardService must capture window snapshots on the main looper before handing off",
            src.contains("snapshotWindowsOnMain()"),
        )
        assertTrue(
            "AppGuardService must dispatch BlockActivity startActivity back to the main looper",
            src.contains("tickHandler.post"),
        )
        assertTrue(
            "AppGuardService.onDestroy must flush endCurrent and sidePanes.closeAll with bounded timeout",
            src.contains("guardExecutor.shutdown()") && src.contains("awaitTermination("),
        )
    }

    @Test
    fun `LimitsWatchdog and DeviceOwnerPackageController hoist PolicyStore reads`() {
        val watchdog = codeOnly(mainSource("java/com/jeffers/phonediary/limits/LimitsWatchdog.kt"))
        assertTrue(
            "LimitsWatchdog must hoist PolicyStore.load() into a single snapshot per refresh",
            watchdog.contains("loadPolicySnapshot") &&
                watchdog.contains("PolicyStore.rulesFromBody") &&
                watchdog.contains("PolicyStore.pauseScopeFromBody") &&
                watchdog.contains("PolicyStore.requiredCategoriesFromBody"),
        )

        val governance = codeOnly(mainSource("java/com/jeffers/phonediary/admin/DeviceOwnerGovernance.kt"))
        assertTrue(
            "DeviceOwnerGovernance must hoist PolicyStore.load() outside per-package loops",
            governance.contains("PolicyStore.managedPackagesFromBody") &&
                governance.contains("PolicyStore.pauseScopeFromBody") &&
                governance.contains("PolicyStore.rulesFromBody"),
        )
    }

    @Test
    fun `ScreenStateReceiver dispatches work off the main thread via goAsync`() {
        assertSame(Looper.getMainLooper().thread, Thread.currentThread())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val workerThread = AtomicReference<Thread?>()
        val latch = CountDownLatch(1)
        val receiver =
            ScreenStateReceiver(
                onAction = {
                    workerThread.set(Thread.currentThread())
                    latch.countDown()
                },
            )

        receiver.onReceive(context, Intent(Intent.ACTION_SCREEN_OFF))
        assertTrue(
            "ScreenStateReceiver must complete off-main-thread callback within timeout",
            latch.await(5, TimeUnit.SECONDS),
        )
        assertNotSame(
            "ScreenStateReceiver must not execute PolicyStore/EventStore work on the main thread",
            Looper.getMainLooper().thread,
            workerThread.get(),
        )
    }

    @Test
    fun `migrated broadcast receivers do not execute Room queries on the main thread`() {
        assertSame(Looper.getMainLooper().thread, Thread.currentThread())
        val context = ApplicationProvider.getApplicationContext<Context>()

        val packageIntent =
            Intent(Intent.ACTION_PACKAGE_ADDED, Uri.parse("package:com.example.sample"))
                .putExtra(Intent.EXTRA_REPLACING, false)
        AppEventReceiver().onReceive(context, packageIntent)
        NewAppReceiver().onReceive(context, packageIntent)
        PlaceGeofenceReceiver().onReceive(context, Intent("com.jeffers.phonediary.GEOFENCE_EVENT"))
        DeviceOwnerScheduleReceiver().onReceive(context, Intent("com.jeffers.phonediary.FOCUS_TICK"))

        val receivers =
            listOf(
                mainSource("java/com/jeffers/phonediary/apps/AppEventReceiver.kt"),
                mainSource("java/com/jeffers/phonediary/apps/NewAppReceiver.kt"),
                mainSource("java/com/jeffers/phonediary/location/PlaceGeofenceReceiver.kt"),
                mainSource("java/com/jeffers/phonediary/guard/ScreenStateReceiver.kt"),
                mainSource("java/com/jeffers/phonediary/admin/DeviceOwnerScheduleCoordinator.kt"),
                mainSource("java/com/jeffers/phonediary/admin/PhoneDiaryAdmin.kt"),
            )
        for (source in receivers) {
            val code = codeOnly(source)
            assertTrue("receiver must use goAsync()", code.contains("goAsync()"))
            assertTrue("receiver must dispatch to Dispatchers.IO", code.contains("Dispatchers.IO"))
            assertTrue("receiver must finish PendingResult", code.contains("pending?.finish()"))
        }

        val userSpaceAdmin = codeOnly(mainSource("java/com/jeffers/phonediary/admin/UserSpaceAdmin.kt"))
        val adminReceipts = codeOnly(mainSource("java/com/jeffers/phonediary/admin/AdminReceipts.kt"))
        assertTrue("UserSpaceAdmin must use goAsync()", userSpaceAdmin.contains("goAsync()"))
        assertTrue("AdminReceipts must dispatch to Dispatchers.IO", adminReceipts.contains("Dispatchers.IO"))
        assertTrue("AdminReceipts must finish PendingResult", adminReceipts.contains("pending?.finish()"))
    }

    @Test
    fun `migrated UI screens and services offload storage reads and writes from the main thread`() {
        val ioFiles =
            mapOf(
                "LimitsSection.kt" to mainSource("java/com/jeffers/phonediary/guard/LimitsSection.kt"),
                "ConsentAccessSection.kt" to mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt"),
                "PairedHomeTab.kt" to mainSource("java/com/jeffers/phonediary/screens/PairedHomeTab.kt"),
                "ChildReceipt.kt" to mainSource("java/com/jeffers/phonediary/screens/ChildReceipt.kt"),
                "CaptureLogActivity.kt" to mainSource("java/com/jeffers/phonediary/CaptureLogActivity.kt"),
                "UserSpaceAdminSection.kt" to mainSource("java/com/jeffers/phonediary/screens/UserSpaceAdminSection.kt"),
                "MainActivity.kt" to mainSource("java/com/jeffers/phonediary/MainActivity.kt"),
                "GraduationExportActivity.kt" to mainSource("java/com/jeffers/phonediary/admin/GraduationExportActivity.kt"),
                "SelfUpdateInstallReceiver.kt" to mainSource("java/com/jeffers/phonediary/update/SelfUpdateInstallReceiver.kt"),
            )
        for ((name, source) in ioFiles) {
            assertTrue(
                "$name must offload storage access onto Dispatchers.IO",
                codeOnly(source).contains("Dispatchers.IO"),
            )
        }

        val notificationCollector =
            codeOnly(mainSource("java/com/jeffers/phonediary/notifications/NotificationCollector.kt"))
        assertTrue(
            "NotificationCollector must use a dedicated background executor",
            notificationCollector.contains("pd-notif-collector"),
        )
        assertTrue(
            "NotificationCollector must shut down its executor in onDestroy",
            notificationCollector.contains("collectorExecutor.shutdown()"),
        )

        val voiceCheckIn = codeOnly(mainSource("java/com/jeffers/phonediary/media/VoiceCheckInService.kt"))
        assertTrue(
            "VoiceCheckInService must use a dedicated background executor",
            voiceCheckIn.contains("pd-voice-checkin"),
        )
        assertTrue(
            "VoiceCheckInService must shut down its executor in onDestroy",
            voiceCheckIn.contains("workerExecutor.shutdown()"),
        )

        val compliance =
            codeOnly(mainSource("java/com/jeffers/phonediary/admin/PolicyComplianceActivity.kt"))
        assertTrue(
            "PolicyComplianceActivity must move enrollment/policy work off the main thread",
            compliance.contains("runOnUiThread"),
        )
        assertFalse(
            "PolicyComplianceActivity must not leave PolicyStore unguarded on UI thread",
            compliance.contains("allowMainThreadQueries"),
        )
    }
}
