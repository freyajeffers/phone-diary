package com.jeffers.phonediary.push

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.unifiedpush.android.connector.data.PushMessage

/**
 * The sole accepted UnifiedPush payload. Commands, identifiers, and child data
 * are fetched through the authenticated sync RPC and never trusted from a wake.
 */
object PushWake {
    private const val MAX_PAYLOAD_BYTES = 256
    private const val VERSION = 1
    private const val TYPE = "sync"

    fun isContentFreeSync(message: PushMessage): Boolean = isContentFreeSync(message.content)

    fun isContentFreeSync(content: ByteArray): Boolean {
        if (content.isEmpty() || content.size > MAX_PAYLOAD_BYTES) return false
        val objectValue =
            runCatching { Json.parseToJsonElement(content.decodeToString()).jsonObject }
                .getOrNull() ?: return false
        if (objectValue.keys != setOf("v", "t")) return false
        return objectValue["v"]?.jsonPrimitive?.intOrNull == VERSION &&
            objectValue["t"]?.jsonPrimitive?.content == TYPE
    }
}
