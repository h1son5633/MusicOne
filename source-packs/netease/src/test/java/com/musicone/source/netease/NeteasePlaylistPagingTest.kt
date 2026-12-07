package com.musicone.source.netease

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NeteasePlaylistPagingTest {
    @Test fun theFullIdDirectoryDoesNotCauseAllSongDetailsToLoadOnOpen() {
        val total = 1_205
        val requests = mutableListOf<List<String>>()
        var detailRequests = 0
        val loader = NeteasePlaylistPaging({ url, _ ->
            detailRequests++
            assertTrue(url.contains("n=100&"))
            JSONObject().put("code", 200).put("playlist", JSONObject().put("id", 1).put("name", "完整歌单")
                .put("trackCount", total).put("trackIds", JSONArray().apply {
                    (1..total).forEach { put(JSONObject().put("id", it)) }
                }))
        }, { ids, _, _ ->
            requests += ids
            ids.map { NeteaseTrack("netease-$it", NeteaseOrigin.NETEASE, it, "", "", 0, 0, 0, "", "") }
        })
        val shell = NeteasePlaylist("netease-1", NeteaseOrigin.NETEASE, "", "", "", total, 0, 0, "", emptyList(), isOwned = true)
        val first = loader.page(shell, "", false, null)
        assertEquals(100, first.playlist.tracks.size)
        assertEquals(1, requests.size)
        assertTrue(first.playlist.isOwned)
        var current = first
        while (current.next != null) {
            current = mergePlaylistTrackPage(current, loader.page(current.playlist, "", false, current.next))
        }
        assertEquals(1, detailRequests)
        assertEquals(total, current.playlist.tracks.size)
        assertEquals("netease-1205", current.playlist.tracks.last().id)
        assertTrue(requests.all { it.size <= 100 })
    }

    @Test fun previewKeepsEmbeddedInPlaceAndFillMatchesTheDirectFirstPage() {
        val total = 5
        val detailJson = JSONObject().put("code", 200).put("playlist", JSONObject()
            .put("id", 9).put("name", "预览歌单").put("trackCount", total)
            .put("trackIds", JSONArray().apply { (1..total).forEach { put(JSONObject().put("id", it)) } })
            .put("tracks", JSONArray().apply {
                listOf(1, 3).forEach { id -> put(JSONObject().put("id", id).put("name", "歌$id")
                    .put("ar", JSONArray().put(JSONObject().put("name", "歌手")))
                    .put("al", JSONObject().put("name", "专辑")).put("dt", 1000)) }
            }))
        val loader = NeteasePlaylistPaging({ _, _ -> detailJson }, { ids, _, _ ->
            ids.map { NeteaseTrack("netease-$it", NeteaseOrigin.NETEASE, "歌$it", "", "", 0, 0, 0, "", "") }
        })
        val shell = NeteasePlaylist("netease-9", NeteaseOrigin.NETEASE, "", "", "", total, 0, 0, "", emptyList())
        val preview = loader.preview(shell, "", false)
        assertEquals(listOf("2", "4", "5"), preview.missing)
        val previewTracks = preview.previewTracks()
        assertEquals(total, previewTracks.size)
        assertEquals("歌1", previewTracks[0].title)
        assertEquals("netease-2", previewTracks[1].id)
        assertEquals("", previewTracks[1].title)
        assertEquals("true", previewTracks[1].providerData[NETEASE_PENDING_TRACK_DATA])
        assertFalse(previewTracks[1].playable)
        val filled = loader.fill(preview, "", false)
        val direct = loader.page(shell, "", false, null)
        assertEquals(direct.playlist.tracks.map { it.id }, filled.playlist.tracks.map { it.id })
        assertEquals(direct.next, filled.next)
        assertTrue(filled.playlist.tracks.none { it.providerData.containsKey(NETEASE_PENDING_TRACK_DATA) })
    }
}
