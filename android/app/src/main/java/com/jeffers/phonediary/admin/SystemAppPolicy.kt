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

    fun restoreTargets(
        baselines: List<DeviceOwnerSystemAppBaseline>,
        currentEnabled: Map<String, Boolean>,
        excludedPackages: Set<String> = emptySet(),
    ): List<String> =
        baselines
            .asSequence()
            .filter { baseline ->
                baseline.enabled &&
                    baseline.packageName !in excludedPackages &&
                    currentEnabled[baseline.packageName] != true
            }.map(DeviceOwnerSystemAppBaseline::packageName)
            .toList()
}
