package com.sopifo.printagent.ui.shell

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One of the shop's printing devices, as "Replace one?" lists it. */
data class DeviceSlot(val id: String, val name: String, val platform: String, val lastSeenAt: Long?)

/**
 * 2.1.23 (TC-597): a shop prints on at most 3 devices. Logging in on a 4th is refused with the
 * list (/api/app/link-device 409 `device_limit`, unless one wasn't seen for 30 days); the seller
 * picks the one to replace, the one unused longest picked to start with. Pure, so it is tested.
 */
object DeviceLimit {
    private val json = Json { ignoreUnknownKeys = true }

    /** The shop's devices when [body] is the "already 3 devices" refusal, else null. */
    fun parse(code: Int, body: String): List<DeviceSlot>? {
        if (code != 409) return null
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        if (root["code"]?.jsonPrimitive?.contentOrNull != "device_limit") return null
        return runCatching {
            root["devices"]!!.jsonArray.map { el ->
                val d: JsonObject = el.jsonObject
                DeviceSlot(
                    id = d["id"]!!.jsonPrimitive.content,
                    name = d["name"]?.jsonPrimitive?.contentOrNull ?: "",
                    platform = d["platform"]?.jsonPrimitive?.contentOrNull ?: "android",
                    lastSeenAt = d["last_seen_at"]?.jsonPrimitive?.contentOrNull
                        ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() },
                )
            }
        }.getOrNull()
    }

    /** Picked to start with: the one unused longest (never seen counts as oldest). */
    fun preselect(list: List<DeviceSlot>): DeviceSlot? = list.minByOrNull { it.lastSeenAt ?: Long.MIN_VALUE }

    /** Whole days since it was last seen; null when never. */
    fun daysAgo(lastSeenAt: Long?, now: Long = System.currentTimeMillis()): Int? =
        lastSeenAt?.let { ((now - it).coerceAtLeast(0) / 86_400_000L).toInt() }
}
