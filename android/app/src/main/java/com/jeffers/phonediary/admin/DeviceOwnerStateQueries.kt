package com.jeffers.phonediary.admin

import android.content.Context

/** Read-only accessors for captured managed-device baselines. */
object DeviceOwnerStateQueries {
    fun baselineRestrictions(context: Context): Set<String> = state(context).baselineRestrictions

    fun baselineSystemApps(context: Context): List<DeviceOwnerSystemAppBaseline> = state(context).systemAppBaselines

    fun baselinePrivateDns(context: Context): DeviceOwnerPrivateDnsBaseline? = state(context).privateDnsBaseline

    fun baselineVpn(context: Context): DeviceOwnerVpnBaseline? = state(context).vpnBaseline

    fun baselineFrp(context: Context): DeviceOwnerFrpBaseline? = state(context).frpBaseline

    private fun state(context: Context) = DeviceOwnerStateLedger.read(context)
}
