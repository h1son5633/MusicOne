package com.musicone

import androidx.media3.common.MediaItem

/** 和卡住检测共用日志标签，诊断日志里前后连着看。 */
internal const val STUCK_RECOVERY_TAG = "MusicOneStall"

/**
 * 卡住恢复不自带次数账（融合口径，2026-12-06）：看门狗只做静默卡死的检测触发，
 * 升级恢复的次数与播放器报错续源共用 PlaybackFailureRecovery 的同一本账
 * （上限即 PLAYER_ERROR_RENEW_LIMIT 与音源声明的较大值），避免两条恢复路各记各的、同时抢恢复。
 */

/**
 * 卡住恢复时要丢弃的缓存键：只丢边播边存的在线缓存，本地文件、手动下载的离线歌曲和试听不动。
 * 取播放器当前条目上的缓存键，和实际读写的完全一致。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun stuckRecoveryCacheKey(track: MusicTrack, item: MediaItem?): String? {
    if (track.source == MusicSource.LOCAL || offlinePlaybackKey(track.previewUrl) != null) return null
    if (item == null || item.mediaId != track.id) return null
    return item.localConfiguration?.customCacheKey?.takeUnless { it.startsWith("uncached-trial:") }
}
