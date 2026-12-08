package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.security.BreakGlassStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64

/**
 * Handing the break-glass seed to the server, once.
 *
 * The phone chooses this seed; the server never invents one, because a seed the server
 * picked is a seed the server can guess. What the server keeps is a copy sealed with the
 * host-only KEK (`app.breakglass_kek`), which is what lets a parent be handed a code while
 * the child's phone is offline.
 *
 * Named functions beside the client rather than methods on it: `PhoneDiaryApi` is at
 * Detekt's twenty-five-function ceiling, and these are one RPC and one guard around it,
 * not a new family of endpoints.
 */
fun PhoneDiaryApi.registerBreakGlassSeed(seed: ByteArray): Boolean {
    val body = buildJsonObject { put("p_seed", BreakGlassSeedCodec.encode(seed)) }
    val response =
        request(
            "POST",
            "/rest/v1/rpc/rpc_register_breakglass_seed_v1",
            body.toString(),
            requireSessionToken(),
        )
    return Json
        .parseToJsonElement(response)
        .jsonObject["registered"]
        ?.jsonPrimitive
        ?.booleanOrNull == true
}

/**
 * Makes sure this phone has a seed the server knows about.
 *
 * Called from the sync path, so it costs one RPC on the first sync after pairing and
 * nothing at all afterwards. Failures are silent by design — a sync must not fail because
 * break-glass could not be provisioned — but the retry is throttled to once an hour
 * ([BreakGlassStore.shouldTry]) so a deployment without a KEK is not asked every cycle.
 */
fun ensureBreakGlassSeed(
    context: Context,
    api: PhoneDiaryApi,
    nowMillis: Long = System.currentTimeMillis(),
): Boolean {
    val store = BreakGlassStore(context)
    if (store.isRegistered()) return true
    if (!store.shouldTry(nowMillis)) return false

    val seed = store.ensureSeed() ?: return false
    store.recordAttempt(nowMillis)
    val uploaded = runCatching { api.registerBreakGlassSeed(seed) }.getOrDefault(false)
    if (uploaded) store.markUploaded()
    return uploaded
}

/** base64url without padding: what the server's `pd_b64url_decode` expects. */
internal object BreakGlassSeedCodec {
    fun encode(seed: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(seed)
}
