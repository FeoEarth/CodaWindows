// SPDX-License-Identifier: AGPL-3.0-or-later
// Swift SyncRecord, SyncRevisionClock and the original folder domains, Coda 575e364.
// Adapted from FeoEarth/CodaAndroid (AGPL-3.0-or-later)
package coda.library

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

internal data class SettingRevision(val counter: Long, val deviceID: String) : Comparable<SettingRevision> {
    override fun compareTo(other: SettingRevision): Int =
        if (counter == other.counter) deviceID.compareTo(other.deviceID) else counter.compareTo(other.counter)

    fun encode() = JSONObject().put("counter", counter).put("deviceID", deviceID)

    companion object {
        fun decode(json: JSONObject?): SettingRevision? {
            val counter = when (val raw = json?.opt("counter")) {
                is Int -> raw.toLong()
                is Long -> raw
                else -> return null
            }
            val device = (json.opt("deviceID") as? String)?.uppercase(Locale.ROOT) ?: return null
            return if (counter in 1 until Long.MAX_VALUE && HandoffCodec.uuid(device)) SettingRevision(counter, device) else null
        }
    }
}

internal object PortableSettingsCodec {
    const val METERED = "settings.cellularPlaybackQuality"
    const val ANNOTATION = "settings.lyricsAnnotation"
    const val WIFI = "settings.wifiPlaybackQuality"
    const val QUALITY = "settings.audioQuality"
    const val HIGHEST_QUALITY = "settings.alwaysHighestAudioQuality"
    const val TRANSLATION = "settings.showLyricsTranslation"

    fun encode(value: Any, revision: SettingRevision): JSONObject {
        val type = when (value) {
            is String -> "string"
            is Boolean -> "boolean"
            else -> error("Unsupported settings value")
        }
        return JSONObject().put("value", JSONObject().put(type, JSONObject().put("_0", value)))
            .put("revision", revision.encode())
    }

    fun decode(key: String, edit: JSONObject?): Pair<SettingRevision, Any>? {
        val revision = SettingRevision.decode(edit?.optJSONObject("revision")) ?: return null
        val value = edit?.optJSONObject("value") ?: return null
        val parsed = when (key) {
            ANNOTATION -> value.optJSONObject("string")?.opt("_0")?.takeIf { it in setOf("off","romaji","furigana") }
            METERED, WIFI -> value.optJSONObject("string")?.opt("_0")?.takeIf { it is String && it in setOf("standard", "higher", "exhigh", "lossless", "hires", "master", "highest") }
            QUALITY -> value.optJSONObject("string")?.opt("_0")?.takeIf { it is String && it in validQualities }
            HIGHEST_QUALITY, TRANSLATION -> value.optJSONObject("boolean")?.opt("_0")?.takeIf { it is Boolean }
            else -> null
        } ?: return null
        return revision to parsed
    }
}

internal enum class SyncDomain(val file: String) {
    Playback("playback"), Preferences("preferences"), Plugins("plugins"), Accounts("accounts"), Profiles("windows-profiles"), Library("windows-library"), Listening("listening");
    val switchKey get() = "sync-on-$file"
    val defaultOn get() = this == Playback || this == Preferences
}

internal data class SyncDevice(val id: String, val name: String, val updatedAt: Long)

internal interface SyncFiles {
    val deviceID: String
    val deviceName: String
    fun checkActive()
    fun records(domain: SyncDomain): List<JSONObject>
    fun publish(domain: SyncDomain, payload: JSONObject?)
    fun observe(revision: SettingRevision)
    fun nextRevision(): SettingRevision
    fun listeningNames(): List<String>
    fun readListening(name: String): JSONObject
    fun writeListening(name: String, data: JSONObject)
}

// JSONEncoder.outputFormatting = .sortedKeys. Compare bytes, never expose the input in diagnostics.
internal fun syncDigest(value: Any): String {
    fun quoted(s: String) = JSONObject.quote(s).replace("\\/", "/").replace("/", "\\/")
    fun encode(node: Any?, depth: Int): String {
        require(depth <= 40)
        return when (node) {
            is JSONObject -> node.keys().asSequence().sorted().joinToString(",", "{", "}") {
                quoted(it) + ":" + encode(node.get(it), depth + 1)
            }
            is JSONArray -> (0 until node.length()).joinToString(",", "[", "]") { encode(node.get(it), depth + 1) }
            is String -> quoted(node)
            is Boolean, is Number -> node.toString()
            null, JSONObject.NULL -> "null"
            else -> throw IOException("同步字段类型无效")
        }
    }
    return sha256(encode(value, 0))
}

internal fun SyncFiles.deviceRecord(payload: JSONObject?): JSONObject =
    JSONObject().put("schemaVersion", 1).put("revision", nextRevision().encode())
        .put("deviceName", deviceName).put("updatedAt", System.currentTimeMillis() / 1000.0 - 978307200.0)
        .put("payload", payload)
