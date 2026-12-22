// SPDX-License-Identifier: AGPL-3.0-or-later
// PlaybackSourcePicker, Wow-CaiCai/Coda 0.1.7 and FeoEarth/CodaAndroid.
package coda.core

internal val qualityLabels = linkedMapOf(
    "standard" to "标准", "higher" to "较高", "exhigh" to "极高", "lossless" to "无损",
    "hires" to "Hi-Res", "jyeffect" to "高清臻音", "sky" to "全景声", "jymaster" to "母带",
)

internal fun qualityLevel(value: String) = when (value.lowercase()) {
    "128k", "low" -> "standard"
    "192k" -> "higher"
    "320k", "high" -> "exhigh"
    "flac", "ape" -> "lossless"
    "flac24bit", "24bit", "hi-res", "hi_res" -> "hires"
    "master" -> "jymaster"
    "spatial", "atmos", "atmos_plus" -> "sky"
    else -> value.lowercase()
}

internal fun qualityRank(value: String) = when (val tier = qualityLevel(value)) {
    "jyeffect","sky" -> qualityLabels.keys.indexOf("lossless")
    else -> qualityLabels.keys.indexOf(tier)
}
enum class QualityGroup { Local, Original, Platform, Custom }
internal const val LX_RACE_PREFERENCE = "lxStaggeredRace"
internal class RecordingUnavailable(val alternatives: List<Song> = emptyList()) : IllegalArgumentException("没有唯一匹配的录音") {
    val ambiguous get() = alternatives.size > 1
}
internal class AudioDurationMismatch : IllegalArgumentException("音频时长不符")
internal class LxCatalogRequired : IllegalStateException("缺少可供 LX 匹配的曲库")

// Android PlaybackDuration.matches. Allow a few seconds of silence
// between releases, but cap the difference even for long recordings.
internal fun Song.matchesAudioDuration(actualMs: Long): Boolean {
    if (actualMs <= 0) return false
    if (durationMs <= 0) return true
    val tolerance = if (sourceId == "local") maxOf(3_000L,durationMs / 50)
        else minOf(maxOf(2_000L,durationMs / 33), maxOf(125L,durationMs / 15), 5_000L)
    return kotlin.math.abs(actualMs - durationMs) <= tolerance
}

data class QualityOption(
    val group: QualityGroup, val title: String, val selection: Selection,
    val issue: String? = null, val verified: QualityFacts? = null,
    val cached: Boolean = false, val account: String? = null,
    val revision: Triple<String,Long,String>? = null, val hasOptions: Boolean = false, val automatic: Boolean = false,
    val accessIssue: AccessIssue? = null,
)
data class QualityFacts(
    val quality: String, val format: String, val durationMs: Long,
    val sizeBytes: Long? = null, val verificationMs: Long? = null,
)

internal val QualityOption.downgraded: Boolean get() {
    val actual = verified?.quality ?: return false
    return issue == null && qualityRank(actual) in 0 until qualityRank(selection.quality)
}

internal fun bestQuality(rows: List<QualityOption>) = rows.asSequence()
    .filter { it.issue == null && it.verified != null && qualityRank(it.verified.quality) >= 0 }
    .maxWithOrNull(compareBy<QualityOption> { qualityRank(it.verified!!.quality) }
        .thenBy { it.group == QualityGroup.Local })

interface QualityService {
    val metered: Boolean
    suspend fun downloadTiers(song: Song): List<Tier>
    suspend fun inventory(song: Song, selection: Selection = Selection()): List<QualityOption>
    /** Refresh only revocable media handles. No provider metadata calls or audio requests. */
    suspend fun resources(song: Song, previous: List<QualityOption>): List<QualityOption>
    suspend fun claims(song: Song, row: QualityOption): List<QualityOption>
    /** A manually reviewed version is valid for this verification and its returned pin only. */
    suspend fun query(song: Song, row: QualityOption, version: Song? = null): QualityOption
}

internal interface QualityResolver : QualityService {
    var inspect: suspend (Stream) -> QualityFacts
}

// Coda 0.1.7 LXQualityToken: retain a script's native token, avoid charging for aliases twice.
internal fun List<Tier>.distinctScriptTiers() = distinctBy { it.selection }.groupBy { it.selection.provider }
    .values.flatMap { tiers ->
        val tokens = tiers.mapTo(hashSetOf()) { it.selection.quality }
        tiers.filter { tier -> when (tier.selection.quality) {
            "24bit" -> "flac24bit" !in tokens
            "jymaster" -> "master" !in tokens
            else -> qualityRank(tier.selection.quality) >= 0
        } }.sortedByDescending { qualityRank(it.selection.quality) }
    }

internal fun downloadPreference(prefs: java.util.prefs.Preferences, metered: Boolean): String =
    prefs.get("downloadQuality","").ifBlank {
        prefs.get(if (metered) "audioQualityMetered" else "audioQuality","exhigh")
    }

// Coda 0.1.7 CustomAudioSource.spatialTokens. Keep the original spelling
// for the provider, and never infer a spatial mix from a surround effect.
private val spatialTokens = listOf("atmos_plus", "atmos", "sky", "spatial")

internal fun declaredSpatialTier(tiers: List<String>): String? =
    spatialTokens.firstNotNullOfOrNull { token -> tiers.firstOrNull { it.equals(token, ignoreCase = true) } }

internal fun preferSpatialFor(selection: Selection, target: String, enabled: Boolean) =
    enabled && selection == Selection() && qualityLevel(target) !in setOf("sky", "jyeffect")

// An independent preference for automatic playback only. Explicit selections
// and downloads still use their own tokens or the unmodified quality ladder.
internal fun playbackTier(tiers: List<String>, target: String, spatial: Boolean): String? {
    if (spatial) declaredSpatialTier(tiers)?.let { return it }
    return preferredTier(tiers, target)
}

// Alternative mixes are opt-in, independent of the fidelity ladder.
private fun List<String>.ordinaryTiers() = filter { qualityLevel(it) !in setOf("sky","jyeffect") && qualityRank(it) >= 0 }

// Coda 0.1.7 CustomAudioSource.tokens. Retain the provider's spelling
// and never request two aliases of the same fallback quality.
internal fun lowerOrdinaryTiers(available: List<String>, requested: String): List<String> {
    val rank = qualityRank(requested)
    return available.ordinaryTiers().filter { qualityRank(it) < rank }
        .distinctBy(::qualityRank).sortedByDescending(::qualityRank)
}

internal fun preferredTier(tiers: List<String>, target: String): String? {
    val key = qualityLevel(target)
    tiers.firstOrNull { it == target }?.let { return it }
    tiers.firstOrNull { qualityLevel(it) == key }?.let { return it }
    val ordinary = tiers.ordinaryTiers()
    val limit = if (key == "highest" || key == "jymaster") Int.MAX_VALUE else qualityRank(key)
    return ordinary.filter { qualityRank(it) <= limit }.maxByOrNull(::qualityRank)
        ?: ordinary.minByOrNull(::qualityRank)
}

// Coda 0.1.7 AudioQualityCheck.losslessTier and lossyTier. The demuxer's
// stream bitrate is in kb/s. Never credit a lossy codec with a lossless claim.
internal fun measuredQuality(codec: String, bits: Int?, rate: Int, kbps: Int?, reported: String): String {
    val lossless = codec.startsWith("pcm_") || codec in setOf("flac","alac","ape","wavpack","tta","tak")
    val measured = when {
        lossless && ((bits ?: 0) > 16 || rate > 48000) -> "hires"
        lossless -> "lossless"
        kbps == null || kbps <= 0 -> ""
        kbps > 192 -> "exhigh"
        kbps > 128 -> "higher"
        else -> "standard"
    }
    val known = qualityLevel(reported).takeIf { it in qualityLabels }.orEmpty()
    return when {
        known.isEmpty() -> measured
        measured.isEmpty() && codec in setOf("aac","mp3","mp2","opus","vorbis","wmav1","wmav2") &&
            known in setOf("lossless","hires","jymaster") -> ""
        qualityRank(known) <= qualityRank(measured) -> known
        lossless && known == "jymaster" -> known
        else -> measured.ifBlank { known }
    }
}
