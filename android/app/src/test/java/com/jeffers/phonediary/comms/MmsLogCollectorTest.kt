package com.jeffers.phonediary.comms

import android.app.Application
import android.database.MatrixCursor
import android.provider.Telephony
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MmsLogCollectorTest {
    @Test
    fun mmsEventCapturesUnredactedBodyParticipantsAndAttachments() {
        val cursor =
            MatrixCursor(
                arrayOf(
                    Telephony.Mms._ID,
                    Telephony.Mms.THREAD_ID,
                    Telephony.Mms.DATE,
                    Telephony.Mms.DATE_SENT,
                    Telephony.Mms.MESSAGE_BOX,
                    Telephony.Mms.SUBJECT,
                    Telephony.Mms.CONTENT_TYPE,
                    Telephony.Mms.MESSAGE_SIZE,
                    Telephony.Mms.MESSAGE_ID,
                    Telephony.Mms.TRANSACTION_ID,
                    Telephony.Mms.READ,
                    Telephony.Mms.SEEN,
                    Telephony.Mms.LOCKED,
                    Telephony.Mms.SUBSCRIPTION_ID,
                    Telephony.Mms.CREATOR,
                    Telephony.Mms.TEXT_ONLY,
                ),
            )
        cursor.addRow(
            arrayOf<Any?>(
                7L,
                21L,
                1_766_800_000L,
                1_766_799_990L,
                Telephony.Mms.MESSAGE_BOX_INBOX,
                "Soccer photos",
                "application/vnd.wap.multipart.related",
                245_760L,
                "msg-id-7",
                "tx-id-7",
                1,
                1,
                0,
                1,
                "com.google.android.apps.messaging",
                0,
            ),
        )
        assertTrue(cursor.moveToFirst())

        val participants =
            MmsLogCollector.Participants(
                from = "+17755550111",
                to = listOf("+17755550222", "+17755550333"),
                cc = listOf("+17755550444"),
                bcc = emptyList(),
            )
        val parts =
            MmsLogCollector.PartsSummary(
                textBody = "Here is the code 654321 and photo",
                attachments =
                    listOf(
                        MmsLogCollector.AttachmentMeta(
                            contentType = "image/jpeg",
                            name = "goal.jpg",
                            filename = "goal.jpg",
                            contentId = "<goal>",
                            sizeBytes = 240_000L,
                        ),
                    ),
            )

        val event =
            MmsLogCollector.mmsEvent(
                cursor = cursor,
                rowId = 7L,
                dateSec = 1_766_800_000L,
                participants = participants,
                parts = parts,
                wantBody = true,
            )
        assertEquals("MMS_MESSAGE", event.eventType)
        val payload = event.payload
        assertEquals("mms", payload["message_kind"]!!.jsonPrimitive.content)
        assertEquals(7L, payload["message_id"]!!.jsonPrimitive.long)
        assertEquals(21L, payload["thread_id"]!!.jsonPrimitive.long)
        assertEquals("incoming", payload["direction"]!!.jsonPrimitive.content)
        assertEquals("thread:21", payload["address"]!!.jsonPrimitive.content)
        assertEquals(true, payload["is_group"]!!.jsonPrimitive.boolean)
        assertEquals("Here is the code 654321 and photo", payload["text"]!!.jsonPrimitive.content)
        assertEquals("Soccer photos", payload["subject"]!!.jsonPrimitive.content)
        assertEquals(245_760L, payload["message_size"]!!.jsonPrimitive.long)
        assertEquals(false, payload["text_only"]!!.jsonPrimitive.boolean)
        assertEquals(1, payload["subscription_id"]!!.jsonPrimitive.int)
        assertEquals(
            listOf("+17755550222", "+17755550333"),
            payload["to"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val attachment = payload["attachments"]!!.jsonArray.single().jsonObject
        assertEquals("image/jpeg", attachment["content_type"]!!.jsonPrimitive.content)
        assertEquals("goal.jpg", attachment["filename"]!!.jsonPrimitive.content)
        assertEquals(240_000L, attachment["size_bytes"]!!.jsonPrimitive.long)

        val metaOnly =
            MmsLogCollector.mmsEvent(
                cursor = cursor,
                rowId = 7L,
                dateSec = 1_766_800_000L,
                participants = participants,
                parts = parts,
                wantBody = false,
            )
        assertEquals("MMS_METADATA", metaOnly.eventType)
        assertNull(metaOnly.payload["text"])
        assertNull(metaOnly.payload["subject"])
        assertEquals(1, metaOnly.payload["attachments"]!!.jsonArray.size)
    }

    @Test
    fun groupMmsUsesStableThreadKeyAcrossIncomingAndOutgoing() {
        val incomingGroup =
            MmsLogCollector.Participants(
                from = "+17755550111",
                to = listOf("+17755550222", "+17755550999"),
                cc = emptyList(),
                bcc = emptyList(),
            )
        val outgoingGroup =
            MmsLogCollector.Participants(
                from = "+17755550999",
                to = listOf("+17755550111", "+17755550222"),
                cc = emptyList(),
                bcc = emptyList(),
            )
        assertEquals("thread:42", MmsLogCollector.primaryAddress("incoming", incomingGroup, threadId = 42L))
        assertEquals("thread:42", MmsLogCollector.primaryAddress("outgoing", outgoingGroup, threadId = 42L))
        assertEquals(
            "+17755550111, +17755550222",
            MmsLogCollector.primaryAddress("outgoing", outgoingGroup, threadId = null),
        )
    }

    @Test
    fun readAddressesAndReadPartsFailClosedWhenProviderReturnsNull() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertNull(MmsLogCollector.readAddresses(context, 999L))
        assertNull(MmsLogCollector.readParts(context, 999L, wantBody = true))
    }

    @Test
    fun decodeMmsSubjectDecodesDeclaredUtf8Charset() {
        val original = "¡Feliz cumpleaños!"
        val storedAsLatin1 = String(original.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        assertEquals(original, MmsLogCollector.decodeMmsSubject(storedAsLatin1, 106))
        assertEquals("Soccer photos", MmsLogCollector.decodeMmsSubject("Soccer photos", null))
        assertNull(MmsLogCollector.decodeMmsSubject("", 106))

        val cursor = MatrixCursor(arrayOf(Telephony.Mms.SUBJECT, Telephony.Mms.SUBJECT_CHARSET))
        cursor.addRow(arrayOf<Any?>(storedAsLatin1, 106))
        assertTrue(cursor.moveToFirst())
        val event =
            MmsLogCollector.mmsEvent(
                cursor = cursor,
                rowId = 9L,
                dateSec = 1_766_800_000L,
                participants =
                    MmsLogCollector.Participants(
                        from = "+17755550111",
                        to = listOf("+17755550222"),
                        cc = emptyList(),
                        bcc = emptyList(),
                    ),
                parts = MmsLogCollector.PartsSummary(textBody = "hi", attachments = emptyList()),
                wantBody = true,
            )
        assertEquals(original, event.payload["subject"]!!.jsonPrimitive.content)
    }

    @Test
    fun shouldDeferIncompleteRowRetriesDuringPersistenceGraceWindowOnly() {
        val nowSec = 1_766_800_100L
        assertTrue(
            MmsLogCollector.shouldDeferIncompleteRow(
                dateSec = nowSec - 5L,
                nowSec = nowSec,
                hasAddresses = false,
                hasParts = true,
            ),
        )
        assertTrue(
            MmsLogCollector.shouldDeferIncompleteRow(
                dateSec = nowSec - 5L,
                nowSec = nowSec,
                hasAddresses = true,
                hasParts = false,
            ),
        )
        assertFalse(
            MmsLogCollector.shouldDeferIncompleteRow(
                dateSec = nowSec - 5L,
                nowSec = nowSec,
                hasAddresses = true,
                hasParts = true,
            ),
        )
        assertFalse(
            MmsLogCollector.shouldDeferIncompleteRow(
                dateSec = nowSec - 60L,
                nowSec = nowSec,
                hasAddresses = false,
                hasParts = false,
            ),
        )
    }

    @Test
    fun terminalMessageBoxSelectionExcludesDraftsAndOutbox() {
        assertTrue(Telephony.Mms.MESSAGE_BOX_INBOX in MmsLogCollector.TERMINAL_MESSAGE_BOXES)
        assertTrue(Telephony.Mms.MESSAGE_BOX_SENT in MmsLogCollector.TERMINAL_MESSAGE_BOXES)
        assertTrue(Telephony.Mms.MESSAGE_BOX_FAILED in MmsLogCollector.TERMINAL_MESSAGE_BOXES)
        assertFalse(Telephony.Mms.MESSAGE_BOX_DRAFTS in MmsLogCollector.TERMINAL_MESSAGE_BOXES)
        assertFalse(Telephony.Mms.MESSAGE_BOX_OUTBOX in MmsLogCollector.TERMINAL_MESSAGE_BOXES)
        assertTrue(MmsLogCollector.TERMINAL_BOX_SELECTION.startsWith("${Telephony.Mms.MESSAGE_BOX} IN ("))
    }
}
