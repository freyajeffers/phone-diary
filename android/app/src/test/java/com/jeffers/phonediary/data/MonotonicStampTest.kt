package com.jeffers.phonediary.data

import android.content.Context
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

/**
 * The device half of R6-07: a capture-time monotonic reading on every stored event.
 *
 * `observed_at` is the phone's wall clock and can be changed; `elapsedRealtime` + the boot
 * count cannot. The reading is taken when the event is captured and survives being stored and
 * read back.
 */
@RunWith(RobolectricTestRunner::class)
class MonotonicStampTest {
    @get:Rule
    val offMain = OffMainThreadRule()

    private lateinit var context: Context
    private lateinit var name: String
    private lateinit var database: PhoneDiaryDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        name = "monotonic-${UUID.randomUUID()}.db"
        database = DiaryDatabase.open(context, name, FrameworkSQLiteOpenHelperFactory())
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(name)
    }

    private fun event(id: String) =
        DeviceEvent(
            eventId = id,
            eventType = "SCREEN_ON",
            observedAt = "2026-12-15T10:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    @Test
    fun `attach carries the reading and read returns it`() {
        val reading = MonotonicReading(elapsedRealtimeMs = 123_456L, bootCount = 7L)
        val stamped = MonotonicStamp.attach(event("e1"), reading)

        assertEquals(reading, MonotonicStamp.read(stamped.payload))
    }

    @Test
    fun `attach keeps a reading the event already carries`() {
        val first = MonotonicReading(elapsedRealtimeMs = 10L, bootCount = 1L)
        val second = MonotonicReading(elapsedRealtimeMs = 99L, bootCount = 2L)
        val once = MonotonicStamp.attach(event("e1"), first)
        val again = MonotonicStamp.attach(once, second)

        assertSame("a capture-time reading is not replaced later", once, again)
        assertEquals(first, MonotonicStamp.read(again.payload))
    }

    @Test
    fun `an unknown boot count is recorded rather than guessed`() {
        val reading = MonotonicReading(elapsedRealtimeMs = 5L, bootCount = -1L)
        val stamped = MonotonicStamp.attach(event("e1"), reading)

        assertEquals(-1L, MonotonicStamp.read(stamped.payload)?.bootCount)
    }

    @Test
    fun `an event without a stamp reads as null`() {
        assertNull(MonotonicStamp.read(event("e1").payload))
    }

    @Test
    fun `a stored event carries the monotonic reading the phone took`() {
        val reading = MonotonicReading(elapsedRealtimeMs = 424_242L, bootCount = 9L)
        val store = EventStore(database) { reading }

        store.append(event("stamped-1"))

        val stored = store.peek().single()
        assertEquals(reading, MonotonicStamp.read(stored.payload))
        assertNotNull(stored.localSeq)
    }

    @Test
    fun `a queued message keeps its reading across a thread replace`() {
        val reading = MonotonicReading(elapsedRealtimeMs = 777L, bootCount = 3L)
        val store = EventStore(database) { reading }
        val message =
            DeviceEvent(
                eventId = "msg-1",
                eventType = "NOTIFICATION_POSTED",
                observedAt = "2026-12-15T10:00:00Z",
                payload =
                    JsonObject(
                        mapOf(
                            "notification_key" to kotlinx.serialization.json.JsonPrimitive("thread-a"),
                            "content_hash" to kotlinx.serialization.json.JsonPrimitive("hash-1"),
                        ),
                    ),
            )

        store.appendOrReplace("thread-a", message)

        val stored = store.peek().single()
        assertEquals(reading, MonotonicStamp.read(stored.payload))
    }
}
