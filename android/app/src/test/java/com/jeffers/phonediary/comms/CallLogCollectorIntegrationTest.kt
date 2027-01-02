package com.jeffers.phonediary.comms

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.StorageRule
import com.jeffers.phonediary.data.StoredPolicy
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.MetaRow
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CallLogCollectorIntegrationTest {
    @get:Rule
    val storage = StorageRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var provider: TestCallLogProvider

    @Before
    fun setUp() {
        installDatabaseCache(storage.database)
        ShadowContentResolver.reset()
        clearConsent()
        clearCollectionStop()
        shadowOf(context).denyPermissions(Manifest.permission.READ_CALL_LOG)
        CollectionGate.install(resolver = { category ->
            ConsentPreferences(context).categoryOptedIn(category)
        })
    }

    @After
    fun tearDown() {
        ShadowContentResolver.reset()
        clearConsent()
        clearCollectionStop()
        shadowOf(context).denyPermissions(Manifest.permission.READ_CALL_LOG)
        CollectionGate.install(resolver = { false })
        clearDatabaseCache()
    }

    @Test
    fun `collection requires policy consent and read call log permission before querying`() {
        installCallLogProvider()
        seedWatermark(0L, -1L)
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)

        assertFalse(ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG))
        assertEquals(0, CallLogCollector.collect(context))
        assertEquals(0, provider.queryCount)

        installCallLogPolicy()
        assertEquals(0, CallLogCollector.collect(context))
        assertEquals(0, provider.queryCount)

        ConsentPreferences(context).setCategoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG, true)
        shadowOf(context).denyPermissions(Manifest.permission.READ_CALL_LOG)
        assertEquals(0, CallLogCollector.collect(context))
        assertEquals(0, provider.queryCount)

        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)
        assertEquals(0, CallLogCollector.collect(context))
        assertEquals(1, provider.queryCount)
    }

    @Test
    fun `crisis calls are silently filtered while accepted calls and composite watermark persist`() {
        installCallLogPolicyAndConsent()
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)
        installCallLogProvider(
            CallRow(10L, "911", 1_000L),
            CallRow(11L, "+1 555 0100", 1_000L),
            CallRow(12L, "988", 1_000L),
            CallRow(13L, "741-741", 1_000L),
            CallRow(14L, "1-800-799-7233", 1_000L),
            CallRow(15L, "+1 555 0101", 1_000L),
        )
        seedWatermark(0L, -1L)

        assertEquals(2, CallLogCollector.collect(context))

        val events = EventStore(storage.database).peek()
        assertEquals(listOf(11L, 15L), events.map { it.payload["call_id"]!!.jsonPrimitive.long })
        assertEquals("1000", storage.database.meta().value(LAST_CALL_DATE))
        assertEquals("15", storage.database.meta().value(LAST_CALL_ID))
        assertFalse(events.any { it.payload.containsKey("crisis") })
        assertEquals(1, provider.queryCount)

        // The provider applies the persisted composite selection. A second collection must not
        // reprocess accepted rows or revisit silently filtered crisis rows.
        assertEquals(0, CallLogCollector.collect(context))
        assertEquals(2, EventStore(storage.database).peek().size)
        assertEquals(2, provider.queryCount)
        assertEquals("15", storage.database.meta().value(LAST_CALL_ID))
        assertTrue(provider.selections.all { it.size == 3 })
    }

    @Test
    fun `a same date id tie advances only to newer ids and never moves backward`() {
        installCallLogPolicyAndConsent()
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)
        installCallLogProvider(
            CallRow(20L, "+1 555 0100", 2_000L),
            CallRow(21L, "988", 2_000L),
            CallRow(22L, "+1 555 0101", 2_000L),
        )
        seedWatermark(2_000L, 20L)

        assertEquals(1, CallLogCollector.collect(context))
        assertEquals(listOf(22L), EventStore(storage.database).peek().map { it.payload["call_id"]!!.jsonPrimitive.long })
        assertEquals("2000", storage.database.meta().value(LAST_CALL_DATE))
        assertEquals("22", storage.database.meta().value(LAST_CALL_ID))

        assertEquals(0, CallLogCollector.collect(context))
        assertEquals(listOf(22L), EventStore(storage.database).peek().map { it.payload["call_id"]!!.jsonPrimitive.long })
    }

    @Test
    fun `revoked call log consent stops later collection without moving the watermark`() {
        installCallLogPolicyAndConsent()
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)
        installCallLogProvider(CallRow(40L, "+1 555 0100", 4_000L))
        seedWatermark(0L, -1L)

        assertEquals(1, CallLogCollector.collect(context))
        assertEquals("40", storage.database.meta().value(LAST_CALL_ID))

        ConsentPreferences(context).setCategoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG, false)
        installCallLogProvider(CallRow(41L, "+1 555 0101", 5_000L))

        assertEquals(0, CallLogCollector.collect(context))
        assertEquals(0, provider.queryCount)
        assertEquals(1, EventStore(storage.database).peek().size)
        assertEquals("40", storage.database.meta().value(LAST_CALL_ID))
    }

    @Test
    fun `emergency stop prevents collection even when the other gates are satisfied`() {
        installCallLogPolicyAndConsent()
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)
        installCallLogProvider(CallRow(30L, "+1 555 0100", 3_000L))
        seedWatermark(0L, -1L)

        assertEquals(0, CallLogCollector.collect(context, emergencyStopActive = true))
        assertEquals(0, provider.queryCount)
        assertEquals(0, EventStore(storage.database).peek().size)
        assertEquals("0", storage.database.meta().value(LAST_CALL_DATE))
        assertEquals("-1", storage.database.meta().value(LAST_CALL_ID))
    }

    private fun installCallLogPolicyAndConsent() {
        installCallLogPolicy()
        ConsentPreferences(context).setCategoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG, true)
    }

    private fun installCallLogPolicy() {
        PolicyStore(storage.database).save(
            StoredPolicy(
                revision = 1,
                keyId = "test-key",
                signingKeyPem = "",
                canonical = "{}",
                body = """{"rules":{"collection":{"required":["call_log"]}}}""",
                appliedAtEpochMillis = 1L,
            ),
        )
        assertEquals(setOf(ConsentPreferences.CATEGORY_CALL_LOG), PolicyStore(storage.database).requiredCategories())
    }

    private fun seedWatermark(
        dateMs: Long,
        rowId: Long,
    ) {
        storage.database.meta().put(MetaRow(LAST_CALL_DATE, dateMs.toString()))
        storage.database.meta().put(MetaRow(LAST_CALL_ID, rowId.toString()))
    }

    private fun installCallLogProvider(vararg rows: CallRow) {
        provider = TestCallLogProvider(rows.toList())
        ShadowContentResolver.registerProviderInternal(CallLog.Calls.CONTENT_URI.authority!!, provider)
    }

    private fun clearConsent() {
        context
            .getSharedPreferences(ConsentPreferences.FILE, 0)
            .edit()
            .clear()
            .commit()
    }

    private fun clearCollectionStop() {
        context
            .getSharedPreferences("collection_gate", 0)
            .edit()
            .clear()
            .commit()
    }

    private fun installDatabaseCache(database: PhoneDiaryDatabase) {
        cachedDatabaseField().set(null, database)
    }

    private fun clearDatabaseCache() {
        cachedDatabaseField().set(null, null)
    }

    private fun cachedDatabaseField() = DiaryDatabase::class.java.getDeclaredField("cached").apply { isAccessible = true }

    private data class CallRow(
        val id: Long,
        val number: String,
        val dateMs: Long,
    )

    private class TestCallLogProvider(
        private val rows: List<CallRow>,
    ) : ContentProvider() {
        var queryCount: Int = 0
            private set
        val selections = mutableListOf<Array<out String>>()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryCount++
            if (selectionArgs != null) selections += selectionArgs
            val lastDate = selectionArgs?.getOrNull(0)?.toLongOrNull() ?: Long.MIN_VALUE
            val lastId = selectionArgs?.getOrNull(2)?.toLongOrNull() ?: Long.MIN_VALUE
            val cursor = MatrixCursor(CALL_LOG_PROJECTION)
            rows
                .filter { it.dateMs > lastDate || (it.dateMs == lastDate && it.id > lastId) }
                .sortedWith(compareBy<CallRow> { it.dateMs }.thenBy { it.id })
                .forEach { row ->
                    cursor.addRow(
                        arrayOf<Any?>(
                            row.id,
                            row.number,
                            CallLog.Calls.INCOMING_TYPE,
                            row.dateMs,
                            87L,
                            "Mom",
                            2,
                            "Mobile",
                            "US",
                            "Reno, NV",
                            CallLog.Calls.PRESENTATION_ALLOWED,
                            0,
                            "sim-slot-1",
                            1,
                            0,
                            null,
                            null,
                        ),
                    )
                }
            return cursor
        }

        override fun getType(uri: Uri): String = "vnd.android.cursor.dir/calls"

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private companion object {
        const val LAST_CALL_DATE = "comms.call.last_date_ms"
        const val LAST_CALL_ID = "comms.call.last_id"
        val CALL_LOG_PROJECTION =
            arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.CACHED_NUMBER_TYPE,
                CallLog.Calls.CACHED_NUMBER_LABEL,
                CallLog.Calls.COUNTRY_ISO,
                CallLog.Calls.GEOCODED_LOCATION,
                CallLog.Calls.NUMBER_PRESENTATION,
                CallLog.Calls.FEATURES,
                CallLog.Calls.PHONE_ACCOUNT_ID,
                CallLog.Calls.IS_READ,
                CallLog.Calls.NEW,
                CallLog.Calls.VIA_NUMBER,
                CallLog.Calls.POST_DIAL_DIGITS,
            )
    }
}
