package com.jeffers.phonediary.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.security.NetworkSecurityPolicy
import com.jeffers.phonediary.data.DiaryEnvironment
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.StorageState

/**
 * Live-verified summary of the Android local protections enforced on this phone.
 *
 * Every field comes from the live runtime rather than a static string: `DiaryDatabase.state()`,
 * `DeviceKeyVault.activeSecurityLevel()`, `DeviceKeyVault.allowNonStrongBoxFallback`,
 * `ApplicationInfo.FLAG_ALLOW_BACKUP`, `DiaryEnvironment.allowCleartext`, and
 * `NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted`.
 */
data class LocalSecurityStatus(
    val storageState: StorageState,
    val hardwareKeyLevel: DeviceKeyVault.SecurityLevel?,
    val allowNonStrongBoxFallback: Boolean,
    val backupExcluded: Boolean,
    val cleartextPermitted: Boolean,
    val allowCleartextOverride: Boolean,
) {
    /** Where the local protection summary is displayed, which controls manual export guidance. */
    enum class DisplayMode {
        Onboarding,
        Settings,
    }

    /** Plain-language summary of local SQLCipher database encryption. */
    fun encryptionLine(): String =
        when (storageState) {
            StorageState.READY ->
                "Local diary records are stored in an encrypted SQLCipher database with secure delete enabled."
            StorageState.CORRUPTED_OR_WIPED ->
                "Local SQLCipher diary is locked closed because its hardware wrapping key is missing or unreadable."
        }

    /**
     * Plain-language summary of the hardware wrapping key.
     *
     * Never claims StrongBox is active on debug builds where `allowNonStrongBoxFallback` is
     * enabled or when the active key is TEE-backed.
     */
    fun hardwareKeyLine(): String =
        when {
            storageState == StorageState.CORRUPTED_OR_WIPED ->
                "Hardware wrapping key is missing or reset; the app refuses to start an empty diary over encrypted records."
            allowNonStrongBoxFallback && hardwareKeyLevel == DeviceKeyVault.SecurityLevel.TRUSTED_ENVIRONMENT ->
                "Wrapping key is active in the device's hardware Trusted Execution Environment (TEE, debug fallback; release builds require StrongBox)."
            allowNonStrongBoxFallback && hardwareKeyLevel == DeviceKeyVault.SecurityLevel.STRONGBOX ->
                "Wrapping key is active in hardware-backed Android Keystore (debug build allows TEE fallback; software keys are blocked)."
            allowNonStrongBoxFallback ->
                "Hardware-backed Android Keystore wraps local secrets (debug build allows TEE fallback; software keys are blocked)."
            hardwareKeyLevel == DeviceKeyVault.SecurityLevel.STRONGBOX ->
                "StrongBox hardware key is active to wrap the database key and local secrets."
            else ->
                "StrongBox hardware key is required to wrap the database key and local secrets (TEE and software fallbacks are blocked)."
        }

    /** Plain-language summary of Android cloud backup and cable transfer exclusions. */
    fun backupLine(includeManualExportGuidance: Boolean): String =
        if (backupExcluded) {
            if (includeManualExportGuidance) {
                "Android cloud backup and cable device transfer are disabled for this app. " +
                    "Use manual .pdb backup export below when moving to a new phone."
            } else {
                "Android cloud backup and cable device transfer are disabled so local diary files cannot leave this phone through system backups."
            }
        } else {
            "Android system backup is permitted by this build's manifest."
        }

    /** Plain-language summary of HTTPS and certificate trust enforcement. */
    fun transportLine(): String =
        when {
            !allowCleartextOverride && !cleartextPermitted ->
                "Network connections require HTTPS using system certificates only (cleartext HTTP and user-installed CAs are blocked)."
            allowCleartextOverride ->
                "Connections use HTTPS with system certificates by default (this debug build allows local developer HTTP)."
            else ->
                "Cleartext HTTP is permitted by this build's runtime network policy."
        }

    companion object {
        /**
         * Fast synchronous snapshot that reads in-memory state and platform policy without
         * calling into Android Keystore on the main thread.
         */
        fun initial(context: Context): LocalSecurityStatus =
            evaluate(
                storageState = DiaryDatabase.state(),
                hardwareKeyLevel = null,
                allowNonStrongBoxFallback = DeviceKeyVault.allowNonStrongBoxFallback,
                backupExcluded = isBackupExcluded(context),
                cleartextPermitted = isCleartextTrafficPermitted(),
                allowCleartextOverride = DiaryEnvironment.allowCleartext,
            )

        /**
         * Full live-verified snapshot, including reading the active wrapping key's hardware
         * security level from Android Keystore. Call off the main thread.
         */
        fun inspect(context: Context): LocalSecurityStatus =
            evaluate(
                storageState = DiaryDatabase.state(),
                hardwareKeyLevel = DeviceKeyVault.activeSecurityLevel(),
                allowNonStrongBoxFallback = DeviceKeyVault.allowNonStrongBoxFallback,
                backupExcluded = isBackupExcluded(context),
                cleartextPermitted = isCleartextTrafficPermitted(),
                allowCleartextOverride = DiaryEnvironment.allowCleartext,
            )

        /** Pure factory for deterministic unit tests and snapshot construction. */
        fun evaluate(
            storageState: StorageState,
            hardwareKeyLevel: DeviceKeyVault.SecurityLevel?,
            allowNonStrongBoxFallback: Boolean,
            backupExcluded: Boolean,
            cleartextPermitted: Boolean,
            allowCleartextOverride: Boolean,
        ): LocalSecurityStatus =
            LocalSecurityStatus(
                storageState = storageState,
                hardwareKeyLevel = hardwareKeyLevel,
                allowNonStrongBoxFallback = allowNonStrongBoxFallback,
                backupExcluded = backupExcluded,
                cleartextPermitted = cleartextPermitted,
                allowCleartextOverride = allowCleartextOverride,
            )

        private fun isBackupExcluded(context: Context): Boolean =
            runCatching {
                (context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) == 0
            }.getOrDefault(false)

        private fun isCleartextTrafficPermitted(): Boolean =
            runCatching {
                NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted
            }.getOrDefault(false)
    }
}
