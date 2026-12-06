package com.musicone.source.netease

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

@Composable internal fun NeteaseHomeContent(owner: NeteasePackageState, actions: NeteaseTrackActions) {
    var createPlaylistOpen by remember { mutableStateOf(false) }
    key(owner.dataRevision) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            if (owner.account != null) { owner.refreshHome(); owner.ensureLibrary(); actions.refreshFavorites() }
        }
    }
    if (owner.account == null) { NeteaseSignedOut(owner, "连接网易云，获取你的推荐音乐"); return }
    if (createPlaylistOpen) {
        NeteaseCreatePlaylistDialog(
            onDismiss = { createPlaylistOpen = false },
            onConfirm = { name -> createPlaylistOpen = false; owner.createMyPlaylist(name) },
        )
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
        item(span = { GridItemSpan(maxLineSpan) }) { NeteaseMyPlaylistsSection(owner, onAddClick = { createPlaylistOpen = true }) }
        item(span = { GridItemSpan(maxLineSpan) }) { NeteaseSectionHeading("推荐歌曲", if (owner.homeTracks.loading) "正在更新" else "今天可以听这些",
            onRefresh = { owner.refreshHome(true) }, enabled = !owner.homePlaylists.loading && !owner.homeTracks.loading) }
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
@Composable internal fun NeteaseSectionHeading(title: String, note: String, onRefresh: (() -> Unit)? = null, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleLarge.copy(letterSpacing = (-.5).sp))
            Text(note, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp) }
        if (onRefresh != null) {
            // 玻璃质感：半透明底 + 细亮边 + 无投影，配色与宿主底部胶囊的玻璃取同一套。
            val dark = MaterialTheme.colorScheme.background.luminance() < .3f
            Button(onClick = onRefresh, enabled = enabled,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (dark) Color(0xFF242526).copy(alpha = .55f) else Color.White.copy(alpha = .55f),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    disabledContainerColor = if (dark) Color(0xFF242526).copy(alpha = .35f) else Color.White.copy(alpha = .35f),
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                border = BorderStroke(1.dp, if (dark) Color.White.copy(alpha = .16f) else Color(0xFFE0E2E6)),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp)) {
                Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("刷新", fontSize = 13.sp)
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
                    FilledIconButton(onClick = { owner.action {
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
/** 首页「我的歌单」：账号自己创建的网易云歌单（含“我喜欢的音乐”），数据与“我的”页共用 owner.library。 */
@Composable private fun NeteaseMyPlaylistsSection(owner: NeteasePackageState, onAddClick: () -> Unit) {
    val mine = owner.myPlaylists
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("我的歌单", style = MaterialTheme.typography.titleLarge.copy(letterSpacing = (-.5).sp))
                Text("你创建的网易云歌单", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
            }
            // 玻璃质感与本页“刷新”按钮同一套：半透明底 + 细亮边 + 无投影。
            val dark = MaterialTheme.colorScheme.background.luminance() < .3f
            Button(onClick = onAddClick,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (dark) Color(0xFF242526).copy(alpha = .55f) else Color.White.copy(alpha = .55f),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                border = BorderStroke(1.dp, if (dark) Color.White.copy(alpha = .16f) else Color(0xFFE0E2E6)),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp)) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("添加自定义歌单", fontSize = 13.sp)
            }
        }
        when {
            mine.isNotEmpty() -> BoxWithConstraints(Modifier.fillMaxWidth()) {
                val visible = minOf(mine.size, 3)
                val chipWidth = (maxWidth - 12.dp * (visible - 1)) / visible
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(mine, key = { it.id }) { playlist -> NeteaseMyPlaylistChip(owner, playlist, chipWidth) }
                }
            }
            owner.myPlaylistsLoading -> Text("正在加载我的歌单…", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            owner.myPlaylistsError != null -> Text(owner.myPlaylistsError ?: "我的歌单加载失败",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            else -> Surface(onClick = onAddClick, shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Add, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text("添加你的第一个歌单", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable private fun NeteaseMyPlaylistChip(owner: NeteasePackageState, playlist: NeteasePlaylist, width: Dp) {
    Surface(onClick = { owner.openPlaylist(playlist) }, shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.width(width)) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            val bitmap by rememberArtworkBitmap(playlist.artworkUrl)
            Box(Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))) {
                PlaylistSyncedArtwork(bitmap, bitmap == null, playlist.artworkUrl, playlist.artworkStart, playlist.artworkEnd,
                    playlist.artworkMark, Modifier.fillMaxSize(), 20.sp, RoundedCornerShape(10.dp), playlist.id)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(playlist.title, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${playlist.count} 首", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable private fun NeteaseCreatePlaylistDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建歌单") },
        text = {
            OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true,
                label = { Text("歌单名称") }, modifier = Modifier.fillMaxWidth())
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) { Text("创建") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable internal fun NeteaseSignedOut(owner: NeteasePackageState, message: String) {
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("网易云音乐", style = MaterialTheme.typography.headlineSmall); Spacer(Modifier.height(10.dp)); Text(message)
        Button(onClick = { owner.open("authentication") }, modifier = Modifier.padding(top = 20.dp)) { Text("登录网易云音乐") }
    }
}
