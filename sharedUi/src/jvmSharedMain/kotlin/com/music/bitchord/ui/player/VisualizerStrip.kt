package com.music.bitchord.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.music.bitchord.data.settings.VisualizerStyle
import kotlin.math.exp
import kotlin.math.max

private const val BANDS = 24
private const val HISTORY = 48

/**
 * The live visualizer strip under the player's credits, in the style the user
 * picked. One Canvas, fed by the same heard-spectrum the Poster rim uses; the
 * frame loop only runs while it is on screen and playing, and the strip is
 * not composed at all when the style is OFF, so it costs nothing then.
 */
@Composable
fun VisualizerStrip(
    style: VisualizerStyle,
    isPlaying: Boolean,
    reduceAnimation: Boolean,
    color: Color = Color.Unspecified,
    modifier: Modifier = Modifier,
    height: Dp = 52.dp,
) {
    if (style == VisualizerStyle.OFF) return
    // Album-adaptive: unspecified follows the cover accent of each song.
    val color = if (color == Color.Unspecified) LocalPlayerAccent.current else color
    val levels = remember { FloatArray(BANDS) }
    val raw = remember { FloatArray(BANDS) }
    val peaks = remember { FloatArray(BANDS) }
    val history = remember { Array(HISTORY) { FloatArray(BANDS) } }
    val historyHead = remember { intArrayOf(0) }
    val tick = remember { mutableLongStateOf(0L) }

    DisposableEffect(Unit) {
        PlayerPlatform.host.setVisualizerActive(true)
        onDispose { PlayerPlatform.host.setVisualizerActive(false) }
    }
    LaunchedEffect(isPlaying, reduceAnimation) {
        if (reduceAnimation) {
            levels.fill(0f)
            tick.longValue++
            return@LaunchedEffect
        }
        var lastNs = 0L
        val minStepNs = 14_000_000L
        while (true) {
            val now = withFrameNanos { it }
            if (lastNs != 0L && now - lastNs < minStepNs) continue
            val dt = if (lastNs == 0L) 0.016f else ((now - lastNs) / 1e9f).coerceIn(0.001f, 0.08f)
            lastNs = now
            val heard = isPlaying && PlayerPlatform.host.readVisualizerSpectrum(raw)
            var maxLevel = 0f
            val attack = 1f - exp(-dt * 28f)
            val decay = 1f - exp(-dt * 11f)
            for (i in levels.indices) {
                val target = if (heard) raw[i].coerceIn(0f, 1f) else 0f
                val cur = levels[i]
                val next = cur + (target - cur) * if (target > cur) attack else decay
                levels[i] = if (next < 0.003f) 0f else next
                peaks[i] = max(levels[i], peaks[i] - dt * 0.35f)
                if (levels[i] > maxLevel) maxLevel = levels[i]
            }
            if (style == VisualizerStyle.SPECTROGRAM && heard) {
                val slot = history[historyHead[0] % HISTORY]
                levels.copyInto(slot)
                historyHead[0]++
            }
            tick.longValue = now
            if (!isPlaying && maxLevel == 0f) break
        }
    }

    Canvas(modifier.fillMaxWidth().height(height)) {
        // Read the tick so each frame redraws this Canvas and nothing else.
        tick.longValue
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val slot = w / BANDS
        val barW = slot * 0.62f
        fun barX(i: Int) = i * slot + (slot - barW) / 2f
        when (style) {
            VisualizerStyle.OFF -> Unit
            VisualizerStyle.BARS, VisualizerStyle.RTA -> {
                for (i in 0 until BANDS) {
                    val bh = max(2f, levels[i] * h)
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(barX(i), h - bh),
                        size = Size(barW, bh),
                        cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                    )
                    if (style == VisualizerStyle.RTA && peaks[i] > 0.02f) {
                        val py = h - peaks[i] * h
                        drawLine(color.copy(alpha = 0.85f), Offset(barX(i), py), Offset(barX(i) + barW, py), strokeWidth = 2f)
                    }
                }
            }
            VisualizerStyle.MIRROR_BARS -> {
                val mid = h / 2f
                for (i in 0 until BANDS) {
                    // Bass in the centre, reflected outwards, like Levyra.
                    val fromCentre = if (i % 2 == 0) i / 2 else BANDS - 1 - i / 2
                    val level = levels[fromCentre]
                    val bh = max(2f, level * h)
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(barX(i), mid - bh / 2f),
                        size = Size(barW, bh),
                        cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                    )
                }
            }
            VisualizerStyle.LED -> {
                val rows = 10
                val cellH = h / rows
                for (i in 0 until BANDS) {
                    val lit = (levels[i] * rows).toInt().coerceIn(0, rows)
                    for (r in 0 until rows) {
                        val on = r < lit
                        drawRoundRect(
                            color = if (on) color else color.copy(alpha = 0.14f),
                            topLeft = Offset(barX(i), h - (r + 1) * cellH + cellH * 0.18f),
                            size = Size(barW, cellH * 0.64f),
                            cornerRadius = CornerRadius(2f, 2f),
                        )
                    }
                }
            }
            VisualizerStyle.CURVE, VisualizerStyle.OSCILLOSCOPE -> {
                val path = Path()
                val mid = h / 2f
                for (i in 0 until BANDS) {
                    val x = i * slot + slot / 2f
                    val y = if (style == VisualizerStyle.CURVE) {
                        h - max(2f, levels[i] * h)
                    } else {
                        val sign = if (i % 2 == 0) 1f else -1f
                        mid - sign * levels[i] * mid * 0.92f
                    }
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color, style = Stroke(width = 3f, cap = StrokeCap.Round))
            }
            VisualizerStyle.SPECTROGRAM -> {
                val colW = w / HISTORY
                for (c in 0 until HISTORY) {
                    val frame = history[(historyHead[0] + c) % HISTORY]
                    for (i in 0 until BANDS) {
                        val v = frame[i]
                        if (v <= 0.02f) continue
                        val cellH = h / BANDS
                        drawRect(
                            color = color.copy(alpha = 0.15f + 0.85f * v),
                            topLeft = Offset(c * colW, h - (i + 1) * cellH),
                            size = Size(colW + 1f, cellH + 1f),
                        )
                    }
                }
            }
        }
    }
}
