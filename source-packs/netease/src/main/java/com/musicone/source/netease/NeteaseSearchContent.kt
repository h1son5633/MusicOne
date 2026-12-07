package com.musicone.source.netease

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

@Composable internal fun NeteaseSearchContent(owner: NeteasePackageState, actions: NeteaseTrackActions, background: NeteaseBackgroundUiController, overlay: Boolean = false) {
    if (owner.account == null) { NeteaseSignedOut(owner, "登录后搜索网易云音乐"); return }
    val visual = background.visual
    val customBackground = background.hasCustomGlobal
    Box(Modifier.fillMaxSize()) {
        if (customBackground) {
            if (overlay) {
                // 宿主展开层自带不透明主题底，宿主在根底层画的那份全局背景被完全盖住，
                // 浮层内只能由包自己按同一套画法再画一份，不存在两份叠加。
                NeteaseSearchBackdrop(visual, Modifier.fillMaxSize())
            } else {
                // 页内呈现：宿主已在根底层画好全局背景且本页透明放行，
                // 与「我的/最近」一致，这里不重复画图。
                NeteaseProfileBackdrop(visual, Modifier.fillMaxSize())
            }
        }
        val body: @Composable () -> Unit = {
            // 展开层呈现时表面已盖住页头，顶部只需状态栏加少量留白；页内呈现时要让开宿主页头。
            Column(Modifier.fillMaxSize().padding(top = (if (overlay) 16.dp else 82.dp) + WindowInsets.statusBars.asPaddingValues().calculateTopPadding())) {
                val searchEnabled = !owner.loading && owner.searchQuery.isNotBlank()
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(owner.searchQuery, { owner.searchQuery = it }, modifier = Modifier.weight(1f).height(56.dp),
                        shape = RoundedCornerShape(50),
                        placeholder = { Text("搜索歌曲、歌手") }, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { owner.search(owner.searchQuery) }),
                        trailingIcon = { IconButton(onClick = { owner.search("") }) { Icon(Icons.Default.Close, "清空搜索") } })
                    // 与输入框等高（56dp）的正圆搜索键：描边同输入框静止态（outline / 1dp），点按即搜索。
                    // 放大镜与描边同色（outline）；加载中换成同色细圈在原地转，搜完自动变回放大镜
                    //（加载状态不再用输入框下方的整行长条呈现）。加载时 searchEnabled 为假，圆键保持不可点。
                    IconButton(onClick = { owner.search(owner.searchQuery) }, enabled = searchEnabled,
                        modifier = Modifier.size(56.dp).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)) {
                        if (owner.loading) CircularProgressIndicator(Modifier.size(22.dp),
                            color = MaterialTheme.colorScheme.outline, strokeWidth = 2.dp)
                        else Icon(Icons.Default.Search, "搜索", tint = MaterialTheme.colorScheme.outline)
                    }
                }
                LazyColumn(contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
                    items(owner.searchTracks, key = { it.id }) { track -> NeteaseTrackRow(owner, actions, track, onClick = { owner.play(owner.searchTracks, owner.searchTracks.indexOf(track)) }) }
                    if (owner.searchTracks.isEmpty() && !owner.loading) item { Text(owner.message ?: "输入关键词搜索音乐", Modifier.padding(20.dp)) }
                    owner.message?.takeIf { owner.searchTracks.isNotEmpty() }?.let { text -> item { Text(text, Modifier.padding(20.dp)) } }
                    item { Spacer(Modifier.height((owner.bottomInset + 20).dp)) }
                }
            }
        }
        if (customBackground) NeteaseAdaptiveForeground(visual) { body() } else body()
    }
}

/** 浮层专用背景：照宿主 SourceBackdrop 的画法——主题底打底、原图 Crop 铺满、同组保护渐变收尾，保证文字可读。 */
@Composable
private fun NeteaseSearchBackdrop(visual: NeteaseProfileVisual, modifier: Modifier = Modifier) {
    Box(modifier.background(MaterialTheme.colorScheme.background)) {
        Crossfade(targetState = visual.bitmap, animationSpec = musicMotion(450), label = "搜索页背景交接") { bitmap ->
            bitmap?.let {
                Image(bitmap = it.asImageBitmap(), contentDescription = null,
                    modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
            visual.protectionColor.copy(alpha = if (visual.useDarkForeground) .16f else .3f),
            visual.protectionColor.copy(alpha = if (visual.useDarkForeground) .08f else .16f),
            visual.protectionColor.copy(alpha = if (visual.useDarkForeground) .24f else .48f),
            visual.protectionColor.copy(alpha = if (visual.useDarkForeground) .48f else .68f),
        ))))
    }
}
