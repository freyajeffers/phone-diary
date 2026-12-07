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
 */
object DiaryEnvironment {
    @Volatile
    private var url: String = ""

    @Volatile
    private var anonKey: String = ""

    val supabaseUrl: String get() = url

    val supabaseAnonKey: String get() = anonKey

    fun install(
        url: String,
        anonKey: String,
    ) {
        this.url = url
        this.anonKey = anonKey
    }

    /** True when this build was given a backend to talk to. */
    fun configured(): Boolean = url.isNotBlank()
}
