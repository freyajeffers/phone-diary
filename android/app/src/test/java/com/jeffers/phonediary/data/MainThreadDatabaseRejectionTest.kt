package com.jeffers.phonediary.data

import android.content.Context
import android.os.Looper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies that [DiaryDatabase.open] disallows main-thread Room queries at runtime and that
 * [PolicyStore]'s pure body-parsing helpers avoid redundant database round-trips.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainThreadDatabaseRejectionTest {
    @Test
    fun `direct main-thread query on DiaryDatabase throws IllegalStateException`() {
        assertSame(
            "test must run on the Android main looper to verify Room's main-thread guard",
            Looper.getMainLooper().thread,
            Thread.currentThread(),
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "main-thread-guard-${UUID.randomUUID()}.db"
        val db = DiaryDatabase.open(context, name, FrameworkSQLiteOpenHelperFactory())
        try {
            val policyError =
                assertThrows(IllegalStateException::class.java) {
                    db.policy().load()
                }
            assertTrue(
                "expected Room main-thread rejection message, got: ${policyError.message}",
                policyError.message.orEmpty().contains("main thread", ignoreCase = true),
            )

            val eventError =
                assertThrows(IllegalStateException::class.java) {
                    db.events().oldest(1)
                }
            assertTrue(
                "expected Room main-thread rejection message, got: ${eventError.message}",
                eventError.message.orEmpty().contains("main thread", ignoreCase = true),
            )
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `background thread query on DiaryDatabase succeeds`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "bg-thread-ok-${UUID.randomUUID()}.db"
        val db = DiaryDatabase.open(context, name, FrameworkSQLiteOpenHelperFactory())
        try {
            val failure = AtomicReference<Throwable?>()
            val loaded = AtomicReference<StoredPolicy?>()
            val events = AtomicReference<List<DeviceEvent>>()
            val worker =
                Thread(
                    {
                        try {
                            loaded.set(PolicyStore(db).load())
                            events.set(EventStore(db).peek(5))
                        } catch (error: Throwable) {
                            failure.set(error)
                        }
                    },
                    "pd-main-thread-test-worker",
                )
            worker.start()
            worker.join()
            failure.get()?.let { throw it }
            assertNull(loaded.get())
            assertEquals(emptyList<DeviceEvent>(), events.get())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `DiaryDatabase source does not call allowMainThreadQueries`() {
        val src = codeOnly(mainSource("java/com/jeffers/phonediary/db/DiaryDatabase.kt"))
        assertFalse(
            "DiaryDatabase.open must not call allowMainThreadQueries()",
            src.contains("allowMainThreadQueries"),
        )
    }

    @Test
    fun `PolicyStore pure body parsers decode rules, pause scope, and managed packages without DB access`() {
        val body =
            """
            {
              "rules": {
                "collection": {
                  "required": ["usage", "screen"]
                },
                "pause": {
                  "scope": "all"
                },
                "apps": [
                  { "package": "com.example.video", "daily_budget_seconds": 1800 },
                  { "package": "com.example.game", "daily_budget_seconds": 900 }
                ]
              }
            }
            """.trimIndent()

        assertEquals(setOf("usage", "screen"), PolicyStore.requiredCategoriesFromBody(body))
        assertEquals("all", PolicyStore.pauseScopeFromBody(body))
        assertEquals(
            setOf("com.example.video", "com.example.game"),
            PolicyStore.managedPackagesFromBody(body),
        )
        assertEquals(
            mapOf("com.example.video" to 1800, "com.example.game" to 900),
            PolicyStore.rulesFromBody(body),
        )

        assertEquals(emptyMap<String, Int>(), PolicyStore.rulesFromBody(null))
        assertEquals(emptyMap<String, Int>(), PolicyStore.rulesFromBody("{not-json"))
        assertEquals("managed", PolicyStore.pauseScopeFromBody(null))
        assertEquals(emptySet<String>(), PolicyStore.managedPackagesFromBody(null))
    }
}
