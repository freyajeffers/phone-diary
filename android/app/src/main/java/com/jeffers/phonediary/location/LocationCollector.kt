package com.jeffers.phonediary.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.util.Log
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.device.LocationAccess
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.round

/**
 * A position sample, already reduced to the precision this family is allowed.
 *
 * The device coarsens before uploading, not only after: the server rounds what
 * arrives as a second line of defence, but the strongest guarantee is that exact
 * coordinates never leave the phone when the family has not consented to them.
 */
data class LocationSample(
    val latitude: Double,
    val longitude: Double,
    val accuracyMetres: Float,
    val provider: String,
    val precision: String,
    val altitudeMetres: Double? = null,
    val speedMetresPerSecond: Float? = null,
    val bearingDegrees: Float? = null,
    val isMocked: Boolean = false,
    /** Seconds between the fix and the moment it was read; null when unknown. */
    val ageSeconds: Long? = null,
    /**
     * When the position was actually measured. The diary records the event at this
     * instant, not at upload time: a fix replayed from four hours ago belongs four
     * hours ago, or the timeline puts her somewhere she was not.
     */
    val fixTimeMillis: Long? = null,
)

object LocationPrecision {
    /**
     * Rounds to two decimals, roughly 1 km. Deliberately the same rule the server
     * applies, so a coarse sample and a coarsened one are indistinguishable —
     * otherwise the shape of the data would reveal which device had consent.
     */
    fun coarsen(value: Double): Double = round(value * 100.0) / 100.0

    // The parameters are the fix's own fields; a wrapper type here would only rename them.
    @Suppress("LongParameterList")
    fun sample(
        latitude: Double,
        longitude: Double,
        accuracy: Float,
        provider: String,
        precise: Boolean,
        altitude: Double? = null,
        speed: Float? = null,
        bearing: Float? = null,
        mocked: Boolean = false,
        ageSeconds: Long? = null,
        fixTimeMillis: Long? = null,
    ): LocationSample {
        val coords =
            if (precise) latitude to longitude else coarsen(latitude) to coarsen(longitude)

        return LocationSample(
            latitude = coords.first,
            longitude = coords.second,
            accuracyMetres = accuracy,
            provider = provider,
            precision = if (precise) "exact" else "coarse",
            // Altitude and speed describe the same position, so they are kept
            // with it rather than discarded as "extra"; a mocked fix is marked
            // so a parent is never shown a developer's test coordinate as real.
            altitudeMetres = altitude,
            speedMetresPerSecond = speed,
            bearingDegrees = bearing,
            isMocked = mocked,
            ageSeconds = ageSeconds,
            fixTimeMillis = fixTimeMillis,
        )
    }
}

/**
 * Reads position from the platform, without Play Services.
 *
 * `LocationManager` rather than FusedLocationProvider because the app ships on
 * F-Droid and must work on a device with no Google services at all.
 *
 * This deliberately does not request continuous updates: a periodic sample on the
 * sync cycle answers the questions a parent actually asks ("did they get to
 * school?") without building a movement trace, which is a different and more
 * invasive product.
 */
class LocationCollector(
    private val context: Context,
) {
    /**
     * The three answers a sample depends on, in one place.
     *
     * `permitted` is only the first of them: a phone with the permission granted and the
     * Location switch off refuses every read, and one granted "while using the app" reads
     * nothing from a sync that runs with the app closed. Both used to look identical from
     * inside this class — a null sample and a log line about providers.
     */
    fun access(): LocationAccess = LocationAccess.read(context)

    fun hasPermission(): Boolean = access().permitted

    /** Whether the whole phone's Location switch is on. */
    fun isLocationEnabled(): Boolean = access().masterSwitchOn

    /** Whether the OS lets this app read a position while it is not in the foreground. */
    fun hasBackgroundLocation(): Boolean = access().backgroundGranted

    /**
     * The freshest last-known fix across the available providers, or null when
     * nothing has a position (a phone with location off, or a bare emulator).
     *
     * Any provider failure means "no fix this cycle"; there is no useful narrower type.
     */
    @Suppress("TooGenericExceptionCaught")
    // Lint looks for ContextCompat.checkSelfPermission at the call site; this class
    // checks hasPermission() immediately before every request instead.
    @SuppressLint("MissingPermission")
    fun currentSample(
        precise: Boolean,
        providers: List<String> = listOf("gps", "network"),
    ): LocationSample? {
        // An emergency stop halts location before any provider is asked (R9-SM-01).
        if (!CollectionGateStore.isOpen(context)) return null
        val access = access()
        if (!access.permitted) {
            Log.i(TAG, "location required but not permitted; skipping")
            return null
        }

        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null

        // The switch is a separate refusal from the permission, and the platform answers it
        // by returning nothing from every provider. Asking anyway costs a twelve-second
        // timeout per provider on every sync and produces the same null, so it is named
        // here instead: the reporter turns this same state into "the switch is off" for
        // the parent, and the phone's settings are where it gets fixed.
        if (!access.masterSwitchOn) {
            Log.i(TAG, "location switch is off for the phone; no sample this cycle")
            return null
        }

        // Not a reason to skip: a sync with the app open still reads a position, and it is
        // the only collection this install can do until the grant is changed. Logged
        // because it explains the gaps between foreground syncs.
        if (!access.backgroundGranted) {
            Log.i(TAG, "background location not granted; samples only occur while the app is open")
        }

        // Only the requested providers, and only those this phone actually has: a
        // policy that says "fused" on a de-Googled device must still record, not
        // fail. The intersection is logged so a parent can see what was used.
        val usable = providers.filter { it in manager.allProviders }
        val candidateProviders = usable.ifEmpty { manager.allProviders }

        Log.i(TAG, "sampling providers=$candidateProviders policy=$providers")

        val lastKnown =
            candidateProviders
                .mapNotNull { provider ->
                    // Not `runCatching{}.getOrNull()`: swallowing the reason makes a refused
                    // read indistinguishable from a phone that genuinely has no position, and
                    // the parent sees the same hole either way. Log why, then keep going —
                    // one unreadable provider must not cost the sample.
                    try {
                        manager.getLastKnownLocation(provider)
                    } catch (error: SecurityException) {
                        Log.w(TAG, "reading $provider denied: ${error.message}")
                        null
                    } catch (error: RuntimeException) {
                        Log.w(TAG, "reading $provider failed: ${error.message}")
                        null
                    }
                }.filterNot { fix ->
                    if (android.os.Build.VERSION.SDK_INT >= 31 && fix.isMock) {
                        Log.w(TAG, "mock location rejected from provider=${fix.provider}")
                        false
                    } else {
                        true
                    }
                }.maxByOrNull { it.time }

        // A last-known fix can be hours old, which for this product is worse than no
        // fix: the parent is shown where the child *was* and reads it as where she is.
        // Ask for one fresh position, bounded, and prefer it; fall back to the cached
        // one rather than returning nothing. Blocking here is fine — this runs inside
        // the sync worker, never on a UI thread.
        val fresh =
            if (lastKnown == null || nowMillis() - lastKnown.time > STALE_AFTER_MS) {
                requestOneFix(manager, candidateProviders)
            } else {
                null
            }
        val best = fresh ?: lastKnown

        if (best == null) {
            Log.i(TAG, "no last known location from any provider")
            return null
        }

        return LocationPrecision.sample(
            latitude = best.latitude,
            longitude = best.longitude,
            accuracy = best.accuracy,
            provider = best.provider ?: "unknown",
            precise = precise,
            altitude = if (best.hasAltitude()) best.altitude else null,
            speed = if (best.hasSpeed()) best.speed else null,
            bearing = if (best.hasBearing()) best.bearing else null,
            mocked = if (android.os.Build.VERSION.SDK_INT >= 31) best.isMock else false,
            // Stated, not implied: the portal shows "as of N minutes ago" from this.
            ageSeconds = ((nowMillis() - best.time) / 1000).coerceAtLeast(0),
            fixTimeMillis = best.time.takeIf { it > 0 },
        )
    }

    /**
     * One position from the first provider that answers, or null after the timeout.
     *
     * `getLastKnownLocation` also returns null for a test provider even when the
     * platform holds a fix for it, so a device test could place one and see nothing.
     * Requesting an update is the path that works for both a real and a mocked
     * provider, and it is the fresher answer for a real phone too.
     *
     * Lint wants `ContextCompat.checkSelfPermission` at the call site; this class
     * checks [hasPermission] immediately before every request instead, which lint cannot
     * see, so the suppression below is deliberate.
     */
    @SuppressLint("MissingPermission")
    private fun requestOneFix(
        manager: LocationManager,
        providers: List<String>,
    ): Location? {
        for (provider in providers) {
            if (provider !in manager.allProviders) continue
            val latch = CountDownLatch(1)
            val received = AtomicReference<Location?>(null)
            val listener =
                object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        received.set(location)
                        latch.countDown()
                    }

                    @Deprecated("Required by LocationListener")
                    override fun onStatusChanged(
                        provider: String?,
                        status: Int,
                        extras: Bundle?,
                    ) = Unit

                    override fun onProviderEnabled(provider: String) = Unit

                    override fun onProviderDisabled(provider: String) = Unit
                }

            // A permission revoked between the loop starting and this call would
            // otherwise throw SecurityException out of a provider callback.
            if (!hasPermission()) {
                Log.i(TAG, "location permission withdrawn mid-request; skipping $provider")
                continue
            }
            val requested =
                runCatching {
                    manager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                }
            if (requested.isFailure) {
                Log.w(TAG, "update from $provider refused: ${requested.exceptionOrNull()?.message}")
                continue
            }

            try {
                latch.await(FIX_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                runCatching { manager.removeUpdates(listener) }
            }

            val fix = received.get()
            if (fix != null) {
                val age = nowMillis() - fix.time
                if (isStale(fix.time, nowMillis())) {
                    // A provider can replay a cached fix — passive does exactly this after
                    // the phone sleeps. Accepting it stamped the position with the current
                    // time and the portal showed a four-hour-old place as where she is now.
                    Log.i(TAG, "stale fix from $provider age=${age / 1000}s — ignored")
                } else {
                    Log.i(TAG, "fresh fix from $provider age=${age / 1000}s")
                    return fix
                }
            }
        }
        return null
    }

    companion object {
        private const val TAG = "PD_LOCATION"

        /** Beyond this, a cached fix is a memory, not a position. */
        private const val STALE_AFTER_MS = 120_000L

        /** Long enough for a first fix indoors, short enough not to hold the sync open. */
        private const val FIX_TIMEOUT_MS = 12_000L

        private fun nowMillis(): Long = System.currentTimeMillis()

        /**
         * The exact payload the server receives for a sample.
         *
         * It lives here, not inline in the sync worker, so the wire contract can be
         * tested: the server reads `latitude`/`longitude` and the portal renders
         * `accuracy_m`, and a renamed key would not fail anything — the sample would
         * simply arrive with no position and be dropped as malformed. That is how a
         * feature can be "implemented" and never once produce a row.
         */
        fun payloadOf(sample: LocationSample): JsonObject =
            buildJsonObject {
                put("latitude", sample.latitude)
                put("longitude", sample.longitude)
                put("accuracy_m", sample.accuracyMetres)
                put("provider", sample.provider)
                put("precision", sample.precision)
                sample.altitudeMetres?.let { put("altitude_m", it) }
                sample.speedMetresPerSecond?.let { put("speed_mps", it) }
                sample.bearingDegrees?.let { put("bearing_deg", it) }
                put("is_mocked", sample.isMocked)
                sample.ageSeconds?.let { put("fix_age_seconds", it) }
            }

        /**
         * A fix older than [STALE_AFTER_MS] is a memory of a place, not the place.
         * Pure, so the rule that decides whether a parent is shown a stale position is
         * testable without a location provider.
         */
        fun isStale(
            fixTimeMillis: Long,
            nowMillis: Long,
            maxAgeMs: Long = STALE_AFTER_MS,
        ): Boolean {
            if (fixTimeMillis <= 0) return false
            if (nowMillis - fixTimeMillis < -60_000L) return true
            return nowMillis - fixTimeMillis > maxAgeMs
        }

        /**
         * The instant an event is recorded at: the fix's own time when it has one.
         * Pure and shared with the sync path so the rule that puts a position in the
         * timeline is the rule the tests exercise.
         */
        fun observedAtIso(
            fixTimeMillis: Long?,
            nowMillis: Long,
        ): String =
            java.time.Instant
                .ofEpochMilli(fixTimeMillis?.takeIf { it > 0 } ?: nowMillis)
                .toString()

        /**
         * Whether a sample is due, against wall clock rather than the number of
         * syncs. Pure, so the arithmetic that decides how often a child is located
         * is testable without a device: an off-by-one here is the difference
         * between 96 points a day and 96,000.
         */
        fun isDue(
            lastSampleMillis: Long,
            nowMillis: Long,
            intervalSeconds: Long,
        ): Boolean {
            if (intervalSeconds <= 0) return true
            if (lastSampleMillis <= 0) return true
            // A stamp in the future means the clock moved backwards. Treat it as due:
            // otherwise a time-zone or NTP jump would silently stop collection until
            // the clock caught up, and the diary would show a gap nobody could explain.
            if (lastSampleMillis > nowMillis) return true
            return nowMillis - lastSampleMillis >= intervalSeconds * 1000L
        }
    }
}
