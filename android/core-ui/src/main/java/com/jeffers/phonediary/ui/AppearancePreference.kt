package com.jeffers.phonediary.ui

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * The three appearance choices offered in Settings.
 *
 * [System] follows the device's light/dark setting and, on Android 14+, its system contrast
 * level (`UiModeManager.getContrast()`). [HighContrast] picks `HcDark` or `HcLight` to match
 * the current dark mode, and [Oled] picks true-black `Oled`.
 */
enum class AppearanceOption {
    System,
    HighContrast,
    Oled,
}

/**
 * Device-local persistence and resolution for the active [PhoneDiaryThemeMode].
 *
 * Stored values are either [SYSTEM_ID] (`"system"`) or one of [PhoneDiaryThemeMode.id]
 * (`"light"`, `"dark"`, `"oled"`, `"hc-light"`, `"hc-dark"`), parsed through
 * [PhoneDiaryThemeMode.fromId] so storage and the theme enum cannot drift apart.
 */
object AppearancePreferences {
    const val PREFS_NAME: String = "appearance"
    const val KEY_MODE: String = "theme_mode"
    const val SYSTEM_ID: String = "system"

    /** Parses a stored preference string into an explicit mode, or null for System. */
    fun parseMode(raw: String?): PhoneDiaryThemeMode? {
        if (raw == null || raw == SYSTEM_ID) return null
        return PhoneDiaryThemeMode.fromId(raw)
    }

    /** Serializes an explicit [mode] to its [PhoneDiaryThemeMode.id], or [SYSTEM_ID] for null. */
    fun serializeMode(mode: PhoneDiaryThemeMode?): String = mode?.id ?: SYSTEM_ID

    /** Resolves a stored preference id against the current [dark] and [systemContrast] state. */
    fun resolveMode(
        storedId: String?,
        dark: Boolean,
        systemContrast: Float,
    ): PhoneDiaryThemeMode {
        val explicit = parseMode(storedId)
        return explicit ?: PhoneDiaryThemeMode.forSystemContrast(dark = dark, contrast = systemContrast)
    }

    /** Maps a stored preference id to the Settings option it represents. */
    fun optionFor(storedId: String?): AppearanceOption =
        when (parseMode(storedId)) {
            PhoneDiaryThemeMode.Oled -> AppearanceOption.Oled
            PhoneDiaryThemeMode.HcLight, PhoneDiaryThemeMode.HcDark -> AppearanceOption.HighContrast
            else -> AppearanceOption.System
        }

    /** Maps a Settings [option] and current [dark] mode to the mode to persist (null for System). */
    fun modeFor(
        option: AppearanceOption,
        dark: Boolean,
    ): PhoneDiaryThemeMode? =
        when (option) {
            AppearanceOption.System -> null
            AppearanceOption.HighContrast -> PhoneDiaryThemeMode.forSystem(dark = dark, highContrast = true)
            AppearanceOption.Oled -> PhoneDiaryThemeMode.Oled
        }

    /** Reads the stored appearance id, defaulting safely to [SYSTEM_ID]. */
    fun readStoredId(context: Context): String =
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODE, SYSTEM_ID)
                ?: SYSTEM_ID
        }.getOrDefault(SYSTEM_ID)

    /** Persists [mode] (or [SYSTEM_ID] when null) to device-local preferences. */
    fun writeMode(
        context: Context,
        mode: PhoneDiaryThemeMode?,
    ) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MODE, serializeMode(mode))
                .apply()
        }
    }

    /**
     * Reads Android 14+ system contrast, returning 0f on API 33 or when unavailable.
     */
    fun readSystemContrast(context: Context): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0f
        return runCatching {
            context.getSystemService(UiModeManager::class.java)?.contrast ?: 0f
        }.getOrDefault(0f)
    }
}

/**
 * Observes the stored appearance preference id for live updates across Compose screens.
 */
@Composable
fun rememberAppearanceStoredId(): String {
    val context = LocalContext.current
    var storedId by remember(context) { mutableStateOf(AppearancePreferences.readStoredId(context)) }
    DisposableEffect(context) {
        val prefs =
            runCatching {
                context.applicationContext.getSharedPreferences(
                    AppearancePreferences.PREFS_NAME,
                    Context.MODE_PRIVATE,
                )
            }.getOrNull()
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == AppearancePreferences.KEY_MODE) {
                    storedId = AppearancePreferences.readStoredId(context)
                }
            }
        if (prefs != null) {
            storedId = AppearancePreferences.readStoredId(context)
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }
        onDispose {
            prefs?.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    return storedId
}

/**
 * Resolves the active [PhoneDiaryThemeMode] from the local appearance preference, system dark
 * theme, and live Android 14+ `UiModeManager.getContrast()` changes.
 */
@Composable
fun rememberPhoneDiaryThemeMode(): PhoneDiaryThemeMode {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val storedId = rememberAppearanceStoredId()
    var systemContrast by remember(context) { mutableFloatStateOf(AppearancePreferences.readSystemContrast(context)) }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        DisposableEffect(context) {
            val uiModeManager =
                runCatching { context.getSystemService(UiModeManager::class.java) }.getOrNull()
            val listener =
                UiModeManager.ContrastChangeListener { contrast ->
                    systemContrast = contrast
                }
            if (uiModeManager != null) {
                systemContrast = AppearancePreferences.readSystemContrast(context)
                runCatching {
                    uiModeManager.addContrastChangeListener(context.mainExecutor, listener)
                }
            }
            onDispose {
                if (uiModeManager != null) {
                    runCatching { uiModeManager.removeContrastChangeListener(listener) }
                }
            }
        }
    }

    return AppearancePreferences.resolveMode(
        storedId = storedId,
        dark = dark,
        systemContrast = systemContrast,
    )
}
