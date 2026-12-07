package com.musicone

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.musicone.sourceintegration.isPendingTrackDetail

internal class RecommendationNavigation(private val selectedPlaylist: MutableState<MusicPlaylist?>, val motion: PageMotion, val cards: PlaylistCardTransition) {
    val playlist: MusicPlaylist?
        get() = selectedPlaylist.value

    /** 本次打开的入口（主页/「我的」页），决定详情页背景来源读哪份设置；每次成功 open 时覆盖。 */
    var backdropOrigin: PlaylistBackdropOrigin = PlaylistBackdropOrigin.HOME
        private set

    private var afterClosed: (() -> Unit)? = null

    init {
        motion.beforeShownHandoff = ::settlePlaylistCoverHandoff
        motion.onHidden = {
            selectedPlaylist.value = null
            cards.restore()
            afterClosed?.also { callback ->
                afterClosed = null
                callback()
            }
        }
    }

    fun open(playlist: MusicPlaylist, origin: PlaylistBackdropOrigin = PlaylistBackdropOrigin.HOME) {
        if (motion.mounted && selectedPlaylist.value?.id != playlist.id) return
        backdropOrigin = origin
        selectedPlaylist.value = playlist
        motion.coverKey = cards.activeSourceKey ?: playlist.id
        motion.request(true)
    }
    fun update(playlist: MusicPlaylist) {
        if (selectedPlaylist.value?.id == playlist.id) selectedPlaylist.value = playlist
    }
    fun close(onClosed: () -> Unit = {}) {
        afterClosed = onClosed
        motion.request(false)
    }
}

@Composable
internal fun rememberRecommendationNavigation(): RecommendationNavigation {
    val selectedPlaylist = remember { mutableStateOf<MusicPlaylist?>(null) }
    val motion = rememberPageMotion(
        initialOpen = selectedPlaylist.value != null,
        exitAnimation = PlaylistReturnAnimation,
        enterAnimation = PlaylistEnterAnimation,
        dragAnimation = PlaylistGestureSettlementAnimation,
    )
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val context = LocalContext.current
    val sourceContent = remember(context) { com.musicone.sourceintegration.SourceApplicationHost.get(context).contentUi }
    val cards = remember {
        PlaylistCardTransition(scope) {
            // 包内公共卡片先交付歌单请求，再由原宿主 effect 打开，不能提前恢复封面。
            selectedPlaylist.value != null || sourceContent.request != null ||
                sourceContent.pages.active is com.musicone.source.sdk.SourcePageRequest.Collection
        }
    }
    motion.coverKey = cards.activeSourceKey ?: selectedPlaylist.value?.id.orEmpty()
    return remember(selectedPlaylist, motion) { RecommendationNavigation(selectedPlaylist, motion, cards) }
}

@Composable
internal fun RecommendationDestination(
    navigation: RecommendationNavigation,
    state: MusicOneUiState,
    viewModel: MusicPlaybackRuntime,
    bottomInset: Dp,
    loadingPlaylistId: String?,
    loadMessage: String?,
    mainLibrary: MainSourceLibraryUiState,
    accountId: String?,
    onToggleSourceCollection: (MusicPlaylist) -> Unit,
    onReturnFromSourcePlaylist: (MusicPlaylist, Boolean) -> Unit,
    toolbarState: PlaylistToolbarOverlayState,
    floatingToolsState: PlaylistFloatingToolsOverlayState,
    sourcePlaylistBackgroundRevision: Int,
    onChooseSourcePlaylistBackground: (MusicPlaylist) -> Unit,
    onRestoreSourcePlaylistBackground: (MusicPlaylist) -> Unit,
) {
    val context = LocalContext.current
    val favorites = LocalMusicFavorites.current
    val libraryPageState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val catalog: MusicCatalogViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val savedPlaylistIds by viewModel.playlistLibrary.ids.collectAsStateWithLifecycle()
    ObserveLibraryPlaylist(navigation)
    navigation.playlist?.let { original ->
        val paging = catalog.playlists.entry(original)
        val playlist = paging.displayed ?: original
        // 背景在一次访问内只认一个权威来源，进页第一帧起就不许来回换；来源本身可配：
        // 「歌单背景来源」设置按入口分两份（主页/「我的」页），可选歌单封面或第一首歌封面。
        // 页面对象会被入口对象、缓存对象、详情对象轮流替换，而收藏歌单在资料库链里被改写成
        // 「第一首歌的封面」（withFavoriteChanges），详情壳带来的又是歌单自己的 coverImgUrl——
        // 背景若跟着当前对象走，就会在歌曲封面与歌单封面之间来回换键闪烁。
        // 冻结规则：候选封面若是借来的（收藏歌单且与第一首歌封面同 URL）不作数，先用歌单
        // 自己的渐变占位（artworkStart/End 按歌单 id 生成、各个对象一致）等详情封面到达；
        // 选定规则的第一个合格封面一经冻结，之后的对象替换（同图异 URL、资料库对象回潮）不再换键。
        // 渐进第一页的半成品在飞时不冻结（补齐/回滚都会换对象）：展示先跟随候选占位，落定后
        // 按规则一次冻死，一次访问内背景最多在第一页落定时换这一次。
        // 落定前同样不冻结：入口壳对象经 SourceCollection.toMusicPlaylist() 映射时 tracks 恒为空，
        // 而第一页要等 firstWithCache 的 LaunchedEffect 才到达——第一帧就冻，FIRST_TRACK 永远
        // 拿不到第一首歌封面、静默回退歌单封面（私人雷达等推荐/资料库/搜索壳对象全部中招）。
        // 故冻结必须等「已有落定数据可判」：正式页已到（page 非空且非 partial），或缓存已就位
        // 且第一页尚未发布（page 为空时 displayed 即缓存本身，与行渲染同源）。模板/本地歌单的
        // 入口对象自带 tracks 且 entry 初始页即该对象（partial=false），第一帧即满足、行为不变。
        val backdropSource = when (navigation.backdropOrigin) {
            PlaylistBackdropOrigin.HOME -> ExperiencePreferences.options.homePlaylistBackdropSource
            PlaylistBackdropOrigin.LIBRARY -> ExperiencePreferences.options.libraryPlaylistBackdropSource
        }
        var frozenBackdropUrl by remember(playlist.id, backdropSource) { mutableStateOf<String?>(null) }
        val ownArtworkUrl = playlist.artworkUrl?.takeIf { url ->
            url.isNotBlank() && (!playlist.isAccountFavorites() ||
                url != playlist.tracks.firstOrNull()?.artworkUrl)
        }
        // 第一页第一首「真歌」的封面：渐进半成品的占位歌不算，无封面的歌跳过；
        // 取的是歌曲自身的 artworkUrl，不经过资料库链对歌单对象 artworkUrl 的改写。
        val firstTrackArtworkUrl = playlist.tracks.firstOrNull { track ->
            !track.isPendingTrackDetail && !track.artworkUrl.isNullOrBlank()
        }?.artworkUrl
        val backdropCandidate = when (backdropSource) {
            PlaylistBackdropSource.PLAYLIST -> ownArtworkUrl ?: firstTrackArtworkUrl
            PlaylistBackdropSource.FIRST_TRACK -> firstTrackArtworkUrl ?: ownArtworkUrl
        }
        val backdropDataSettled = paging.page?.partial == false || (paging.page == null && paging.cached != null)
        if (frozenBackdropUrl == null && backdropDataSettled) frozenBackdropUrl = backdropCandidate
        // 落定前的垫图按模式区分：PLAYLIST 垫的与落定图同为歌单封面，不存在换图；
        // FIRST_TRACK 若拿歌单封面垫，落定时须硬切成另一张第一首歌封面、等于闪一下，
        // 故落定前传 null 走渐变占位（placeholderStart/End），落定后正图随图片加载淡入，
        // 是「渐变→正图」的过渡，不是「错图→正图」的硬切。
        val backdropUrl = frozenBackdropUrl ?: backdropCandidate.takeIf {
            backdropDataSettled || backdropSource != PlaylistBackdropSource.FIRST_TRACK
        }
        val visuals = com.musicone.sourceintegration.SourcePackageController.get(context).running(playlist.source.id)?.entry?.visuals
        val visualRoute = com.musicone.source.sdk.SourceRoute("playlist", mapOf("id" to playlist.id, "owned" to playlist.isOwned.toString()))
        val visualFlow = remember(visuals, visualRoute) { visuals?.observe(visualRoute) }
        val visualState = visualFlow?.collectAsStateWithLifecycle()?.value
        val playlistVisual = if (visuals == null) null else rememberSourceBackdropVisual(
            customBackgroundUri = visualState?.backgroundUri ?: backdropUrl.takeIf { !playlist.isOwned },
            customBackgroundRevision = sourcePlaylistBackgroundRevision + (visualState?.revision ?: 0).toInt(),
            foregroundArgb = visualState?.foregroundArgb,
            placeholderStartArgb = playlist.artworkStart,
            placeholderEndArgb = playlist.artworkEnd,
        )
        val sort = rememberPlaylistSortSelection(playlist, accountId, mainLibrary.createdPlaylists)
        val pageActions = rememberPlaylistPageActions(catalog.playlists, paging, playlist, sort.value, viewModel) {
            navigation.cards.preparePlayback(navigation.motion.coverKey)
        }
        val detailCache = rememberPlaylistDetailCache(
            playlistDetailCacheable(original, mainLibrary.createdPlaylists, mainLibrary.collectedPlaylists))
        androidx.compose.runtime.LaunchedEffect(pageActions) { pageActions.firstWithCache(detailCache, original, accountId) }
        PlaylistDetailCacheSaveEffect(paging, detailCache, accountId)
        androidx.compose.runtime.LaunchedEffect(paging.page) { paging.page?.playlist?.let(navigation::update) }
        androidx.compose.runtime.DisposableEffect(paging) {
            onDispose { catalog.playlists.release(playlist.id, paging) }
        }
        val sorted = remember(playlist, sort.value) {
            playlist.copy(tracks = sortedPlaylistTracks(playlist.tracks, sort.value))
        }
        val contentActivation = rememberPlaylistContentActivation(playlist.id, navigation.motion)
        val dataEntrance = androidx.compose.runtime.key(playlist.id) {
            rememberEntityDataEntrance(paging.page != null || playlist.tracks.isNotEmpty())
        }
        val sourceFavorites = com.musicone.sourceintegration.SourcePackageController.get(context)
            .running(playlist.source.id)?.entry?.favorites
        val supportsCollections = sourceFavorites?.supportsCollections == true
        val refreshAfterAnyReturn = (com.musicone.sourceintegration.SourcePackageController.get(context)
            .running(playlist.source.id)?.entry?.collections as? com.musicone.source.sdk.SourceCollectionReturnBehavior)
            ?.refreshLibraryAfterAnyReturn == true
        val showCollection = supportsCollections && playlist.canCollectWith(sourceFavorites, accountId) && !playlist.isManagedLibrary && !playlist.isSourceAlbum &&
            !playlist.isOwned && mainLibrary.createdPlaylists.none { it.source == playlist.source && it.id == playlist.id }
        val deferFavoriteRemovals = playlist.isAccountFavorites()
        androidx.compose.runtime.DisposableEffect(playlist.id, deferFavoriteRemovals) {
            onDispose { if (deferFavoriteRemovals) favorites.flushDeferredRemovals {} }
        }
        val closePlaylist = {
            navigation.close {
                if (shouldSyncSourceLibraryAfterPlaylistReturn(playlist, refreshAfterAnyReturn)) {
                    if (deferFavoriteRemovals || refreshAfterAnyReturn) {
                        val contentChanged = favorites.currentState().deferredRemovalIds.isNotEmpty()
                        favorites.flushDeferredRemovals { onReturnFromSourcePlaylist(playlist, contentChanged) }
                    } else {
                        onReturnFromSourcePlaylist(playlist, false)
                    }
                }
            }
        }
        MainSourcePlaylistSongMenuHost(
            playlist = playlist,
            createdPlaylists = mainLibrary.createdPlaylists,
            bottomInset = bottomInset,
            onRemoved = { removed -> navigation.playlist?.let { current ->
                paging.remove(removed.id)
                navigation.update(current.copy(tracks = current.tracks.filterNot { it.id == removed.id },
                    count = (current.count - 1).coerceAtLeast(0)))
            } },
            onChanged = { changed -> onReturnFromSourcePlaylist(changed, true) },
            onFavorite = if (deferFavoriteRemovals) favorites.toggleDeferredRemoval else favorites.toggle,
        ) {
        PlaylistMotionHost(navigation.motion, playlist, playlistVisual) {
            SourceBackdropForeground(playlistVisual) {
            val entranceProgress = remember(contentActivation) { { contentActivation.entrance.value } }
            androidx.compose.runtime.CompositionLocalProvider(
                LocalPlaylistContentEntrance provides entranceProgress,
                LocalPlaylistLoadedContent provides true,
                LocalPlaylistPagination provides pageActions,
            ) {
                libraryPageState.SaveableStateProvider(playlist.id) {
                RecommendationScreen(
                    playlist = sorted,
                    state = state,
                    bottomInset = bottomInset,
                    // 已经在显示缓存时后台核对不算加载中。
                    loading = (paging.loading && paging.cached == null) || loadingPlaylistId == playlist.id,
                    loadMessage = paging.error ?: loadMessage,
                    onBack = closePlaylist,
                    saved = if (supportsCollections) mainLibrary.collectedPlaylists.any { sameSourceCollection(it, playlist, sourceFavorites, accountId) } else playlist.id in savedPlaylistIds,
                    updatingCollection = playlist.id in mainLibrary.updatingCollections,
                    collectionMessage = mainLibrary.collectionMessage,
                    showCollection = showCollection,
                    sort = sort.value,
                    onSort = sort.select,
                    onToggleSaved = { if (supportsCollections) onToggleSourceCollection(playlist) else viewModel.playlistLibrary.toggle(playlist) },
                    onPlay = { pageActions.play(shuffle = false) },
                    onShuffle = { pageActions.play(shuffle = true) },
                    onTrackClick = { pageActions.play(track = it) },
                    onFavorite = if (deferFavoriteRemovals) favorites.toggleDeferredRemoval else favorites.toggle,
                    toolbarState = toolbarState,
                    floatingToolsState = floatingToolsState,
                    contentMounted = contentActivation.mounted,
                    dataEntrance = { dataEntrance.value },
                    usePageBackground = playlistVisual != null,
                    hasCustomBackground = visualState?.customBackground == true,
                    onChooseCustomBackground = if (visuals?.supportsCustomBackground == true && playlist.isOwned) {
                        { onChooseSourcePlaylistBackground(playlist) }
                    } else null,
                    onRestoreInheritedBackground = if (visuals?.supportsCustomBackground == true && playlist.isOwned) {
                        { onRestoreSourcePlaylistBackground(playlist) }
                    } else null,
                )
                }
            }
            if (playlistVisual == null) {
                // 占位的颜色和字只用歌单自己的，并与卡片、歌单页封面一样居中绘制：
                // 借第一首歌的会随排序和加载变化，偏离中心则起飞和落地各跳一下。
                FlyingPlaylistArtwork(
                    motion = navigation.motion,
                    imageUrl = sorted.artworkUrl,
                    start = sorted.artworkStart,
                    end = sorted.artworkEnd,
                    mark = sorted.artworkMark,
                    centeredMark = true,
                )
            }
            }
        }
        }
    }
}

internal fun shouldSyncSourceLibraryAfterPlaylistReturn(playlist: MusicPlaylist,
    refreshAfterAnyReturn: Boolean = false): Boolean =
    playlist.source != MusicSource.LOCAL && (refreshAfterAnyReturn || !playlist.isSourceAlbum)
