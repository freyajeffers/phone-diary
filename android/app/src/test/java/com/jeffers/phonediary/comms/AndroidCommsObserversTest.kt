package com.jeffers.phonediary.comms

import android.Manifest
import android.app.Application
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AndroidCommsObserversTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var host: AndroidCommsObservers

    @Before
    fun setUp() {
        host = AndroidCommsObservers()
    }

    @After
    fun tearDown() {
        host.stop(context)
        shadowOf(context as ContextWrapper).denyPermissions(Manifest.permission.READ_CALL_LOG)
    }

    @Test
    fun `does not create a call observer without read call log permission`() {
        host.start(context)

        assertNull(callHandle())
    }

    @Test
    fun `repeated starts keep one call observer`() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)

        host.start(context)
        val first = callHandle()
        host.start(context)

        assertNotNull(first)
        assertSame(first, callHandle())
    }

    @Test
    fun `permission revocation unregisters the call observer on the next lifecycle start`() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)
        host.start(context)
        val first = callHandle()!!

        shadowOf(context as ContextWrapper).denyPermissions(Manifest.permission.READ_CALL_LOG)
        host.start(context)

        assertNull(callHandle())
        first.thread.join(1_000)
        assertFalse(first.thread.isAlive)
    }

    @Test
    fun `start stop cycles release the old call observer before registering a new one`() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALL_LOG)
        host.start(context)
        val first = callHandle()!!

        host.stop(context)
        assertNull(callHandle())
        first.thread.join(1_000)
        assertFalse(first.thread.isAlive)

        host.start(context)
        val second = callHandle()
        assertNotNull(second)
        assertNotSame(first, second)
        host.stop(context)
        second!!.thread.join(1_000)
        assertFalse(second.thread.isAlive)
    }

    private fun callHandle(): CallLogCollector.ObserverHandle? {
        val field = AndroidCommsObservers::class.java.getDeclaredField("calls")
        field.isAccessible = true
        return field.get(host) as? CallLogCollector.ObserverHandle
    }
}
