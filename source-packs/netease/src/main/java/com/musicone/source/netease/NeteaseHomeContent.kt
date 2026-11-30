package com.musicone.source.netease

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

@Composable internal fun NeteaseHomeContent(owner: NeteasePackageState, actions: NeteaseTrackActions) {
    key(owner.dataRevision) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            if (owner.account != null) { owner.refreshHome(); actions.refreshFavorites() }
        }
    }
    if (owner.account == null) { NeteaseSignedOut(owner, "连接网易云，获取你的推荐音乐"); return }
    LazyVerticalGrid(columns = GridCells.Adaptive(340.dp), modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 82.dp + WindowInsets.statusBars.asPaddingValues().calculateTopPadding(), bottom = (owner.bottomInset + 20).dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            NeteaseSectionHeading("今日推荐", "为你整理的音乐氛围")
            if (owner.homePlaylists.loading && owner.recommendations.isEmpty()) Text("正在加载推荐…", fontSize = 12.sp)
            else if (owner.recommendations.isEmpty()) Text(owner.homePlaylists.error ?: "暂时无法加载推荐歌单")
            else NeteaseRecommendations(owner)
        } }
        item(span = { GridItemSpan(maxLineSpan) }) { NeteaseSectionHeading("推荐歌曲", if (owner.homeTracks.loading) "正在更新" else "今天可以听这些",
            onRefresh = { owner.refreshHome(true) }, enabled = !owner.homePlaylists.loading && !owner.homeTracks.loading) }
        if (owner.recommendedTracks.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text(if (owner.homeTracks.loading) "正在加载推荐歌曲…" else owner.homeTracks.error ?: "暂时无法加载推荐歌曲") }
        items(owner.recommendedTracks, key = { it.id }) { track ->
            // 首页推荐保持原有不展示 VIP／付费角标规则，其他页面仍按真实权限显示。
            NeteaseTrackRow(owner, actions, track, showBadges = false)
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
        val compact = maxWidth < 600.dp
        val mainW = if (compact) maxWidth * .62f else maxWidth * .42f
        val height = mainW / if (compact) .82f else .84f
        val stepX = mainW * .36f
        val pagerState = rememberPagerState(pageCount = { owner.recommendations.size })
        val scope = rememberCoroutineScope()
        // 三封面水平错位叠放：槽位步距 stepX 决定每张封面的左缘位置，封面本体宽 mainW，
        // 靠下面的 layout 覆写挣脱槽位宽度约束横向溢出叠放；位置/透明度只在绘制阶段
        // （graphicsLayer）按相对滚动位置 d 连续求值，滚动中不重组、不改尺寸。
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth().height(height),
            contentPadding = PaddingValues(start = 20.dp),
            pageSize = PageSize.Fixed(stepX),
            beyondViewportPageCount = 3,
            pageSpacing = 0.dp,
        ) { index ->
            val playlist = owner.recommendations.getOrNull(index) ?: return@HorizontalPager
            val bitmap by rememberArtworkBitmap(playlist.artworkUrl)
            Box(
                Modifier
                    // 层级与规格书的 -d 等价：任意滚动位置下相对顺序都只由 index 决定，
                    // 用静态值避免滚动中为 zIndex 触发重测重排。
                    .zIndex(-index.toFloat())
                    .graphicsLayer {
                        val d = index - (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                        alpha = when {
                            d < -1f -> 0f
                            d < 0f -> 1f + d
                            d < 1f -> 1f - .45f * d
                            d < 2f -> .55f - .25f * (d - 1f)
                            d < 3f -> .30f * (3f - d)
                            else -> 0f
                        }
                        if (d in -1f..0f) translationX = d * ((mainW * .85f).roundToPx() - stepX.roundToPx())
                    }
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(Constraints.fixed(mainW.roundToPx(), height.roundToPx()))
                        layout(constraints.maxWidth, height.roundToPx()) { placeable.placeRelative(0, 0) }
                    }
                    .clip(RoundedCornerShape(26.dp))
                    .clickable {
                        if (index == pagerState.settledPage && !pagerState.isScrollInProgress) owner.openPlaylist(playlist)
                        else scope.launch { pagerState.animateScrollToPage(index) }
                    }
            ) {
                PlaylistSyncedArtwork(bitmap, bitmap == null, playlist.artworkUrl, playlist.artworkStart, playlist.artworkEnd,
                    playlist.artworkMark, Modifier.fillMaxSize(), 70.sp, RoundedCornerShape(26.dp), playlist.id)
                // 标题/副标题/播放按钮只属于主封面：随 |d| 增大先于封面本体淡出。
                Box(Modifier.fillMaxSize().graphicsLayer {
                    val d = index - (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                    alpha = (1f - abs(d)).coerceIn(0f, 1f)
                }) {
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
                    } }, enabled = index == pagerState.settledPage,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)) { Icon(Icons.Default.PlayArrow, "播放歌单") }
                }
            }
        }
    }
}
@Composable internal fun NeteaseSignedOut(owner: NeteasePackageState, message: String) {
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("网易云音乐", style = MaterialTheme.typography.headlineSmall); Spacer(Modifier.height(10.dp)); Text(message)
        Button(onClick = { owner.open("authentication") }, modifier = Modifier.padding(top = 20.dp)) { Text("登录网易云音乐") }
    }
}
