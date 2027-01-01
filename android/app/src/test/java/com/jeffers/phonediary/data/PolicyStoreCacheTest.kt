package com.jeffers.phonediary.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class PolicyStoreCacheTest {
    private val openedDatabases = mutableListOf<Pair<String, PhoneDiaryDatabase>>()

    @After
    fun tearDown() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DiaryDatabase.close()
        openedDatabases.forEach { (name, db) ->
            runCatching { db.close() }
            context.deleteDatabase(name)
        }
        openedDatabases.clear()
    }

    private fun openCountingDatabase(): Pair<PhoneDiaryDatabase, AtomicInteger> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "policy-cache-${UUID.randomUUID()}.db"
        val policySelects = AtomicInteger(0)
        val db =
            Room
                .databaseBuilder(context, PhoneDiaryDatabase::class.java, name)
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
        db.openHelper.writableDatabase
        openedDatabases += name to db
        return db to policySelects
    }

    private fun storedPolicy(
        revision: Int,
        pkg: String = "com.example.video",
        budgetSeconds: Int = 1800,
        pauseScope: String = PauseScope.ALL,
        bedtimeStart: String = "21:00",
        bedtimeEnd: String = "07:00",
    ): StoredPolicy {
        val body =
            """
            {
              "rules": {
                "apps": [
                  { "package": "$pkg", "daily_budget_seconds": $budgetSeconds }
                ],
                "collection": {
                  "required": ["usage", "screen_text"]
                },
                "pause": {
                  "scope": "$pauseScope"
                },
                "capture": {
                  "app_open_seconds": 15,
                  "screen_text_seconds": 20
                },
                "device_owner": {
                  "bedtime": { "start": "$bedtimeStart", "end": "$bedtimeEnd" },
                  "enforcement_mode": "SUSPEND"
                }
              }
            }
            """.trimIndent()
        return StoredPolicy(
            revision = revision,
            keyId = "k1",
            signingKeyPem = "pem",
            canonical = body,
            body = body,
            appliedAtEpochMillis = 1_700_000_000_000L + revision,
        )
    }

    @Test
    fun `all PolicyStore accessors share one database load until save or clear invalidates`() {
        val (db, policySelects) = openCountingDatabase()
        val store = PolicyStore(db)
        store.save(storedPolicy(revision = 1))
        policySelects.set(0)

        assertEquals(mapOf("com.example.video" to 1800), store.rules())
        assertEquals(
            ManagedDevicePolicy.DailyWindow(LocalTime.of(21, 0), LocalTime.of(7, 0)),
            store.bedtimeWindow(),
        )
        assertEquals(setOf("usage", "screen_text"), store.requiredCategories())
        assertEquals(PauseScope.ALL, store.pauseScope())
        assertEquals(15L, store.capture().appOpenSeconds)
        assertEquals(setOf("com.example.video"), store.managedPackages())
        assertEquals(1, PolicyStore(db).load()?.revision)
        assertEquals(1, policySelects.get())

        store.save(storedPolicy(revision = 2, pkg = "com.example.game", budgetSeconds = 600, pauseScope = PauseScope.MANAGED))
        assertEquals(mapOf("com.example.game" to 600), store.rules())
        assertEquals(PauseScope.MANAGED, store.pauseScope())
        assertEquals(setOf("com.example.game"), store.managedPackages())
        assertEquals(2, policySelects.get())

        store.clear()
        assertNull(store.load())
        assertEquals(emptyMap<String, Int>(), store.rules())
        assertEquals(PauseScope.MANAGED, store.pauseScope())
        assertEquals(3, policySelects.get())
    }

    @Test
    fun `separate PhoneDiaryDatabase instances never share cached policy state`() {
        val (dbA, selectsA) = openCountingDatabase()
        val (dbB, selectsB) = openCountingDatabase()

        PolicyStore(dbA).save(storedPolicy(revision = 1, pkg = "com.example.alpha", budgetSeconds = 900))
        PolicyStore(dbB).save(storedPolicy(revision = 2, pkg = "com.example.beta", budgetSeconds = 300))
        selectsA.set(0)
        selectsB.set(0)

        assertEquals(mapOf("com.example.alpha" to 900), PolicyStore(dbA).rules())
        assertEquals(mapOf("com.example.beta" to 300), PolicyStore(dbB).rules())
        assertEquals(1, selectsA.get())
        assertEquals(1, selectsB.get())
    }

    @Test
    fun `DiaryDatabase close and wipe synchronously invalidate PolicyStore cache`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val (db, policySelects) = openCountingDatabase()
        val store = PolicyStore(db)
        store.save(storedPolicy(revision = 1))
        policySelects.set(0)

        assertNotNull(store.load())
        assertEquals(1, policySelects.get())

        DiaryDatabase.close()
        assertNotNull(store.load())
        assertEquals(2, policySelects.get())

        DiaryDatabase.wipe(context)
        assertNotNull(store.load())
        assertEquals(3, policySelects.get())
    }
}
