package com.musicone

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import java.nio.ByteBuffer
import java.security.MessageDigest

internal data class CachedAudioIntegrity(
    val md5Hex: String,
    val frameCount: Int,
    val durationMs: Long,
)

/**
 * 缓存完整性校验（任务式下载的 VERIFYING 步）：整流 MD5 + MediaExtractor 全帧扫描 + 时长比对。
 * 任一不过（字节数对不上、解不出帧、时长超出 mediaDurationMatches 容差）都返回 null，
 * 调用方据此删掉这首的缓存并把任务标失败，绝不把半截/损坏文件当已缓存。
 * MediaDataSource 的读法与 CachedAudioInspector.cachedAudioDuration 同一套（只读 SimpleCache 跨度，
 * 已缓存部分天然支持断点续传后的完整性复查）。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun verifyCachedAudioIntegrity(cache: Cache, key: String, url: String, expectedDurationMs: Long): CachedAudioIntegrity? = runCatching {
    val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
    if (length <= 0 || !cache.isCached(key, 0, length)) return null

    // 1) 整流 MD5：顺序读完整个缓存流，字节数必须与元数据长度一致。
    val digest = MessageDigest.getInstance("MD5")
    val reader = CacheDataSource.Factory().setCache(cache).createDataSource()
    var total = 0L
    try {
        reader.open(DataSpec.Builder().setUri(url).setKey(key).setPosition(0).setLength(length).build())
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = reader.read(buffer, 0, buffer.size)
            if (read < 0) break
            if (read > 0) {
                digest.update(buffer, 0, read)
                total += read
            }
        }
    } finally {
        reader.close()
    }
    if (total != length) return null
    val md5Hex = digest.digest().joinToString("") { "%02x".format(it) }

    // 2) 全帧扫描：逐帧 readSampleData 走到流尾，数帧数并取时长。
    val source = object : MediaDataSource() {
        override fun getSize(): Long = length
        override fun close() = Unit
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= length) return -1
            if (size == 0) return 0
            val count = minOf(size.toLong(), length - position).toInt()
            val chunkReader = CacheDataSource.Factory().setCache(cache).createDataSource()
            return try {
                chunkReader.open(DataSpec.Builder().setUri(url).setKey(key).setPosition(position).setLength(count.toLong()).build())
                chunkReader.read(buffer, offset, count)
            } finally {
                chunkReader.close()
            }
        }
    }
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(source)
        val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio") == true
        } ?: return null
        extractor.selectTrack(trackIndex)
        val format = extractor.getTrackFormat(trackIndex)
        val formatDurationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
            format.getLong(MediaFormat.KEY_DURATION) / 1000
        } else 0L
        val sampleBuffer = ByteBuffer.allocate(2 * 1024 * 1024)
        var frames = 0
        var lastSampleTimeUs = 0L
        while (true) {
            val sampleSize = extractor.readSampleData(sampleBuffer, 0)
            if (sampleSize < 0) break
            frames++
            if (extractor.sampleTime > lastSampleTimeUs) lastSampleTimeUs = extractor.sampleTime
            extractor.advance()
        }
        if (frames <= 0) return null
        val durationMs = if (formatDurationMs > 0) formatDurationMs else lastSampleTimeUs / 1000
        if (expectedDurationMs > 0 && !mediaDurationMatches(durationMs, expectedDurationMs)) return null
        CachedAudioIntegrity(md5Hex, frames, durationMs)
    } finally {
        extractor.release()
        source.close()
    }
}.getOrNull()
