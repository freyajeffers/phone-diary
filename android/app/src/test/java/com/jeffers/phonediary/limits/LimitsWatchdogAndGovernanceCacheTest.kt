package com.jeffers.phonediary.limits

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.admin.DeviceOwnerPackageController
import com.jeffers.phonediary.admin.PhoneDiaryAdmin
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.EmergencyStopCollection
import com.jeffers.phonediary.data.EmergencyStopStore
import com.jeffers.phonediary.data.PauseScope
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.StoredPolicy
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
class LimitsWatchdogAndGovernanceCacheTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var database: PhoneDiaryDatabase
    private val policySelects = AtomicInteger(0)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "watchdog-gov-cache-${UUID.randomUUID()}.db"
        policySelects.set(0)
        database =
            Room
                .databaseBuilder(context, PhoneDiaryDatabase::class.java, dbName)
                .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
                .addMigrations(*DiaryDatabase.MIGRATIONS.toTypedArray())
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .allowMainThreadQueries()
                .setQueryCallback(
                    { sql, _ ->
                        val normalized = sql.trim().lowercase()
                        if (normalized.startsWith("select") && normalized.contains("from policy")) {
                            policySelects.incrementAndGet()
                        }
                    },
                    { runnable -> runnable.run() },
                ).build()
        database.openHelper.writableDatabase
        installTestDatabase(database)
    }

    @After
    fun tearDown() {
        DiaryDatabase.close()
        runCatching { database.close() }
        context.deleteDatabase(dbName)
        EmergencyStopCollection.fileFor(context).delete()
    }

    private fun installTestDatabase(db: PhoneDiaryDatabase) {
        val field = DiaryDatabase::class.java.getDeclaredField("cached")
        field.isAccessible = true
        field.set(DiaryDatabase, db)
        invalidatePolicyCache()
    }

    private fun invalidatePolicyCache() {
        val method =
            PolicyStore.Companion::class.java.declaredMethods.first {
                it.name.startsWith("invalidateCache")
            }
        method.isAccessible = true
        method.invoke(PolicyStore.Companion)
    }

    private fun invalidateGateCache() {
        val method =
            EmergencyStopStore.Companion::class.java.declaredMethods.first {
                it.name.startsWith("invalidateCache")
            }
        method.isAccessible = true
        method.invoke(EmergencyStopStore.Companion)
    }

    private fun gateDiskReads(): Long {
        val field = EmergencyStopStore::class.java.getDeclaredField("diskReads")
        field.isAccessible = true
        return (field.get(null) as AtomicLong).get()
    }

    private fun resetGateDiskReads() {
        val field = EmergencyStopStore::class.java.getDeclaredField("diskReads")
        field.isAccessible = true
        (field.get(null) as AtomicLong).set(0L)
    }

    private fun savePolicyWithCandidates(candidateCount: Int) {
        val appsJson =
            (1..candidateCount).joinToString(",") { index ->
                """{ "package": "com.example.app$index", "daily_budget_seconds": 1800 }"""
            }
        val body =
            """
            {
              "rules": {
                "apps": [$appsJson],
                "collection": { "required": ["usage", "screen_text"] },
                "pause": { "scope": "${PauseScope.MANAGED}" },
                "capture": { "app_open_seconds": 10, "screen_text_seconds": 10 },
                "device_owner": {
                  "enforcement_mode": "SUSPEND",
                  "bedtime": { "start": "21:00", "end": "07:00" }
                }
              }
            }
            """.trimIndent()
        PolicyStore(context).save(
            StoredPolicy(
                revision = 1,
                keyId = "k1",
                signingKeyPem = "pem",
                canonical = body,
                body = body,
                appliedAtEpochMillis = 1_700_000_000_000L,
            ),
        )
        policySelects.set(0)
    }

    @Test
    fun `LimitsWatchdog refresh loads policy at most once on cold cache and zero times in steady state`() {
        savePolicyWithCandidates(candidateCount = 10)

        LimitsWatchdog.refresh(context)
        assertEquals("first refresh should load policy once", 1, policySelects.get())

        repeat(20) {
            LimitsWatchdog.refresh(context)
        }
        assertEquals("steady-state refreshes should execute zero policy DB reads", 1, policySelects.get())
    }

    @Test
    fun `DeviceOwnerPackageController reconcile and reapplyIfNeeded load policy at most once regardless of candidate count`() {
        savePolicyWithCandidates(candidateCount = 25)
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        shadowOf(dpm).setDeviceOwner(ComponentName(context, PhoneDiaryAdmin::class.java))

        DeviceOwnerPackageController.reconcile(context)
        assertEquals("reconcile with 25 candidates must load policy at most once", 1, policySelects.get())

        DeviceOwnerPackageController.reapplyIfNeeded(context, "com.example.app1")
        assertEquals("warm reapplyIfNeeded must execute zero additional DB reads", 1, policySelects.get())

        invalidatePolicyCache()
        DeviceOwnerPackageController.reapplyIfNeeded(context, "com.example.app1")
        assertEquals("cold reapplyIfNeeded must load policy at most once", 2, policySelects.get())
    }

    @Test
    fun `benchmark 1000 simulated window switches and watchdog ticks compares uncached vs cached reads`() {
        savePolicyWithCandidates(candidateCount = 10)
        val gateFile = EmergencyStopCollection.fileFor(context)
        gateFile.writeText("")
        val iterations = 1_000

        // Uncached baseline: invalidate before every simulated cycle to measure uncached cost.
        policySelects.set(0)
        resetGateDiskReads()
        val uncachedStartNs = System.nanoTime()
        repeat(iterations) { index ->
            invalidatePolicyCache()
            invalidateGateCache()
            val pkg = "com.example.app${(index % 10) + 1}"
            val policy = PolicyStore(context)
            CollectionGateStore.isOpen(context)
            policy.requiredCategories()
            policy.capture()
            policy.rules()[pkg]
            policy.pauseScope()
            LimitsWatchdog.refresh(context)
        }
        val uncachedElapsedMs = (System.nanoTime() - uncachedStartNs) / 1_000_000.0
        val uncachedPolicyReads = policySelects.get()
        val uncachedGateReads = gateDiskReads()

        // Cached steady-state: warm once, then execute 1,000 cycles.
        PolicyStore(context).snapshot()
        CollectionGateStore.isOpen(context)
        policySelects.set(0)
        resetGateDiskReads()
        val cachedStartNs = System.nanoTime()
        repeat(iterations) { index ->
            val pkg = "com.example.app${(index % 10) + 1}"
            val policy = PolicyStore(context)
            CollectionGateStore.isOpen(context)
            policy.requiredCategories()
            policy.capture()
            policy.rules()[pkg]
            policy.pauseScope()
            LimitsWatchdog.refresh(context)
        }
        val cachedElapsedMs = (System.nanoTime() - cachedStartNs) / 1_000_000.0
        val cachedPolicyReads = policySelects.get()
        val cachedGateReads = gateDiskReads()

        println(
            "BENCHMARK($iterations cycles): " +
                "uncached=${"%.1f".format(uncachedElapsedMs)}ms " +
                "($uncachedPolicyReads policy DB reads, $uncachedGateReads gate disk reads), " +
                "cached=${"%.1f".format(cachedElapsedMs)}ms " +
                "($cachedPolicyReads policy DB reads, $cachedGateReads gate disk reads)",
        )
        assertTrue("uncached baseline should execute >= $iterations policy reads", uncachedPolicyReads >= iterations)
        assertTrue("uncached baseline should execute >= $iterations gate reads", uncachedGateReads >= iterations)
        assertEquals("cached steady-state must execute zero policy DB reads", 0, cachedPolicyReads)
        assertEquals("cached steady-state must execute zero gate disk reads", 0L, cachedGateReads)
    }
}
