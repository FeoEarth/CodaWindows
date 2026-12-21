// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 PlaybackPreferenceSections. Discrete playback levels are separate
// from provider tokens and the format choices in the download picker.
package coda.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coda.core.*
import kotlin.math.roundToInt

internal val playbackLevels = listOf("standard","higher","exhigh","lossless","hires","jymaster","highest")
private val details = listOf("128 kb/s","192 kb/s","320 kb/s","16 bit","24 bit","优先母带","音源上限")
private fun levelTitle(index: Int) = if (index == playbackLevels.lastIndex) "最高" else qualityName(playbackLevels[index])

internal fun Playback.canRetune(expected: String?, active: Boolean) =
    active && expected != null && currentId == expected && song != null && song?.sourceId != "local" &&
        selection.provider != "local" && resolvedProvider != "local" && mixPercent == null && !switching

// Both the settings route and a sheet can be visible. Observe changes from
// either surface and from sync without having to leave the underlying route.
@Composable
internal fun Session.audioPreference(key: String, fallback: String): MutableState<String> {
    val value = remember(prefs,key) { mutableStateOf(prefs.get(key,fallback)) }
    DisposableEffect(prefs,key) {
        val listener = java.util.prefs.PreferenceChangeListener {
            if (it.key == key) value.value = prefs.get(key,fallback)
        }
        prefs.addPreferenceChangeListener(listener)
        value.value = prefs.get(key,fallback)
        onDispose { prefs.removePreferenceChangeListener(listener) }
    }
    return value
}

@Composable
internal fun Session.currentNetworkMetered(): Boolean {
    val service = player.quality ?: return false
    var metered by remember(service) { mutableStateOf(service.metered) }
    LaunchedEffect(service) {
        while (true) {
            kotlinx.coroutines.delay(1500L)
            metered = service.metered
        }
    }
    return metered
}

@Composable
internal fun Session.ListeningPreference(cost: Boolean, active: Boolean, value: String, enabled: Boolean,
                                          save: (String) -> Unit) {
    val label = if (cost) "计费网络" else "常规网络"
    // Legacy explicit mixes stay intact until the listener moves the slider.
    var stored by remember(cost,value) { mutableIntStateOf(playbackLevels.indexOf(qualityLevel(value))) }
    var draft by remember(cost,value) { mutableStateOf<Int?>(null) }
    var slot by remember { mutableStateOf<String?>(null) }
    val position = draft ?: stored.takeIf { it >= 0 } ?: playbackLevels.indexOf("lossless")
    val explicitMix = draft == null && stored < 0
    val title = if (explicitMix) qualityName(value) else levelTitle(position)
    val detail = if (explicitMix) "指定版本" else details[position]
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(Modifier.fillMaxWidth(),Arrangement.spacedBy(6.dp),Alignment.CenterVertically) {
            Icon(if (cost) R.NetworkCell else R.Wifi,null,Modifier.size(16.dp),colors.onSurfaceVariant)
            Line(label)
            if (active) Line("当前网络",Modifier.background(colors.primary.copy(.10f),CircleShape)
                .padding(6.dp,1.dp),11,colors.primary,FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            Caption("$title · $detail")
        }
        CodaSlider(position.toFloat(), { point ->
            if (draft == null) slot = player.state.value.currentId
            draft = point.roundToInt().coerceIn(playbackLevels.indices)
        },Modifier.fillMaxWidth().height(29.dp).semantics {
            contentDescription = label
            stateDescription = "$title，$detail"
        },valueRange = 0f..playbackLevels.lastIndex.toFloat(),steps = playbackLevels.size - 2, enabled = enabled,
            onValueChangeFinished = {
                val level = draft
                draft = null
                if (enabled && level != null && level != stored) {
                    save(playbackLevels[level])
                    stored = level
                    val id = slot
                    if (id != null && player.state.value.canRetune(id,player.quality?.metered == cost))
                        player.switchFor(id,Selection())
                }
            })
        Row(Modifier.fillMaxWidth().clearAndSetSemantics {}, Arrangement.SpaceBetween) {
            for (index in playbackLevels.indices)
                Line(levelTitle(index),size = 11,color = if (!explicitMix && index == position) colors.onSurface else colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun Session.SpatialPreference() {
    var prefer by audioPreference("preferSpatialAudio","false")
    Toggle("优先全景声",prefer.toBoolean()) {
        prefer = it.toString()
        prefs.putBoolean("preferSpatialAudio",it)
    }
    Text("从下一首开始优先使用音源提供的全景声版本，没有时按音质偏好播放。",
        style = MaterialTheme.typography.bodySmall,color = colors.onSurfaceVariant)
}
