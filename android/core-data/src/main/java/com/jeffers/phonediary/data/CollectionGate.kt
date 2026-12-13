package com.jeffers.phonediary.data

/**
 * The local half of every "may this be collected at all" decision (R10-ADV8-02).
 *
 * A signed policy is a parent's request, not a child's consent. Class D is the collection that
 * reads the inside of a life — what is on the screen, what was said in a message, what the
 * microphone heard, what the camera saw — and no document arriving over the network is allowed
 * to switch it on by itself. This object is asked by the collectors *after* the policy says yes
 * and *before* anything is read; it answers from a local preference the person holding the
 * phone set.
 *
 * The default is deny. An uninstalled resolver (a process that never got as far as
 * `Application.onCreate`, a unit test) must not read a screen.
 *
 * The resolver is injected rather than implemented here because the preference store lives in
 * the app module, while the guard module is the caller — the same seam `CustodyLatch` uses.
 */
object CollectionGate {
    /** Categories that only the person holding the phone may turn on. */
    val LOCAL_CONSENT_REQUIRED: Set<String> =
        setOf(
            "screen_text",
            "comms",
            "sms_text",
            "call_text",
            "audio",
            "camera",
            "location_precise",
            // Notification words are other people's words. The collector kept its own switch for
            // this one, which meant a category could read as "off" on the phone while the
            // collector still read it; it asks this gate as well now, so the answer is one.
            "notification_text",
        )

    @Volatile
    private var resolver: (String) -> Boolean = { false }

    @Volatile
    private var revoker: (String, String) -> Unit = { _, _ -> }

    /** Installs the local consent source. Called once at process start. */
    fun install(
        resolver: (String) -> Boolean,
        revoker: (String, String) -> Unit = { _, _ -> },
    ) {
        this.resolver = resolver
        this.revoker = revoker
    }

    /** True when the category may be collected: not Class D, or locally consented. */
    fun allows(category: String): Boolean {
        if (category !in LOCAL_CONSENT_REQUIRED) return true
        return runCatching { resolver(category) }.getOrDefault(false)
    }

    fun requiresLocalConsent(category: String): Boolean = category in LOCAL_CONSENT_REQUIRED

    /**
     * Withdraws a local yes and, when the caller supplies one, records why.
     *
     * Revocation is deliberately local and immediate: a child who turns a category off must
     * stop being read on the next event, whether or not the server accepted the change. The
     * revoker only runs so the household can be told.
     */
    fun revoke(
        category: String,
        reason: String = "revoked on the phone",
    ) {
        runCatching { revoker(category, reason) }
    }

    /** A category from the policy that must be reported to the child before it can run. */
    fun escalations(requiredCategories: Collection<String>): Set<String> {
        val required = requiredCategories.filter(::requiresLocalConsent)
        return required.toSet()
    }
}
