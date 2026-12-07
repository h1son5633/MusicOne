package com.musicone

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class PlaylistPagingEntry(playlist: MusicPlaylist) {
    var page by mutableStateOf(if (playlist.isManagedLibrary || !shouldCachePlaylistDetail(playlist))
        PlaylistTrackPage(playlist) else null)
        internal set
    var loading by mutableStateOf(false); internal set
    /** 进入时从本地读到的完整列表；后台核对期间继续显示它，核对完才换成最新结果，避免逐页到达时列表反复变化。 */
    var cached by mutableStateOf<MusicPlaylist?>(null)
    val displayed: MusicPlaylist? get() = page?.takeIf { cached == null || it.next == null }?.playlist ?: cached
    var error by mutableStateOf<String?>(null); internal set
    internal val mutex = Mutex()

    fun remove(trackId: String) {
        page = page?.let { it.copy(playlist = it.playlist.copy(
            tracks = it.playlist.tracks.filterNot { track -> track.id == trackId },
            count = (it.playlist.count - 1).coerceAtLeast(0))) }
        cached = cached?.let { it.copy(tracks = it.tracks.filterNot { track -> track.id == trackId },
            count = (it.count - 1).coerceAtLeast(0)) }
    }

    /** 第一页确认缓存仍然有效：沿用缓存的歌曲，只更新歌单资料，不再拉取后续分页。 */
    fun adoptCached() {
        val current = page ?: return
        val saved = cached ?: return
        page = PlaylistTrackPage(current.playlist.copy(tracks = saved.tracks), null)
    }
}

/** 浏览只推进一页；完整操作复用同一游标与互斥锁，不并发重复拉取。 */
internal class PlaylistPagingController(
    /**
     * 可选的渐进第一页拉取（置于首参：既有的尾随 lambda 构造仍绑定到末位的 [fetch]）：
     * 拉取中可经回调推一页半成品先行展示，返回值仍是完整第一页；为 null 时第一页与普通拉取无异。
     */
    private val fetchFirst: (suspend (MusicPlaylist, onPartial: suspend (PlaylistTrackPage) -> Unit) -> PlaylistTrackPage)? = null,
    private val fetch: suspend (MusicPlaylist, PlaylistTrackCursor?) -> PlaylistTrackPage,
) {
    private val entries = mutableMapOf<String, PlaylistPagingEntry>()
    fun entry(playlist: MusicPlaylist): PlaylistPagingEntry {
        val result = entries.getOrPut(playlist.id) { PlaylistPagingEntry(playlist) }
        if (playlist.isManagedLibrary || !shouldCachePlaylistDetail(playlist)) {
            if (result.page?.playlist != playlist) result.page = PlaylistTrackPage(playlist)
        }
        return result
    }
    fun clear() { entries.clear() }
    fun invalidate(id: String) { entries.remove(id) }
    fun release(id: String, expected: PlaylistPagingEntry) {
        if (entries[id] === expected) entries.remove(id)
    }

    suspend fun first(playlist: MusicPlaylist): MusicPlaylist = advance(playlist, first = true)
    suspend fun more(playlist: MusicPlaylist): MusicPlaylist = advance(playlist, first = false)

    suspend fun complete(playlist: MusicPlaylist): MusicPlaylist {
        val target = entry(playlist)
        var result = first(playlist)
        while (target.page?.next != null) {
            currentCoroutineContext().ensureActive()
            checkCurrent(playlist, target)
            result = more(result)
        }
        return result
    }

    fun checkCurrent(playlist: MusicPlaylist, target: PlaylistPagingEntry) {
        if (entries[playlist.id] !== target) throw CancellationException("歌单会话已更新")
    }

    private suspend fun advance(playlist: MusicPlaylist, first: Boolean): MusicPlaylist {
        val target = entry(playlist)
        return target.mutex.withLock {
            checkCurrent(playlist, target)
            val previous = target.page
            // 半成品页只是拉取期间的临时展示：不能当作已加载结果短路返回，也不能作合并底稿
            // （占位与真歌同 id，mergePlaylistTrackPage 的去重会让先到的占位顶掉真歌）。
            val settled = previous?.takeUnless { it.partial }
            if (first && settled != null || !first && settled != null && settled.next == null) {
                return@withLock requireNotNull(settled).playlist
            }
            target.loading = true
            target.error = null
            var partialPage: PlaylistTrackPage? = null
            try {
                val incoming = if (first && fetchFirst != null) fetchFirst(settled?.playlist ?: playlist) { partial ->
                    // 半成品只在第一页拉取期间发布；正式页仍以本次拉取的返回值为准。
                    partialPage = partial
                    target.page = partial
                } else fetch(settled?.playlist ?: playlist, settled?.next)
                currentCoroutineContext().ensureActive()
                checkCurrent(playlist, target)
                val merged = withContext(Dispatchers.Default) { mergePlaylistTrackPage(settled, incoming) }
                currentCoroutineContext().ensureActive()
                checkCurrent(playlist, target)
                target.page = merged
                merged.playlist
            } catch (cancelled: CancellationException) {
                rollbackPartial(target, partialPage, previous)
                throw cancelled
            } catch (error: Throwable) {
                rollbackPartial(target, partialPage, previous)
                target.error = error.asUserMessage()
                throw error
            } finally {
                target.loading = false
            }
        }
    }

    /** 拉取失败或取消时撤下已发布的半成品页，回到拉取前状态：占位行不许留作死行，错误走既有提示/重试路径。 */
    private fun rollbackPartial(target: PlaylistPagingEntry, partialPage: PlaylistTrackPage?, previous: PlaylistTrackPage?) {
        if (partialPage != null && target.page === partialPage) target.page = previous
    }
}
