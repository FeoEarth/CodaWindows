// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import coda.core.Playback

internal enum class PlayerTool { Quality, LyricSearch, Devices, Graphics }
internal data class PlayerSheet(val tool: PlayerTool, val item: String, val song: String) {
    fun owns(state: Playback) = when (tool) {
        PlayerTool.Devices, PlayerTool.Graphics -> state.song != null
        PlayerTool.Quality, PlayerTool.LyricSearch -> item == state.currentId && song == state.song?.key
    }
}

// Keep the player and the underlying navigation stack mounted. A repeated song
// in another queue slot is a new target even if its metadata is identical.
@Composable
internal fun Session.PlayerSheets() {
    val target = playerSheet ?: return
    val snapshot = playbackLayout()
    fun close() { if (playerSheet === target) playerSheet = null }
    if (!target.owns(snapshot) || target.tool == PlayerTool.Quality && snapshot.mixPercent != null) {
        LaunchedEffect(target) { close() }
        return
    }
    key(target) {
        CompositionLocalProvider(LocalBottomClearance provides 0.dp) {
            when (target.tool) {
                PlayerTool.Quality -> QualityPicker(snapshot, ::close)
                PlayerTool.LyricSearch -> CodaSheet(::close, 544.dp, 560.dp) {
                    LyricSourcesPanel(onDismiss = ::close)
                }
                PlayerTool.Devices, PlayerTool.Graphics -> CodaSheet(::close, 480.dp, 440.dp) {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Title(if (target.tool == PlayerTool.Graphics) "背景与画质" else "播放设备", Modifier.weight(1f), 17)
                        PanelClose(::close)
                    }
                    Feed(inset = 20) {
                        item {
                            if (target.tool == PlayerTool.Graphics) Panel { PlayerGraphics() } else DevicesPanel(short = true)
                        }
                    }
                }
            }
        }
    }
}
