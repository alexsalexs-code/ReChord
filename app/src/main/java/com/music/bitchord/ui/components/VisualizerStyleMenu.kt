package com.music.bitchord.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.VisualizerStyle
import com.music.bitchord.ui.icons.SfIcons
import com.music.bitchord.ui.theme.ArtworkPalette

/**
 * Visualizer shortcut in the player menu, next to "Diseño del reproductor":
 * the same eight styles and the same setting as in Ajustes, one tap away
 * instead of buried in the settings list. Both surfaces read and write
 * [AppSettings.visualizerStyle], so they always agree.
 */

/** The one label list for a style, shared by the menu shortcut and Ajustes. */
internal fun VisualizerStyle.labelRes(): Int = when (this) {
    VisualizerStyle.OFF -> R.string.visualizer_off
    VisualizerStyle.BARS -> R.string.visualizer_bars
    VisualizerStyle.MIRROR_BARS -> R.string.visualizer_mirror_bars
    VisualizerStyle.LED -> R.string.visualizer_led
    VisualizerStyle.CURVE -> R.string.visualizer_curve
    VisualizerStyle.RTA -> R.string.visualizer_rta
    VisualizerStyle.SPECTROGRAM -> R.string.visualizer_spectrogram
    VisualizerStyle.OSCILLOSCOPE -> R.string.visualizer_oscilloscope
}

@Composable
internal fun VisualizerStyleActionRow(accent: Color, onClick: () -> Unit) {
    val style by AppSettings.visualizerStyle.collectAsStateWithLifecycle()
    ActionRow(
        SfIcons.GraphicEq,
        stringResource(R.string.visualizer_style),
        value = stringResource(style.labelRes()),
        accent = accent,
        onClick = onClick,
    )
}

@Composable
internal fun VisualizerStylePicker(palette: ArtworkPalette, onBack: () -> Unit) {
    val chosen by AppSettings.visualizerStyle.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth()) {
        SleepTimerHeader(
            title = stringResource(R.string.visualizer_style),
            subtitle = stringResource(R.string.visualizer_style_subtitle),
            onBack = onBack,
        )
        HorizontalDivider(thickness = 0.5.dp, color = palette.divider)
        VisualizerStyle.entries.forEach { style ->
            IosMenuRow(
                label = stringResource(style.labelRes()),
                icon = if (style == chosen) SfIcons.Check else null,
                onClick = {
                    AppSettings.setVisualizerStyle(style)
                    onBack()
                },
                iconTint = palette.accent,
            )
        }
    }
}
