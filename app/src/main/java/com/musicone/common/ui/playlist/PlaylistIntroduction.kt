package com.musicone

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect

@Composable
internal fun PlaylistCover(
    playlist: MusicPlaylist,
    modifier: Modifier = Modifier,
    usePageBackground: Boolean = false,
) {
    val pageColor = PlaylistPageColor
    val track = playlist.tracks.firstOrNull()
    BoxWithConstraints(modifier) {
        val markSize = minOf(120f, maxHeight.value * .38f).sp
        val motion = LocalPlaylistMotion.current
        val artworkModifier = Modifier.fillMaxSize().motionAnchor(motion, motion?.coverKey ?: playlist.id, true, markSize = markSize.value, markX = 0f, markY = 0f, bottomFade = 1f)
        val imageUrl = playlist.artworkUrl ?: track?.artworkUrl
        val requestedArtwork by rememberArtworkBitmap(imageUrl.takeUnless { usePageBackground })
        val artwork = requestedArtwork ?: LocalPlaylistCardTransition.current?.activeArtwork.takeUnless { usePageBackground }
        // 沉浸背景模式只保留转场锚点，不再把首歌封面或不透明渐隐盖到页面上。
        val coverModifier = if (usePageBackground) artworkModifier else artworkModifier.drawWithContent {
            drawContent()
            drawPlaylistArtworkFade(Rect(0f, 0f, size.width, size.height), 1f, pageColor)
        }
        Box(coverModifier) {
            if (!usePageBackground) {
                PlaylistSyncedArtwork(
                    artwork,
                    imageUrl?.isNotBlank() == true && artwork == null,
                    // 第一首歌只借封面图片；占位的颜色和字固定用歌单自己的，各处保持一致。
                    playlist.artworkStart,
                    playlist.artworkEnd,
                    playlist.artworkMark,
                    Modifier.fillMaxSize(),
                    markSize,
                    RectangleShape,
                    Alignment.Center,
                    sourceKey = motion?.coverKey ?: playlist.id, imageUrl = imageUrl,
                    animateFirstArtwork = LocalPlaylistLoadedContent.current,
                )
            }
        }
    }
}

@Composable
internal fun PlaylistIntroduction(
    playlist: MusicPlaylist,
    sort: PlaylistSort,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onSort: (PlaylistSort) -> Unit,
    fixedLayout: Boolean = false,
    showPlaybackActions: Boolean = true,
    showDescription: Boolean = true,
    horizontalPadding: Dp = 24.dp,
    titleMaxLines: Int = Int.MAX_VALUE,
    hasCustomBackground: Boolean = false,
    onChooseCustomBackground: (() -> Unit)? = null,
    onRestoreInheritedBackground: (() -> Unit)? = null,
) {
    var backgroundDialogOpen by remember { mutableStateOf(false) }
    val slots = LocalTabletPlaylistTextSlots.current
    Column(
        Modifier.fillMaxWidth().padding(horizontal = horizontalPadding).playlistDetailReveal(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PlaylistLoadedValue(playlist.title) { title ->
            Text(musicOneEditorialAnnotatedString(title), style = MusicOneTextStyles.editorialTitle,
                modifier = if (slots == null) Modifier else Modifier.height(slots.title).wrapContentHeight(Alignment.Bottom),
                textAlign = TextAlign.Center, maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis)
        }
        if (playlist.isSourceAlbum) Text("专辑", fontSize = 20.sp, lineHeight = 26.sp,
            modifier = if (slots == null) Modifier else Modifier.height(slots.album), textAlign = TextAlign.Center)
        PlaylistLoadedValue(playlist.subtitle) { subtitle ->
            Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                modifier = if (slots == null) Modifier else Modifier.height(slots.subtitle),
                lineHeight = if (slots == null) androidx.compose.ui.unit.TextUnit.Unspecified else 18.sp,
                maxLines = if (slots == null) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center)
        }
        // 曲数与播放量一行并排（学 Coda 详情页）；播放量缺失/为 0 的音源只显示曲数，不显示「0 次播放」。
        val trackCount = playlist.count.takeIf { it > 0 } ?: playlist.tracks.size
        if (trackCount > 0) Text(
            if (playlist.playCount > 0) "$trackCount 首歌曲 · ${formatPlayCount(playlist.playCount)} 次播放" else "$trackCount 首歌曲",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, textAlign = TextAlign.Center,
        )
        if (onChooseCustomBackground != null) {
            TextButton(onClick = { if (hasCustomBackground) backgroundDialogOpen = true else onChooseCustomBackground() }) {
                Icon(Icons.Default.Wallpaper, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (hasCustomBackground) "背景设置" else "自定义背景")
            }
        }
        if (showPlaybackActions) PlaylistPlaybackActions(sort, playlist.tracks.isNotEmpty() || playlist.count > 0, onPlay, onShuffle, onSort, playlist.source)
        if (showDescription) PlaylistDescription(playlist.description, fixedLayout, playlist.isSourceAlbum)
    }
    if (backgroundDialogOpen) {
        AlertDialog(
            onDismissRequest = { backgroundDialogOpen = false },
            title = { Text("歌单背景") },
            text = { Text("可以重新裁剪一张图片，或恢复为“我的”页面使用的全局背景。") },
            confirmButton = {
                TextButton(onClick = {
                    backgroundDialogOpen = false
                    onChooseCustomBackground?.invoke()
                }) { Text("更换图片") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        backgroundDialogOpen = false
                        onRestoreInheritedBackground?.invoke()
                    }) { Text("恢复全局背景") }
                    TextButton(onClick = { backgroundDialogOpen = false }) { Text("取消") }
                }
            },
        )
    }
}

@Composable
internal fun PlaylistPlaybackActions(
    sort: PlaylistSort,
    hasTracks: Boolean,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onSort: (PlaylistSort) -> Unit,
    source: MusicSource,
) {
    val pageActions = LocalPlaylistPagination.current
    val busy = pageActions?.playBusy == true
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    fun confirmHaptic() = haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.widthIn(max = 380.dp).fillMaxWidth().padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledIconButton(
                onClick = { confirmHaptic(); onShuffle() }, enabled = hasTracks && !busy, modifier = Modifier.size(48.dp), shape = CircleShape,
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .06f), contentColor = MaterialTheme.colorScheme.onSurface),
            ) { Icon(Icons.Default.Shuffle, contentDescription = "随机播放") }
            Button(
                onClick = { confirmHaptic(); onPlay() }, enabled = hasTracks && !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onSurface, contentColor = MaterialTheme.colorScheme.surface),
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = MaterialTheme.colorScheme.surface, strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("加载中", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                } else {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("播放", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
            MainSourcePlaylistSortButton(sort, onSort)
        }
        // 播放/补页失败不再静默吞进 entry.error：就近显示在按钮下方。
        pageActions?.entry?.error?.takeIf { it.isNotBlank() }?.let { message ->
            Text(message, color = MaterialTheme.colorScheme.error, fontSize = 12.sp,
                textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth())
        }
    }
}

/** 播放量按 Coda 的口径折算：不足万显示原数；万级/亿级保留一位小数，尾数 .0 去掉（如 2亿、1万）。 */
internal fun formatPlayCount(playCount: Long): String = when {
    playCount < 10_000L -> playCount.toString()
    playCount < 100_000_000L -> scaledPlayCount(playCount, 10_000L) + "万"
    else -> scaledPlayCount(playCount, 100_000_000L) + "亿"
}

private fun scaledPlayCount(value: Long, divisor: Long): String {
    val tenths = (value * 10 + divisor / 2) / divisor
    val whole = tenths / 10
    val fraction = tenths % 10
    return if (fraction == 0L) whole.toString() else "$whole.$fraction"
}

@Composable
internal fun PlaylistDescription(description: String, showInDialog: Boolean, album: Boolean = false,
    centered: Boolean = false) {
    PlaylistLoadedValue(description) { displayed ->
        PlaylistDescriptionContent(displayed, showInDialog, album, centered)
    }
}

@Composable
private fun PlaylistDescriptionContent(description: String, showInDialog: Boolean, album: Boolean,
    centered: Boolean) {
    var expanded by rememberSaveable(description) { mutableStateOf(false) }
    var overflows by remember(description) { mutableStateOf(false) }
    val slots = LocalTabletPlaylistTextSlots.current
    val reveal = rememberPlaylistDescriptionReveal(expanded && !showInDialog, description)
    // 收起动画期间仍按全文排版，动画结束才切回两行省略。
    val fullLayout = !showInDialog && (expanded || reveal.opened)
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp)) {
        // 简介内容变化时直接到位，只有点“更多／收起”才把下面的歌曲平滑挤开。
        key(description) {
            Text(
                description, fontSize = 15.sp, lineHeight = 23.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = if (showInDialog) Modifier else Modifier.playlistDescriptionReveal(reveal, fullLayout),
                maxLines = if (fullLayout) Int.MAX_VALUE else 2,
                minLines = if (slots == null) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = if (centered) TextAlign.Center else TextAlign.Start,
                // 只在真正两行排版时判断是否超出，收起途中的全文排版不能把“更多”藏掉。
                onTextLayout = { if (!expanded && !fullLayout) overflows = it.hasVisualOverflow },
            )
        }
        Box(Modifier.align(Alignment.End).then(if (slots == null) Modifier else Modifier.height(slots.more))) {
            if (overflows || expanded) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起" else "更多", color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
    if (showInDialog) {
        GlassReadingWindow(expanded, if (album) "专辑简介" else "歌单简介", description) { expanded = false }
    }
}
