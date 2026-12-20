package com.jeffers.phonediary.notifications

import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.ui.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The notifier's contract is observable, not aesthetic: which channel a notice lands
 * on, which stable ID it uses, and what it says. The injected NotificationManager is
 * the whole seam — no shadow of the app's runtime, no permission stub, just a
 * recording manager the test can read back.
 */
@RunWith(RobolectricTestRunner::class)
class ParentUpdateNotifierPostingTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun posted(id: Int) = shadowOf(manager).getNotification(id)

    /** NotificationCompat sets the text in the extras; the framework's own field is not reliable on a posted shadow. */
    private fun textOf(notification: Notification): String =
        notification.extras
            .getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()
            .orEmpty()

    @Test
    fun `channel registration is idempotent and uses the parent update channel`() {
        ParentUpdateNotifier.ensureChannelRegistered(context, manager)
        ParentUpdateNotifier.ensureChannelRegistered(context, manager)

        val channel = manager.getNotificationChannel(ParentUpdateNotifier.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(ParentUpdateNotifier.CHANNEL_ID, channel.id)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertEquals(context.getString(R.string.notification_parent_channel), channel.name.toString())
        assertEquals(
            context.getString(R.string.notification_parent_channel_description),
            channel.description.toString(),
        )
    }

    @Test
    fun `bonus notification posts stable id on parent update channel`() {
        ParentUpdateNotifier.notifyBonusTimeApplied(context, 30, managerOverride = manager)

        val notification = posted(ParentUpdateNotifier.NOTIFICATION_ID_BONUS)
        assertNotNull(notification)
        assertEquals(ParentUpdateNotifier.CHANNEL_ID, notification.channelId)
        assertEquals(R.drawable.ic_stat_limit, notification.smallIcon.resId)
        assertTrue(textOf(notification), textOf(notification).contains("30 minutes"))
    }

    @Test
    fun `bonus names the app the grant was for`() {
        ParentUpdateNotifier.notifyBonusTimeApplied(
            context,
            30,
            appPackageName = "com.example.someapp",
            managerOverride = manager,
        )

        val notification = posted(ParentUpdateNotifier.NOTIFICATION_ID_BONUS)
        assertNotNull(notification)
        assertTrue(textOf(notification), textOf(notification).contains("com.example.someapp"))
    }

    @Test
    fun `a null grant amount posts nothing`() {
        manager.cancel(ParentUpdateNotifier.NOTIFICATION_ID_BONUS)

        assertFalse(ParentUpdateNotifier.notifyBonusTimeApplied(context, null, managerOverride = manager))
        assertNull(posted(ParentUpdateNotifier.NOTIFICATION_ID_BONUS))
    }

    @Test
    fun `paused notification posts stable id on parent update channel`() {
        ParentUpdateNotifier.notifyPaused(
            context,
            untilMillis = System.currentTimeMillis() + 60 * 60 * 1000L,
            managerOverride = manager,
        )

        val notification = posted(ParentUpdateNotifier.NOTIFICATION_ID_PAUSE)
        assertNotNull(notification)
        assertEquals(ParentUpdateNotifier.CHANNEL_ID, notification.channelId)
        assertEquals(R.drawable.ic_stat_paused, notification.smallIcon.resId)
        assertTrue(textOf(notification), textOf(notification).contains("paused"))
    }

    @Test
    fun `a lapsed pause cancels the notice instead of announcing a pause that is over`() {
        ParentUpdateNotifier.notifyPaused(
            context,
            untilMillis = System.currentTimeMillis() + 60 * 60 * 1000L,
            managerOverride = manager,
        )
        assertNotNull(posted(ParentUpdateNotifier.NOTIFICATION_ID_PAUSE))

        assertFalse(
            ParentUpdateNotifier.notifyPaused(
                context,
                untilMillis = System.currentTimeMillis() - 1,
                managerOverride = manager,
            ),
        )
        assertNull(posted(ParentUpdateNotifier.NOTIFICATION_ID_PAUSE))
    }

    @Test
    fun `resumed notification posts stable id on parent update channel`() {
        ParentUpdateNotifier.notifyResumed(context, managerOverride = manager)

        val notification = posted(ParentUpdateNotifier.NOTIFICATION_ID_RESUME)
        assertNotNull(notification)
        assertEquals(ParentUpdateNotifier.CHANNEL_ID, notification.channelId)
        assertEquals(R.drawable.ic_stat_limit, notification.smallIcon.resId)
    }

    @Test
    fun `resumed notification replaces a paused notice`() {
        ParentUpdateNotifier.notifyPaused(
            context,
            untilMillis = System.currentTimeMillis() + 60 * 60 * 1000L,
            managerOverride = manager,
        )
        assertNotNull(posted(ParentUpdateNotifier.NOTIFICATION_ID_PAUSE))

        ParentUpdateNotifier.notifyResumed(context, managerOverride = manager)

        assertNull(posted(ParentUpdateNotifier.NOTIFICATION_ID_PAUSE))
        assertNotNull(posted(ParentUpdateNotifier.NOTIFICATION_ID_RESUME))
    }

    @Test
    fun `a repeat bonus replaces rather than stacks`() {
        ParentUpdateNotifier.notifyBonusTimeApplied(context, 30, managerOverride = manager)
        ParentUpdateNotifier.notifyBonusTimeApplied(context, 60, managerOverride = manager)

        // Two posts, one ID, one live notice — and the second copy carries the new amount.
        assertEquals(1, shadowOf(manager).allNotifications.size)

        val bonus = posted(ParentUpdateNotifier.NOTIFICATION_ID_BONUS)
        assertTrue(textOf(bonus), textOf(bonus).contains("60 minutes"))
    }
}
