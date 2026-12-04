package com.jeffers.phonediary.limits

import android.database.ContentObserver
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AccessibilitySettingsRegistrationTest {
    @Test
    fun `registration observes accessibility services and unregisters the same observer`() {
        val registrar = RecordingRegistrar()
        val observer =
            object : ContentObserver(null) {}
        val registration = AccessibilitySettingsRegistration(registrar, observer)

        registration.register()

        assertEquals(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, registrar.registeredSetting)
        assertSame(observer, registrar.registeredObserver)

        registration.unregister()

        assertSame(observer, registrar.unregisteredObserver)
    }

    private class RecordingRegistrar : ContentObserverRegistrar {
        var registeredSetting: String? = null
        var registeredObserver: ContentObserver? = null
        var unregisteredObserver: ContentObserver? = null

        override fun register(
            settingName: String,
            observer: ContentObserver,
        ) {
            registeredSetting = settingName
            registeredObserver = observer
        }

        override fun unregister(observer: ContentObserver) {
            unregisteredObserver = observer
        }
    }
}
