package com.jeffers.phonediary.data

/**
 * The backend this build was configured with.
 *
 * The URL and the anonymous key arrive as Gradle properties and used to be read from the
 * application module's `BuildConfig`. More than one module constructs a [PhoneDiaryApi]
 * now, and a library's `BuildConfig.APPLICATION_ID` is the library's own id rather than the
 * application's — so the app installs the values once at process start and everything
 * reads them from here.
 *
 * A blank value is a real configuration: a build without `-PpdSupabaseUrl` is a build that
 * cannot sync, which is what the setup screen reports rather than pretending otherwise.
 *
 * [portalUrl] is here for the same reason and one more: a zero-touch QR carries a portal
 * address and a backend address, and both have to be checked against what this build was
 * compiled for before a phone acts on them. Reading the compiled value through this object
 * is what lets `:feature-admin` — which has no `BuildConfig` of its own — make that check.
 */
object DiaryEnvironment {
    @Volatile
    private var url: String = ""

    @Volatile
    private var anonKey: String = ""

    @Volatile
    private var portal: String = ""

    /**
     * Whether this build may talk to a plaintext backend.
     *
     * True only in a debug build, and the application sets it from `BuildConfig.DEBUG` at
     * process start. The default is false: an uninstalled environment (a test, a library
     * process) must not be the one that decides a diary can travel in the clear.
     */
    @Volatile
    var allowCleartext: Boolean = false
        private set

    val supabaseUrl: String get() = url

    val supabaseAnonKey: String get() = anonKey

    /** The portal this build points at, blank when it was not configured with one. */
    val portalUrl: String get() = portal

    fun install(
        url: String,
        anonKey: String,
        portalUrl: String = "",
        allowCleartext: Boolean = false,
    ) {
        this.url = url
        this.anonKey = anonKey
        this.portal = portalUrl
        this.allowCleartext = allowCleartext
    }

    /** True when this build was given a backend to talk to. */
    fun configured(): Boolean = url.isNotBlank()
}
