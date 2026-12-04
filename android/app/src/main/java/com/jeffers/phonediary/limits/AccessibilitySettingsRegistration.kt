package com.jeffers.phonediary.limits

import android.content.ContentResolver
import android.database.ContentObserver
import android.provider.Settings

/** Narrow Android boundary used to test observer registration without framework mocks. */
internal interface ContentObserverRegistrar {
    fun register(
        settingName: String,
        observer: ContentObserver,
    )

    fun unregister(observer: ContentObserver)
}

internal class AndroidContentObserverRegistrar(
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
internal class AccessibilitySettingsRegistration(
    private val registrar: ContentObserverRegistrar,
    private val observer: ContentObserver,
) {
    fun register() {
        registrar.register(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, observer)
    }

    fun unregister() {
        registrar.unregister(observer)
    }
}
