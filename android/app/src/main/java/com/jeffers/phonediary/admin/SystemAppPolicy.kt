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
    ): List<String> =
        baselines
            .asSequence()
            .filter { baseline -> baseline.enabled && currentEnabled[baseline.packageName] != true }
            .map(DeviceOwnerSystemAppBaseline::packageName)
            .toList()
}
