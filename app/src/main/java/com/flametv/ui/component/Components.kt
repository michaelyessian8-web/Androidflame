package com.flametv.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.flametv.data.database.MediaItemEntity
import com.flametv.ui.isCompactWidth
import com.flametv.ui.pagePadding
import com.flametv.ui.tvClickable
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.FocusYellow
import com.flametv.ui.theme.SurfaceDark
import com.flametv.ui.theme.SurfaceLight
import com.flametv.ui.theme.TextSecondary

@Composable
fun TvFocusCard(
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    content: @Composable (focused: Boolean) -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .graphicsLayer {
                val s = if (focused) 1.08f else 1f
                scaleX = s; scaleY = s
            }
            .border(
                width = if (focused) 3.dp else 0.dp,
                color = if (focused) Color.White else Color.Transparent,
                shape = RoundedCornerShape(8.dp)
            )
            .background(SurfaceDark)
            .tvClickable { onClick() },
        contentAlignment = Alignment.Center
    ) { content(focused) }
}

/** 16:9 backdrop card used in horizontal carousels, with optional watch-progress bar. */
@Composable
fun MediaCard(
    item: MediaItemEntity,
    modifier: Modifier = Modifier,
    titleOverride: String? = null,
    subtitleOverride: String? = null,
    onClick: () -> Unit
) {
    val imageUrl = item.backdropUrl.ifBlank { item.episodeStillUrl }.ifBlank { item.posterUrl }
    val cardWidth = if (isCompactWidth()) 240.dp else 300.dp
    Column(modifier = modifier.width(cardWidth)) {
        TvFocusCard(modifier = Modifier.height(cardWidth * 0.5625f).fillMaxWidth(), onClick = onClick) { focused ->
            Box(Modifier.fillMaxSize()) {
                if (imageUrl.isNotBlank()) {
                    AsyncImage(
                        model = imageUrl,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(SurfaceLight, SurfaceDark))))
                    Text(
                        text = item.title.take(2).uppercase(),
                        color = FlameRed, fontSize = 42.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                if (item.progressFraction > 0f) {
                    Box(
                        Modifier.align(Alignment.BottomStart).fillMaxWidth()
                            .height(5.dp).background(Color.Black.copy(alpha = 0.6f))
                    ) {
                        Box(
                            Modifier.fillMaxWidth(item.progressFraction).height(5.dp)
                                .background(FlameRed)
                        )
                    }
                }
                if (focused) {
                    Box(
                        Modifier.align(Alignment.Center).size(56.dp)
                            .clip(RoundedCornerShape(28.dp)).background(FlameRed),
                        contentAlignment = Alignment.Center
                    ) { Text("▶", color = Color.White, fontSize = 22.sp) }
                }
            }
        }
        Text(
            text = titleOverride ?: item.episodeTitle.ifBlank { item.title },
            color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp, start = 4.dp)
        )
        Text(
            text = subtitleOverride ?: buildString {
                if (item.isTv) append("S${item.season ?: 0} E${item.episode ?: 0}  ")
                if (item.year != null) append(item.year)
                if (item.rating > 0f) append("  ★ %.1f".format(item.rating))
            },
            color = TextSecondary, fontSize = 12.sp, maxLines = 1,
            modifier = Modifier.padding(start = 4.dp)
        )
    }
}

/** 2:3 poster card used for Movies / TV Shows libraries. */
@Composable
fun PosterCard(
    item: MediaItemEntity,
    modifier: Modifier = Modifier,
    width: Dp = 160.dp,
    onClick: () -> Unit
) {
    Column(modifier = modifier.width(width)) {
        TvFocusCard(modifier = Modifier.height(width * 1.5f).fillMaxWidth(), onClick = onClick) { _ ->
            Box(Modifier.fillMaxSize()) {
                val imageUrl = item.posterUrl.ifBlank { item.backdropUrl }
                if (imageUrl.isNotBlank()) {
                    AsyncImage(
                        model = imageUrl,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(SurfaceLight, SurfaceDark))))
                    Text(
                        text = item.title,
                        color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center).padding(10.dp)
                    )
                }
                if (item.incomplete) {
                    Text(
                        "▼ ${(item.downloadPercent * 100).toInt()}%",
                        color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(Color(0xFFE50914), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        Text(
            text = item.title, color = Color.White, fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp, start = 2.dp)
        )
        Text(
            text = buildString {
                if (item.year != null) append(item.year)
                if (item.rating > 0f) append("  ★ %.1f".format(item.rating))
            },
            color = TextSecondary, fontSize = 12.sp,
            modifier = Modifier.padding(start = 2.dp)
        )
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text = text,
        color = Color.White,
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = pagePadding(), top = 24.dp, bottom = 12.dp)
    )
}
