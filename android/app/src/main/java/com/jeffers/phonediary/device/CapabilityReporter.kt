package com.jeffers.phonediary.device

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.StoragePermissions
import com.jeffers.phonediary.admin.UserSpaceAdminOffer
import com.jeffers.phonediary.admin.UserSpaceAdminReporting
import com.jeffers.phonediary.data.AccessibilityState
import com.jeffers.phonediary.data.PhoneDiaryApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * What this phone is actually able to collect, as opposed to what the policy asks for.
 *
 * The gap between the two is invisible today: a parent turns location on, nothing
 * arrives, and there is nothing to read — the diary can describe an event, not an
 * absence. Reporting these states lets the portal say "this phone cannot collect
 * location: the permission is switched off", which is the difference between a bug
 * report and a one-tap fix.
 *
 * Best effort by design: a phone that cannot report this must still sync its events.
 */
object CapabilityReporter {
    private const val TAG = "PD_CAPABILITIES"
    private const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"
    private const val USAGE_OP = AppOpsManager.OPSTR_GET_USAGE_STATS

    /**
     * Capability names a server older than this app may not know.
     *
     * `rpc_report_capabilities_v1` refuses the whole report when one name is unknown, by
     * design: an unrenderable row is silence in a new place. That makes a new name a
     * deploy-order hazard — a phone that ships before its backend loses *every*
     * capability it used to report, not only the new one. The base set therefore goes on
     * its own first, and anything here is sent in a second call: an older server refuses
     * only the second, and the states the portal already renders keep arriving.
     *
     * `device_admin` is a state observation, not a grant, and it is new to the server's
     * closed list, so it belongs here rather than in the base call: a server that predates
     * it refuses only the second call, and the base report lands as before.
     */
    private val OPTIONAL_CAPABILITIES = setOf("location_background", ENVELOPE_V2, DEVICE_ADMIN)

    /**
     * The device-admin capability name.
     *
     * It is the one capability whose payload carries booleans rather than a grant state,
     * and the server derives its `owner`/`active`/`inactive` row from them. The label sent
     * is still the truthful one, because the server validates the label even though the
     * payload is authoritative.
     */
    const val DEVICE_ADMIN = "device_admin"

    /**
     * The capability that lets the server send this phone a v2 envelope (R10-05).
     *
     * It is in the optional set on purpose. `rpc_report_capabilities_v1` grew this name with
     * the v2 envelope itself, so a server older than that refuses the whole call — and a phone
     * that put it in the base report would lose every other capability it reports, not only
     * this one. Sent second, an old server refuses only this, and the flux of states the
     * portal already renders keeps arriving.
     *
     * `granted` is not a permission here: it is this build's statement that it can verify a
     * tagged envelope, which is what makes a v2 policy safe to emit. There is no state in
     * which the answer is no — the code either has the verifier or the build is not this one.
     */
    const val ENVELOPE_V2 = "envelope_v2"

    /**
     * What this phone can actually collect, as the capability rows the server gates consent
     * on.
     *
     * `file_system` is `granted` only when the all-files grant (or, below API 30, the SDK's
     * read grant) is actually held: the server gates a `file_system` consent row on this
     * name being granted within the last 24 hours, so reporting a state the phone does not
     * have would let a consent be recorded for a phone that cannot read anything. `denied`
     * is the honest answer when the access is missing; there is no `limited` here because
     * the all-files grant is all-or-nothing for the inventory's roots.
     *
     * The admin state is optional: a caller that only gates consent passes nothing, and the
     * sync passes the tracker's snapshot so the state travels in the same report.
     */
    fun snapshot(
        context: Context,
        deviceAdmin: UserSpaceAdminReporting.Snapshot? = null,
    ): JsonArray =
        describe(
            location = LocationAccess.read(context),
            usageAccess = hasUsageAccess(context),
            notificationAccess = hasNotificationAccess(context),
            accessibility = hasAccessibility(context),
            callLogState = callLogState(context),
            smsState = smsState(context),
            fileSystemState = if (StoragePermissions.isGranted(context)) "granted" else "denied",
            deviceAdmin = deviceAdmin,
        )

    /**
     * Pure, so the wire shape is testable without an Android runtime. The server refuses
     * an unknown capability name or state, and a refused name would take the whole report
     * with it — every other capability would silently stop being reported too.
     */
    fun describe(
        location: LocationAccess,
        usageAccess: Boolean,
        notificationAccess: Boolean,
        accessibility: Boolean,
        callLogState: String = "denied",
        smsState: String = "denied",
        fileSystemState: String = "denied",
        /**
         * The admin state to report with the rest, or null to omit the capability.
         *
         * Omission is a valid answer: a phone that could not read its own admin state
         * should still report every grant it has. The server keeps the last good
         * `device_admin` row when the name is absent, so a transient failure is not a
         * lie and not a lost base report.
         */
        deviceAdmin: UserSpaceAdminReporting.Snapshot? = null,
    ): JsonArray =
        buildJsonArray {
            add(capability("location", location.locationState))
            add(capability("location_precise", location.preciseState))
            // Not folded into `location`: a phone can read a fix while the app is open and
            // nothing at all once it is closed, and the two have different fixes.
            add(capability("location_background", location.backgroundState))
            add(capability("usage_access", state(usageAccess)))
            add(capability("notification_access", state(notificationAccess)))
            add(capability("accessibility", state(accessibility)))
            add(capability("call_log", callLogState))
            add(capability("sms", smsState))
            // File metadata: the all-files grant the inventory walks with. Its
            // `checked_at` is written by the report itself (one row per name, upserted),
            // which is what keeps the server's 24-hour gate honest.
            add(capability("file_system", fileSystemState))
            add(capability(ENVELOPE_V2, "granted"))
            // Last, so the ordering a reader sees puts the grant list first and the state
            // observation after it; the server treats the array as a set.
            deviceAdmin?.let { snapshot ->
                add(
                    buildJsonObject {
                        put("capability", DEVICE_ADMIN)
                        // The label the server validates; the payload is authoritative, and
                        // the label must still be the truthful one.
                        put(
                            "state",
                            if (snapshot.isDeviceOwner) {
                                "owner"
                            } else if (snapshot.adminActive) {
                                "active"
                            } else {
                                "inactive"
                            },
                        )
                        // All four keys are always present, including the null: the server
                        // refuses a missing key rather than reading it as null, so omission
                        // would be a refusal, not an absent value.
                        put(
                            "payload",
                            buildJsonObject {
                                put("isDeviceOwner", snapshot.isDeviceOwner)
                                put("adminActive", snapshot.adminActive)
                                put("hasPublishedPolicy", snapshot.hasPublishedPolicy)
                                put(
                                    "deactivatedAt",
                                    // The contract forbids an active admin carrying a
                                    // deactivation time; the tracker maintains that, and this
                                    // keeps a hand-built snapshot from producing a payload the
                                    // server would refuse.
                                    (if (snapshot.adminActive) null else snapshot.deactivatedAt)
                                        ?.let { JsonPrimitive(it) } ?: JsonNull,
                                )
                            },
                        )
                    },
                )
            }
            // Ownership travels in the device's `info`, not here: capabilities are grants the
            // phone reports as they change, and ownership is a fixed attribute of the handset
            // (it can only be set before pairing). Two homes for one fact drift apart.
        }

    private fun state(allowed: Boolean) = if (allowed) "granted" else "denied"

    /** Permission is unavailable on devices without telephony; otherwise Android owns the state. */
    internal fun callLogState(
        hasPermission: Boolean,
        hasTelephony: Boolean,
    ): String =
        when {
            !hasTelephony -> "unavailable"
            hasPermission -> "granted"
            else -> "denied"
        }

    private fun callLogState(context: Context): String {
        val permission =
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
                PackageManager.PERMISSION_GRANTED
        val telephony = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        return callLogState(
            permission,
            telephony,
        )
    }

    /**
     * Reports the current capabilities. Never throws: a capability report is not worth
     * failing a sync over.
     */
    fun report(
        api: PhoneDiaryApi,
        context: Context,
    ) {
        report(
            send = { capabilities ->
                api.rpc(
                    "rpc_report_capabilities_v1",
                    buildJsonObject { put("p_capabilities", capabilities) },
                )
            },
            context = context,
        )
    }

    /**
     * Builds the report and sends the base capabilities first and the optional ones second,
     * isolating each call.
     *
     * The base call lands before the optional one, so an older server that refuses the new
     * name loses nothing the portal already renders. Each call is independently guarded: a
     * refusal is logged, never raised, because a capability report is not worth failing a
     * sync — and the second call must not be able to take the first with it.
     *
     * The admin facts are injected so the transition can be exercised without a
     * DevicePolicyManager; production passes [UserSpaceAdminOffer.read].
     */
    internal fun report(
        send: (JsonArray) -> JsonObject,
        context: Context,
        facts: (Context) -> UserSpaceAdminOffer.Facts = UserSpaceAdminOffer::read,
    ) {
        val report =
            snapshot(
                context,
                UserSpaceAdminReporting.snapshot(context, facts),
            )
        val (optional, base) =
            report.partition { item ->
                item.jsonObject["capability"]?.jsonPrimitive?.contentOrNull in OPTIONAL_CAPABILITIES
            }
        // A local rather than a member: the sending policy is one place, but the object's
        // function count is a gate and a member here would push it over.
        val sendSafely: (JsonArray) -> Unit = { capabilities ->
            runCatching { send(capabilities) }.onFailure { error ->
                // Named rather than silent: a server that does not know one of these yet is a
                // deploy-order problem an operator can see in the log, while the base report
                // above has already landed.
                Log.i(TAG, "capability report refused: ${error.message}")
            }
        }
        sendSafely(JsonArray(base))
        if (optional.isNotEmpty()) sendSafely(JsonArray(optional))
    }

    private fun capability(
        name: String,
        state: String,
    ) = buildJsonObject {
        put("capability", name)
        put("state", state)
    }

    /**
     * The usage-access decision. `ops` is passed in rather than read here so the branch is
     * one place: a null service is the same answer as a denied op.
     */
    internal fun hasUsageAccess(context: Context): Boolean {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode =
            runCatching {
                ops.checkOpNoThrow(USAGE_OP, Process.myUid(), context.packageName)
            }.getOrNull()
        return mode == AppOpsManager.MODE_ALLOWED
    }

    internal fun hasNotificationAccess(context: Context): Boolean =
        hasNotificationListener(
            context.packageName,
            Settings.Secure.getString(
                context.contentResolver,
                ENABLED_NOTIFICATION_LISTENERS,
            ),
        )

    /**
     * Some Android 16/OEM builds expose an enabled listener through the secure setting and
     * system service, while NotificationManagerCompat returns an incomplete package set. The
     * setting is the user-granted source of truth, so parse its component packages directly.
     */
    internal fun hasNotificationListener(
        packageName: String,
        enabledListeners: String?,
    ): Boolean =
        enabledListeners
            ?.split(':')
            ?.asSequence()
            ?.mapNotNull { component -> component.substringBefore('/').takeIf { it.isNotEmpty() } }
            ?.any { it == packageName }
            ?: false
}

internal fun CapabilityReporter.hasAccessibility(context: Context): Boolean = AccessibilityState.isOn(context)

/** SMS permission is unavailable on devices without telephony; otherwise Android owns the state. */
internal fun CapabilityReporter.smsState(
    hasPermission: Boolean,
    hasTelephony: Boolean,
): String = callLogState(hasPermission, hasTelephony)

internal fun CapabilityReporter.smsState(context: Context): String {
    val permission =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
    val telephony = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    return smsState(permission, telephony)
}
