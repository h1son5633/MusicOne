package com.musicone

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.musicone.sourceintegration.isPendingTrackDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalPlaylistPagination = staticCompositionLocalOf<PlaylistPageActions?> { null }

internal class PlaylistPageActions(
    val entry: PlaylistPagingEntry,
    private val controller: PlaylistPagingController,
    private val scope: CoroutineScope,
    private val playlist: () -> MusicPlaylist,
    private val sort: () -> PlaylistSort,
    private val playback: MusicPlaybackRuntime,
    private val preparePlayback: () -> Unit,
    private val isOnline: () -> Boolean,
    private val cachedTrackIds: suspend () -> Set<String>,
) {
    private var playJob: Job? = null
    private var completeJob: Job? = null

    /** 播放按钮忙碌态：点播请求在飞时为 true，界面据此转圈并禁用三键（F3）。 */
    var playBusy by mutableStateOf(false)
        private set

    suspend fun first() { if (isOnline()) attempt { controller.first(playlist()) } }

    suspend fun selectionTracks(): List<MusicTrack> {
        val full = controller.complete(playlist())
        return sortedPlaylistTracks(full.tracks, sort())
    }

    fun loadedSelectionTracks(): List<MusicTrack>? = entry.displayed?.let {
        // 占位歌曲没有详情，不许进多选名单（拿去添加/入队会造出空壳条目）。
        sortedPlaylistTracks(it.tracks.filterNot { track -> track.isPendingTrackDetail }, sort())
    }

    fun more() {
        if (entry.loading || !isOnline()) return
        scope.launch { attempt { controller.more(playlist()) } }
    }

    fun remaining() {
        if (completeJob?.isActive == true || !isOnline()) return
        completeJob = scope.launch { attempt { controller.complete(playlist()) } }
    }

    fun play(track: MusicTrack? = null, shuffle: Boolean = false) {
        playJob?.cancel()
        completeJob?.cancel()
        playBusy = true
        playJob = scope.launch {
            try {
                if (!isOnline()) {
                    // 离线路径保持原样：只播已完整缓存的歌曲。
                    val full = playlistForPlayback(entry.displayed ?: playlist(), false, cachedTrackIds) {
                        completePlaylistForSelectedTrack({
                            controller.checkCurrent(playlist(), entry)
                            entry.displayed ?: playlist()
                        }, track) {
                            controller.complete(playlist())
                        }
                    }
                    val sorted = full.copy(tracks = sortedPlaylistTracks(full.tracks, sort()))
                    val selected = track?.let { wanted ->
                        sorted.tracks.firstOrNull { it.id == wanted.id } ?: error("这首歌曲尚未完整缓存")
                    }
                    preparePlayback()
                    if (selected != null) playback.playPlaylistTrack(sorted, selected)
                    else playback.playPlaylist(sorted, shuffle = shuffle)
                    return@launch
                }
                val displayed = entry.displayed ?: playlist()
                // 渐进第一页补齐未落定时，展示中混有占位歌曲：只播已到手的真歌（保持相对顺序），
                // 占位不进队列；全量仍由 completeInBackground 补齐后并入，与「第一页先行」语义一致。
                val ready = displayed.copy(tracks = displayed.tracks.filterNot { it.isPendingTrackDetail })
                val trackInDisplayed = track == null ||
                    (track?.isPendingTrackDetail != true &&
                        ready.tracks.any { it.id == track.id && it.source == track.source })
                if (ready.tracks.isNotEmpty() && trackInDisplayed) {
                    // 第一页先播：已展示的先响，不再串行等全部页面拉完；全量在后台补齐后并入队列。
                    val sorted = ready.copy(tracks = sortedPlaylistTracks(ready.tracks, sort()))
                    val selected = track?.let { wanted -> sorted.tracks.first { it.id == wanted.id && it.source == wanted.source } }
                    preparePlayback()
                    if (selected != null) playback.playPlaylistTrack(sorted, selected)
                    else playback.playPlaylist(sorted, shuffle = shuffle)
                    completeInBackground()
                } else {
                    // 还没有任何已展示歌曲（或点的歌不在已展示页里）：先拉第一页再播，之后同样后台补齐。
                    controller.first(playlist())
                    val firstDisplayed = entry.displayed ?: playlist()
                    if (firstDisplayed.tracks.isEmpty()) error("歌单暂时没有可播放的歌曲")
                    val sorted = firstDisplayed.copy(tracks = sortedPlaylistTracks(firstDisplayed.tracks, sort()))
                    val selected = track?.let { wanted ->
                        sorted.tracks.firstOrNull { it.id == wanted.id && it.source == wanted.source }
                    }
                    preparePlayback()
                    if (selected != null) playback.playPlaylistTrack(sorted, selected)
                    else playback.playPlaylist(sorted, shuffle = shuffle)
                    completeInBackground()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                entry.error = error.asUserMessage()
            } finally {
                playBusy = false
            }
        }
    }

    /** 后台补齐全量并并入播放队列尾部；失败只写 entry.error 提示，不打断已开始的播放。 */
    private fun completeInBackground() {
        if (completeJob?.isActive == true) return
        completeJob = scope.launch {
            try {
                val full = controller.complete(playlist())
                playback.extendPlaylistQueue(sortedPlaylistTracks(full.tracks, sort()))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                entry.error = error.asUserMessage()
            }
        }
    }

    private suspend fun attempt(action: suspend () -> Unit) {
        try { action() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { entry.error = error.asUserMessage() }
    }
}

@Composable
internal fun rememberPlaylistPageActions(
    controller: PlaylistPagingController, entry: PlaylistPagingEntry, playlist: MusicPlaylist,
    sort: PlaylistSort, playback: MusicPlaybackRuntime, preparePlayback: () -> Unit,
): PlaylistPageActions {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val currentPlaylist = rememberUpdatedState(playlist)
    val currentSort = rememberUpdatedState(sort)
    val prepare = rememberUpdatedState(preparePlayback)
    return remember(controller, entry, playback, context) {
        PlaylistPageActions(entry, controller, scope, { currentPlaylist.value }, { currentSort.value }, playback,
            { prepare.value() }, { context.hasMusicNetwork() },
            { withContext(Dispatchers.IO) { OfflineMusicStore(context).availableTrackIds() } })
    }
}

/** 复用歌手页的末尾八项预取规则；搜索和全局排序按页补齐，不创建全量行节点。 */
@Composable
internal fun ObservePlaylistPagination(scroll: LazyListState, enabled: Boolean, complete: Boolean) {
    val actions = LocalPlaylistPagination.current ?: return
    LaunchedEffect(actions, scroll, enabled, complete) {
        if (!enabled) return@LaunchedEffect
        snapshotFlow {
            val layout = scroll.layoutInfo
            val nearEnd = layout.visibleItemsInfo.lastOrNull()?.index?.let {
                it >= layout.totalItemsCount - 9
            } == true
            actions.entry.page?.next?.offset?.takeIf {
                !actions.entry.loading && actions.entry.error == null && (nearEnd || complete)
            }
        }.distinctUntilChanged().collect { offset ->
            if (offset != null) {
                if (complete) actions.remaining() else actions.more()
            }
        }
    }
}

@Composable
internal fun PlaylistPaginationFooter() {
    val actions = LocalPlaylistPagination.current ?: return
    ArtistLoadMore(actions.entry.loading, actions.entry.error, actions.entry.page?.next != null, actions::more)
}
