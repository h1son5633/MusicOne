package com.musicone.source.netease

import org.json.JSONObject

/** 第一页第一阶段的产物：详情请求已回、补齐请求未发。壳、名单与已内嵌歌曲都在，缺的只剩名单。 */
internal data class NeteaseFirstPagePreview(
    val playlist: NeteasePlaylist,
    val trackIds: List<String>,
    val pageIds: List<String>,
    val embedded: List<NeteaseTrack>,
    val missing: List<String>,
) {
    val next: NeteaseTrackCursor?
        get() = if (pageIds.size < trackIds.size) NeteaseTrackCursor(pageIds.size, trackIds) else null

    /** 预览页歌曲：内嵌完整的原位放真歌，缺的原位放占位；位置与补齐后的正式页完全一致。 */
    fun previewTracks(): List<NeteaseTrack> {
        val byRemoteId = embedded.associateBy(NeteaseTrack::remoteId)
        return pageIds.map { id -> byRemoteId[id] ?: pendingPlaylistTrack(id) }
    }
}

/**
 * 第一页占位歌曲：只有 remoteId 与按 id 生成的占位色，标题/歌手一律留空（不伪造信息），
 * 不可播放；补齐后被同 id 的正式歌曲原位替换。
 */
internal fun pendingPlaylistTrack(remoteId: String): NeteaseTrack {
    val colors = artworkColors(remoteId)
    return NeteaseTrack(
        id = "netease-$remoteId", source = NeteaseOrigin.NETEASE, title = "", artists = "", album = "",
        durationMs = 0, artworkStart = colors.first, artworkEnd = colors.second, artworkMark = "",
        previewUrl = "", artworkUrl = null, playable = false, unavailableReason = "歌曲详情加载中",
        providerData = mapOf(NETEASE_PENDING_TRACK_DATA to "true"),
    )
}

/** [pendingPlaylistTrack] 在包内的标记键；跨到宿主时由 toDetails 转成 SDK 的 SOURCE_PENDING_TRACK_KEY。 */
internal const val NETEASE_PENDING_TRACK_DATA = "netease.pendingTrack"

internal class NeteasePlaylistPaging(
    private val detail: (String, String) -> JSONObject,
    private val songs: (List<String>, String, Boolean) -> List<NeteaseTrack>,
) {
    fun page(fallback: NeteasePlaylist, cookie: String, vip: Boolean, cursor: NeteaseTrackCursor?): NeteaseTrackPage {
        val offset = cursor?.offset ?: 0
        val response = if (cursor?.trackIds == null) {
            detail("https://music.163.com/api/v6/playlist/detail?id=${fallback.remoteId().formEncoded()}&n=$PLAYLIST_TRACK_PAGE_SIZE&s=8", cookie)
                .also { it.requireSuccess("歌单加载失败") }
        } else null
        val shell = response?.parsePlaylistShell()
        val playlist = shell?.first?.copy(isOwned = fallback.isOwned) ?: fallback
        val ids = cursor?.trackIds ?: shell?.second.orEmpty()
        val pageIds = ids.drop(offset).take(PLAYLIST_TRACK_PAGE_SIZE)
        val embedded = response?.parsePlaylistEmbeddedTracks(vip).orEmpty()
        val missing = missingPlaylistTrackIds(pageIds, embedded)
        val tracks = orderedPlaylistTracks(pageIds, embedded + songs(missing, cookie, vip))
        val end = offset + pageIds.size
        return NeteaseTrackPage(playlist.copy(tracks = tracks),
            if (end < ids.size) NeteaseTrackCursor(end, ids) else null)
    }

    /** 第一页第一阶段：只发详情请求，拿到壳、完整名单与已内嵌歌曲，待补名单留给 [fill]。 */
    fun preview(fallback: NeteasePlaylist, cookie: String, vip: Boolean): NeteaseFirstPagePreview {
        val response = detail("https://music.163.com/api/v6/playlist/detail?id=${fallback.remoteId().formEncoded()}&n=$PLAYLIST_TRACK_PAGE_SIZE&s=8", cookie)
            .also { it.requireSuccess("歌单加载失败") }
        val shell = response.parsePlaylistShell()
        val playlist = shell.first.copy(isOwned = fallback.isOwned)
        val ids = shell.second
        val pageIds = ids.take(PLAYLIST_TRACK_PAGE_SIZE)
        val embedded = response.parsePlaylistEmbeddedTracks(vip)
        return NeteaseFirstPagePreview(playlist, ids, pageIds, embedded,
            missingPlaylistTrackIds(pageIds, embedded))
    }

    /** 第一页第二阶段：一次批量请求补齐待补歌曲，产出与 [page] 第一页完全一致的完整页。 */
    fun fill(preview: NeteaseFirstPagePreview, cookie: String, vip: Boolean): NeteaseTrackPage {
        val tracks = orderedPlaylistTracks(preview.pageIds, preview.embedded + songs(preview.missing, cookie, vip))
        return NeteaseTrackPage(preview.playlist.copy(tracks = tracks), preview.next)
    }
}
