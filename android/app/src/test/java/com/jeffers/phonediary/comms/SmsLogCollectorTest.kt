package com.jeffers.phonediary.comms

import android.app.Application
import android.database.MatrixCursor
import android.provider.Telephony
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SmsLogCollectorTest {
    @Test
    fun crisisAddressesAreDroppedByDigitsOnly() {
        assertEquals(true, SmsLogCollector.isCrisisAddress("988"))
        assertEquals(true, SmsLogCollector.isCrisisAddress("741741"))
        assertEquals(false, SmsLogCollector.isCrisisAddress("+1 555 0100"))
        assertEquals(true, SmsLogCollector.isCrisisAddress("1-800-273-8255"))
    }

    @Test
    fun smsEventPreservesUnredactedLongBodyAndFullMetadata() {
        val longBody = "Your code 123456 is ready. " + "A".repeat(700)
        val cursor =
            MatrixCursor(
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.DATE,
                    Telephony.Sms.DATE_SENT,
                    Telephony.Sms.BODY,
                    Telephony.Sms.READ,
                    Telephony.Sms.SEEN,
                    Telephony.Sms.STATUS,
                    Telephony.Sms.SERVICE_CENTER,
                    Telephony.Sms.SUBSCRIPTION_ID,
                    Telephony.Sms.SUBJECT,
                    Telephony.Sms.PROTOCOL,
                    Telephony.Sms.LOCKED,
                    Telephony.Sms.ERROR_CODE,
                    Telephony.Sms.CREATOR,
                ),
            )
        cursor.addRow(
            arrayOf<Any?>(
                99L,
                14L,
                "+17755550123",
                Telephony.Sms.MESSAGE_TYPE_INBOX,
                1_766_800_000_000L,
                1_766_799_995_000L,
                longBody,
                1,
                1,
                0,
                "+12063130004",
                2,
                "Pickup",
                0,
                0,
                0,
                "com.google.android.apps.messaging",
            ),
        )
        assertTrue(cursor.moveToFirst())

        val event =
            SmsLogCollector.smsEvent(
                cursor = cursor,
                rowId = 99L,
                dateMs = 1_766_800_000_000L,
                address = "+17755550123",
                wantBody = true,
            )
        assertEquals("SMS_MESSAGE", event.eventType)
        val payload = event.payload
        assertEquals("sms", payload["message_kind"]!!.jsonPrimitive.content)
        assertEquals(99L, payload["message_id"]!!.jsonPrimitive.long)
        assertEquals(14L, payload["thread_id"]!!.jsonPrimitive.long)
        assertEquals("incoming", payload["direction"]!!.jsonPrimitive.content)
        assertEquals("+17755550123", payload["address"]!!.jsonPrimitive.content)
        assertEquals(longBody, payload["text"]!!.jsonPrimitive.content)
        assertEquals(true, payload["read"]!!.jsonPrimitive.boolean)
        assertEquals(true, payload["seen"]!!.jsonPrimitive.boolean)
        assertEquals("+12063130004", payload["service_center"]!!.jsonPrimitive.content)
        assertEquals(2, payload["subscription_id"]!!.jsonPrimitive.int)
        assertEquals("Pickup", payload["subject"]!!.jsonPrimitive.content)
        assertEquals("com.google.android.apps.messaging", payload["creator"]!!.jsonPrimitive.content)

        val metaOnly =
            SmsLogCollector.smsEvent(
                cursor = cursor,
                rowId = 99L,
                dateMs = 1_766_800_000_000L,
                address = "+17755550123",
                wantBody = false,
            )
        assertEquals("SMS_METADATA", metaOnly.eventType)
        assertNull(metaOnly.payload["text"])
        assertNull(metaOnly.payload["subject"])
        assertEquals("+17755550123", metaOnly.payload["address"]!!.jsonPrimitive.content)
    }
}
