package com.musicone.source.netease

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal data class NeteaseCaptchaResult(
    val message: String,
    val cookie: String,
)

internal data class NeteaseLoginResult(
    val cookie: String,
    val account: NeteaseAccount,
)

internal data class NeteaseQrCode(
    val key: String,
    val url: String,
    val cookie: String,
)

internal data class NeteaseQrCheckResult(
    val status: NeteaseQrLoginStatus,
    val message: String,
    val cookie: String,
    val account: NeteaseAccount? = null,
)

internal class NeteaseApiException(
    message: String,
    val apiCode: Int? = null,
) : Exception(message)

internal class NeteaseApiClient(
    private val deviceId: () -> String = { fallbackDeviceId },
) {
    private val lyricRequests = NeteaseLyricRequests()
    private val sms = NeteaseSmsLoginClient()
    fun sendCaptcha(phone: String, countryCode: String, deviceId: String, cookie: String = ""): NeteaseCaptchaResult {
        val (number, country) = normalizePhone(phone, countryCode)
        return sms.sendCaptcha(number, country, cookie)
    }

    fun loginByCaptcha(phone: String, countryCode: String, captcha: String, deviceId: String, cookie: String): NeteaseLoginResult {
        val (number, country) = normalizePhone(phone, countryCode)
        val code = captcha.trim()
        if (code.length !in 4..10 || code.any { !it.isDigit() }) throw NeteaseApiException("请输入正确的验证码")
        val credential = sms.login(number, country, code, cookie)
        return NeteaseLoginResult(credential, account(credential))
    }

    fun account(cookie: String): NeteaseAccount {
        if (cookie.isBlank()) throw NeteaseApiException("尚未登录", 301)
        val response = getJson(ACCOUNT_API, cookie)
        response.requireSuccess("登录状态检查失败")
        val summary = response.toMusicAccount()
        return runCatchingCancellable {
            val details = getJson("$USER_DETAIL_API/${summary.userId}", cookie).also {
                it.requireSuccess("用户资料加载失败")
            }.toMusicAccount()
            details.copy(hasVipAccess = summary.hasVipAccess || details.hasVipAccess,
                confirmedMusicMembership = true.takeIf {
                    summary.confirmedMusicMembership == true || details.confirmedMusicMembership == true
                })
        }.getOrDefault(summary)
    }

    fun createQrCode(cookie: String = ""): NeteaseQrCode {
        val response = postForm(
            url = QR_KEY_API,
            values = mapOf("type" to "3"),
            cookie = cookie,
            headers = mapOf("User-Agent" to QR_LOGIN_USER_AGENT),
        )
        response.body.requireSuccess("二维码生成失败")
        val key = response.body.optString("unikey")
            .ifBlank { response.body.optJSONObject("data")?.optString("unikey").orEmpty() }
        if (key.isBlank()) throw NeteaseApiException("网易云没有返回二维码凭据")
        return NeteaseQrCode(
            key = key,
            url = "https://music.163.com/login?codekey=${key.formEncoded()}",
            cookie = mergeCookies(cookie, response.cookie),
        )
    }

    fun checkQrCode(key: String, cookie: String): NeteaseQrCheckResult {
        if (key.isBlank()) throw NeteaseApiException("二维码凭据无效")
        val response = postForm(
            url = QR_CHECK_API,
            values = mapOf("key" to key, "type" to "3"),
            cookie = cookie,
            headers = mapOf("User-Agent" to QR_LOGIN_USER_AGENT),
        )
        val code = response.body.optInt("code", -1)
        val mergedCookie = mergeCookies(cookie, response.cookie, response.body.optString("cookie"))
        response.body.throwIfNeteaseSecurityVerificationRequired(mergedCookie)
        val status = qrLoginStatus(code) ?: throw NeteaseApiException(
            response.body.apiMessage().ifBlank { "二维码登录失败（$code）" },
            code.takeIf { it > 0 },
        )
        val message = when (status) {
            NeteaseQrLoginStatus.WAITING_SCAN -> "请使用网易云音乐扫码"
            NeteaseQrLoginStatus.WAITING_CONFIRM -> "已扫码，请在手机上确认"
            NeteaseQrLoginStatus.EXPIRED -> "二维码已过期，请刷新"
            else -> response.body.apiMessage()
        }
        if (code != 803) return NeteaseQrCheckResult(status, message, mergedCookie)
        if (mergedCookie.isBlank()) throw NeteaseApiException("网易云没有返回登录凭据")
        return NeteaseQrCheckResult(status, "登录成功", mergedCookie, account(mergedCookie))
    }

    fun search(query: String, cookie: String, hasVipAccess: Boolean = false): List<NeteaseTrack> {
        val normalized = query.trim()
        if (normalized.isBlank()) return emptyList()
        // 旧的 linux/forward 转发接口已被网易云停用（恒 502），改走与播放、歌词相同的 eapi 通道。
        val payload = JSONObject().put("s", normalized).put("type", 1).put("offset", 0).put("limit", 30)
        val response = postEapi(SEARCH_EAPI, payload, cookie, "搜索失败")
        val tracks = response.parseSearchTracks(hasVipAccess)
        // 搜索缺少歌曲权限时批量补详情，未知状态保留可重试，不能按 VIP 标签猜测版权。
        val missing = response.optJSONObject("result")?.optJSONArray("songs")?.let { songs ->
            (0 until songs.length()).mapNotNull { index ->
                songs.optJSONObject(index)?.takeIf { it.optJSONObject("privilege") == null }
                    ?.optLong("id")?.takeIf { it > 0L }?.toString()
            }
        }.orEmpty()
        if (missing.isEmpty()) return tracks
        val details = try { songDetails(missing, cookie, hasVipAccess).associateBy { it.id } }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { return tracks }
        return tracks.map { details[it.id] ?: it }
    }

    fun recommendedPlaylists(cookie: String, limit: Int = 8, page: Int = 0): List<NeteasePlaylist> {
        // 每日推荐歌单与 personalized 并行拉取后合并：每日优先、同 id 去重，再走同一套窗口轮换。
        // 每日接口失败只降级为纯 personalized，不拖垮整页推荐（本函数在 IO 上下文被调用，runBlocking 安全）。
        val (daily, personalized) = runBlocking {
            coroutineScope {
                val dailyDeferred = async(Dispatchers.IO) {
                    runCatchingCancellable { dailyRecommendPlaylists(cookie) }.getOrDefault(emptyList())
                }
                val personalizedDeferred = async(Dispatchers.IO) {
                    val response = getJson("$RECOMMENDED_API?limit=30", cookie)
                    response.requireSuccess("推荐歌单加载失败")
                    response.parseRecommendedPlaylists()
                }
                dailyDeferred.await() to personalizedDeferred.await()
            }
        }
        val merged = (daily + personalized).distinctBy { it.id }
        return recommendationWindow(merged, limit.coerceIn(1, 30), page)
    }

    /** 每日推荐歌单（recommend/resource 的 recommend 数组，与 personalized 的 result 同形）。 */
    fun dailyRecommendPlaylists(cookie: String): List<NeteasePlaylist> {
        if (cookie.isBlank()) return emptyList()
        val response = getJson(DAILY_PLAYLISTS_API, cookie)
        response.requireSuccess("每日推荐歌单加载失败")
        return response.parseDailyRecommendPlaylists()
    }

    fun recommendedTracks(cookie: String, page: Int = 0, limit: Int = 12, hasVipAccess: Boolean = false): List<NeteaseTrack> {
        if (cookie.isNotBlank()) {
            val daily = runCatchingCancellable {
                getJson(DAILY_TRACKS_API, cookie).also { it.requireSuccess("每日推荐歌曲加载失败") }
                    .parseDailyRecommendedTracks(hasVipAccess)
            }.getOrDefault(emptyList())
            if (daily.isNotEmpty()) return recommendationWindow(daily, limit, page)
        }
        val response = getJson("$PUBLIC_TRACKS_API?limit=30", cookie)
        response.requireSuccess("推荐歌曲加载失败")
        return recommendationWindow(response.parsePublicRecommendedTracks(hasVipAccess), limit, page)
    }

    /** 私人 FM 拉歌：radio/get 的 data 数组就是完整的歌曲详情数组，包一层走既有 parseSongDetails。 */
    fun personalFmTracks(cookie: String, hasVipAccess: Boolean = false): List<NeteaseTrack> {
        if (cookie.isBlank()) throw NeteaseApiException("请先登录网易云音乐", 301)
        val response = getJson(FM_API, cookie)
        response.requireSuccess("私人 FM 加载失败")
        val data = response.optJSONArray("data") ?: return emptyList()
        val privileges = JSONArray()
        for (index in 0 until data.length()) data.optJSONObject(index)?.optJSONObject("privilege")?.let { privileges.put(it) }
        val wrapped = JSONObject().put("songs", data).put("privileges", privileges)
        return wrapped.parseSongDetails(hasVipAccess)
    }

    /** 私人 FM 垃圾桶：把歌移入 trash，官方语义同时表达「不喜欢」。 */
    fun fmTrash(cookie: String, trackId: String) {
        if (cookie.isBlank()) throw NeteaseApiException("请先登录网易云音乐", 301)
        requireNumericId(trackId, "歌曲")
        val response = getJson("$FM_TRASH_API?songId=${trackId.formEncoded()}", cookie)
        response.requireSuccess("移入垃圾桶失败")
    }

    fun likedTrackIds(cookie: String, userId: String): Set<String> {
        if (cookie.isBlank()) throw NeteaseApiException("请先登录网易云音乐", 301)
        requireNumericId(userId, "用户")
        val playlists = getJson("$USER_PLAYLIST_API?uid=${userId.formEncoded()}&offset=0&limit=50", cookie)
        playlists.requireSuccess("我喜欢的音乐加载失败")
        val values = playlists.optJSONArray("playlist")
        val likedPlaylistId = (0 until (values?.length() ?: 0))
            .mapNotNull { values?.optJSONObject(it) }
            .firstOrNull { it.optInt("specialType") == 5 }
            ?.optLong("id")
            ?.takeIf { it > 0L }
            ?: throw NeteaseApiException("没有找到我喜欢的音乐")
        val detail = getJson("$PLAYLIST_API?id=$likedPlaylistId&n=1000&s=0", cookie)
        detail.requireSuccess("我喜欢的音乐加载失败")
        return detail.optJSONObject("playlist")?.optJSONArray("trackIds")
            ?.let { ids -> buildSet { for (index in 0 until ids.length()) add("netease-${ids.optJSONObject(index)?.optLong("id")}") } }
            .orEmpty()
            .filterNotTo(linkedSetOf()) { it == "netease-0" }
    }

    fun userPlaylists(cookie: String, userId: String): List<NeteasePlaylist> {
        if (cookie.isBlank()) throw NeteaseApiException("请先登录网易云音乐", 301)
        requireNumericId(userId, "用户")
        val response = getJson(
            "$USER_PLAYLIST_API?uid=${userId.formEncoded()}&offset=0&limit=100",
            cookie,
        )
        response.requireSuccess("我的歌单加载失败")
        return response.parseUserPlaylists(userId)
    }

    fun createPlaylist(cookie: String, name: String) {
        if (cookie.isBlank()) throw NeteaseApiException("请先登录网易云音乐", 301)
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "歌单名称不能为空" }
        postEapi(
            CREATE_PLAYLIST_EAPI,
            JSONObject().put("name", trimmed).put("privacy", 0).put("type", "NORMAL"),
            cookie,
            "新建歌单失败",
        )
    }

    fun setTrackLiked(cookie: String, userId: String, trackId: String, liked: Boolean) {
        if (cookie.isBlank()) throw NeteaseApiException("请先登录网易云音乐", 301)
        requireNumericId(userId, "用户")
        requireNumericId(trackId, "歌曲")
        postEapi(
            LIKE_EAPI,
            JSONObject().put("trackId", trackId.toLong()).put("userid", userId.toLong()).put("like", liked),
            cookie,
            "我喜欢操作失败",
        )
    }

    /** 播放开始日志：让歌曲进入官方客户端的「最近播放」。尽力上报，失败由调用方记录并忽略。 */
    fun startPlayLog(cookie: String, trackId: String) {
        if (cookie.isBlank()) return
        requireNumericId(trackId, "歌曲")
        playLog(cookie, "startplay", JSONObject()
            .put("id", trackId.toLong()).put("type", "song"))
    }

    /** 听歌打卡：把实际收听秒数上报网易云，给听歌排行计数。尽力上报，失败由调用方记录并忽略。 */
    fun scrobble(cookie: String, trackId: String, seconds: Long) {
        if (cookie.isBlank() || seconds <= 0) return
        requireNumericId(trackId, "歌曲")
        playLog(cookie, "play", JSONObject()
            .put("download", 0).put("end", "playend")
            .put("id", trackId.toLong()).put("sourceId", "")
            .put("time", seconds).put("type", "song").put("wifi", 0)
            .put("source", "list"))
    }

    /**
     * 官方最近播放记录（听歌上报对账用）：返回 (remoteId, playTimeMs) 列表。
     * 解析防御式：条目可能是 {data:{id}, playTime} 或扁平形状，两种都认；拿不到就空表，
     * 对账方据此只能得出「未确认」，不会误报已入账。
     */
    fun recentPlayedSongs(cookie: String): List<Pair<String, Long>> {
        if (cookie.isBlank()) return emptyList()
        val root = postEapi(RECENT_SONGS_EAPI, JSONObject().put("limit", 50), cookie, "最近播放读取失败")
        val list = root.optJSONArray("list") ?: root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        return buildList {
            for (index in 0 until list.length()) {
                val item = list.optJSONObject(index) ?: continue
                val data = item.optJSONObject("data") ?: item
                val id = data.optLong("id").takeIf { it > 0 }?.toString() ?: continue
                val playTime = item.optLong("playTime").takeIf { it > 0 } ?: data.optLong("playTime")
                add(id to playTime)
            }
        }
    }

    /**
     * NCBL 播放日志上报（移植 Coda 的 clientlog 上传协议，见 NeteasePlaybackLog）：
     * 返回 true 当且仅当服务器回执 data.successfiles 包含本次文件名——HTTP 200 不算入账凭证。
     * 只有连接类失败（域名解析/连接/TLS 握手，请求未达服务器）才换官方备用域名重试一次；
     * 收到任何回执（含拒绝）都不重试，避免重复日志。
     */
    fun uploadPlaybackLogNcbl(
        cookie: String,
        song: NeteasePlaybackLog.Song,
        event: NeteasePlaybackLog.Event,
        seconds: Long,
        completed: Boolean,
    ): Boolean {
        if (cookie.isBlank()) return false
        val upload = NeteasePlaybackLog.buildUpload(
            song, event, seconds.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), completed,
            cookie.cookieValues(), deviceId(),
        )
        val response = try {
            postNcblMultipart(NCBL_UPLOAD_URL, upload)
        } catch (error: Exception) {
            if (!error.isNcblConnectionFailure()) throw error
            postNcblMultipart(NCBL_UPLOAD_FALLBACK_URL, upload)
        }
        val files = response.optJSONObject("data")?.optJSONArray("successfiles") ?: return false
        return (0 until files.length()).any { files.optString(it) == upload.filename }
    }

    private fun Exception.isNcblConnectionFailure(): Boolean =
        this is java.net.UnknownHostException || this is java.net.ConnectException ||
            this is javax.net.ssl.SSLException

    private fun postNcblMultipart(url: String, upload: NeteasePlaybackLog.Upload): JSONObject {
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", upload.contentType)
            connection.setRequestProperty("Referer", "https://music.163.com/di")
            connection.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Safari/537.36 Chrome/91.0.4472.164 NeteaseMusicDesktop/3.1.35")
            connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.8")
            connection.setRequestProperty("Cookie", upload.cookieHeader)
            connection.outputStream.use { it.write(upload.body) }
            val status = connection.responseCode
            val raw = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.use { it.readBytes() } ?: ByteArray(0)
            return runCatching { JSONObject(String(raw, StandardCharsets.UTF_8)) }.getOrDefault(JSONObject())
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 播放日志走 EAPI + clientlog 域名 + macOS 客户端身份（与 X-Music 逐项核对，2026-11-27）：
     * 日志接口只认客户端通道，网页 weapi 通道会返回成功但不入账；X-Music 的身份表注明
     * 播放日志只认 macOS 档案。其 header 以 JSON 字符串进载荷、Cookie 剔除用户身份字段后
     * 追加 macOS 档案、UA 用 macOS 档案——三处都在 NeteaseRequestContext 的 weblog 专用
     * 构造里，只影响本通道，包内其他接口仍用 PC 档案与对象 header。
     * 来源 id 目前从播放会话拿不到，sourceId/content 按参考实现留空，不伪造。
     */
    private fun playLog(cookie: String, action: String, json: JSONObject) {
        val device = deviceId()
        val payload = buildWeblogPayload(action, json, cookie, device)
        val params = NeteaseCrypto.encryptEapi(WEBLOG_EAPI, payload.toString())
        val response = postForm(WEBLOG_EAPI, mapOf("params" to params), neteaseWeblogCookie(cookie, device),
            headers = mapOf("User-Agent" to NETEASE_OSX_USER_AGENT)).body
        response.requireSuccess("播放日志上报失败")
    }

    fun changePlaylistTrack(cookie: String, playlistId: String, trackId: String, add: Boolean) {
        requireNumericId(playlistId, "歌单")
        requireNumericId(trackId, "歌曲")
        fun request(trackIds: JSONArray) = postEapi(
            "https://interface.music.163.com/eapi/playlist/manipulate/tracks",
            JSONObject().put("op", if (add) "add" else "del")
                .put("pid", playlistId).put("trackIds", trackIds.toString()).put("imme", "true"),
            cookie,
            "网易云歌单歌曲操作失败",
        )
        try {
            request(JSONArray().put(trackId.toLong()))
        } catch (error: NeteaseApiException) {
            if (error.apiCode != 512) throw error
            // 与开源接口保持一致，仅针对 512 兼容重复编号；重试仍需明确返回成功。
            request(JSONArray().put(trackId.toLong()).put(trackId.toLong()))
        }
    }

    suspend fun playlistDetail(id: String, cookie: String, hasVipAccess: Boolean = false): NeteasePlaylist {
        requireNumericId(id, "歌单")
        var shell = NeteasePlaylist("netease-$id", NeteaseOrigin.NETEASE, "", "", "", 0, 0, 0, "", emptyList())
        return collectPlaylistTrackPages { playlistPage(shell, cookie, hasVipAccess, it).also { page -> shell = page.playlist } }
    }

    fun playlistPage(playlist: NeteasePlaylist, cookie: String, hasVipAccess: Boolean, cursor: NeteaseTrackCursor?): NeteaseTrackPage =
        NeteasePlaylistPaging(::getJson, ::songDetails).page(playlist, cookie, hasVipAccess, cursor)

    /** 第一页第一阶段（只发详情请求）：供渐进交付先出壳与预览页。 */
    fun playlistFirstPagePreview(playlist: NeteasePlaylist, cookie: String, hasVipAccess: Boolean): NeteaseFirstPagePreview =
        NeteasePlaylistPaging(::getJson, ::songDetails).preview(playlist, cookie, hasVipAccess)

    /** 第一页第二阶段：补齐 [playlistFirstPagePreview] 的待补歌曲，得到完整第一页。 */
    fun fillPlaylistFirstPage(preview: NeteaseFirstPagePreview, cookie: String, hasVipAccess: Boolean): NeteaseTrackPage =
        NeteasePlaylistPaging(::getJson, ::songDetails).fill(preview, cookie, hasVipAccess)

    fun playlistTrackIds(id: String, cookie: String): Set<String> {
        requireNumericId(id, "歌单")
        val response = getJson("$PLAYLIST_API?id=${id.formEncoded()}&n=0&s=0", cookie)
        response.requireSuccess("歌单成员加载失败")
        return response.parsePlaylistShell().second.mapTo(hashSetOf()) { "netease-$it" }
    }

    fun playbackSource(trackId: String, cookie: String, quality: NeteaseQuality): NeteasePlaybackAddress {
        requireNumericId(trackId, "歌曲")
        var accountFailure: Exception? = null
        val targetBitrate = neteaseQualityBitrate(quality)

        // 备选实现：网易云新版 EAPI (/v1) 接口，若未来网易云正式摈弃旧接口可快速取消注释切回
        /*
        if (cookie.isNotBlank()) {
            val payload = JSONObject()
                .put("ids", JSONArray().put(trackId.toLong()))
                .put("level", quality.providerLevel)
                .put("encodeType", if (quality >= NeteaseQuality.LOSSLESS) "flac" else "aac")
            try { return postEapi(PLAYBACK_EAPI, payload, cookie, "播放地址获取失败").toPlaybackSource(quality) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { accountFailure = error }
        }
        */

        // 当前主力实现：网易云标准码率梯队通道（128k/320k/350k/999k），精准区分 16位普通FLAC 与 24位HiRes
        if (cookie.isNotBlank()) {
            val payload = JSONObject()
                .put("ids", JSONArray().put(trackId.toLong()))
                .put("br", targetBitrate)
            try { return postEapi(PLAYBACK_LEGACY_EAPI, payload, cookie, "播放地址获取失败").toPlaybackSource(quality) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { accountFailure = error }
        }
        if (quality > NeteaseQuality.EXHIGH) throw (accountFailure ?: NeteaseProtocolException("当前账号无法播放${quality.label}"))
        val ids = JSONArray().put(trackId.toLong()).toString().formEncoded()
        val response = getJson("$PLAYBACK_API?ids=$ids&br=$targetBitrate", cookie)
        response.requireSuccess("播放地址获取失败")
        return try { response.toPlaybackSource(quality) }
        catch (error: NeteaseProtocolException) {
            // 账号接口未成功时，匿名接口无地址不能证明账号没有播放权限。
            throw (accountFailure ?: error)
        }
    }

    fun lyrics(trackId: String, cookie: String): List<NeteaseLyricLine> {
        requireNumericId(trackId, "歌曲")
        var richUnavailable = false
        return lyricRequests.load(trackId, cookie, { richUnavailable }) { loadNeteaseLyrics(
            rich = {
                val payload = JSONObject().put("id", trackId.toLong()).put("cp", false)
                    .put("lv", 0).put("tv", 0).put("rv", 0).put("kv", 0)
                    .put("yv", 0).put("ytv", 0).put("yrv", 0)
                postEapi(LYRIC_EAPI, payload, cookie, "逐字歌词加载失败")
            },
            legacy = {
                getJson("$LYRIC_API?id=${trackId.formEncoded()}&lv=-1&tv=-1&rv=-1&yv=-1", cookie)
                    .also { it.requireSuccess("歌词加载失败") }
            },
            richUnavailable = { richUnavailable = true },
        ) }
    }

    internal fun songDetails(ids: List<String>, cookie: String, hasVipAccess: Boolean): List<NeteaseTrack> {
        if (ids.isEmpty()) return emptyList()
        val idArray = JSONArray().also { array -> ids.forEach { array.put(it.toLong()) } }
        val response = getJson("$DETAIL_API?ids=${idArray.toString().formEncoded()}", cookie)
        response.requireSuccess("歌曲详情加载失败")
        return response.parseSongDetails(hasVipAccess)
    }

    private fun postEapi(url: String, payload: JSONObject, cookie: String, fallback: String): JSONObject {
        payload.put("header", neteaseRequestHeader(cookie, deviceId()))
        val params = NeteaseCrypto.encryptEapi(url, payload.toString())
        val response = postForm(url, mapOf("params" to params), cookie,
            headers = mapOf("User-Agent" to NETEASE_PC_USER_AGENT)).body
        response.requireSuccess(fallback)
        return response
    }

    private fun postForm(
        url: String,
        values: Map<String, String>,
        cookie: String = "",
        headers: Map<String, String> = emptyMap(),
        decryptMobileResponse: Boolean = false,
    ): HttpResult {
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 12_000
            connection.readTimeout = 25_000
            connection.doOutput = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("Referer", "https://music.163.com/")
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 MusicOne/0.1")
            if (cookie.isNotBlank()) connection.setRequestProperty("Cookie", cookie)
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            val encoded = values.entries.joinToString("&") { (key, value) -> "${key.formEncoded()}=${value.formEncoded()}" }
            connection.outputStream.use { it.write(encoded.toByteArray(StandardCharsets.UTF_8)) }
            val status = connection.responseCode
            val rawBody = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.use { it.readBytes() }
                ?: ByteArray(0)
            val text = if (decryptMobileResponse && rawBody.isNotEmpty()) NeteaseCrypto.decryptMobileEapi(rawBody) else rawBody.toString(Charsets.UTF_8)
            val body = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            if (status !in 200..299) throw NeteaseApiException(body.apiMessage().ifBlank { "网易云请求失败（$status）" }, status)
            return HttpResult(body, responseCookies(connection))
        } finally {
            connection.disconnect()
        }
    }

    private fun getJson(url: String, cookie: String = ""): JSONObject = getHttpResult(url, cookie).body

    private fun getHttpResult(url: String, cookie: String = ""): HttpResult {
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 12_000
            connection.readTimeout = 25_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Referer", "https://music.163.com/")
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 MusicOne/0.1")
            if (cookie.isNotBlank()) connection.setRequestProperty("Cookie", cookie)
            val status = connection.responseCode
            val text = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()
            val body = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            if (status !in 200..299) throw NeteaseApiException(body.apiMessage().ifBlank { "网易云请求失败（$status）" }, status)
            return HttpResult(body, responseCookies(connection))
        } finally {
            connection.disconnect()
        }
    }

    private fun normalizePhone(phone: String, countryCode: String): Pair<String, String> {
        val normalizedPhone = phone.trim()
        val normalizedCountryCode = countryCode.trim().removePrefix("+").ifBlank { "86" }
        if (normalizedPhone.length !in 6..20 || normalizedPhone.any { !it.isDigit() }) {
            throw NeteaseApiException("请输入正确的手机号码")
        }
        if (normalizedCountryCode.length !in 1..4 || normalizedCountryCode.any { !it.isDigit() }) {
            throw NeteaseApiException("请输入正确的国家或地区代码")
        }
        return normalizedPhone to normalizedCountryCode
    }

    private fun requireNumericId(id: String, label: String) {
        if (id.isBlank() || id.any { !it.isDigit() }) throw NeteaseApiException("$label ID 无效")
    }

    private data class HttpResult(val body: JSONObject, val cookie: String)

    companion object {
        private val fallbackDeviceId = java.util.UUID.randomUUID().toString()
        private const val SEARCH_EAPI = "https://music.163.com/eapi/cloudsearch/pc"
        private const val ACCOUNT_API = "https://music.163.com/api/nuser/account/get"
        private const val USER_DETAIL_API = "https://music.163.com/api/v1/user/detail"
        private const val QR_KEY_API = "https://interface.music.163.com/api/login/qrcode/unikey"
        private const val QR_CHECK_API = "https://interface.music.163.com/api/login/qrcode/client/login"
        private const val QR_LOGIN_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36 NeteaseMusicDesktop/3.0.18.203152"
        private const val RECOMMENDED_API = "https://music.163.com/api/personalized/playlist"
        private const val DAILY_TRACKS_API = "https://music.163.com/api/v3/discovery/recommend/songs"
        private const val DAILY_PLAYLISTS_API = "https://music.163.com/api/v1/discovery/recommend/resource"
        private const val FM_API = "https://music.163.com/api/v1/radio/get"
        private const val FM_TRASH_API = "https://music.163.com/api/radio/trash/add"
        private const val PUBLIC_TRACKS_API = "https://music.163.com/api/personalized/newsong"
        private const val USER_PLAYLIST_API = "https://music.163.com/api/user/playlist"
        private const val PLAYLIST_API = "https://music.163.com/api/v6/playlist/detail"
        private const val DETAIL_API = "https://music.163.com/api/song/detail"
        private const val PLAYBACK_API = "https://music.163.com/api/song/enhance/player/url"
        private const val PLAYBACK_LEGACY_EAPI = "https://interface.music.163.com/eapi/song/enhance/player/url"
        private const val PLAYBACK_EAPI = "https://interface3.music.163.com/eapi/song/enhance/player/url/v1"
        private const val LIKE_EAPI = "https://interface3.music.163.com/eapi/song/like"
        private const val RECENT_SONGS_EAPI = "https://interface.music.163.com/eapi/play-record/song/list"
        private const val NCBL_UPLOAD_URL = "https://clientlog3.music.163.com/api/clientlog/encrypt/upload?multiupload=true"
        private const val NCBL_UPLOAD_FALLBACK_URL = "https://music.163.com/api/clientlog/encrypt/upload?multiupload=true"
        private const val CREATE_PLAYLIST_EAPI = "https://music.163.com/eapi/playlist/create"
        private const val WEBLOG_EAPI = "https://clientlog.music.163.com/eapi/feedback/weblog"
        private const val LYRIC_API = "https://music.163.com/api/song/lyric"
        private const val LYRIC_EAPI = "https://interfacepc.music.163.com/eapi/song/lyric/v1"
    }
}

internal fun qrLoginStatus(code: Int): NeteaseQrLoginStatus? = when (code) {
    800 -> NeteaseQrLoginStatus.EXPIRED
    801 -> NeteaseQrLoginStatus.WAITING_SCAN
    802 -> NeteaseQrLoginStatus.WAITING_CONFIRM
    803 -> NeteaseQrLoginStatus.SUCCESS
    else -> null
}

internal fun <T> recommendationWindow(items: List<T>, limit: Int, page: Int): List<T> {
    if (items.isEmpty()) return emptyList()
    val size = minOf(limit.coerceAtLeast(1), items.size)
    val stride = if (items.size > size) size else maxOf(1, size / 2)
    val start = Math.floorMod(page, items.size) * stride % items.size
    return List(size) { index -> items[(start + index) % items.size] }
}

internal fun String.formEncoded(): String = URLEncoder.encode(this, StandardCharsets.UTF_8.name())

private fun JSONObject.toPlaybackSource(requestedQuality: NeteaseQuality): NeteasePlaybackAddress {
    requireSuccess("播放地址获取失败")
    val value = optJSONArray("data")?.optJSONObject(0)
        ?: throw NeteaseApiException("播放地址响应缺少歌曲数据")
    return neteasePlaybackSource(value, requestedQuality)
}

internal fun JSONObject.requireSuccess(fallback: String) {
    val code = optInt("code", -1)
    if (code != 200) {
        val message = apiMessage().ifBlank { if (code > 0) "$fallback（$code）" else fallback }
        throw NeteaseApiException(message, code.takeIf { it > 0 })
    }
}

private fun JSONObject.apiMessage(): String = optString("message").ifBlank { optString("msg") }

internal fun JSONObject.throwIfNeteaseSecurityVerificationRequired(cookie: String) {
    val code = optInt("code", -1)
    val message = apiMessage()
    val challengeMessage = message.contains("安全风险") || message.contains("行为验证") ||
        message.contains("安全验证") || message.contains("风控")
    val containers = listOf(this, optJSONObject("data"), optJSONObject("result"), optJSONObject("loginExtData")).filterNotNull()
    val hasChallenge = containers.any { it.optString("redirectUrl").isNotBlank() || it.optString("checkToken").isNotBlank() }
    if (code == 200 || code !in setOf(702, 8810, 8820, 8821, 8830, 8860, 10001, 10002, 10003, 10004) && !challengeMessage && !hasChallenge) return
    val url = containers.firstNotNullOfOrNull { value ->
        listOf("securityURL", "securityUrl", "redirectUrl", "verifyUrl", "captchaUrl", "url")
            .firstNotNullOfOrNull { key -> value.optString(key).takeIf { it.startsWith("http") } }
    }.orEmpty().ifBlank { "https://music.163.com/m/login" }
    throw NeteaseSecurityVerificationRequired(
        NeteaseSecurityChallenge(
            source = NeteaseOrigin.NETEASE,
            kind = NeteaseSecurityVerificationKind.WEB,
            title = "网易云音乐安全验证",
            message = "请在页面中完成账号或行为验证",
            url = url,
            credentialSeed = cookie,
        ),
    )
}

private fun responseCookies(connection: HttpURLConnection): String {
    val values = connection.headerFields.entries
        .filter { (name, _) -> name?.equals("Set-Cookie", ignoreCase = true) == true }
        .flatMap { it.value.orEmpty() }
        .map { it.substringBefore(';') }
    return mergeCookies(*values.toTypedArray())
}

internal fun mergeCookies(vararg values: String): String {
    val ignored = setOf("path", "domain", "expires", "max-age", "secure", "httponly", "samesite")
    val cookies = linkedMapOf<String, String>()
    values.forEach { value ->
        value.split(';').forEach { part ->
            val pair = part.trim().split('=', limit = 2)
            val name = pair.firstOrNull().orEmpty().trim()
            if (pair.size == 2 && name.isNotBlank() && name.lowercase() !in ignored) cookies[name] = pair[1].trim()
        }
    }
    return cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
}
