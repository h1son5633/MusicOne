package com.musicone

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** 歌曲菜单独立持有状态与采样层，不将写入和菜单动画塞进页面主组件。 */
@Composable
internal fun MainSourcePlaylistSongMenuHost(
    playlist: MusicPlaylist,
    createdPlaylists: List<MusicPlaylist>,
    bottomInset: Dp,
    onRemoved: (MusicTrack) -> Unit,
    onChanged: (MusicPlaylist) -> Unit,
    onFavorite: (MusicTrack) -> Unit,
    addOnly: Boolean = false,
    relatedOnly: Boolean = false,
    hasLyrics: Boolean = false,
    avoidQueueRow: Boolean = false,
    queueMenu: Boolean = false,
    liveBackdrop: Boolean = false,
    menuRotation: Int = 0,
    externalSelection: PlaylistMultiSelection? = null,
    menuColorScheme: (() -> androidx.compose.material3.ColorScheme)? = null,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val musicLibraryUi = LocalMusicLibraryUi.current
    val menu = remember(playlist.id) { MainSourcePlaylistSongMenuState(scope, PlatformPreferences(context), library = musicLibraryUi.store) }
    val ownSelection = remember(playlist.id) { PlaylistMultiSelection() }
    val selection = externalSelection ?: ownSelection
    val favoriteActions = LocalMusicFavorites.current
    val queueActions = LocalPlaybackQueueActions.current
    val favorites = playlist.isAccountFavorites()
    val removable = !addOnly && !relatedOnly && (favorites ||
        (playlist.isManagedLibrary && musicLibraryUi.snapshot.manualAdditionTargets().any { it.id == playlist.id }) || createdPlaylists.any { it.id == playlist.id } ||
        (playlist.isOwned && com.musicone.source.sdk.SourceCollectionOperation.CHANGE_TRACKS in
            com.musicone.sourceintegration.SourcePackageController.get(context).running(playlist.source.id)
                ?.entry?.collectionEditing?.supportedOperations.orEmpty()))
    // 手机存储即全部本地音乐，移除等于不再跟踪，走音乐库确认流程而不是延迟移出歌单。
    val localMirror = !addOnly && !relatedOnly && playlist.isLocalLibraryMirror
    val removalModel: PlaylistRemovalViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val removalBatch = if (removable && !favorites) removalModel.batch(playlist) else null
    val removalActions = if (removalBatch == null) PlaylistRemovalActions() else PlaylistRemovalActions(
        playlist.id, removalBatch.ids, removalBatch::set)
    SideEffect { menu.removals = removalActions }
    // 底栏直接移除：普通歌单与我喜欢仍是可撤销的延迟移除，手机存储走不再跟踪的确认流程。
    val batchRemoval: ((List<MusicTrack>) -> Unit)? = when {
        localMirror -> { tracks -> selection.close(); musicLibraryUi.removeLocal(tracks) }
        !removable -> null
        favorites -> { tracks ->
            tracks.filter { it.id !in favoriteActions.state.deferredRemovalIds && it.id !in favoriteActions.state.updating }
                .forEach(favoriteActions.toggleDeferredRemoval)
            selection.close()
        }
        else -> { tracks -> tracks.forEach { removalActions.set(it, true) }; selection.close() }
    }
    DisposableEffect(removalBatch) {
        onDispose { removalBatch?.let { removalModel.flush(it, onChanged) { error -> musicLibraryUi.message = error } } }
    }
    BackHandler(enabled = selection.active && !menu.expanded, onBack = selection::close)
    val frame = LocalEntityFrame.current
    val entities = LocalEntityNavigation.current
    SideEffect { if (!addOnly) { if (frame != null) frame.menu = menu else if (menu.expanded) entities?.rootMenu = menu } }
    DisposableEffect(menu) {
        onDispose {
            if (entities?.rootMenu === menu) entities.rootMenu = null
            // 宿主在退场途中离场时也要把延迟动作执行掉，不能丢。
            if (menu.closing) menu.finishClose()
        }
    }
    val backdrop = rememberGraphicsLayer()
    val surface = rememberGraphicsLayer()
    val artistArtwork = remember(menu) { MenuArtistArtworkState(scope) }
    SideEffect {
        menu.surfaceLayer = surface
        menu.artistArtworkState = artistArtwork
    }
    DisposableEffect(menu, artistArtwork) {
        onDispose {
            if (menu.artistArtworkState === artistArtwork) menu.artistArtworkState = null
        }
    }
    var bounds by remember { mutableStateOf(Rect.Zero) }
    SideEffect { menu.backdropLayer = backdrop; menu.backdropBounds = bounds; menu.liveBackdrop = liveBackdrop }
    // expanded 在退场动画期间保持 true，visible 与之同步即可。
    val menuVisible = menu.expanded
    SideEffect { menu.visible = menuVisible }
    PhonePlayerMenuLock(menu, menuVisible)
    CompositionLocalProvider(LocalSongMenuWorking provides menu.busy, LocalPlaylistRemovals provides removalActions,
        LocalPlaylistBatchRemoval provides batchRemoval, LocalPlaylistMultiSelection provides selection, LocalMainSourcePlaylistSongMenu provides menu.takeIf { playlist.supportsSongMenu || addOnly },
        LocalMenuArtistArtwork provides artistArtwork,
        LocalPlaylistRemovalLabel provides if (localMirror) "移除" else if (!removable) null else if (favorites) "移除喜欢" else "移出歌单") {
        BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { bounds = it.boundsInRoot() }) {
            Box(Modifier.fillMaxSize().playerQualityBackdropSnapshot(backdrop, if (liveBackdrop) menuVisible else menu.expanded,
                captureContinuously = liveBackdrop)) { content() }
            // 仅可见菜单订阅动态配色，页面内容不跟随菜单主题重组。
            SongMenuTheme(menuVisible, menuColorScheme) {
            PlayerMenuWindow(menuRotation, bounds) {
            val coordinates = PlayerMenuCoordinates(bounds, menuRotation)
            val localAnchor = coordinates.rectInMenu(menu.anchor)
            val localBounds = coordinates.localBounds
            val density = LocalDensity.current
            val keyboardInset = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
            // 键盘始终占物理底边，横向画布中对应左/右边，不能误扣菜单高度。
            val keyboardSide = if (menuRotation != 0) keyboardInset.coerceAtMost((maxWidth - 24.dp).coerceAtLeast(0.dp)) else 0.dp
            val leftInset = if (menuRotation < 0) keyboardSide else 0.dp
            val usableWidth = maxWidth - keyboardSide
            val usableHeight = maxHeight - maxOf(bottomInset, if (menuRotation == 0) keyboardInset else 0.dp)
            val availableHeight = (usableHeight - 84.dp).coerceAtLeast(100.dp)
            val screenMargin = 16.dp
            val reduceMotion = ExperiencePreferences.options.reduceMotion

            // ---- FlClash 式变形：从「…」按钮处以欠阻尼弹簧长出，退场 500ms 缩回，圆角由胶囊收方。 ----
            val openProgress = remember(menu) { Animatable(0f) }
            val levelProgress = remember(menu) { Animatable(0f) }
            // 首开时卡片真实尺寸测得之前不启动画：未测得就用兜底宽高定位，测得后位置会漂移一段。
            var cardMeasured by remember(menu) { mutableStateOf(false) }
            // 本次打开的位置是否已 snap 到锚点目标：openProgress 的启动门还要等它，
            // 保证第一帧可见画面起位置就是最终停靠点（见下方 xAnim/yAnim 驱动）。
            var menuPositioned by remember(menu) { mutableStateOf(false) }
            // 打开瞬间若已在选择页（多选/长按收藏直达），一级卡直接呈现选择页，不走叠卡。
            var openedAsChoosing by remember(menu) { mutableStateOf(false) }
            var wasExpanded by remember(menu) { mutableStateOf(false) }
            SideEffect {
                if (menu.expanded && !wasExpanded) openedAsChoosing = menu.choosing
                wasExpanded = menu.expanded
            }
            LaunchedEffect(menu.expanded, menu.closing, cardMeasured, menu.editing, menuPositioned) {
                if (menu.expanded && !menu.closing && (menuPositioned || menu.editing) && openProgress.value < 1f) {
                    openProgress.animateTo(1f, if (reduceMotion) snap() else spring(dampingRatio = .754f, stiffness = 400f))
                }
            }
            LaunchedEffect(menu.closing) {
                if (menu.closing) {
                    // 打开途中就关闭时按已播比例缩短退场（FlClash didPop 同款处理），保证回收速度一致。
                    val duration = (500 * openProgress.value).roundToInt().coerceAtLeast(1)
                    openProgress.animateTo(0f, if (reduceMotion) snap() else tween(durationMillis = duration, easing = CubicBezierEasing(.3f, 0f, .7f, 1f)))
                    menu.finishClose()
                }
            }
            LaunchedEffect(menu.choosing) {
                if (openedAsChoosing) levelProgress.snapTo(1f)
                else if (menu.choosing) levelProgress.animateTo(1f,
                    if (reduceMotion) snap() else spring(dampingRatio = .86f, stiffness = 380f))
                else levelProgress.animateTo(0f, if (reduceMotion) snap() else tween(340))
            }

            val darkMenu = MaterialTheme.colorScheme.surface.luminance() < .5f
            // ---- 父卡背景：与底部迷你播放条同款玻璃（MusicOneBackdropGlass 采样后方页面、18dp 模糊、
            // 同量级罩色）：深色 #242526×58% / 浅色白×28%（经典底栏白度）；采样不可用时回退播放条
            // 同款实色兜底（深 #242526 / 浅 #F6F7F8）。子卡保持实色并比父卡感知底色深一档：
            // 深色 surfaceContainer、浅色 surfaceContainerLow。父卡无描边、单层柔影维持原规格。 ----
            val glassBase = Color(0xFF242526)
            val parentGlassTint = if (darkMenu) glassBase.copy(alpha = .58f) else Color.White.copy(alpha = .28f)
            val parentGlassFallback = if (darkMenu) glassBase else Color(0xFFF6F7F8)
            val childBackground = if (darkMenu) MaterialTheme.colorScheme.surfaceContainer
                else MaterialTheme.colorScheme.surfaceContainerLow
            val shadowColor = Color.Black.copy(alpha = if (darkMenu) .177f else .118f)
            // 宽度内容驱动，钳制 160–280dp（FlClash _menuMinWidth/_menuMaxWidth）。
            val maxCardWidth = minOf(280.dp, (usableWidth - screenMargin * 2).coerceAtLeast(1.dp))
            val minCardWidth = minOf(160.dp, maxCardWidth)
            var cardSize by remember(menu) { mutableStateOf(IntSize.Zero) }
            // 几何尺寸：目标位置/缩放原点/缩放起点只认这一份。openProgress 运行期间冻结，
            // 动画落定后才同步 cardSize——open() 的 enrich 中途换 track 会让内容行数变化、
            // cardSize 跳变，若几何跟着实时重算，首开动画中途就会跳位；冻结后落定再温和补间。
            var geometrySize by remember(menu) { mutableStateOf(IntSize.Zero) }
            SideEffect { if (!openProgress.isRunning) geometrySize = cardSize }
            var stackCoordinates by remember(menu) { mutableStateOf<LayoutCoordinates?>(null) }
            var addRowRect by remember(menu) { mutableStateOf(Rect.Zero) }
            // 菜单完全关闭后清掉「添加到」行矩形：下次打开必须用当次布局测得的新位置当叠卡起点，
            // 不能沿用上次打开时（可能已滚动过）的旧矩形。
            LaunchedEffect(menu.expanded) {
                // 打开即预热「添加到」目标歌单（open() 内部已先行触发，这里兜底其他展开路径；
                // 预热内部有在途去重，不会重复加载）。
                if (menu.expanded) menu.prefetchTargets() else addRowRect = Rect.Zero
            }
            val cardWidth = if (geometrySize.width > 0) with(density) { geometrySize.width.toDp() } else maxCardWidth
            val cardHeight = if (geometrySize.height > 0) with(density) { geometrySize.height.toDp() }
                else minOf(320.dp, availableHeight)
            val targetX = with(density) { localAnchor.right.toDp() } - cardWidth
                .coerceIn(leftInset + screenMargin, (leftInset + usableWidth - cardWidth - screenMargin).coerceAtLeast(leftInset + screenMargin))
            // overAnchorEnd：右缘与按钮右缘对齐，顶端盖住按钮顶部再上重叠 8dp，随后钳制进屏幕边距。
            val targetY = (with(density) { localAnchor.top.toDp() } - 8.dp)
                .coerceIn(screenMargin, (usableHeight - cardHeight - screenMargin).coerceAtLeast(screenMargin))
            // 位置改用裸 Animatable 驱动（原 animateDpAsState 的初值在宿主首次组合时捕获：
            // 那时 anchor 还是 Rect.Zero、卡片未测，初值是左上角钳制点，首开时位置要一边
            // 补间追赶真实锚点一边等测完再改目标，卡片半路穿过屏幕中央；后续打开因动画值
            // 与尺寸都留着才正常）。现在每次打开先等几何尺寸落定、把位置 snap 到目标再置
            // menuPositioned 放行 openProgress，第一帧可见画面就在锚点旁；同一次打开内的
            // 后续目标变化仍走原 320ms 补间，关闭后复位，下次打开重新 snap。
            val xAnim = remember(menu) { Animatable(0.dp) }
            val yAnim = remember(menu) { Animatable(0.dp) }
            LaunchedEffect(menu.expanded, menu.closing, geometrySize, targetX, targetY) {
                if (!menu.expanded) { menuPositioned = false; return@LaunchedEffect }
                if (menu.closing) return@LaunchedEffect
                if (!menuPositioned) {
                    if (geometrySize.width > 0 && geometrySize.height > 0) {
                        xAnim.snapTo(targetX); yAnim.snapTo(targetY); menuPositioned = true
                    }
                } else {
                    launch { xAnim.animateTo(targetX, musicMotion(320)) }
                    launch { yAnim.animateTo(targetY, musicMotion(320)) }
                }
            }
            // 变形/退场/位置追平未结束前整卡不响应指针，避免用中间尺寸开页或回退。
            val chromeMoving = menu.closing || openProgress.isRunning || levelProgress.isRunning ||
                abs(yAnim.value.value - targetY.value) > .5f || abs(xAnim.value.value - targetX.value) > .5f
            val contentHeight = if (avoidQueueRow) maxHeight else if (relatedOnly) availableHeight else
                minOf(336.dp, (usableHeight - targetY - screenMargin).coerceAtLeast(80.dp))
            val fling = rememberPlayerVerticalFling(menuRotation)
            // 歌手头像跟随一级卡显隐：展开淡入，子卡压住时随父卡一同变淡。
            val artworkAlpha = remember { derivedStateOf { openProgress.value * (1f - levelProgress.value) } }

            val progress = openProgress.value
            val cardWpx = cardSize.width.toFloat()
            // 圆角做成「活形状」：createOutline 在绘制阶段读 openProgress，与外层 graphicsLayer 里
            // 同样在绘制阶段读的缩放/原点/透明/模糊严格同源同相位。原先圆角在组合阶段算好
            // RoundedCornerShape 喂给 shadow/玻璃/裁剪，而缩放走绘制阶段——动画每帧都触发整棵
            // 菜单重组，重组赶不上帧时圆角就比边缘慢一拍，500ms 快速缩回时错位最明显。
            // smoothstep 相位仍模拟原「延迟展开」手感，收起时同程回到胶囊，与旧公式逐点一致。
            val liveCardShape = remember(menu, localAnchor.width, localAnchor.height, openProgress) {
                object : Shape {
                    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
                        val p = openProgress.value
                        val phase = ((p - .15f) / .85f).coerceIn(0f, 1f)
                        val cornerT = phase * phase * (3f - 2f * phase)
                        val capsulePx = (minOf(localAnchor.width, localAnchor.height) / 2f).coerceAtLeast(0f)
                        val radiusPx = capsulePx + (with(density) { 24.dp.toPx() } - capsulePx) * cornerT
                        return Outline.Rounded(RoundRect(0f, 0f, size.width, size.height, CornerRadius(radiusPx)))
                    }
                }
            }
            val level = levelProgress.value
            // 直达选择页时一级卡本身就是子卡内容，不存在父卡压暗/拦截，层级视觉一律归零。
            val stackLevel = if (openedAsChoosing) 0f else level

            if (menu.expanded) {
                PlayerHighFrameRateWhile { true }
                Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { menu.dismiss() })
                if (menu.editing) {
                    // 编辑资料表单不纳入 FlClash 菜单形态：保持原有居中玻璃卡与 420dp 宽度，
                    // 只借用 openProgress 做显隐，开关流程与菜单共用同一套退场。
                    Box(Modifier.fillMaxSize().padding(bottom = if (menuRotation == 0) keyboardInset else 0.dp),
                        contentAlignment = Alignment.Center) {
                        MusicOneBackdropGlass(
                            backdropLayer = backdrop, backdropBounds = bounds,
                            modifier = Modifier.width(minOf(420.dp, (usableWidth - 24.dp).coerceAtLeast(1.dp)))
                                .heightIn(max = minOf(560.dp, availableHeight))
                                .onGloballyPositioned { menu.surfaceBounds = it.boundsInRoot() }
                                .playerMenuSurfaceSnapshot(surface, menuRotation)
                                .graphicsLayer { alpha = progress }
                                .clickable(remember { MutableInteractionSource() }, null) {},
                            shape = RoundedCornerShape(28.dp), blurRadius = 24.dp,
                            containerColor = playlistMenuContainer,
                            fallbackColor = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.surface.copy(alpha = .2f)),
                        ) {
                            Column(Modifier.songMenuPointerLock(chromeMoving)
                                .verticalScroll(rememberScrollState(), flingBehavior = fling.behavior)
                                .padding(14.dp)) {
                                Text("编辑歌曲资料", color = MaterialTheme.colorScheme.onSurface,
                                    fontWeight = FontWeight.Bold, fontSize = 14.sp,
                                    modifier = Modifier.padding(10.dp))
                                LibraryTrackEditor(menu)
                            }
                        }
                    }
                } else {
                    val stackPlacement = if (avoidQueueRow) {
                        val availableBounds = with(density) { Rect(leftInset.toPx(), 0f, (leftInset + usableWidth).toPx(), localBounds.height) }
                        Modifier.queueSongMenuPlacement(localAnchor, localBounds, availableBounds)
                    } else Modifier.offset { IntOffset(xAnim.value.roundToPx(), yAnim.value.roundToPx()) }
                    Box(stackPlacement
                        .onGloballyPositioned { stackCoordinates = it }
                        .graphicsLayer {
                            // 缩放原点/缩放/透明/模糊全部在绘制阶段读同一批动画值：与活形状的
                            // createOutline 同相位采样 openProgress，圆角与四边逐帧严丝合缝；
                            // 位置用冻结的几何尺寸算原点，动画中途尺寸跳变不改原点。
                            val p = openProgress.value
                            val gw = geometrySize.width.toFloat()
                            val gh = geometrySize.height.toFloat()
                            transformOrigin = if (avoidQueueRow || gw <= 0f || gh <= 0f)
                                qualityMenuTransformOrigin(localAnchor.center, localBounds)
                            else TransformOrigin(
                                ((localAnchor.center.x - xAnim.value.toPx()) / gw).coerceIn(0f, 1f),
                                ((localAnchor.center.y - yAnim.value.toPx()) / gh).coerceIn(0f, 1f),
                            )
                            this.scaleX = if (gw > 0f) {
                                val start = (localAnchor.width / gw).coerceIn(.02f, 1f)
                                start + (1f - start) * p
                            } else 1f
                            this.scaleY = if (gh > 0f) {
                                val start = (localAnchor.height / gh).coerceIn(.02f, 1f)
                                start + (1f - start) * p
                            } else 1f
                            alpha = p
                            clip = false
                            val blurPx = 4.dp.toPx() * (1f - p)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurPx > 0f) {
                                renderEffect = BlurEffect(blurPx, blurPx, TileMode.Clamp)
                            }
                        }
                        .clickable(remember { MutableInteractionSource() }, null) {}) {
                        // 父卡：子菜单展开时以自身为轴缩 5% 并压暗（FlClash 叠卡的下层）。
                        Box(Modifier.graphicsLayer { this.scaleX = 1f - .05f * stackLevel; this.scaleY = 1f - .05f * stackLevel }) {
                            MusicOneBackdropGlass(
                                backdropLayer = backdrop, backdropBounds = bounds,
                                modifier = Modifier.onSizeChanged { cardSize = it
                                    if (it.width > 0 && it.height > 0) cardMeasured = true }
                                    .onGloballyPositioned { menu.surfaceBounds = it.boundsInRoot() }
                                    .playerMenuSurfaceSnapshot(surface, menuRotation)
                                    .shadow(16.dp, liveCardShape, ambientColor = shadowColor, spotColor = shadowColor),
                                shape = liveCardShape, blurRadius = 18.dp,
                                containerColor = parentGlassTint,
                                fallbackColor = parentGlassFallback,
                                border = null,
                            ) {
                                Box(Modifier.clip(liveCardShape)) {
                                Column(
                                    Modifier.songMenuPointerLock(chromeMoving || (!openedAsChoosing && menu.choosing))
                                        .widthIn(min = minCardWidth, max = maxCardWidth)
                                        .width(IntrinsicSize.Max)
                                        .heightIn(max = contentHeight)
                                        .then(fling.modifier)
                                        .verticalScroll(rememberScrollState(), flingBehavior = fling.behavior)
                                        .padding(8.dp),
                                ) {
                                    if (openedAsChoosing) {
                                        SongMenuChoosingHeader(menu, arrowRotation = 90f)
                                        SongMenuDivider()
                                        SongMenuChoosingRows(menu, onChanged)
                                    } else if (menu.choosingArtist) {
                                        Text(menu.track?.title.orEmpty(),
                                            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                                        menu.message?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }
                                        CompositionLocalProvider(LocalMenuArtistContentAlpha provides artworkAlpha) {
                                            RelatedEntityMenu(menu, choosingArtist = true, artworkVisible = !menu.choosing)
                                        }
                                    } else {
                                        Text(if (menu.batchTracks.isNotEmpty()) "已选 ${menu.batchTracks.size} 首歌曲" else menu.track?.title.orEmpty(),
                                            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                                        menu.message?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }
                                        if (removable) SongMenuRow(if (favorites) "移除我喜欢" else "移出当前歌单", !menu.busy) {
                                            menu.dismissAfter {
                                                if (favorites && menu.batchTracks.isNotEmpty()) {
                                                    menu.batchTracks.filter { it.id !in favoriteActions.state.deferredRemovalIds &&
                                                        it.id !in favoriteActions.state.updating }
                                                        .forEach(favoriteActions.toggleDeferredRemoval)
                                                } else if (favorites) {
                                                    menu.track?.let(onFavorite)
                                                } else {
                                                    (menu.batchTracks.ifEmpty { listOfNotNull(menu.track) }).forEach { removalActions.set(it, true) }
                                                }
                                                selection.close()
                                            }
                                        }
                                        if (localMirror && menu.batchTracks.isNotEmpty()) SongMenuRow("从本地音乐移除", !menu.busy && !musicLibraryUi.busy) {
                                            val tracks = menu.batchTracks
                                            menu.dismissAfter {
                                                selection.close()
                                                musicLibraryUi.removeLocal(tracks)
                                            }
                                        }
                                        if (!relatedOnly && menu.batchTracks.isEmpty() && queueActions != null) {
                                            SongMenuRow(if (queueMenu) "下一首播放" else "插入队列", !menu.busy) {
                                                menu.dismissAfter { menu.track?.let(queueActions.insertNext) }
                                            }
                                            if (queueMenu) SongMenuRow("移出队列", !menu.busy) {
                                                val selected = menu.track
                                                menu.dismissAfter { selected?.let(queueActions.remove) }
                                            }
                                        }
                                        if (!relatedOnly) Box(Modifier.onGloballyPositioned { row ->
                                            val root = stackCoordinates
                                            if (root != null && root.isAttached && row.isAttached) {
                                                val pos = root.localPositionOf(row, Offset.Zero)
                                                addRowRect = Rect(pos.x, pos.y, pos.x + row.size.width, pos.y + row.size.height)
                                            }
                                        }) {
                                            SongMenuRow("添加到", !menu.busy) { menu.choose() }
                                        }
                                        if (menu.batchTracks.isEmpty()) LibrarySongMenuActions(menu, playlist, playerMenu = relatedOnly, hasLyrics = hasLyrics)
                                        if (!addOnly && !menu.fromLyricsTitle && menu.batchTracks.isEmpty() && menu.track?.source != MusicSource.LOCAL) {
                                            CompositionLocalProvider(LocalMenuArtistContentAlpha provides artworkAlpha) {
                                                RelatedEntityMenu(menu, choosingArtist = false, artworkVisible = !menu.choosing)
                                            }
                                        }
                                    }
                                }
                                // 父卡压暗罩：半透玻璃之上改用黑色罩，alpha 随层级进度至 0.3，
                                // 深浅主题都只压暗不提亮，与玻璃底色不再互相打架。
                                if (stackLevel > 0f) Box(Modifier.matchParentSize()
                                    .background(Color.Black.copy(alpha = .3f * stackLevel)))
                                }
                            }
                        }
                        // 点被盖住的父卡任意处 = 收回子卡（FlClash 同款交互）。
                        if (stackLevel > 0f) Box(Modifier.matchParentSize()
                            .clickable(remember { MutableInteractionSource() }, null) { if (!menu.busy) menu.back() })
                        if (!openedAsChoosing && (menu.choosing || level > 0f)) {
                            // 子卡：从「添加到」行矩形原地长出，右缘与父卡对齐钉住，逐层 ×1.12 放宽。
                            // 行矩形必须用当次布局测得的真实值：未测得时不渲染子卡（测得后按当前层级
                            // 进度接入，通常就在下一帧），绝不用兜底矩形在错误位置（曾落到屏幕中央）开场。
                            val eightPx = with(density) { 8.dp.toPx() }
                            val rowRect = addRowRect
                            val childReady = !rowRect.isEmpty && cardWpx > 0f
                            val childTargetWpx = (cardWpx * 1.12f)
                                .coerceIn(with(density) { minCardWidth.toPx() }, with(density) { maxCardWidth.toPx() })
                            val childRowCount = menu.targets.size +
                                if (menu.targets.isEmpty() && !menu.busy && !menu.loadingTargets) 1 else 0
                            val childTargetH = minOf(44.dp + 17.dp + 44.dp * childRowCount +
                                if (menu.message != null) 30.dp else 0.dp, minOf(336.dp, availableHeight))
                            val childTargetHpx = with(density) { childTargetH.toPx() }
                            val childTargetXpx = cardWpx - childTargetWpx
                            val childTargetYpx = if (avoidQueueRow) rowRect.top - eightPx else {
                                val topMarginPx = with(density) { screenMargin.toPx() }
                                val yPx = with(density) { targetY.toPx() }
                                val usableHpx = with(density) { usableHeight.toPx() }
                                (rowRect.top - eightPx).coerceIn(topMarginPx - yPx,
                                    (usableHpx - childTargetHpx - topMarginPx - yPx).coerceAtLeast(topMarginPx - yPx))
                            }
                            val curXpx = rowRect.left + (childTargetXpx - rowRect.left) * level
                            val curYpx = rowRect.top + (childTargetYpx - rowRect.top) * level
                            val curWpx = rowRect.width + (childTargetWpx - rowRect.width) * level
                            val curHpx = rowRect.height + (childTargetHpx - rowRect.height) * level
                            val childShape = RoundedCornerShape((16f + 8f * level).dp)
                            if (childReady) {
                                // 底板：只有阴影与背景的空盒，按当前窗口（cur 矩形）逐帧绘制，成本可忽略；
                                // 内容不在这一层，窗口怎么变都不牵动歌单行测量。
                                Box(Modifier.songMenuOverlay(
                                        with(density) { curXpx.toDp() }, with(density) { curYpx.toDp() },
                                        with(density) { curWpx.toDp() }, with(density) { curHpx.toDp() })
                                    .shadow(12.dp, childShape, ambientColor = shadowColor, spotColor = shadowColor)
                                    .background(childBackground, childShape)
                                    .clip(childShape))
                                // 内容：按最终尺寸只测一次，右缘与窗口右缘对齐放置（生长轨迹与旧实现
                                // 逐点一致），绘制期用 clipRect 只露出当前窗口——动画期间歌单行零重测、
                                // 零重排，行内的成员核对等异步工作也只在内容首次组合时启动一次，
                                // 不与展开动画抢帧。窗口外的命中由动画期指针锁统一吞掉，落定后恢复。
                                Box(Modifier.songMenuOverlay(
                                        with(density) { (curXpx + curWpx - childTargetWpx).toDp() }, with(density) { curYpx.toDp() },
                                        with(density) { childTargetWpx.toDp() }, with(density) { childTargetHpx.toDp() })
                                    .drawWithContent {
                                        clipRect(childTargetWpx - curWpx, 0f, childTargetWpx, curHpx) {
                                            this@drawWithContent.drawContent()
                                        }
                                    }
                                    .songMenuPointerLock(chromeMoving || levelProgress.isRunning)
                                    .clickable(remember { MutableInteractionSource() }, null) {}) {
                                    Column(Modifier.fillMaxSize()) {
                                        SongMenuChoosingHeader(menu, arrowRotation = 90f * level)
                                        SongMenuDivider()
                                        Column(Modifier.weight(1f)
                                            .songMenuPointerLock(chromeMoving || levelProgress.isRunning)
                                            .verticalScroll(rememberScrollState(), flingBehavior = fling.behavior)
                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                            .graphicsLayer { alpha = ((level - .05f) / .35f).coerceIn(0f, 1f) }) {
                                            SongMenuChoosingRows(menu, onChanged)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
            }
            MenuArtistArtworkOverlay(artistArtwork, bounds, menu.expanded && !menu.closing, menuRotation)
        }
    }
    // 在详情页之后注册，返回键优先收回子菜单，不直接关闭歌单。
    if (menu.expanded && (addOnly || relatedOnly || (LocalEntityActive.current && LocalPlayerMotion.current?.mounted != true))) BackHandler { menu.back() }
}

@Composable
internal fun SongMenuRow(label: String, enabled: Boolean, onClick: () -> Unit) {
    SongMenuRow(label, enabled, trailing = {}, onClick = onClick)
}

@Composable
internal fun SongMenuRow(label: String, enabled: Boolean, trailing: @Composable () -> Unit, onClick: () -> Unit) {
    // FlClash 行规格：高约 44dp（上下 padding 12 + 15sp/20sp 行高），按下瞬间整行铺高亮、无涟漪。
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
    val highlight = if (dark) Color(0x40CCCCCC) else Color(0x66BCBCBC)
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
        .background(if (pressed) highlight else Color.Transparent, RoundedCornerShape(16.dp))
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled || LocalSongMenuWorking.current) 1f else .38f),
            fontSize = 15.sp, lineHeight = 20.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        trailing()
    }
}

internal val LocalSongMenuWorking = staticCompositionLocalOf { false }

/** 子卡标题行：即父条目「添加到」的复刻，箭头随展开进度旋转 90°，点按收回这一层。 */
@Composable
private fun SongMenuChoosingHeader(menu: MainSourcePlaylistSongMenuState, arrowRotation: Float) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
        .clickable(enabled = !menu.busy) { menu.back() }
        .padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (menu.batchTracks.isEmpty()) "添加到歌单" else "添加 ${menu.batchTracks.size} 首到歌单",
            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold,
            fontSize = 15.sp, lineHeight = 20.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Icon(Icons.Default.ChevronRight, contentDescription = "收起",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp).rotate(arrowRotation))
    }
}

/** 分节线：总高 17dp（上下各 8 + 线 1），与 FlClash _dividerHeight 一致。 */
@Composable
private fun SongMenuDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))
}

/** 选择页内容（标题行以下）：错误信息 + 目标歌单行 + 空态重载行；勾选为瞬切、点选保持菜单打开。 */
@Composable
private fun SongMenuChoosingRows(menu: MainSourcePlaylistSongMenuState, onChanged: (MusicPlaylist) -> Unit) {
    menu.message?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }
    menu.targets.forEach { target ->
        PlaylistAddMenuRow(target.title + if (!target.isManagedLibrary && menu.batchTracks.any { it.source != target.source })
            "（可添加 ${menu.batchTracks.count { it.source == target.source }} 首）" else "",
            target, menu, onChanged)
    }
    if (menu.targets.isEmpty() && !menu.busy && !menu.loadingTargets) SongMenuRow("重新加载", true) { menu.choose() }
}

/** 覆盖层放置：按指定矩形测量子项，但向父容器上报 0 尺寸，父卡尺寸只由一级卡决定。 */
private fun Modifier.songMenuOverlay(x: Dp, y: Dp, width: Dp, height: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(Constraints.fixed(width.roundToPx().coerceAtLeast(0), height.roundToPx().coerceAtLeast(0)))
    layout(0, 0) { placeable.place(x.roundToPx(), y.roundToPx()) }
}

/**
 * 菜单内容尺寸变化期间吞掉指针事件；只在 Initial 阶段消费，空白处点击收起和键盘事件不受影响。
 * 未锁定时不额外添加节点，恢复原有按行 enabled 的点击判断。
 */
internal fun Modifier.songMenuPointerLock(locked: Boolean): Modifier =
    if (!locked) this else pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
    }

@Composable
private fun SongMenuTheme(visible: Boolean, colors: (() -> androidx.compose.material3.ColorScheme)?,
    content: @Composable () -> Unit) {
    if (colors == null) { content(); return }
    MaterialTheme(colorScheme = if (visible) colors() else MaterialTheme.colorScheme, content = content)
}
