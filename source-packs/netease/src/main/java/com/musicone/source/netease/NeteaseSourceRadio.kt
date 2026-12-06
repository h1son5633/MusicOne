package com.musicone.source.netease

import com.musicone.source.sdk.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 网易云私人 FM（宿主 SourceRadioQueue 驱动）：next 拉一批歌，空/失败按 Coda 的节奏重试；
 * feedback 把喜欢映射到红心、垃圾桶映射到官方 trash 接口，心动模式不在本批范围。
 */
internal class NeteaseSourceRadio(private val state: () -> NeteasePackageState) : SourceRadio {
    override suspend fun next(previous: SourcePayload?): SourceRadioBatch {
        val owner = state()
        val revision = owner.revision.get()
        val tracks = withContext(Dispatchers.IO) {
            var lastError: Exception? = null
            var result: List<NeteaseTrack> = emptyList()
            for (attempt in 0 until FM_MAX_ATTEMPTS) {
                try {
                    result = owner.api.personalFmTracks(owner.credential(), owner.account?.hasVipAccess == true)
                    if (result.isNotEmpty()) break
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { lastError = error }
                if (attempt < FM_MAX_ATTEMPTS - 1) delay(FM_RETRY_DELAY_MS)
            }
            if (result.isEmpty()) throw SourceOperationException(
                "SOURCE_REQUEST_FAILED", lastError?.message ?: "私人 FM 暂时没有歌曲")
            result
        }
        currentCoroutineContext().ensureActive()
        owner.check(revision)
        return SourceRadioBatch(tracks.map { it.toDetails(owner.account?.userId) })
    }

    override suspend fun feedback(track: SourceTrackDetails, action: String) {
        val owner = state()
        val revision = owner.revision.get()
        withContext(Dispatchers.IO) {
            val cookie = owner.credential()
            val userId = owner.account?.userId.orEmpty()
            val remoteId = track.track.identity.remoteId
            when (action) {
                "like" -> owner.api.setTrackLiked(cookie, userId, remoteId, true)
                "unlike" -> owner.api.setTrackLiked(cookie, userId, remoteId, false)
                // 垃圾桶：官方语义 = 不喜欢并移入 trash；切下一首由宿主队列负责。
                "trash", "dislike" -> owner.api.fmTrash(cookie, remoteId)
                else -> Unit // skip 等其余动作网易云 FM 无需上报
            }
        }
        currentCoroutineContext().ensureActive()
        owner.check(revision)
    }

    private companion object {
        const val FM_MAX_ATTEMPTS = 3
        const val FM_RETRY_DELAY_MS = 1_000L
    }
}
