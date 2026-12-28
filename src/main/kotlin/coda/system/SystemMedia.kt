// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

// Called serially by Client's IO collector. A metadata packet takes a snapshot
// of the cover on the posting thread. Clock and transport changes never read it.
internal class SystemMedia(
    private val post: (String, String, String, String, String, Long, Long, Long) -> Boolean,
) {
    private val imagePath = Regex("""[A-Za-z]:[/\\][^:\x00]+[.](?i:png|jpg|jpeg|webp)""")
    private var title = ""
    private var artist = ""
    private var album = ""
    private var cover = ""
    private var generation = 0L
    private var playing = false
    private var position = -1L
    private var duration = -1L

    fun update(name: String, author: String, record: String, active: Boolean, positionMs: Long, durationMs: Long,
               artwork: String?, artworkGeneration: Long) {
        val length = durationMs.coerceIn(0, Long.MAX_VALUE / 10000)
        val pos = positionMs.coerceIn(0, length)
        val cleanTitle = name.take(512)
        val cleanArtist = author.take(512)
        val cleanAlbum = record.take(512)
        // Never accept remote/signed URLs, UNC paths or alternate data streams.
        val path = when {
            cleanTitle.isEmpty() || artwork == null -> ""
            artwork == cover || imagePath.matches(artwork) -> artwork
            else -> ""
        }
        val version = if (path.isEmpty()) 0L else artworkGeneration
        val flag = if (active) 1L else 0L
        if (position < 0 || cleanTitle != title || cleanArtist != artist || cleanAlbum != album ||
            path != cover || version != generation) {
            if (!post("media", cleanTitle, cleanArtist, cleanAlbum, path, pos, length, flag)) return
            title = cleanTitle
            artist = cleanArtist
            album = cleanAlbum
            cover = path
            generation = version
        } else {
            if (pos == position && length == duration && active == playing) return
            if (!post("timeline", "", "", "", "", pos, length, flag)) return
        }
        position = pos
        duration = length
        playing = active
    }
}
