package com.jeffers.phonediary.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Zero-touch pairing, as the phone sees it: trade a QR's token for a pairing code, then
 * attribute the enrollment back to the token that authorised it.
 *
 * Kept out of [PhoneDiaryApi] rather than added to it. That class already sits at the
 * Detekt budget of 25 functions, and these two calls are a pair that only the
 * provisioning worker makes — an endpoint nothing else calls belongs beside its caller,
 * as a top-level extension over the same transport, not in the middle of the client every
 * screen uses.
 */
data class ProvisioningRedemption(
    val familyId: String,
    val code: String,
    val nickname: String,
    val profile: String,
    val replacesDeviceId: String?,
)

/**
 * Redeems the one-use token a scanned QR carried.
 *
 * Returns a value only when the server actually issued a code: an empty family or code is
 * a bug on the other side, and pretending otherwise would send the worker into enrollment
 * with a blank credential and a misleading audit line. Every refusal the server makes —
 * unknown, expired, revoked, already spent — arrives as `ApiException(NOT_FOUND)`,
 * deliberately indistinguishable, and the worker treats all four the same way.
 */
fun PhoneDiaryApi.redeemProvisioningToken(token: String): ProvisioningRedemption {
    val body =
        rpc(
            "rpc_redeem_provisioning_token_v1",
            buildJsonObject { put("p_token", token) },
        )
    val redemption =
        ProvisioningRedemption(
            familyId = body["family_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            code = body["code"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            nickname = body["nickname"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            profile = body["profile"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            replacesDeviceId = body["replaces_device_id"]?.jsonPrimitive?.contentOrNull,
        )
    require(redemption.familyId.isNotBlank() && redemption.code.isNotBlank()) {
        "provisioning redemption returned no family or no code"
    }
    return redemption
}

/**
 * Says which device the token bought. Best-effort: the pairing already succeeded, and a
 * phone that fails to say so is a missing audit detail, not a failed setup.
 */
fun PhoneDiaryApi.attributeProvisioning(deviceId: String) {
    rpc(
        "rpc_attribute_provisioning_v1",
        buildJsonObject { put("p_device", deviceId) },
    )
}
