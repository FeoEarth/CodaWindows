// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** One batch per JS turn. No Bundles, object deserialization, or unbounded arrays. */
internal class LxEvents {
    private val bytes = ByteArrayOutputStream()
    private val output = DataOutputStream(bytes)
    private var count = 0

    fun append(kind: String, payload: String) {
        if (++count > MAX_EVENTS || kind.length > 32 || payload.length > MAX_CHARS) throw LxRequestTimeout()
        val data = payload.toByteArray()
        if (bytes.size() + data.size + 128 > LxIpc.MAX_REPLY) throw LxRequestTimeout()
        output.writeUTF(kind)
        output.writeInt(data.size)
        output.write(data)
    }

    fun encode(): ByteArray = bytes.toByteArray()

    companion object {
        const val MAX_CHARS = 1_048_576
        private const val MAX_EVENTS = 512

        // JSON.stringify emits strict JSON. Bound nesting and element count
        // before Android's recursive JSONTokener sees script-controlled input.
        fun json(payload: String): JSONObject {
            var depth = 0
            var entries = 0
            var quoted = false
            var escaped = false
            for (ch in payload) {
                if (quoted) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') quoted = false
                } else when (ch) {
                    '"' -> quoted = true
                    '{', '[' -> if (++depth > 64) throw LxRequestTimeout()
                    '}', ']' -> if (--depth < 0) throw LxDisconnected()
                    ',' -> if (++entries > 16_384) throw LxRequestTimeout()
                    '/', '#', '\'', ';' -> throw LxDisconnected()
                }
            }
            if (quoted || depth != 0) throw LxDisconnected()
            return try {
                JSONObject(payload)
            } catch (_: org.json.JSONException) {
                throw LxDisconnected()
            }
        }

        fun read(data: ByteArray, accept: (String, String) -> Unit) {
            if (data.size > LxIpc.MAX_REPLY) throw LxDisconnected()
            val input = DataInputStream(ByteArrayInputStream(data))
            var count = 0
            while (input.available() > 0) {
                if (input.available() < 6) throw LxDisconnected()
                val kind = try { input.readUTF() } catch (_: IOException) { throw LxDisconnected() }
                if (input.available() < 4) throw LxDisconnected()
                val size = input.readInt()
                if (++count > MAX_EVENTS || kind.length > 32 || size !in 0..minOf(input.available(), 3 * MAX_CHARS))
                    throw LxDisconnected()
                val payload = String(data, data.size - input.available(), size, Charsets.UTF_8)
                if (payload.length > MAX_CHARS || input.skipBytes(size) != size) throw LxDisconnected()
                accept(kind, payload)
            }
        }
    }
}

internal object LxIpc { const val MAX_REPLY = 4 * 1024 * 1024 }
