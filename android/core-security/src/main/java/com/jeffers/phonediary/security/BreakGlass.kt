package com.jeffers.phonediary.security

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * What this phone remembers about break-glass attempts.
 *
 * One value rather than three fields because a verdict has to replace all of it at once:
 * a code that is accepted clears the failure count *and* the lockout, and a code that is
 * wrong advances the count and may arm the lockout. Splitting those across fields is how
 * a phone ends up locked after a success.
 */
data class BreakGlassState(
    /** Highest step spent per scope. A step at or below this is a replay. */
    val lastStepByScope: Map<String, Long> = emptyMap(),
    /** Consecutive wrong codes, reset by any accepted code. */
    val failures: Int = 0,
    /** Monotonic deadline (`elapsedRealtime`) while guessing is paused; 0 when it is not. */
    val lockedUntilElapsedMillis: Long = 0L,
    /**
     * The boot the deadline above was measured on, or -1 when no deadline was armed.
     *
     * `elapsedRealtime` restarts at every boot, so a deadline armed on one boot is a number
     * about a clock that no longer exists. Without this field a phone that had been up for a
     * day and then rebooted compared the old deadline against a few seconds of uptime and
     * stayed locked for as long as the previous boot had lasted — a multi-day offline
     * lockout, from a code the parent was still holding (R12-CR-07).
     */
    val lockedBootCount: Long = BreakGlass.UNKNOWN_BOOT,
)

/** The answer to one typed code. */
sealed interface BreakGlassVerdict {
    /** [scope] says which action the code was minted for, so the phone applies that one. */
    data class Accepted(
        val scope: String,
        val step: Long,
        val state: BreakGlassState,
    ) : BreakGlassVerdict

    /** A real code, already spent. Distinguished from a wrong one so the screen can say so. */
    data class Replayed(
        val scope: String,
        val state: BreakGlassState,
    ) : BreakGlassVerdict

    data class WrongCode(
        val state: BreakGlassState,
    ) : BreakGlassVerdict

    data class Locked(
        val remainingMillis: Long,
        val state: BreakGlassState,
    ) : BreakGlassVerdict
}

/**
 * The offline break-glass code: HKDF-scoped HMAC-SHA256 TOTP (RFC 6238), verified on the
 * phone with no network.
 *
 * A parent who cannot reach the server still has to be able to lift a block, and a rule
 * that only works when the server is up is a rule that fails exactly when it matters. So
 * the phone holds a 32-byte master seed (wrapped by [DeviceKeyVault]) and derives one
 * subkey per action:
 *
 *     HKDF-SHA256(master, salt = device id, info = "pd:bg:v1:" + scope)
 *
 * The scope in the info string is what makes a code for "fifteen more minutes" useless as
 * a code for anything else: the keys are different, so the eight digits are different.
 * The device id in the salt keeps two phones that somehow share a seed from accepting each
 * other's codes.
 *
 * What this does *not* do, stated plainly: it cannot stop someone who has the seed from
 * minting codes. The seed lives in Keystore-wrapped storage and is only unwrapped inside
 * this app, which is the same boundary every other key in the app already relies on.
 *
 * The server-side half of the design (a KEK-sealed copy of the seed and the audited
 * derivation a parent uses to read a code out) lives in
 * `supabase/migrations/20261207130000_breakglass_totp.sql`. Both halves compute the same
 * numbers; `BreakGlassTest` pins them to the RFC vectors so neither can drift alone.
 */
object BreakGlass {
    const val SEED_BYTES = 32
    const val DIGITS = 8
    const val PERIOD_SECONDS = 30L
    const val INFO_PREFIX = "pd:bg:v1:"

    /** A lockout with no boot on record. Matches nothing, so it is never honoured. */
    const val UNKNOWN_BOOT = -1L

    /**
     * The scopes the phone is willing to redeem.
     *
     * Ordered by how little they cost the family: extra time first, then a pause, then
     * releasing the app. A code's digits only match the scope it was minted for, so trying
     * all three cannot turn a bonus code into a pause — it only spares the child from
     * having to guess which button the parent meant.
     */
    val DEVICE_SCOPES = listOf("bonus_30m", "dns_pause_15m", "exit_focus")

    /** Owner-only, and never redeemed here: it removes the phone's management entirely. */
    const val UNENROLL_SCOPE = "unenroll"

    val SCOPES = DEVICE_SCOPES + UNENROLL_SCOPE

    /**
     * The scopes the block screen will even look at.
     *
     * [DEVICE_SCOPES] plus the owner's — the last one is recognised so an owner's code is
     * answered with "that code belongs to the portal" instead of "that code did not match".
     * Recognising it is not performing it: [com.jeffers.phonediary.guard.BreakGlassRedeemer]
     * refuses the scope and says where it belongs (R12-A8-07).
     */
    val ATTEMPTED_SCOPES = DEVICE_SCOPES + UNENROLL_SCOPE

    /** A fresh master seed. 32 bytes is the HKDF output length and the HMAC key size. */
    fun newSeed(): ByteArray {
        val seed = ByteArray(SEED_BYTES)
        SecureRandom().nextBytes(seed)
        return seed
    }

    /** HKDF-SHA256 (RFC 5869): extract, then one expand block — 32 bytes is all TOTP needs. */
    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
    ): ByteArray {
        // An absent salt is HashLen zero bytes (RFC 5869 §2.2), not the empty string.
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "HmacSHA256")) }
        mac.update(info)
        mac.update(0x01)
        return mac.doFinal()
    }

    /** The action-scoped subkey: the device salts it, the scope is its info. */
    fun scopeKey(
        seed: ByteArray,
        deviceId: String,
        scope: String,
    ): ByteArray =
        hkdfSha256(
            seed,
            deviceId.toByteArray(Charsets.UTF_8),
            (INFO_PREFIX + scope).toByteArray(Charsets.UTF_8),
        )

    /** The eight digits for one counter value: HMAC, dynamic truncation, zero-padded. */
    fun code(
        key: ByteArray,
        step: Long,
    ): String {
        val counter = ByteArray(8)
        var remaining = step
        for (index in 7 downTo 0) {
            counter[index] = (remaining and 0xFF).toByte()
            remaining = remaining shr 8
        }
        val mac = hmac(key, counter)
        val offset = mac[mac.size - 1].toInt() and 0x0F
        val binary =
            ((mac[offset].toInt() and 0x7F) shl 24) or
                ((mac[offset + 1].toInt() and 0xFF) shl 16) or
                ((mac[offset + 2].toInt() and 0xFF) shl 8) or
                (mac[offset + 3].toInt() and 0xFF)
        return (binary % 100_000_000).toString().padStart(DIGITS, '0')
    }

    /** Digits only: a parent reading a code out loud says "1234 5678", not eight characters. */
    fun digitsOnly(text: String): String = text.filter { it in '0'..'9' }.take(DIGITS)

    /**
     * How long guessing stops for, given how many consecutive wrong codes there have been.
     *
     * Three is where a typo becomes a pattern; eight is where the phone stops being polite.
     * The deadline rides `elapsedRealtime`, so moving the wall clock neither shortens nor
     * extends it. A reboot clears it, which is the honest cost of using a monotonic clock:
     * a child who reboots a managed phone still has the block screen waiting for them.
     */
    fun lockoutMillis(failures: Int): Long =
        when {
            failures >= 8 -> 30 * 60_000L
            failures >= 5 -> 5 * 60_000L
            failures >= 3 -> 30_000L
            else -> 0L
        }

    /**
     * One typed code against one phone.
     *
     * Drift: the current thirty-second step and its two neighbours are accepted, because a
     * parent reading a code out takes longer than thirty seconds and the phone's clock is
     * only as good as its last sync. Replay: a step at or below the one already spent for
     * that scope is refused even though its digits are right — the same code must not open
     * two blocks.
     */
    fun verify(
        typed: String,
        seed: ByteArray,
        deviceId: String,
        scopes: List<String>,
        state: BreakGlassState,
        wallMillis: Long,
        nowElapsedMillis: Long,
        nowBootCount: Long,
    ): BreakGlassVerdict {
        val locked = lockoutInForce(state, nowElapsedMillis, nowBootCount)
        if (locked != null) return locked
        // A deadline from another boot is dropped here, not in the answer above: the caller
        // stores what it is given, so this is where a stale lockout stops existing.
        val current = if (state.lockedUntilElapsedMillis > 0L) state.copy(lockedUntilElapsedMillis = 0L) else state

        val digits = digitsOnly(typed)
        if (digits.length != DIGITS) return wrong(current, nowElapsedMillis, nowBootCount)

        val currentStep = Math.floorDiv(wallMillis, PERIOD_SECONDS * 1000L)
        var replayed: String? = null
        for (scope in scopes) {
            val key = scopeKey(seed, deviceId, scope)
            for (offset in -1L..1L) {
                val step = currentStep + offset
                if (step < 0) continue
                if (!MessageDigest.isEqual(code(key, step).toByteArray(), digits.toByteArray())) continue
                val last = state.lastStepByScope[scope]
                if (last != null && step <= last) {
                    replayed = scope
                    continue
                }
                return BreakGlassVerdict.Accepted(
                    scope = scope,
                    step = step,
                    state =
                        current.copy(
                            lastStepByScope = current.lastStepByScope + (scope to step),
                            failures = 0,
                            lockedUntilElapsedMillis = 0L,
                            lockedBootCount = nowBootCount,
                        ),
                )
            }
        }
        if (replayed != null) return BreakGlassVerdict.Replayed(replayed, current)
        return wrong(current, nowElapsedMillis, nowBootCount)
    }

    /**
     * The lockout that is still in force, or null.
     *
     * Two independent bounds, because one is not enough. The deadline only counts on the boot
     * that armed it — `elapsedRealtime` restarts at every boot, so a deadline from an earlier
     * one is a measurement of a clock that no longer exists (R12-CR-07). And the remaining
     * time is clamped to the ladder's ceiling for the failures already on record, so even a
     * phone whose boot identity cannot be read can never be locked for longer than its own
     * failure count allows.
     */
    private fun lockoutInForce(
        state: BreakGlassState,
        nowElapsedMillis: Long,
        nowBootCount: Long,
    ): BreakGlassVerdict.Locked? {
        val lockedUntil = state.lockedUntilElapsedMillis
        if (lockedUntil <= nowElapsedMillis) return null
        if (state.lockedBootCount < 0L || state.lockedBootCount != nowBootCount) return null
        val ceiling = lockoutMillis(state.failures)
        if (ceiling <= 0L) return null
        return BreakGlassVerdict.Locked((lockedUntil - nowElapsedMillis).coerceAtMost(ceiling), state)
    }

    /** One failure, and the lockout if this failure is the one that arms it. */
    private fun wrong(
        state: BreakGlassState,
        nowElapsedMillis: Long,
        nowBootCount: Long,
    ): BreakGlassVerdict {
        val failures = state.failures + 1
        val wait = lockoutMillis(failures)
        return BreakGlassVerdict.WrongCode(
            state.copy(
                failures = failures,
                lockedUntilElapsedMillis = if (wait > 0) nowElapsedMillis + wait else 0L,
                lockedBootCount = if (wait > 0) nowBootCount else state.lockedBootCount,
            ),
        )
    }

    private fun hmac(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        return mac.doFinal(data)
    }
}
