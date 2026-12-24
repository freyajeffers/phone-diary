package com.jeffers.phonediary.notifications

import android.app.Notification
import android.app.Person
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * R9-AN-07, the notification half: a conversation is more than its last line, and an
 * ongoing call is still a record.
 *
 * The collector dropped every ongoing notification (`if (sbn.isOngoing) return`), which
 * is right for a foreground service's status line and wrong for a call in progress, and
 * it read only the flat extras, so a MessagingStyle's history and an InboxStyle's lines
 * were never captured. The decision is pinned here on a real [Notification], without a
 * listener service.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationCommsTest {
    // A Notification.Builder needs a Context for its resources; Robolectric provides one.
    private val context = RuntimeEnvironment.getApplication()

    private fun comms(notification: Notification) = NotificationCollector.isCommsNotification(notification)

    @Test
    fun `a call in progress is comms, a foreground service is not`() {
        val call =
            Notification
                .Builder(context, "calls")
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setCategory(Notification.CATEGORY_CALL)
                .build()
        val service =
            Notification
                .Builder(context, "sync")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build()

        assertTrue("an ongoing call is exactly the case where the notification is the record", comms(call))
        assertFalse("a foreground service's status line is state, not a message", comms(service))
    }

    @Test
    fun `a messaging style is comms even without a category`() {
        val notification =
            Notification
                .Builder(context, "messages")
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setStyle(
                    Notification
                        .MessagingStyle(Person.Builder().setName("me").build())
                        .addMessage("hello", 0, Person.Builder().setName("them").build()),
                )
                .build()

        assertTrue(comms(notification))
    }

    @Test
    fun `every line of a conversation is read, not only the last one`() {
        val notification =
            Notification
                .Builder(context, "messages")
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setStyle(
                    Notification
                        .MessagingStyle(Person.Builder().setName("me").build())
                        .addMessage("first", 1_000, Person.Builder().setName("them").build())
                        .addMessage("second", 2_000, Person.Builder().setName("them").build()),
                ).build()

        val lines = NotificationCollector.textLines(Notification.EXTRA_MESSAGES, notification.extras)

        assertTrue("both messages: $lines", lines?.contains("first") == true && lines.contains("second"))
    }

    @Test
    fun `inbox style lines are read`() {
        val notification =
            Notification
                .Builder(context, "mail")
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setStyle(Notification.InboxStyle().addLine("one").addLine("two"))
                .build()

        assertEquals("one\ntwo", NotificationCollector.textLines(Notification.EXTRA_TEXT_LINES, notification.extras))
    }

    @Test
    fun `a malformed extra is ignored rather than fatal`() {
        // An app can put anything in an extra; the listener must not crash on it. A lone
        // string is not a list of messages, but it is still the notification's own text,
        // so it is read as one line rather than discarded.
        val notAList = Bundle().apply { putString(Notification.EXTRA_MESSAGES, "not an array") }
        assertEquals("not an array", NotificationCollector.textLines(Notification.EXTRA_MESSAGES, notAList))

        // An array of things that are not text contributes nothing, and blank lines drop.
        val mixed =
            Bundle().apply {
                putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf("kept", "  "))
                putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(null, null))
            }
        assertEquals("kept", NotificationCollector.textLines(Notification.EXTRA_TEXT_LINES, mixed))
        assertNull(NotificationCollector.textLines(Notification.EXTRA_MESSAGES, mixed))
    }

    @Test
    fun `no styled lines is null rather than an empty string`() {
        assertNull(NotificationCollector.textLines(Notification.EXTRA_MESSAGES, Bundle()))
    }
}
