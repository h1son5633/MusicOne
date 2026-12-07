package com.musicone.source.netease

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Radio
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

@Composable internal fun NeteaseHomeContent(owner: NeteasePackageState, actions: NeteaseTrackActions, visual: NeteaseProfileVisual) {
    var shelfPickerOpen by remember { mutableStateOf(false) }
    key(owner.dataRevision) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            if (owner.account != null) { owner.refreshHome(); owner.ensureLibrary(); actions.refreshFavorites() }
        }
    }
    if (owner.account == null) { NeteaseSignedOut(owner, "连接网易云，获取你的推荐音乐"); return }
    if (shelfPickerOpen) {
        NeteaseShelfPickerDialog(owner, onDismiss = { shelfPickerOpen = false })
    }
    LazyVerticalGrid(columns = GridCells.Adaptive(340.dp), modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 82.dp + WindowInsets.statusBars.asPaddingValues().calculateTopPadding(), bottom = (owner.bottomInset + 20).dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            NeteaseSectionHeading("今日推荐", "为你整理的音乐氛围")
            if (owner.homePlaylists.loading && owner.recommendations.isEmpty()) Text("正在加载推荐…", fontSize = 12.sp)
            else if (owner.recommendations.isEmpty()) Text(owner.homePlaylists.error ?: "暂时无法加载推荐歌单")
            else NeteaseRecommendations(owner)
        } }
        item(span = { GridItemSpan(maxLineSpan) }) {
            // 与推荐歌曲行一样完全透明：不画任何底色，直接透出页面底（原先套了不透明 surfaceContainer，深色下像黑块）。
            val haptic = LocalHapticFeedback.current
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                .clickable {
                    // 播放触发震动：照宿主 PlaybackControlFeedback 的 Confirm 模式，跟随系统触感开关。
                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    owner.openPersonalFm()
                }
                .padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Radio, null, Modifier.size(20.dp), tint = NeteaseMusicThemeColor)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("私人FM", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text("按你的口味无限续播", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Default.PlayArrow, "打开私人FM", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) { NeteaseMyPlaylistsSection(owner, onAddClick = { shelfPickerOpen = true }, visual = visual) }
        item(span = { GridItemSpan(maxLineSpan) }) { NeteaseSectionHeading("推荐歌曲", if (owner.homeTracks.loading) "正在更新" else "今天可以听这些",
            onRefresh = { owner.refreshHome(true) }, enabled = !owner.homePlaylists.loading && !owner.homeTracks.loading, visual = visual) }
        if (owner.recommendedTracks.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text(if (owner.homeTracks.loading) "正在加载推荐歌曲…" else owner.homeTracks.error ?: "暂时无法加载推荐歌曲") }
        itemsIndexed(owner.recommendedTracks, key = { _, track -> track.id }) { index, track ->
            // 首页推荐保持原有不展示 VIP／付费角标规则，其他页面仍按真实权限显示。
            // 点任意一首把整列推荐入队并从这首开始播（学 Coda 的整列入队），不再只播单曲。
            NeteaseTrackRow(owner, actions, track, showBadges = false,
                onClick = { owner.play(owner.recommendedTracks, index) })
        }
        owner.message?.let { text -> item(span = { GridItemSpan(maxLineSpan) }) { Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
    }
}
@Composable internal fun NeteaseSectionHeading(title: String, note: String, onRefresh: (() -> Unit)? = null, enabled: Boolean = true, visual: NeteaseProfileVisual? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleLarge.copy(letterSpacing = (-.5).sp))
            Text(note, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp) }
        if (onRefresh != null) {
            // 玻璃质感：有全局背景图时采样身后背景做真模糊（NeteaseGlassFill）+ 同系罩色；
            // 无图时回退半透明底 + 细亮边 + 无投影的老配方。配色与宿主底部胶囊的玻璃取同一套。
            val dark = MaterialTheme.colorScheme.background.luminance() < .3f
            val base = if (dark) Color(0xFF242526) else Color.White
            val glassVisual = visual?.takeIf { it.bitmap != null }
            Box {
                if (glassVisual != null) NeteaseGlassFill(glassVisual, RoundedCornerShape(50),
                    base.copy(alpha = if (enabled) .55f else .35f), Modifier.matchParentSize())
                Button(onClick = onRefresh, enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (glassVisual != null) Color.Transparent else base.copy(alpha = .55f),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        disabledContainerColor = if (glassVisual != null) Color.Transparent else base.copy(alpha = .35f),
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    border = BorderStroke(1.dp, if (dark) Color.White.copy(alpha = .16f) else Color(0xFFE0E2E6)),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp)) {
                    Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("刷新", fontSize = 13.sp)
                }
            }
        }
    }
}
/** 把横滑行撑到屏幕两边：按左右边距各扩一截再移回去，裁剪落在真实屏幕边缘。 */
private fun Modifier.neteaseHomeEdgeLayout(edgeInset: Dp): Modifier =
    if (edgeInset == 0.dp) this else layout { measurable, constraints ->
        val inset = edgeInset.roundToPx()
        val placeable = measurable.measure(constraints.copy(
            minWidth = constraints.maxWidth + inset * 2,
            maxWidth = constraints.maxWidth + inset * 2,
        ))
        layout(constraints.maxWidth, placeable.height) { placeable.placeRelative(-inset, 0) }
    }

@Composable private fun NeteaseRecommendations(owner: NeteasePackageState) {
    val haptic = LocalHapticFeedback.current
    BoxWithConstraints(Modifier.fillMaxWidth().neteaseHomeEdgeLayout(20.dp)) {
        val contentWidth = maxWidth - 40.dp
        val compact = maxWidth < 600.dp
        val width = if (compact) (contentWidth * .74f).coerceIn(226.dp, 264.dp).coerceAtMost(contentWidth)
            else (contentWidth * .31f).coerceIn(260.dp, 300.dp).coerceAtMost(contentWidth)
        val height = width / if (compact) .82f else .84f
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(horizontal = 20.dp)) {
            items(owner.recommendations, key = { it.id }) { playlist ->
                val bitmap by rememberArtworkBitmap(playlist.artworkUrl)
                Box(Modifier.width(width).height(height).clip(RoundedCornerShape(26.dp)).clickable { owner.openPlaylist(playlist) }) {
                    PlaylistSyncedArtwork(bitmap, bitmap == null, playlist.artworkUrl, playlist.artworkStart, playlist.artworkEnd,
                        playlist.artworkMark, Modifier.fillMaxSize(), 70.sp, RoundedCornerShape(26.dp), playlist.id)
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .7f)))))
                    Column(Modifier.align(Alignment.BottomStart).padding(18.dp).padding(end = 36.dp)) {
                        Text(playlist.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(playlist.subtitle, color = Color.White.copy(alpha = .78f), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    FilledIconButton(onClick = {
                        // 与私人 FM 行同款：播放触发 Confirm 震动，跟随系统触感开关。
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        owner.action {
                        val expected = owner.revision.get(); val cookie = owner.credential(); val vip = owner.account?.hasVipAccess == true
                        val full = withContext(Dispatchers.IO) { owner.api.playlistDetail(playlist.remoteId(), cookie, vip) }
                        owner.check(expected)
                        val sortId = owner.collectionSort.selected(playlist.toCollection(owner.account?.userId), owner.account?.userId)
                        owner.play(sortedNeteaseCollection(full.tracks, sortId) { it.title })
                    } }, modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)) { Icon(Icons.Default.PlayArrow, "播放歌单") }
                }
            }
        }
    }
}
/** 首页「我的歌单」精选货架：只显示用户从选择器挑上架的自有歌单（owner.homeShelfPlaylists），不再自动罗列全部。 */
@Composable private fun NeteaseMyPlaylistsSection(owner: NeteasePackageState, onAddClick: () -> Unit, visual: NeteaseProfileVisual) {
    val shelf = owner.homeShelfPlaylists
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("我的歌单", style = MaterialTheme.typography.titleLarge.copy(letterSpacing = (-.5).sp))
                Text("你挑选到首页的网易云歌单", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
            }
            // 纯图标按钮（玻璃质感与本页“刷新”按钮同一套）：文字已按需求删除，无障碍标签保留。
            // 有全局背景图时底下垫一层采样模糊（NeteaseGlassFill），按钮本体转透明；无图时用老配方。
            val dark = MaterialTheme.colorScheme.background.luminance() < .3f
            val base = if (dark) Color(0xFF242526) else Color.White
            val glassVisual = visual.takeIf { it.bitmap != null }
            Box {
                if (glassVisual != null) NeteaseGlassFill(glassVisual, RoundedCornerShape(50),
                    base.copy(alpha = .55f), Modifier.matchParentSize())
                Button(onClick = onAddClick,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (glassVisual != null) Color.Transparent else base.copy(alpha = .55f),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    border = BorderStroke(1.dp, if (dark) Color.White.copy(alpha = .16f) else Color(0xFFE0E2E6)),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp)) {
                    Icon(Icons.Default.Add, "添加歌单到首页", Modifier.size(18.dp))
                }
            }
        }
        when {
            shelf.isNotEmpty() -> BoxWithConstraints(Modifier.fillMaxWidth()) {
                val visible = minOf(shelf.size, 3)
                val chipWidth = (maxWidth - 12.dp * (visible - 1)) / visible
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(shelf, key = { it.id }) { playlist -> NeteaseMyPlaylistChip(owner, playlist, chipWidth) }
                }
            }
            owner.myPlaylistsLoading -> Text("正在加载我的歌单…", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            owner.myPlaylistsError != null -> Text(owner.myPlaylistsError ?: "我的歌单加载失败",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            else -> Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).clickable(onClick = onAddClick)
                .padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text("添加你的第一个歌单", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** 竖排小卡：名字在封面上方（一行省略），下面只有封面；长按只从首页移除，绝不删网易云端歌单。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun NeteaseMyPlaylistChip(owner: NeteasePackageState, playlist: NeteasePlaylist, width: Dp) {
    // 同 FM 行：去掉不透明容器底，名字与封面直接躺在页面底上，只保留圆角裁剪给点击水波纹。
    Column(Modifier.width(width).clip(RoundedCornerShape(16.dp)).combinedClickable(
        onClick = { owner.openPlaylist(playlist) },
        onLongClick = { owner.removeFromHomeShelf(playlist) },
    ).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(playlist.title, fontSize = 14.sp, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        val bitmap by rememberArtworkBitmap(playlist.artworkUrl, maxSide = 192)
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp))) {
            PlaylistSyncedArtwork(bitmap, bitmap == null, playlist.artworkUrl, playlist.artworkStart, playlist.artworkEnd,
                playlist.artworkMark, Modifier.fillMaxSize(), 28.sp, RoundedCornerShape(10.dp), playlist.id)
        }
    }
}

/** 货架选择器：列出账号在网易云已建的全部歌单，点选切换上架/下架（只动首页货架，不动云端）。 */
@Composable private fun NeteaseShelfPickerDialog(owner: NeteasePackageState, onDismiss: () -> Unit) {
    LaunchedEffect(Unit) { owner.ensureLibrary() }
    val mine = owner.myPlaylists
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择要放到首页的歌单") },
        text = {
            when {
                mine.isNotEmpty() -> androidx.compose.foundation.lazy.LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(mine, key = { it.id }) { playlist ->
                        val onShelf = owner.isOnHomeShelf(playlist)
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .clickable { owner.toggleHomeShelf(playlist) }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(playlist.title, Modifier.weight(1f), fontSize = 14.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (onShelf) Icon(Icons.Default.Check, "已在首页", Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                owner.myPlaylistsLoading -> Text("正在加载你的歌单…", fontSize = 13.sp)
                else -> Text(owner.myPlaylistsError ?: "还没有可选择的歌单", fontSize = 13.sp)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

@Composable internal fun NeteaseSignedOut(owner: NeteasePackageState, message: String) {
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("网易云音乐", style = MaterialTheme.typography.headlineSmall); Spacer(Modifier.height(10.dp)); Text(message)
        Button(onClick = { owner.open("authentication") }, modifier = Modifier.padding(top = 20.dp)) { Text("登录网易云音乐") }
    }
}
