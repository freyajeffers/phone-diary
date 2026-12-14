package com.jeffers.phonediary.sneakernet

import android.content.Context
import android.net.Uri
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerPolicyController
import com.jeffers.phonediary.admin.DeviceOwnerScheduleCoordinator
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Moving bytes between this phone and a file, for the days the network is not there.
 *
 * Two directions, and they are deliberately not symmetric:
 *
 *  * **Out** — the unsent queue leaves as an encrypted file. The parent carries it to any
 *    machine with a connection and uploads it on the portal. Nothing is deleted from the
 *    queue: a file that was copied but never delivered must not cost the child their
 *    diary, so the queue settles the normal way once a sync reaches the server.
 *  * **In** — a policy file is verified and applied. It is the same six fields the server
 *    serves, checked by the same code, so a USB stick is not a weaker path than HTTPS.
 *
 * Everything here is blocking file and crypto work; callers run it off the main thread.
 */
object SneakernetTransfer {
    /** What an export wrote, for a sentence the person holding the phone can act on. */
    data class Exported(
        val events: Int,
        val bytes: Int,
    )

    /** What an import applied. */
    data class Imported(
        val revision: Int,
    )

    /**
     * Writes this phone's unsent queue to [uri].
     *
     * @throws SneakernetFormat.NotBundle when the queue cannot be described in a bundle
     *   (nothing queued, or no enrollment to name), because a file that says nothing is
     *   worse than an honest refusal.
     */
    fun exportEvents(
        context: Context,
        uri: Uri,
        passphrase: CharArray,
    ): Exported {
        val enrollment =
            DeviceStore(context).load()
                ?: throw SneakernetFormat.NotBundle("This phone is not set up, so it has nothing to carry.")
        val queued = EventStore(context).peek()
        if (queued.isEmpty()) {
            throw SneakernetFormat.NotBundle("There is nothing waiting to send, so there is nothing to carry.")
        }

        val plaintext =
            SneakernetBundle.eventsBody(
                events = queued,
                familyId = enrollment.familyId,
                deviceId = enrollment.deviceId,
                createdAt = now(),
            )
        val container = SneakernetFormat.seal(plaintext, passphrase)
        context.contentResolver.openOutputStream(uri)?.use { stream -> stream.write(container) }
            ?: throw SneakernetFormat.NotBundle("That place cannot be written to.")
        return Exported(events = queued.size, bytes = container.size)
    }

    /**
     * Reads a policy bundle from [uri] and applies it.
     *
     * The file's own header is inspected before the passphrase is spent, so a wrong file
     * costs nothing, and the family is checked before the signature so a bundle meant for
     * another child is refused as such rather than as a cryptographic failure.
     */
    fun importPolicy(
        context: Context,
        uri: Uri,
        passphrase: CharArray,
    ): Imported {
        val enrollment =
            DeviceStore(context).load()
                ?: throw SneakernetBundle.NotABundle(
                    "This phone is not set up, so it has no family to take rules from.",
                )

        val body = readPolicyBundle(context, uri, passphrase)
        val payload = checkNotNull(body.policy)

        val outcome =
            SneakernetPolicy.install(
                payload = payload,
                store = PolicyStore(context),
                expectedFamilyId = enrollment.familyId,
                bundleFamilyId = body.familyId,
                expectedDeviceId = enrollment.deviceId,
                bundleDeviceId = body.deviceId,
                harden = { policy, categories -> hardeningFailure(context, policy, categories) },
            )

        return when (outcome) {
            is SneakernetPolicy.Outcome.Applied -> {
                runCatching { DeviceOwnerScheduleCoordinator.refresh(context) }
                // The child's own receipt, so a limit that arrived by hand is as visible as
                // one that arrived over the network.
                runCatching { CaptureLog.forContext(context).record(POLICY_IMPORTED, "from a file") }
                Imported(outcome.revision)
            }
            is SneakernetPolicy.Outcome.Refused -> throw PolicyBundleRefused(outcome.reason)
            SneakernetPolicy.Outcome.Current -> throw PolicyBundleRefused(ALREADY_CURRENT)
        }
    }

    /**
     * Opens the file and insists it is a policy, before anything is applied.
     *
     * The header is inspected before the passphrase is spent, and the kind before the
     * signature is checked: a wrong file and a diary bundle are both cheap to refuse, and
     * refusing them first is what makes the passphrase's cost land only on real bundles.
     */
    private fun readPolicyBundle(
        context: Context,
        uri: Uri,
        passphrase: CharArray,
    ): SneakernetBundle.Body {
        val container = readContainer(context, uri)
        SneakernetFormat.inspect(container)
        val body = SneakernetBundle.read(SneakernetFormat.open(container, passphrase))
        if (body.kind != SneakernetBundle.KIND_POLICY) {
            throw SneakernetBundle.NotABundle("That bundle carries diary entries, not a policy.")
        }
        if (body.policy == null) {
            throw SneakernetBundle.NotABundle("That policy bundle carries no policy.")
        }
        return body
    }

    /**
     * Reads the file, refusing one larger than a bundle can be.
     *
     * The ceiling is enforced while reading rather than after, so a stranger's file cannot
     * exhaust a child's phone; `readNBytes` is newer than this app's minSdk, hence the loop.
     */
    private fun readContainer(
        context: Context,
        uri: Uri,
    ): ByteArray =
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val buffer = ByteArray(SneakernetBundle.MAX_BYTES + 1)
            var filled = 0
            while (filled < buffer.size) {
                val read = stream.read(buffer, filled, buffer.size - filled)
                if (read <= 0) break
                filled += read
            }
            if (filled > SneakernetBundle.MAX_BYTES) {
                throw SneakernetBundle.NotABundle("That file is too large to be a Phone Diary bundle.")
            }
            buffer.copyOf(filled)
        } ?: throw SneakernetFormat.NotBundle("That file cannot be read.")

    /** The stable failure code hardening reports, or null when it let the policy through. */
    private fun hardeningFailure(
        context: Context,
        policy: com.jeffers.phonediary.data.ManagedDevicePolicy,
        categories: Set<String>,
    ): String? =
        when (val outcome = DeviceOwnerGuard.harden(context, policy, categories)) {
            is DeviceOwnerPolicyController.Outcome.Failed -> outcome.reason
            else -> null
        }

    /** A policy bundle that was read, verified and refused. */
    class PolicyBundleRefused(
        val reason: String,
    ) : Exception(reason)

    /** This phone already holds this revision or newer. */
    const val ALREADY_CURRENT: String = "already_current"

    /** The receipt type for a policy that arrived as a file. */
    const val POLICY_IMPORTED: String = "POLICY_IMPORTED"

    private fun now(): String = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
}
