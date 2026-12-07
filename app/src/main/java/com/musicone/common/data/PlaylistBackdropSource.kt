package com.musicone

/** 歌单详情页背景图来源：歌单自己的封面，或第一页第一首歌的封面。主页与「我的」页各存一份设置。 */
internal enum class PlaylistBackdropSource(val storedValue: String, val label: String, val description: String) {
    PLAYLIST("playlist", "歌单封面", "使用歌单自己的封面作为背景"),
    FIRST_TRACK("first_track", "歌曲封面（第一首）", "使用歌单第一首歌曲的封面作为背景");

    companion object {
        fun fromStored(value: String?): PlaylistBackdropSource =
            entries.firstOrNull { it.storedValue == value } ?: PLAYLIST
    }
}

/** 歌单详情页的打开入口：决定背景来源读哪一份设置（主页一份、「我的」页一份）。 */
internal enum class PlaylistBackdropOrigin { HOME, LIBRARY }

/**
 * 包请求直开等分不清入口的路径按歌单自身属性近似归类：自有/「我喜欢」算资料库，其余算主页。
 * 与 playlistDetailCacheable 的归类口径一致——这类歌单在「我的」页资料库里出现，反之多为主页推荐。
 */
internal fun MusicPlaylist.playlistBackdropOriginHeuristic(): PlaylistBackdropOrigin =
    if (isOwned || isAccountFavorites()) PlaylistBackdropOrigin.LIBRARY else PlaylistBackdropOrigin.HOME
