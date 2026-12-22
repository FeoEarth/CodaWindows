// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda v0.1.7 NowPlayingQualityControl.swift.
package coda.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import coda.core.*
import kotlin.math.PI
import kotlin.math.sin

internal fun Playback.qualityLockLabel(): String? = when {
    mixPercent != null -> "混音中 $mixPercent%"
    switching -> "切换音源中…"
    else -> null
}

internal fun Playback.qualityWave() = !switching && mixPercent == null &&
    qualityRank(resolvedQuality) >= qualityRank("lossless")

private val pill = Modifier.height(21.dp).clip(CircleShape)
    .border(.75.dp, Color.White.copy(.28f), CircleShape)

@Composable
internal fun Session.QualityBadge(p: Playback) {
    if (p.song == null) return
    val mixing = p.mixPercent != null
    val motion = detailMotion
    AnimatedContent(mixing, transitionSpec = {
        if (!motion) (EnterTransition.None togetherWith ExitTransition.None) using null
        else (fadeIn(tween(250)) + scaleIn(tween(250), initialScale = .92f)) togetherWith
            (fadeOut(tween(250)) + scaleOut(tween(250), targetScale = .92f))
    }, contentAlignment = Alignment.Center, label = "音质与混音") { active ->
        if (active) MixStatus(p.mixPercent ?: 100, p.mixTarget, motion && p.playing && mixing)
        else {
            // Use the served tier only. Preferences and codec details stay in the picker.
            val title = qualityLabels[qualityLevel(p.resolvedQuality)] ?: "音质"
            val tint = Color.White.copy(if (highContrast) 1f else .70f)
            Row(pill.semantics { contentDescription = p.qualityLockLabel() ?: "当前音质 · $title" }
                .then(if (p.qualityLockLabel() == null) Modifier.action { openQuality() } else Modifier.semantics { disabled() })
                .padding(horizontal = 7.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
                if (p.switching) CircularProgressIndicator(Modifier.size(11.dp), tint, 1.3.dp)
                else if (p.qualityWave()) WaveMark(tint)
                Text(title, color = tint, fontWeight = FontWeight.Medium, fontSize = 10.5.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun WaveMark(tint: Color) {
    Spacer(Modifier.size(15.dp, 11.dp).drawWithCache {
        val waves = Path()
        repeat(3) { wave ->
            waves.moveTo(wave * size.width * .14f, size.height / 2)
            for (step in 1..32) {
                val t = step / 32f
                waves.lineTo(size.width * (wave * .14f + .72f * t),
                    size.height / 2 - sin(t * 2 * PI).toFloat() * size.height * .38f)
            }
        }
        val stroke = Stroke(.85.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        onDrawBehind { drawPath(waves, tint, style = stroke) }
    })
}

@Composable
private fun MixStatus(percent: Int, title: String?, animate: Boolean) {
    val value = percent.coerceIn(0, 100)
    val progress = if (animate) animateFloatAsState(value / 100f, tween(120, easing = LinearEasing))
        else rememberUpdatedState(value / 100f)
    val tint = Color.White.copy(.86f)
    val font = TextStyle(fontFamily = uiFamily, color = tint, fontSize = 10.5.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
    Row(pill.background(Color.White.copy(.16f)).padding(horizontal = 8.dp).clearAndSetSemantics {
        contentDescription = "自动混音中" + if (title.isNullOrBlank()) "" else " · $title"
        progressBarRangeInfo = ProgressBarRangeInfo(value / 100f, 0f..1f)
    }, Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
        val phase = if (animate) rememberInfiniteTransition().animateFloat(0f, 1f,
            infiniteRepeatable(tween(850, easing = LinearEasing))) else null
        Canvas(Modifier.size(11.dp, 10.dp)) {
            repeat(5) { i ->
                val level = if (phase == null) 1f else .65f + .35f * sin((phase.value - i * .15f) * 2 * PI).toFloat()
                val h = size.height * when (i) { 0, 4 -> .14f; 1 -> .33f; 2 -> .43f; else -> .26f }
                val x = (i + .5f) * size.width / 5
                drawLine(tint, Offset(x, size.height / 2 - h), Offset(x, size.height / 2 + h), 1.35.dp.toPx(), StrokeCap.Round, alpha = level)
            }
        }
        Text("混音中", style = font, maxLines = 1)
        Canvas(Modifier.size(30.dp, 3.dp).clip(CircleShape).background(Color.White.copy(.25f))) {
            drawRect(Color.White.copy(.9f), size = size.copy(width = size.width * progress.value))
        }
        Text("$value%", Modifier.widthIn(min = 24.dp), style = font, textAlign = TextAlign.End, maxLines = 1)
    }
}
