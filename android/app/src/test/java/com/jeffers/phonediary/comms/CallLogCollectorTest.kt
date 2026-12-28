package com.jeffers.phonediary.comms

import android.app.Application
import android.database.MatrixCursor
import android.provider.CallLog
import com.jeffers.phonediary.data.advanceCommsWatermark
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CallLogCollectorTest {
    @Test
    fun `crisis and emergency call numbers are filtered before recording`() {
        assertTrue(SmsLogCollector.isCrisisAddress("911"))
        assertTrue(SmsLogCollector.isCrisisAddress("988"))
        assertTrue(SmsLogCollector.isCrisisAddress("800-273-8255"))
        assertEquals(false, SmsLogCollector.isCrisisAddress("+1 555 0100"))
    }

    @Test
    fun `watermark advances even when a filtered call is skipped`() {
        assertEquals(2_000L to 9L, advanceCommsWatermark(1_000L, 8L, 2_000L, 9L))
    }

    @Test
    fun `call event captures unredacted phone number and full call metadata`() {
        val cursor =
            MatrixCursor(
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
                ),
            )
        cursor.addRow(
            arrayOf<Any?>(
                42L,
                "+17755550199",
                CallLog.Calls.VOICEMAIL_TYPE,
                1_766_800_000_000L,
                87L,
                "Mom",
                2,
                "Mobile",
                "US",
                "Reno, NV",
                CallLog.Calls.PRESENTATION_ALLOWED,
                CallLog.Calls.FEATURES_HD_CALLING or CallLog.Calls.FEATURES_WIFI,
                "sim-slot-1",
                1,
                0,
                "+17755550100",
                ",1234",
            ),
        )
        assertTrue(cursor.moveToFirst())

        val event = CallLogCollector.buildCallEvent(cursor, 42L, 1_766_800_000_000L, "+17755550199")
        assertEquals("CALL_LOG", event.eventType)
        val payload = event.payload
        assertEquals(42L, payload["call_id"]!!.jsonPrimitive.long)
        assertEquals("voicemail", payload["call_type"]!!.jsonPrimitive.content)
        assertEquals("+17755550199", payload["number"]!!.jsonPrimitive.content)
        assertEquals(87L, payload["duration_seconds"]!!.jsonPrimitive.long)
        assertEquals("Mom", payload["cached_name"]!!.jsonPrimitive.content)
        assertEquals(2, payload["cached_number_type"]!!.jsonPrimitive.int)
        assertEquals("Mobile", payload["cached_number_label"]!!.jsonPrimitive.content)
        assertEquals("US", payload["country_iso"]!!.jsonPrimitive.content)
        assertEquals("Reno, NV", payload["geocoded_location"]!!.jsonPrimitive.content)
        assertEquals("allowed", payload["number_presentation"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("hd_calling", "wifi"),
            payload["features"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("sim-slot-1", payload["phone_account_id"]!!.jsonPrimitive.content)
        assertEquals(true, payload["is_read"]!!.jsonPrimitive.boolean)
        assertEquals(false, payload["is_new"]!!.jsonPrimitive.boolean)
        assertEquals("+17755550100", payload["via_number"]!!.jsonPrimitive.content)
        assertEquals(",1234", payload["post_dial_digits"]!!.jsonPrimitive.content)
    }
}
