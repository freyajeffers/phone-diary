package com.jeffers.phonediary.limits

import android.content.ContentResolver
import android.database.ContentObserver
import android.provider.Settings

/** Narrow Android boundary used to test observer registration without framework mocks. */
interface ContentObserverRegistrar {
    fun register(
        settingName: String,
        observer: ContentObserver,
    )

    fun unregister(observer: ContentObserver)
}

class AndroidContentObserverRegistrar(
    private val resolver: ContentResolver,
) : ContentObserverRegistrar {
    override fun register(
        settingName: String,
        observer: ContentObserver,
    ) {
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(settingName),
            false,
            observer,
        )
    }

    override fun unregister(observer: ContentObserver) {
        resolver.unregisterContentObserver(observer)
    }
}

/** Owns one registration for the Accessibility setting watched by the guard service. */
class AccessibilitySettingsRegistration(
    private val registrar: ContentObserverRegistrar,
    private val observer: ContentObserver,
) {
    fun register() {
        registrar.register(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, observer)
        registrar.register(NOTIFICATION_LISTENERS_SETTING, observer)
    }

    private companion object {
        // Settings.Secure has no public SDK constant on all API levels we support.
        const val NOTIFICATION_LISTENERS_SETTING = "enabled_notification_listeners"
    }

    fun unregister() {
        registrar.unregister(observer)
    }
}
