package com.jeffers.phonediary.guard

import android.content.Context

/**
 * The guard's seam to the SMS and call-log ContentObservers (R7-06).
 *
 * The accessibility service lives in `:feature-guard`; the collectors need the consent
 * preferences and policy store, which live above it, so the implementation arrives as a
 * host installed by `PhoneDiaryApplication` — the same arrangement as [DeviceOwner] and
 * [Syncs]. Without an installed host the calls are inert rather than throwing.
 */
interface CommsObserverHost {
    /** Idempotent: registering twice must not leak a second observer thread. */
    fun start(context: Context)

    fun stop(context: Context)
}

object CommsObservers {
    @Volatile private var host: CommsObserverHost? = null

    fun install(host: CommsObserverHost) {
        this.host = host
    }

    fun start(context: Context) {
        host?.start(context.applicationContext)
    }

    fun stop(context: Context) {
        host?.stop(context.applicationContext)
    }

    fun isInstalled(): Boolean = host != null
}
