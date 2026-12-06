package com.musicone

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** 下载任务状态：DONE/FAILED 是终态，其余状态在进程重启后都会被重置为 QUEUED 续传。 */
internal enum class DownloadTaskState { QUEUED, DOWNLOADING, VERIFYING, DONE, FAILED }

internal data class DownloadTaskRecord(
    /** = track.cacheIdentity()，同一首歌只保留一条任务。 */
    val id: String,
    val playlistKey: String,
    val track: MusicTrack,
    /** 入队时的账号签名（directory.signature() 扁平化）；账号变化后旧任务直接丢弃，不串号续传。 */
    val ownersSignature: String,
    var state: DownloadTaskState = DownloadTaskState.QUEUED,
    var md5: String? = null,
    var error: String? = null,
)

/**
 * 任务式下载的持久队列（filesDir/download_tasks.json）：
 * 任务入队即落盘，进程被杀/重启后由 MusicCacheManager 在 init/configure 时恢复续传，
 * 不再像旧的进程内 batch 一样随进程死亡而整批丢失。
 */
internal class DownloadTaskStore(private val context: android.content.Context) {
    private val file: File get() = File(context.filesDir, "download_tasks.json")

    @Synchronized fun load(): MutableList<DownloadTaskRecord> {
        if (!file.isFile) return mutableListOf()
        return runCatching {
            val array = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optJSONObject(index) ?: continue
                    val track = value.optJSONObject("track")?.toStoredTrack() ?: continue
                    add(DownloadTaskRecord(
                        id = value.optString("id"),
                        playlistKey = value.optString("playlistKey"),
                        track = track,
                        ownersSignature = value.optString("ownersSignature"),
                        state = runCatching { DownloadTaskState.valueOf(value.optString("state")) }
                            .getOrDefault(DownloadTaskState.QUEUED),
                        md5 = value.optString("md5").takeIf(String::isNotBlank),
                        error = value.optString("error").takeIf(String::isNotBlank),
                    ))
                }
            }.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    @Synchronized fun save(records: List<DownloadTaskRecord>) {
        runCatching {
            file.parentFile?.mkdirs()
            val array = JSONArray()
            records.forEach { record ->
                array.put(JSONObject()
                    .put("id", record.id)
                    .put("playlistKey", record.playlistKey)
                    .put("track", record.track.toStoredTrackJson())
                    .put("ownersSignature", record.ownersSignature)
                    .put("state", record.state.name)
                    .put("md5", record.md5)
                    .put("error", record.error))
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(array.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(array.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
