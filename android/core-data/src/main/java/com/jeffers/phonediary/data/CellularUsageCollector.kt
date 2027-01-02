package com.jeffers.phonediary.data

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Process
import java.time.Instant

/** One bounded, explicit answer for a managed package's mobile-data usage. */
data class CellularUsageReport(
    val packageName: String,
    val status: String,
    val bytes: Long = 0L,
    val observedAt: String = Instant.now().toString(),
)

/** Reads cellular totals without turning a missing app-op into a guessed zero. */
class CellularUsageCollector(
    private val context: Context,
) {
    fun reports(
        packages: Set<String>,
        startMillis: Long,
        endMillis: Long,
    ): List<CellularUsageReport> {
        val manager =
            context.getSystemService(NetworkStatsManager::class.java)
                ?: return packages.take(MAX_PACKAGES).map { CellularUsageReport(it, "unavailable") }
        val allowed = hasUsageAccess()
        return packages
            .take(MAX_PACKAGES)
            .map { packageName -> readOne(manager, packageName, startMillis, endMillis, allowed) }
    }

    private fun readOne(
        manager: NetworkStatsManager,
        packageName: String,
        startMillis: Long,
        endMillis: Long,
        allowed: Boolean,
    ): CellularUsageReport {
        if (!allowed) return CellularUsageReport(packageName, "permission_denied")
        val uid =
            runCatching {
                context.packageManager
                    .getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
                    .uid
            }.getOrNull()
                ?: return CellularUsageReport(packageName, "unavailable")

        @Suppress("DEPRECATION")
        val mobileNetworkType = ConnectivityManager.TYPE_MOBILE
        return runCatching {
            manager
                .queryDetailsForUid(
                    mobileNetworkType,
                    null,
                    startMillis,
                    endMillis,
                    uid,
                ).use { stats -> CellularUsageReport(packageName, "used", sum(stats)) }
        }.getOrElse {
            if (it is SecurityException) {
                CellularUsageReport(packageName, "permission_denied")
            } else {
                CellularUsageReport(packageName, "unavailable")
            }
        }
    }

    private fun hasUsageAccess(): Boolean {
        val appOps =
            context.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
                ?: return false
        return appOps.checkOpNoThrow(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        ) == android.app.AppOpsManager.MODE_ALLOWED
    }

    private fun sum(stats: NetworkStats): Long {
        val bucket = NetworkStats.Bucket()
        var total = 0L
        while (stats.hasNextBucket()) {
            stats.getNextBucket(bucket)
            total = (total + bucket.rxBytes + bucket.txBytes).coerceAtMost(Long.MAX_VALUE)
        }
        return total
    }

    companion object {
        const val MAX_PACKAGES = 100
    }
}
