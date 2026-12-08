package com.musicone

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.statusBars
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import kotlinx.coroutines.CancellationException

/** 菜单与结果共用连续运动值，反向时保留当前进度和速度。 */
internal class MainSourceSearchMotion {
    val menu = Animatable(0f)
    val full = Animatable(0f)
    /** 搜索按钮在窗口中的真实边界，展开动画从这里长出（与设置页 ExpandingPageSurface 同一套原点逻辑）。 */
    var origin: Rect = Rect.Zero
    var fullMoving by mutableStateOf(false)
    var resultsReady by mutableStateOf(false)
    var backdropSnapshot by mutableStateOf<ImageBitmap?>(null)
    var snapshotUnavailable by mutableStateOf(false)
    var frozenMenuSize: Pair<Dp, Dp>? = null
    var inputLayer by mutableStateOf<GraphicsLayer?>(null)
    var inputBounds by mutableStateOf(Rect.Zero)
    var inputVisibility: () -> Float = { 1f }
    val mounted get() = menu.value > 0f || full.value > 0f
}

/** 根界面只观察挂载端点，菜单和全屏之间的逐帧进度仍留在搜索内部。 */
@Composable
internal fun rememberMainSourceSearchMounted(motion: MainSourceSearchMotion): State<Boolean> =
    remember(motion) { derivedStateOf { motion.mounted } }

@Composable
internal fun rememberMainSourceSearchMotion(state: MainSourceSearchState, backdrop: GraphicsLayer): MainSourceSearchMotion {
    val motion = remember { MainSourceSearchMotion() }
    LaunchedEffect(state.opened) { motion.menu.animateTo(if (state.opened) 1f else 0f,
        if (state.opened) PlayerEnterAnimation else PlayerReturnAnimation) }
    LaunchedEffect(state.full) {
        if (!state.full && motion.full.value == 0f) {
            motion.fullMoving = false
            motion.resultsReady = false
            motion.backdropSnapshot = null
            motion.snapshotUnavailable = false
            return@LaunchedEffect
        }
        motion.fullMoving = true
        val opening = state.full
        if (opening) {
            // 每次展开都先清后重拍固化像素，而不是仅保存仍会随页面变化的图层引用：
            // 旧快照可能来自上一次展开（关闭动画中途被取消时，旧实现写在动画之后的
            // 清理跑不到，旧图就留给了下一次），沿用它会整场供旧图，连下拉菜单阶段
            // 的玻璃也先读快照、一起被污染。拍失败置 snapshotUnavailable 走底色兜底。
            motion.backdropSnapshot = null
            motion.snapshotUnavailable = false
            try { motion.backdropSnapshot = backdrop.toImageBitmap() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { motion.snapshotUnavailable = true }
        }
        try {
            withFrameNanos { }
            motion.full.animateTo(if (state.full) 1f else 0f,
                if (state.full) PlayerEnterAnimation else PlayerReturnAnimation)
            withFrameNanos { }
            motion.resultsReady = state.full
            motion.fullMoving = false
        } finally {
            // 清理只由「关闭轮」的效果在 finally 里做：旧实现把清理写在动画之后，
            // 关闭动画中途被取消（快速重开、离页、重组销毁）时根本跑不到，旧快照
            // 与冻结尺寸就残留给下一次展开。带两重守卫——本轮是打开轮时不清
            // （它的快照要留给紧接着的关闭动画继续冻结显示，关闭轮会负责清）；
            // 本轮是关闭轮但已被重开接管（state.full 已变回 true）时也不清，
            // 新一轮展开自己负责重拍，不许误删它刚拍的快照。冻结尺寸只在动画
            // 真正落到 0 后才解冻，半途取消时留给接管的关闭动画继续用。
            if (!opening && !state.full) {
                motion.resultsReady = false
                motion.backdropSnapshot = null
                motion.snapshotUnavailable = false
                if (motion.full.value == 0f) {
                    motion.fullMoving = false
                    motion.frozenMenuSize = null
                }
            }
        }
    }
    return motion
}

internal fun searchMenuHeight(window: Float, keyboard: Float, top: Float, desired: Float): Float =
    minOf(window / 2f, (window - keyboard - top - 12f).coerceAtLeast(0f), desired).coerceAtLeast(0f)

internal data class MainSourceSearchGeometry(val width: Dp, val height: Dp, val right: Dp, val top: Dp, val corner: Dp,
    val contentWidth: Dp, val contentHeight: Dp)

internal fun searchSuggestionHeight(count: Int, error: Boolean, rowHeight: Float): Float =
    56f + 12f + maxOf(1, count) * rowHeight + if (error) 48f else 0f

@Composable
internal fun searchGeometry(width: Dp, height: Dp, state: MainSourceSearchState, motion: MainSourceSearchMotion): () -> MainSourceSearchGeometry {
    val density = LocalDensity.current
    val ime = with(density) { WindowInsets.ime.getBottom(this).toDp() }
    val gutter = if (width >= 600.dp) maxOf(32.dp, (width - 1120.dp) / 2) else 20.dp
    val menuWidth = minOf(480.dp, width - gutter * 2)
    val target = searchMenuHeight(height.value, ime.value, 10f,
        if (state.query.isBlank()) (if (state.supportsHotSearch) 300f else 204f) else searchSuggestionHeight(state.suggestions.size,
            state.suggestionError != null, maxOf(48f, 20f * density.fontScale + 28f))).dp
    val menuHeight by animateDpAsState(target, musicMotion(360), label = "历史联想菜单高度")
    // 展开原点 = 搜索按钮的真实边界（菜单容器已垫状态栏高度，纵坐标换算到容器内）；
    // 还没拿到边界时退回旧近似（右上 48dp 圆）。
    val origin = motion.origin
    val hasOrigin = !origin.isEmpty
    val statusTop = with(density) { WindowInsets.statusBars.getTop(this).toDp() }
    val startRight = if (hasOrigin) width - with(density) { origin.right.toDp() } else gutter
    val startTop = if (hasOrigin) (with(density) { origin.top.toDp() } - statusTop).coerceAtLeast(0.dp) else 10.dp
    val startWidth = if (hasOrigin) with(density) { origin.width.toDp() } else 48.dp
    val startHeight = if (hasOrigin) with(density) { origin.height.toDp() } else 48.dp
    return {
    val open = motion.menu.value
    val full = motion.full.value
    val menuSize = if (state.full || motion.fullMoving) {
        motion.frozenMenuSize ?: (menuWidth to menuHeight).also { motion.frozenMenuSize = it }
    } else (menuWidth to menuHeight).also { motion.frozenMenuSize = it }
    val expandedWidth = startWidth + (menuSize.first - startWidth) * open
    val expandedHeight = startHeight + (menuSize.second - startHeight) * open
    MainSourceSearchGeometry(
        expandedWidth + (width - expandedWidth) * full,
        expandedHeight + (height - expandedHeight) * full,
        startRight * (1f - full), startTop * (1f - full),
        ((startHeight / 2) * (1f - open) + 26.dp * open) * (1f - full),
        menuSize.first, menuSize.second,
    )
    }
}

internal class MainSourceSearchRevealShape(private val geometryProvider: () -> MainSourceSearchGeometry) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        val geometry = geometryProvider()
        val right = size.width - geometry.right.toPx()
        Outline.Rounded(RoundRect(right - geometry.width.toPx(), geometry.top.toPx(),
            right, geometry.top.toPx() + geometry.height.toPx(), CornerRadius(geometry.corner.toPx())))
    }
}

internal val LocalMainSourceSearchMotion = staticCompositionLocalOf<MainSourceSearchMotion?> { null }

/** 尺寸只在端点交接时切换，不能依赖逐帧的展开进度。 */
internal fun searchContentSize(menu: Pair<Dp, Dp>, viewport: Pair<Dp, Dp>, resultsReady: Boolean): Pair<Dp, Dp> =
    if (resultsReady) viewport else menu

/** 内容图层按外层视口定位，不能使用固定测量后的图层自身宽度。 */
internal fun searchContentOffset(viewportWidth: Dp, frame: MainSourceSearchGeometry, open: Float): Dp =
    viewportWidth - frame.right - frame.width + 32.dp * (1f - open)
