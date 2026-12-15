package com.jeffers.phonediary.guard

/**
 * The one network action the guard cannot perform, and cannot import.
 *
 * A locked Private DNS host is written through `DevicePolicyManager`, which lives in
 * `:feature-admin` — a module that depends on this one, so calling it from here would make
 * the two a cycle. The app installs the implementation at process start, exactly as it does
 * for [DeviceOwner], [Syncs] and [Updates].
 *
 * Uninstalled — every ordinary install, and any code path that ran before `onCreate` — the
 * answer is "this phone cannot pause its DNS", which is true: the phone is not managed, so
 * there is no lock to lift.
 */
fun interface ParentDnsPause {
    /**
     * Pauses the phone's locked Private DNS for [minutes] and answers whether the phone is
     * now open.
     *
     * A phone with no locked host answers true: nothing is being filtered, which is the
     * state the parent asked for. A phone that is not an owner answers false, because the
     * write is impossible rather than unnecessary.
     */
    fun pauseFor(minutes: Int): Boolean
}

/** The installed [ParentDnsPause]. */
object DnsPause {
    private val unmanaged = ParentDnsPause { false }

    @Volatile
    private var installed: ParentDnsPause = unmanaged

    fun install(pause: ParentDnsPause) {
        installed = pause
    }

    fun pauseFor(minutes: Int): Boolean = installed.pauseFor(minutes)
}
