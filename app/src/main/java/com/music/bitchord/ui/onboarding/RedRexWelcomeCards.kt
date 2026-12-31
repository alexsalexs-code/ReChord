package com.music.bitchord.ui.onboarding

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.R
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.ic_logo
import org.jetbrains.compose.resources.painterResource

/** RedRex welcome cards: five visual pages, skippable, shown once. */
internal const val WELCOME_CARD_COUNT = 5

@Composable
internal fun ColumnScope.RedRexWelcomeCard(
    index: Int,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    val accent = when (index) {
        0 -> Color(0xFFFF461E)
        1 -> Color(0xFF3CAAFF)
        2 -> Color(0xFFC85AFF)
        3 -> Color(0xFF32DCAA)
        else -> Color(0xFF46DC82)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Text(
            text = stringResource(R.string.welcome_skip),
            color = Color.White.copy(alpha = 0.75f),
            fontSize = 16.sp,
            modifier = Modifier.clickable(onClick = onSkip).padding(12.dp),
        )
    }
    Spacer(Modifier.height(24.dp))
    Box(
        Modifier
            .fillMaxWidth()
            .height(300.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(Brush.verticalGradient(listOf(accent.copy(alpha = 0.55f), Color.Black.copy(alpha = 0.35f)))),
        contentAlignment = Alignment.Center,
    ) {
        when (index) {
            3 -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MiniDesign("Lava", Color(0xFFFF461E))
                    MiniDesign("Selva", Color(0xFF3CDC82))
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MiniDesign("Neón", Color(0xFFFF00C8))
                    MiniDesign("Fósil", Color(0xFFD9A441))
                }
            }
            1 -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                listOf("Spotify · YouTube Music", "Apple Music · Deezer", "Qobuz · Tidal · SoundCloud").forEach {
                    Text(it, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(14.dp))
                }
            }
            else -> Image(
                painter = painterResource(Res.drawable.ic_logo),
                contentDescription = null,
                modifier = Modifier.size(190.dp),
            )
        }
    }
    Spacer(Modifier.height(36.dp))
    Text(
        text = stringResource(
            when (index) {
                0 -> R.string.onboarding_title
                1 -> R.string.welcome_import_title
                2 -> R.string.welcome_video_title
                3 -> R.string.welcome_designs_title
                else -> R.string.welcome_lite_title
            },
        ),
        style = MaterialTheme.typography.headlineMedium,
        fontWeight = FontWeight.Bold,
        color = Color.White,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(14.dp))
    Text(
        text = stringResource(
            when (index) {
                0 -> R.string.welcome_stream_subtitle
                1 -> R.string.welcome_import_subtitle
                2 -> R.string.welcome_video_subtitle
                3 -> R.string.welcome_designs_subtitle
                else -> R.string.welcome_lite_subtitle
            },
        ),
        color = Color.White.copy(alpha = 0.75f),
        fontSize = 17.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
    )
    Spacer(Modifier.weight(1f))
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
    ) {
        repeat(WELCOME_CARD_COUNT) { i ->
            Box(
                Modifier
                    .padding(horizontal = 5.dp)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(if (i == index) accent else Color.White.copy(alpha = 0.35f)),
            )
        }
    }
    Spacer(Modifier.height(24.dp))
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(percent = 50))
            .background(accent)
            .clickable(onClick = onNext)
            .padding(vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(
                if (index == WELCOME_CARD_COUNT - 1) R.string.welcome_start else R.string.onboarding_next,
            ),
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
        )
    }
    Spacer(Modifier.height(20.dp))
}

@Composable
private fun MiniDesign(name: String, accent: Color) {
    Column(
        Modifier
            .size(width = 118.dp, height = 126.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(Res.drawable.ic_logo),
            contentDescription = null,
            modifier = Modifier.size(62.dp),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(10, 22, 34, 22, 12).forEach { h ->
                Box(Modifier.size(width = 6.dp, height = h.dp).clip(RoundedCornerShape(3.dp)).background(accent))
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(name, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}
