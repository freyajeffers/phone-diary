package com.jeffers.phonediary.admin

object SystemAppPolicy {
    private val baselineKinds = setOf("dial", "messaging", "camera", "clock", "contacts")

    fun baselineUtilityKinds(): Set<String> = baselineKinds

    fun enableTargets(
        configured: Set<String>,
        applicationId: String,
    ): Set<String> =
        configured
            .asSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && it != applicationId }
            .toSet()

    fun missingBaselinePackages(
        baselines: List<DeviceOwnerSystemAppBaseline>,
        currentEnabled: Map<String, Boolean>,
        excludedPackages: Set<String> = emptySet(),
    ): Set<String> =
        baselines
            .asSequence()
            .filter { baseline -> baseline.enabled && baseline.packageName !in excludedPackages }
            .map(DeviceOwnerSystemAppBaseline::packageName)
            .filter { it !in currentEnabled }
            .toSet()

    fun restoreTargets(
        baselines: List<DeviceOwnerSystemAppBaseline>,
        currentEnabled: Map<String, Boolean>,
        excludedPackages: Set<String> = emptySet(),
        strippedSystemApps: Set<String> = emptySet(),
    ): List<String> =
        (
            baselines
                .asSequence()
                .filter { baseline ->
                    baseline.enabled &&
                        baseline.packageName !in excludedPackages &&
                        currentEnabled[baseline.packageName] != true
                }.map(DeviceOwnerSystemAppBaseline::packageName) +
                strippedSystemApps.asSequence().filter { it !in excludedPackages }
        ).distinct().toList()
}
