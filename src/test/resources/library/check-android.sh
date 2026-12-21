#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Independent optional reverse check. Supply CodaAndroid, Windows fixture output and org.json jar.
set -eu
a="$(realpath "$1")/app/src/main/java/org/feoearth/coda"
out="$(realpath "$2")"
json="$(realpath "$3")"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
ln -s "$out" reverse
# Keep actual Android data declarations, replace Android services only. Both codecs are compiled unchanged.
sed '/^internal interface PlatformAdapter/,$d' "$a/plugins/SourceIdentity.kt" > Identity.kt
head -n98 "$a/PlaybackQueue.kt" > Slots.kt
sed -n '1,/^    fun toJson/{/^    fun toJson/!p;}' "$a/MusicContent.kt" | sed 's/^) {$/)/' > Model.kt
grep '^data class TrackArtist' "$a/MusicContent.kt" >> Model.kt
sed -n '/^internal fun codaIdentifier/,/^}/p' "$a/HandoffAccount.kt" >> Model.kt
cat >>Model.kt <<'MODEL'
class RadioState
class LocalPlaybackInfo
internal enum class PlaybackIntent { Normal, Aggregate, Version, Download }
internal fun playbackIntent(value:String?) = PlaybackIntent.entries.firstOrNull { it.name == value } ?: PlaybackIntent.Normal
internal val Track.playbackProvider get() = MusicProvider.decode(sourceId) ?: legacyTrackProvider(id)
fun handoffBinding(account:Long):String? { require(account == 65241L); return null }
fun scriptArtwork(url:String):String? = url.takeIf { it.startsWith("https://") }
fun JSONObject.string(vararg keys:String):String? = keys.firstNotNullOfOrNull { opt(it) as? String }
fun JSONObject.text(vararg keys:String) = string(*keys)
fun JSONObject.displayText(key:String) = string(key)
fun JSONArray?.objects() = this?.filterIsInstance<JSONObject>().orEmpty()
fun JSONArray?.lyricNames() = this?.filterIsInstance<String>().orEmpty()
object Hashing { fun sha256Hex(text:String) = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())) }
fun main() {
    fun load(key:String)=JSONObject(java.io.File("reverse/$key.json").readText())
    val offer = load("offer")
    val device = offer.getJSONObject("revision").getString("deviceID")
    val record = requireNotNull(HandoffCodec.parseOffer(offer,device,65241))
    val data=HandoffCodec.decodeQueue(load("queue"),record)
    check(data.position==29087L && data.repeat==QueueRepeat.One && data.arrangement.shuffled)
    check(data.arrangement.order.map { data.arrangement.slots[it].track.id } == listOf("sample.audio:ABC-700:old","sample.audio:ABC-700:old","qishui:475","qq:Mid0001"))
    check(data.arrangement.slots.last().track.mediaMid=="Media0001")
    check(record.track.albumMid=="R71" && record.track.artists.single().mid=="A72")
    check(HandoffCodec.decodeQueue(HandoffCodec.encodeQueue(data.arrangement,65241),record)==data)
    println("Original Android HandoffCodec + HandoffTracks accepted Windows output, repeat/shuffle/credits validated")
}
MODEL
kotlinc -cp "$json" -include-runtime -d verify.jar Identity.kt Slots.kt Model.kt "$a/HandoffCodec.kt" "$a/HandoffTracks.kt"
java -cp "verify.jar:$json" org.feoearth.coda.ModelKt
