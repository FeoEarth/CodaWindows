// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.Song
import kotlinx.coroutines.*
import org.json.JSONObject
import java.nio.file.*
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

internal data class Probed(val song: Song, val digest: String, val format: String,
    val codec: String, val depth: Int?, val sampleRate: Int, val bitrate: Int?)

private val validFormatExt = Regex("[a-z0-9]{2,10}")
private val probeSha256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
private val probeHex = HexFormat.of()

internal class MediaProbe(private val bin: Path, private val covers: Path, private val customCovers: ManagedFolder? = null) {
    private suspend fun run(name: String, vararg args: String): ByteArray = coroutineScope {
        val program = bin.resolve(if (System.getProperty("os.name").startsWith("Windows")) "$name.exe" else name)
        val process = ProcessBuilder(program.toString(), "-v", "error", "-protocol_whitelist", "file",
            *args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            process.outputStream.close()
            val reader = async(Dispatchers.IO) { process.inputStream.use { it.readNBytes(1_048_577) } }
            withTimeout(20000) {
                runInterruptible(Dispatchers.IO) { process.waitFor() }
                require(process.exitValue() == 0)
                reader.await().also { require(it.size <= 1_048_576) }
            }
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
        }
    }

    suspend fun inspect(
        file: Path,
        cover: Boolean,
        calculateDigest: Boolean = true,
        precomputedDigest: String? = null,
    ): Probed {
        val path = file.toAbsolutePath().toString()
        val formats = "mp3,flac,ogg,wav,mov,asf,aac,ape,wv,dsf,aiff,matroska,tta,mpc,ac3,caf,tak"
        val data = JSONObject(run("ffprobe", "-format_whitelist", formats, "-show_entries",
            "format=format_name,duration:format_tags=title,artist,album,album_artist,albumartist,album artist:stream=codec_type,codec_name,duration,sample_rate,channels,bits_per_raw_sample,bits_per_sample,bit_rate:stream_tags=title,artist,album,album_artist,albumartist,album artist:stream_disposition=attached_pic",
            "-of", "json", "-i", path).decodeToString())
        val format = data.getJSONObject("format")
        val streams = data.getJSONArray("streams").filterIsInstance<JSONObject>()
        val audio = streams.first { it.optString("codec_type") == "audio" }
        require(audio.optInt("sample_rate") > 0 && audio.optInt("channels") > 0) { "无可用音频流" }
        val tags = listOfNotNull(format.optJSONObject("tags"), audio.optJSONObject("tags"))
            .flatMap { obj -> obj.keySet().map { it.lowercase() to obj.getString(it).trim().take(4096) } }
            .filter { it.second.isNotBlank() }.toMap()
        val albumArtist = tags["album_artist"] ?: tags["albumartist"] ?: tags["album artist"].orEmpty()
        val digest = when {
            precomputedDigest != null -> precomputedDigest
            calculateDigest -> digest(file)
            else -> ""
        }
        val picture = if (cover && streams.any { it.optJSONObject("disposition")?.optInt("attached_pic") == 1 }) {
            try {
                val target = (customCovers?.child("local",create = true) ?: covers).resolve("$digest.jpg")
                if (!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS)) {
                    val bytes = run("ffmpeg", "-format_whitelist", formats, "-i", path, "-map", "0:v:0",
                        "-frames:v", "1", "-vf", "scale=720:720:force_original_aspect_ratio=decrease",
                        "-c:v", "mjpeg", "-q:v", "3", "-f", "image2pipe", "pipe:1")
                    require(bytes.isNotEmpty())
                    customCovers?.child("local")
                    target.atomicWrite(bytes, sync = false)
                }
                target.toString()
            } catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
        } else null
        val seconds = format.optDouble("duration", audio.optDouble("duration", 0.0))
        val song = Song("local", uuid(), tags["title"].orEmpty().ifBlank { file.toFile().nameWithoutExtension },
            tags["artist"] ?: albumArtist, tags["album"].orEmpty(),
            (seconds * 1000).toLong().coerceAtLeast(0), picture, path, albumArtist = albumArtist)
        val ext = when (val name = format.getString("format_name").substringBefore(',')) {
            "mov" -> "m4a"
            "asf" -> "wma"
            "matroska" -> "webm"
            else -> name.also { require(it.matches(validFormatExt)) }
        }
        return Probed(song, digest, ext, audio.optString("codec_name"),
            maxOf(audio.optInt("bits_per_raw_sample"),audio.optInt("bits_per_sample")).takeIf { it > 0 },
            audio.optInt("sample_rate"),audio.optInt("bit_rate").takeIf { it > 0 }?.div(1000))
    }

    private suspend fun digest(file: Path): String {
        val sha = probeSha256.get()
        sha.reset()
        Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                sha.update(buffer, 0, count)
            }
        }
        return probeHex.formatHex(sha.digest())
    }
}

internal val audioExtensions = setOf("mp3", "flac", "ogg", "oga", "opus", "wav", "m4a", "m4b", "mp4",
    "aac", "wma", "ape", "wv", "dsf", "aiff", "aif", "webm", "mka", "tta", "mpc", "ac3", "caf", "tak")
