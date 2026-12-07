package com.musicone

import androidx.compose.runtime.Composable

/** 歌单背景来源两行：主页与「我的」页分开设，各自二选一（歌单封面/第一首歌曲封面）。 */
@Composable
internal fun PlaylistBackdropSettings() {
    val options = ExperiencePreferences.options
    SettingsMenuRow("主页歌单背景", options.homePlaylistBackdropSource.label,
        PlaylistBackdropSource.entries.map { source ->
            PlaybackSettingsMenuOption(source.label, source == options.homePlaylistBackdropSource,
                description = source.description) {
                ExperiencePreferences.update(ExperiencePreferences.options.copy(homePlaylistBackdropSource = source))
            }
        })
    SettingsMenuRow("“我的”页歌单背景", options.libraryPlaylistBackdropSource.label,
        PlaylistBackdropSource.entries.map { source ->
            PlaybackSettingsMenuOption(source.label, source == options.libraryPlaylistBackdropSource,
                description = source.description) {
                ExperiencePreferences.update(ExperiencePreferences.options.copy(libraryPlaylistBackdropSource = source))
            }
        })
}
