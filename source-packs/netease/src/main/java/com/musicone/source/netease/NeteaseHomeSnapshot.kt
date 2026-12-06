package com.musicone.source.netease

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 首页与曲库的磁盘快照：冷启动/进程重启后先把上次的推荐歌单、推荐歌曲、曲库列表
 * 从磁盘种子进内存显示，网络刷新回来后替换并回写快照（学宿主 RecommendedTracksSnapshotStore 的成法）。
 * 快照按账号 userId 隔离，账号不一致直接当不存在，绝不串号显示别人的推荐。
 * 只保存展示与播放所需的字段；accessBadge/playable 等权限态随快照保留，刷新后以网络结果为准。
 */
internal data class NeteaseHomeSnapshot(
    val accountUserId: String,
    val savedAtMs: Long,
    val homePlaylists: List<NeteasePlaylist>,
    val homeTracks: List<NeteaseTrack>,
    val library: List<NeteasePlaylist>,
)

internal class NeteaseHomeSnapshotStore(private val file: File) {
    fun read(accountUserId: String): NeteaseHomeSnapshot? {
        if (accountUserId.isBlank() || !file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optString("accountUserId") != accountUserId) return null
            NeteaseHomeSnapshot(
                accountUserId = accountUserId,
                savedAtMs = root.optLong("savedAtMs"),
                homePlaylists = root.optJSONArray("homePlaylists").toPlaylists(),
                homeTracks = root.optJSONArray("homeTracks").toTracks(),
                library = root.optJSONArray("library").toPlaylists(),
            )
        }.getOrNull()
    }

    fun write(snapshot: NeteaseHomeSnapshot) {
        runCatching {
            file.parentFile?.mkdirs()
            val root = JSONObject()
                .put("accountUserId", snapshot.accountUserId)
                .put("savedAtMs", snapshot.savedAtMs)
                .put("homePlaylists", JSONArray().apply { snapshot.homePlaylists.forEach { put(it.toSnapshotJson()) } })
                .put("homeTracks", JSONArray().apply { snapshot.homeTracks.forEach { put(it.toSnapshotJson()) } })
                .put("library", JSONArray().apply { snapshot.library.forEach { put(it.toSnapshotJson()) } })
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

private fun NeteasePlaylist.toSnapshotJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("title", title)
    .put("subtitle", subtitle)
    .put("description", description)
    .put("count", count)
    .put("artworkStart", artworkStart)
    .put("artworkEnd", artworkEnd)
    .put("artworkMark", artworkMark)
    .put("artworkUrl", artworkUrl)
    .put("isOwned", isOwned)
    .put("isPlatformFavorites", isPlatformFavorites)

private fun NeteaseTrack.toSnapshotJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("title", title)
    .put("artists", artists)
    .put("album", album)
    .put("durationMs", durationMs)
    .put("artworkStart", artworkStart)
    .put("artworkEnd", artworkEnd)
    .put("artworkMark", artworkMark)
    .put("artworkUrl", artworkUrl)
    .put("accessBadge", accessBadge?.name)
    .put("trialAvailable", trialAvailable)
    .put("playable", playable)
    .put("unavailableReason", unavailableReason)

private fun JSONArray?.toPlaylists(): List<NeteasePlaylist> {
    if (this == null) return emptyList()
    return buildList {
        for (index in 0 until length()) {
            val value = optJSONObject(index) ?: continue
            val title = value.optString("title")
            add(NeteasePlaylist(
                id = value.optString("id"),
                source = NeteaseOrigin.NETEASE,
                title = title,
                subtitle = value.optString("subtitle"),
                description = value.optString("description"),
                count = value.optInt("count"),
                artworkStart = value.optLong("artworkStart"),
                artworkEnd = value.optLong("artworkEnd"),
                artworkMark = value.optString("artworkMark").ifBlank { title.take(1) },
                tracks = emptyList(),
                artworkUrl = value.optString("artworkUrl").takeIf(String::isNotBlank),
                isOwned = value.optBoolean("isOwned"),
                isPlatformFavorites = value.optBoolean("isPlatformFavorites"),
            ))
        }
    }
}

private fun JSONArray?.toTracks(): List<NeteaseTrack> {
    if (this == null) return emptyList()
    return buildList {
        for (index in 0 until length()) {
            val value = optJSONObject(index) ?: continue
            val title = value.optString("title")
            add(NeteaseTrack(
                id = value.optString("id"),
                source = NeteaseOrigin.NETEASE,
                title = title,
                artists = value.optString("artists"),
                album = value.optString("album"),
                durationMs = value.optLong("durationMs"),
                artworkStart = value.optLong("artworkStart"),
                artworkEnd = value.optLong("artworkEnd"),
                artworkMark = value.optString("artworkMark").ifBlank { title.take(1) },
                previewUrl = "",
                artworkUrl = value.optString("artworkUrl").takeIf(String::isNotBlank),
                accessBadge = value.optString("accessBadge").takeIf(String::isNotBlank)
                    ?.let { name -> NeteaseAccessBadge.entries.firstOrNull { it.name == name } },
                trialAvailable = value.optBoolean("trialAvailable"),
                playable = value.optBoolean("playable", true),
                unavailableReason = value.optString("unavailableReason").takeIf(String::isNotBlank),
            ))
        }
    }
}
