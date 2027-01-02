package com.jeffers.phonediary.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.admin.DeviceOwnerStatusReader
import com.jeffers.phonediary.admin.DeviceOwnerStatusRefresh
import com.jeffers.phonediary.admin.DeviceOwnerUnenroller
import com.jeffers.phonediary.admin.GraduationGate
import com.jeffers.phonediary.admin.UnenrollReport
import com.jeffers.phonediary.data.ErrorTextUserErrorMapper
import com.jeffers.phonediary.data.UpdateStatusOutcome
import com.jeffers.phonediary.data.UpdateStatusState
import com.jeffers.phonediary.sync.SyncWorker
import com.jeffers.phonediary.ui.CalmSkeleton
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdCardColumns
import com.jeffers.phonediary.ui.PdDangerButton
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PdStatusBadge
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.UserErrorMapper
import com.jeffers.phonediary.ui.unavailableChecksLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun formatUpdateStatus(
    status: UpdateStatusState,
    errorMapper: UserErrorMapper = ErrorTextUserErrorMapper,
): String {
    val outcome =
        when (status.outcome) {
            UpdateStatusOutcome.NEVER_CHECKED -> "never checked"
            UpdateStatusOutcome.NO_UPDATE -> "no update available"
            UpdateStatusOutcome.AVAILABLE -> "update available"
            UpdateStatusOutcome.AWAITING_PARENT -> "waiting for a parent to approve the update"
            UpdateStatusOutcome.AWAITING_PARENT_PIN -> "waiting for a parent to pin the next update"
            UpdateStatusOutcome.SUBMITTED -> "submitted to Android"
            UpdateStatusOutcome.USER_ACTION_REQUIRED -> "waiting for user confirmation"
            UpdateStatusOutcome.INSTALLED -> "installed"
            UpdateStatusOutcome.FAILED -> {
                val detail =
                    status.detail.takeIf(String::isNotBlank)?.let { raw ->
                        errorMapper.messageForDetail(
                            detail = raw,
                            fallback = "the update could not be installed",
                        )
                    }
                if (detail != null) "failed ($detail)" else "failed"
            }
            UpdateStatusOutcome.HALTED -> "halted after repeated failures"
        }
    if (status.checkedAtEpochMillis <= 0L) return outcome
    val at =
        Instant
            .ofEpochMilli(status.checkedAtEpochMillis)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
    val version =
        status.versionCode
            .takeIf { it > 0 }
            ?.let { "; version $it" }
            .orEmpty()
    return "$outcome at $at$version"
}

private fun fieldUnavailable(
    status: DeviceOwnerStatus,
    keys: Set<String>,
): Boolean =
    status.readState == DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE ||
        status.readErrors.any { error -> keys.any { key -> error == key || error.startsWith("$key:") } }

private fun verifiedText(
    status: DeviceOwnerStatus,
    keys: Set<String>,
    value: String,
    emptyValue: String,
): String = if (fieldUnavailable(status, keys)) "could not verify" else value.ifBlank { emptyValue }

private fun verifiedBoolean(
    status: DeviceOwnerStatus,
    keys: Set<String>,
    value: Boolean,
): String = if (fieldUnavailable(status, keys)) "could not verify" else value.toString()

private fun verifiedList(
    status: DeviceOwnerStatus,
    keys: Set<String>,
    value: List<String>,
    emptyValue: String,
): String = verifiedText(status, keys, value.joinToString(), emptyValue)

@Composable
internal fun OwnerStatusDetails(status: DeviceOwnerStatus) {
    // A wide window holds two of these to a row: they are one-line facts (a restriction
    // list, a boolean, a profile name) and twelve of them in a single 720dp column is a
    // column of white space to the right of each sentence. The flow keeps the declaration
    // order — a reader hears the same list on a phone and on a tablet — and a short last
    // row is left half-width rather than stretched.
    PdCardColumns {
        StatusLine(
            "Active restrictions: ${
                verifiedList(status, setOf("restrictions"), status.restrictions, "none")
            }",
        )
        StatusLine(
            "Phone Diary uninstall blocked: ${
                verifiedBoolean(status, setOf("uninstall_block"), status.uninstallBlocked)
            }",
        )
        StatusLine(
            "Phone Diary force-stop/data controls blocked: ${
                verifiedBoolean(status, setOf("user_control"), status.userControlDisabled)
            }",
        )
        StatusLine(
            "Suspended apps: ${
                verifiedList(
                    status,
                    setOf("package_inventory", "suspended"),
                    status.suspendedPackages,
                    "none",
                )
            }",
        )
        StatusLine(
            "Hidden apps: ${
                verifiedList(status, setOf("package_inventory", "hidden"), status.hiddenPackages, "none")
            }",
        )
        StatusLine(
            "Focus allowlist: ${
                verifiedList(status, setOf("lock_task"), status.lockTaskPackages, "not active")
            }",
        )
        StatusLine(
            "Private DNS: ${
                verifiedText(status, setOf("private_dns"), status.privateDns, "automatic")
            }",
        )
        StatusLine(
            "Always-on VPN: ${
                verifiedText(status, setOf("vpn"), status.vpn, "off")
            }",
        )
        StatusLine(
            "Factory reset protection accounts: ${
                if (fieldUnavailable(status, setOf("frp"))) "could not verify" else status.frpAccounts
            } configured",
        )
        StatusLine(
            "Hardening profile: ${
                if (fieldUnavailable(status, setOf("policy"))) {
                    "could not verify"
                } else {
                    status.hardeningProfile?.name?.lowercase() ?: "unknown"
                }
            }",
        )
        StatusLine(
            "Affiliation: ${
                if (fieldUnavailable(status, setOf("affiliation"))) {
                    "could not verify"
                } else if (status.affiliationVerified) {
                    "verified"
                } else {
                    "not verified"
                }
            }",
        )
        StatusLine(
            "Browser managed bundle: ${
                verifiedText(status, setOf("policy"), status.browserBundle, "none")
            }",
        )
        StatusLine(
            "Android update policy: ${
                verifiedText(status, setOf("policy"), status.updatePolicy, "automatic")
            }",
        )
        StatusLine("Last update check: ${formatUpdateStatus(status.updateStatus)}")
    }
}

/** One fact in the status wall: as wide as the wall's current column, never wider. */
@Composable
private fun FlowRowScope.StatusLine(text: String) {
    Text(text = text, modifier = Modifier.weight(1f))
}

/**
 * The local half of the unenrolment guard.
 *
 * A phone cannot stop being managed from itself — with one exception, and it is the one the
 * family promised: the day `graduation_at` names. Before that day the only path is a signed,
 * device-bound command from the parent portal (`unenroll_device_owner`, applied by
 * `CommandApplier`), because a control on the managed device that removed management would be
 * a control the managed user could press. On the day itself, requiring a parent's signature
 * would turn an eighteen-year-old's autonomy into a request she can be refused, which is the
 * trap R10-ADV8-05 exists to close. [availableLocally] is therefore a function of the
 * graduation decision and of nothing else: no phone state, no policy revision, no clock the
 * phone's owner can set.
 */
internal object UnenrollGuard {
    /** True on every day before the promised one: there is no local path to unenrolment. */
    const val AVAILABLE_BEFORE_GRADUATION: Boolean = false

    /** Who can do it, in the words the screen uses, when the date has not arrived. */
    const val EXPLANATION =
        "Only the parent portal can stop managing this phone before the day it was promised. " +
            "It sends a signed, device-bound command; there is no local removal PIN."

    /** The action a young adult presses on the day itself. */
    const val GRADUATION_ACTION = "Finish managing this phone"

    /** Whether this phone may release itself, now. */
    fun availableLocally(decision: GraduationGate.Decision): Boolean = decision is GraduationGate.Decision.MayGraduate

    /** What the card says, given where the calendar stands. */
    fun explanation(decision: GraduationGate.Decision): String =
        when (decision) {
            GraduationGate.Decision.NotSet -> EXPLANATION
            is GraduationGate.Decision.NotYet ->
                "$EXPLANATION This phone stops being managed on ${decision.graduationAt}."
            is GraduationGate.Decision.MayGraduate ->
                "The day this phone was promised has arrived (${decision.graduationAt}). It can " +
                    "stop being managed from here, without asking anyone."
            // Not a "not yet": this phone cannot tell what day it is, and saying "not yet"
            // would be a claim about the calendar it cannot support.
            GraduationGate.Decision.ClockUntrusted ->
                "This phone's clock is not trusted, so the day it was promised cannot be checked. " +
                    "It syncs with the parent portal to learn the real time; until then, nothing here changes."
        }
}

/**
 * The unenrolment control: the question answered where it is asked.
 *
 * The button is drawn for an owner even when the answer is no, because a person looking for
 * "how do I stop this" needs to see that the question exists and where the answer lives; a
 * hidden control reads as a feature that was forgotten. Its enabled state comes from the
 * calendar decision *and* from the app actually holding the Device Owner role: a device admin
 * that is not the owner can see the question, but `clearDeviceOwnerApp` — the only operation
 * that ends management — needs the owner role, so the local action stays off there and the
 * card says so instead of offering a button that would fail.
 *
 * Before that day the card is not a dead end: it asks the phone whether the parent portal can
 * issue a bound, signed offboarding command at all ([DeviceOwnerUnenroller.hasRemoteOffboardingBinding]),
 * and when it can it says so and offers to sync now, so the command a parent already sent is
 * applied on this launch rather than on the next fifteen-minute cycle.
 *
 * Pressing the control asks a second question ([UnenrollConfirmationDialog]) before
 * [onGraduate] runs: the action releases the phone and cannot be undone from this phone, so
 * it never fires from a single tap on a card that is also used to explain the portal path.
 */
@Composable
private fun GuardedUnenrollCard(
    decision: GraduationGate.Decision,
    status: DeviceOwnerStatus,
    portalReady: Boolean,
    busy: Boolean,
    notice: GraduationNotice?,
    onGraduate: () -> Unit,
    onSyncNow: () -> Unit,
) {
    val available = canReleaseLocally(status, decision, busy)
    var confirming by remember { mutableStateOf(false) }
    PdCard(title = "Stopping management") {
        Text(UnenrollGuard.explanation(decision), style = MaterialTheme.typography.bodySmall)
        when {
            status.isConfirmedOwner ->
                PdDangerButton(
                    label = if (available) UnenrollGuard.GRADUATION_ACTION else "Stop managing this phone",
                    enabled = available && !busy,
                    // The question is asked here, not by the card's caller: the control is a
                    // single tap, and what it ends cannot be undone from this phone.
                    onClick = { confirming = true },
                )
            status.isOwner ->
                // The owner role is present but the read is partial: the phone is managed,
                // so the card must not call it a non-owner, and the action must not claim
                // to work while the state it depends on is still unknown.
                Text(
                    "Management is present, but it could not be read completely, so this " +
                        "phone cannot release itself yet. Check again shortly.",
                    style = MaterialTheme.typography.bodySmall,
                )
            else ->
                Text(
                    "This phone is managed as a device administrator, not as Device Owner. " +
                        "This phone cannot release it from here; only the person or portal that " +
                        "manages it can remove that role.",
                    style = MaterialTheme.typography.bodySmall,
                )
        }
        Text(
            when {
                status.isConfirmedOwner && available ->
                    "The rules, the app blocks and the hidden apps come off in the same order a " +
                        "parent's signed offboarding uses, and this phone records that it happened."
                status.isOwner ->
                    "Management is present but not fully verified; the local release is " +
                        "unavailable until the read completes."
                else ->
                    "Ask your parent to remove this phone from the family in the portal. The " +
                        "command is checked against this phone's own key, and this phone reports " +
                        "the result."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (!available && status.isOwner && portalReady && !busy) {
            PdSecondaryButton(label = "Check for the portal's removal now", onClick = onSyncNow)
        }
        if (notice != null) {
            PdCalloutBox(
                sentence = notice.sentence,
                tone = notice.tone,
                announce = true,
            )
        }
    }
    if (confirming) {
        UnenrollConfirmationDialog(
            onConfirm = {
                confirming = false
                onGraduate()
            },
            onDismiss = { confirming = false },
        )
    }
}

/**
 * The sentence and explicit badge tone shown after a graduation attempt.
 *
 * Success uses [PdBadgeTone.Ok], partial release or not-yet answers use [PdBadgeTone.Warn],
 * and refusals or failures use [PdBadgeTone.Bad]. Raw internal error tokens from
 * [UnenrollReport.errors] are mapped through [UserErrorMapper] rather than shown verbatim.
 */
internal data class GraduationNotice(
    val sentence: String,
    val tone: PdBadgeTone,
) {
    companion object {
        fun from(
            report: UnenrollReport,
            errorMapper: UserErrorMapper = ErrorTextUserErrorMapper,
        ): GraduationNotice =
            when {
                report.ownerCleared && report.authorized ->
                    GraduationNotice(
                        sentence =
                            "This phone is no longer managed. Its rules, its app blocks and its hidden apps " +
                                "were released, and the phone recorded that it happened.",
                        tone = PdBadgeTone.Ok,
                    )
                report.ownerCleared ->
                    GraduationNotice(
                        sentence =
                            "Management was released, but the phone could not finish clearing its own enrollment. " +
                                mappedDetail(report.errors, errorMapper),
                        tone = PdBadgeTone.Warn,
                    )
                report.errors.any { it.startsWith("graduation_date_not_reached") } ->
                    GraduationNotice(
                        sentence = "The day this phone was promised has not arrived yet. Nothing changed.",
                        tone = PdBadgeTone.Warn,
                    )
                report.errors.contains("graduation_date_not_set") ->
                    GraduationNotice(
                        sentence =
                            "No graduation date was written when this phone was paired, so only a parent can " +
                                "stop managing it.",
                        tone = PdBadgeTone.Warn,
                    )
                report.errors.contains("clear_device_owner_rejected") ->
                    GraduationNotice(
                        sentence =
                            "Android refused the final removal, so this phone is still managed. It was not " +
                                "released and keeps its rules and blocks. Try again, or ask your parent to " +
                                "remove this phone from the family in the portal.",
                        tone = PdBadgeTone.Bad,
                    )
                report.authorized ->
                    GraduationNotice(
                        sentence =
                            "This phone is still managed. ${mappedDetail(report.errors, errorMapper)} " +
                                "Try again, or ask your parent to remove this phone from the family in the portal.",
                        tone = PdBadgeTone.Bad,
                    )
                else ->
                    GraduationNotice(
                        sentence =
                            "This phone could not finish managing itself just now. " +
                                mappedDetail(report.errors, errorMapper),
                        tone = PdBadgeTone.Bad,
                    )
            }

        private fun mappedDetail(
            errors: List<String>,
            errorMapper: UserErrorMapper,
        ): String =
            errorMapper.messageForDetail(
                detail = errors.firstOrNull(String::isNotBlank),
                fallback = "Something went wrong while completing the change.",
            )
    }
}

/**
 * What the phone says after a young adult finishes managing it (R10-ADV8-05).
 *
 * Kept out of the composable so the three answers are one decision each rather than a nested
 * ternary inside a card, and so a JVM test can read them.
 *
 * The distinction that matters is `ownerCleared`, not `authorized`: a report can be authorized
 * (the date arrived, the signature was valid) and still fail the teardown. Calling that a
 * release would tell a family their phone was unenrolled while the system still owns it, which
 * is worse than no answer at all.
 */
internal fun graduationReportSentence(report: UnenrollReport): String = GraduationNotice.from(report).sentence

/**
 * Whether this phone may release its own management right now.
 *
 * Three things must hold together, and they must not be able to disagree: the app holds the
 * Device Owner role (`isConfirmedOwner`, not merely device-admin), the calendar has arrived
 * ([UnenrollGuard.availableLocally], which reads the graduation date written at pairing and
 * nothing else), and no attempt is in flight. The card's enabled state and the dialog's
 * confirm action both come from here, so the control cannot be enabled by a stale screen or
 * by a policy revision.
 */
internal fun canReleaseLocally(
    status: DeviceOwnerStatus,
    decision: GraduationGate.Decision,
    busy: Boolean,
): Boolean = status.isConfirmedOwner && UnenrollGuard.availableLocally(decision) && !busy

@Composable
fun DeviceOwnerStatusScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(DeviceOwnerStatus.loading()) }
    var graduation by remember { mutableStateOf<GraduationGate.Decision>(GraduationGate.Decision.NotSet) }
    var graduateBusy by remember { mutableStateOf(false) }
    var graduateNotice by remember { mutableStateOf<GraduationNotice?>(null) }
    // Whether the portal can issue a signed offboarding command for this phone at all. Read
    // once per refresh: it depends on the enrollment and the pinned policy key, not on a clock.
    var portalReady by remember { mutableStateOf(false) }

    fun refreshStatus() {
        scope.launch {
            val read =
                withContext(Dispatchers.IO) {
                    DeviceOwnerStatusReader.read(context) to GraduationGate.status(context)
                }
            status = read.first
            graduation = read.second
            portalReady = withContext(Dispatchers.IO) { DeviceOwnerUnenroller.hasRemoteOffboardingBinding(context) }
        }
    }

    /**
     * Asks the server now whether the family has removed this phone.
     *
     * The same question the periodic sync asks, on demand: a parent who has just confirmed
     * the removal in the portal should not have to wait for the next window to see it land.
     * The notice says what happened either way.
     */
    fun checkForPortalRemoval() {
        if (graduateBusy) return
        graduateBusy = true
        graduateNotice = null
        scope.launch {
            withContext(Dispatchers.IO) { SyncWorker.runNow(context) }
            graduateBusy = false
            graduateNotice =
                GraduationNotice(
                    sentence =
                        "Checked with the portal. If the removal was approved, this phone has already applied it.",
                    tone = PdBadgeTone.Ok,
                )
            refreshStatus()
        }
    }

    /**
     * The one local path to unenrolment, and it is the calendar's decision, not this screen's.
     *
     * [DeviceOwnerUnenroller.unenrollSelf] re-checks the date against the anchored clock, so a
     * stale screen (one drawn yesterday, a phone whose midnight passed while it was open) cannot
     * release early. A refusal is shown as a sentence, not as an error state: it is the answer
     * to the question, and it is "not yet".
     */
    fun graduate() {
        if (graduateBusy) return
        graduateBusy = true
        graduateNotice = null
        scope.launch {
            val report =
                withContext(Dispatchers.IO) {
                    DeviceOwnerUnenroller.unenrollSelf(context)
                }
            graduateBusy = false
            graduateNotice = GraduationNotice.from(report)
            refreshStatus()
        }
    }

    LaunchedEffect(lifecycleOwner, context) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                refreshStatus()
                delay(30_000L)
            }
        }
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (DeviceOwnerStatusRefresh.shouldRefresh(event)) refreshStatus()
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
    ) {
        PdCard(title = "Device management") {
            val loading = status.readErrors.contains("status_loading")
            val (managementLabel, managementTone) = managementBadge(status)
            // A read that is still running is not a failure to verify. The card used to wear
            // a warning badge and say "could not verify" from the first frame, which told a
            // parent something was wrong before anything had been looked at; the placeholder
            // claims only that the reading is happening, and says so once rather than as a
            // row of bars (CalmSkeleton clears itself from the tree).
            if (loading) {
                CalmSkeleton(
                    modifier = Modifier.fillMaxWidth(),
                    lines = 3,
                    label = "Reading the phone's management state",
                )
            } else {
                PdStatusBadge(label = managementLabel, tone = managementTone)
                Text(managementText(status), style = MaterialTheme.typography.bodySmall)
            }
            if (status.isConfirmedOwner) {
                OwnerStatusDetails(status)
            } else if (status.readState == DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL) {
                Text(
                    "Unavailable checks: ${unavailableChecksLabel(status.readErrors)}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        // The unenrolment question only exists on a phone that is managed, and it is answered
        // by the portal rather than here — the card says so where a person would look for it.
        // It is drawn for a device-owner install and for a device-admin install; the local
        // action itself is gated on the owner role inside the card.
        if (status.isConfirmedOwner || status.isDeviceAdmin) {
            GuardedUnenrollCard(
                decision = graduation,
                status = status,
                portalReady = portalReady,
                busy = graduateBusy,
                notice = graduateNotice,
                onGraduate = ::graduate,
                onSyncNow = ::checkForPortalRemoval,
            )
        }
    }
}
