package com.music.bitchord.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.music.bitchord.R
import com.music.bitchord.ui.icons.SfIcons

/**
 * The Levyra-style audio/video switch in the player deck: album cover and
 * audio on the left, the song's video on the right. Tapping the side that is
 * not showing runs the same version switch the song menu offers.
 */
@Composable
internal fun PlayerVersionPill(
    pictureShowing: Boolean,
    enabled: Boolean,
    onShowAudio: () -> Unit,
    onShowVideo: () -> Unit,
) {
    Row(
        modifier = Modifier
            .padding(top = 2.dp, bottom = 6.dp)
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.12f))
            .padding(3.dp),
    ) {
        PillSide(
            icon = SfIcons.MusicNote,
            description = stringResource(R.string.version_pill_audio),
            selected = !pictureShowing,
            enabled = enabled && pictureShowing,
            onClick = onShowAudio,
        )
        PillSide(
            icon = SfIcons.Video,
            description = stringResource(R.string.version_pill_video),
            selected = pictureShowing,
            enabled = enabled && !pictureShowing,
            onClick = onShowVideo,
        )
    }
}

@Composable
private fun PillSide(
    icon: ImageVector,
    description: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Icon(
        imageVector = icon,
        contentDescription = description,
        tint = if (selected) Color.Black else Color.White.copy(alpha = 0.75f),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 6.dp)
            .size(20.dp),
    )
}
