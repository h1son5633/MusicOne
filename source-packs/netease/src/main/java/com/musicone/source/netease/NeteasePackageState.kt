package com.musicone.source.netease

import android.content.Context
import androidx.compose.runtime.*
import com.musicone.source.sdk.*
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val NETEASE_SOURCE_ID = "com.musicone.source.netease"
internal const val NETEASE_PAGE_COLOR = 0xFFE84F50L
internal val NeteaseMusicThemeColor = androidx.compose.ui.graphics.Color(NETEASE_PAGE_COLOR)

internal class NeteasePackageState(val environment: SourceEnvironment) : AutoCloseable {
    private val job = SupervisorJob()
    val scope = CoroutineScope(job + Dispatchers.Main.immediate)
    private val registration = environment.host.registerTask { close() }
    private val preferences = environment.context.getSharedPreferences("platform_settings", Context.MODE_PRIVATE)
    val collectionSort = NeteaseCollectionSort(environment.context)
    val listenTracker by lazy { NeteaseListenTracker(environment.context) }
    val revision = NeteaseAccountRevision()
    var dataRevision by mutableLongStateOf(0L)
        private set
    val loginGeneration = AtomicLong(0)
    @Volatile private var closed = false
    @Volatile var expired = false
    val api = NeteaseApiClient { deviceId() }
    var account by mutableStateOf(readAccount())
    private val mutablePageState = MutableStateFlow(SourcePageState())
    val pageState = mutablePageState.asStateFlow()
    val navigation = NeteasePageNavigation { value ->
        mutablePageState.value = SourcePageState(value,
            when (value) { "playlist" -> selectedPlaylist?.title ?: "歌单"; "recent" -> "最近播放"; "authentication" -> "登录网易云音乐"; "settings" -> "网易云音乐设置"; else -> "网易云音乐" },
            value in setOf("home", "search", "my"))
    }
    var page: String
        get() = navigation.page
        set(value) { navigation.replace(value) }
    var bottomInset by mutableStateOf(80f)
    var message by mutableStateOf<String?>(null)
    val homePlaylists = NeteasePageLoad<List<NeteasePlaylist>>(emptyList())
    val homeTracks = NeteasePageLoad<List<NeteaseTrack>>(emptyList())
    // 主页自动刷新节流：「今日推荐」一天才更新一次，同一天内已有数据就直接沿用，不再重复请求。
    private var lastHomeLoadAtMs = 0L
    private fun isSameDay(aMs: Long, bMs: Long): Boolean {
        if (aMs <= 0L) return false
        val a = java.util.Calendar.getInstance().apply { timeInMillis = aMs }
        val b = java.util.Calendar.getInstance().apply { timeInMillis = bMs }
        return a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR) &&
            a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)
    }
    private val library = NeteasePageLoad<List<NeteasePlaylist>>(emptyList())
    // 首页/曲库磁盘快照：进程重启后先种子上次内容再等网络刷新（见 NeteaseHomeSnapshot）。
    private val homeSnapshotStore by lazy {
        NeteaseHomeSnapshotStore(java.io.File(environment.dataDirectory, "netease_home_snapshot.json"))
    }
    @Volatile private var snapshotRestoreAttempted = false
    private fun restoreHomeSnapshotIfNeeded() {
        if (snapshotRestoreAttempted) return
        snapshotRestoreAttempted = true
        val userId = account?.userId.orEmpty()
        if (userId.isBlank()) return
        val expected = revision.get()
        scope.launch {
            val snapshot = withContext(Dispatchers.IO) { homeSnapshotStore.read(userId) } ?: return@launch
            if (closed || revision.get() != expected) return@launch
            homePlaylists.seed(snapshot.homePlaylists)
            homeTracks.seed(snapshot.homeTracks)
            library.seed(snapshot.library)
        }
    }
    /** 网络结果回来后回写快照：刚回来的那一路用新鲜结果，其余路用当前内存值（load 返回时 value 尚未替换）。 */
    private fun saveHomeSnapshot(
        freshPlaylists: List<NeteasePlaylist>? = null,
        freshTracks: List<NeteaseTrack>? = null,
        freshLibrary: List<NeteasePlaylist>? = null,
    ) {
        val userId = account?.userId.orEmpty()
        if (userId.isBlank()) return
        val snapshot = NeteaseHomeSnapshot(userId, System.currentTimeMillis(),
            freshPlaylists ?: homePlaylists.value,
            freshTracks ?: homeTracks.value,
            freshLibrary ?: library.value)
        scope.launch(Dispatchers.IO) { homeSnapshotStore.write(snapshot) }
    }
    val recommendations get() = homePlaylists.value
    val recommendedTracks get() = homeTracks.value
    val catalog get() = NeteaseCatalogState(library.value, library.loading, library.error)
    // 首页「我的歌单」：账号自己创建的歌单（含“我喜欢的音乐”），与“我的”页共用同一份 library 数据。
    val myPlaylists get() = library.value.filter { it.isOwned }
    val myPlaylistsLoading get() = library.loading
    val myPlaylistsError get() = library.error
    // 首页「我的歌单」精选货架（纠正 round4.5）：不再自动罗列全部自有歌单，
    // 只显示用户从选择器里手动挑选上架的；id 列表按账号存 prefs，长按移除只动这份列表，绝不删网易云端歌单。
    private val shelfPreferences = environment.context.getSharedPreferences("netease_home_shelf", Context.MODE_PRIVATE)
    private var shelfRevision by mutableLongStateOf(0L)
    private fun shelfIds(): List<String> {
        val userId = account?.userId.orEmpty()
        if (userId.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(shelfPreferences.getString("ids_$userId", "[]"))
            (0 until array.length()).map { array.optString(it) }.filter(String::isNotBlank)
        }.getOrDefault(emptyList())
    }
    private fun saveShelfIds(ids: List<String>) {
        val userId = account?.userId.orEmpty()
        if (userId.isBlank()) return
        shelfPreferences.edit().putString("ids_$userId", JSONArray(ids).toString()).apply()
        shelfRevision++
    }
    val homeShelfPlaylists: List<NeteasePlaylist>
        get() {
            @Suppress("UNUSED_VARIABLE") val observed = shelfRevision // 读一次让增删触发重组
            val byId = library.value.associateBy { it.id }
            return shelfIds().mapNotNull { byId[it] }
        }
    fun isOnHomeShelf(playlist: NeteasePlaylist): Boolean = playlist.id in shelfIds()
    fun toggleHomeShelf(playlist: NeteasePlaylist) {
        val ids = shelfIds()
        if (playlist.id in ids) {
            saveShelfIds(ids - playlist.id)
            message = "已从首页移除「${playlist.title}」"
        } else {
            saveShelfIds(ids + playlist.id)
            message = "已把「${playlist.title}」加入首页"
        }
    }
    fun removeFromHomeShelf(playlist: NeteasePlaylist) {
        saveShelfIds(shelfIds() - playlist.id)
        message = "已从首页移除「${playlist.title}」（网易云歌单本身未删除）"
    }
    var selectedPlaylist by mutableStateOf<NeteasePlaylist?>(null)
    var playlistPage by mutableStateOf<NeteaseTrackPage?>(null)
    var searchQuery by mutableStateOf("")
    var searchTracks by mutableStateOf<List<NeteaseTrack>>(emptyList())
    var loading by mutableStateOf(false)
    private var homePage = 0
    private var searchJob: Job? = null
    // 歌单第一页缓存：重复进同一歌单时直接沿用（5 分钟内），不再每次都重新请求整页。
    private data class CachedTrackPage(val atMs: Long, val page: NeteaseTrackPage)
    private val playlistCache = mutableMapOf<String, CachedTrackPage>()
    private fun playlistCacheKey(playlist: NeteasePlaylist) = playlist.remoteKey?.takeIf(String::isNotBlank) ?: playlist.id
    fun cachedFirstPage(playlist: NeteasePlaylist): NeteaseTrackPage? =
        playlistCache[playlistCacheKey(playlist)]?.takeIf { System.currentTimeMillis() - it.atMs < 5 * 60 * 1000L }?.page
    fun storeFirstPage(playlist: NeteasePlaylist, page: NeteaseTrackPage) {
        playlistCache[playlistCacheKey(playlist)] = CachedTrackPage(System.currentTimeMillis(), page)
    }

    // 第一页预览挂起区：详情请求已回、补齐未发时暂存；补齐或作废后立即取走，绝不进上面的第一页缓存。
    private val pendingFirstPages = mutableMapOf<String, NeteaseFirstPagePreview>()
    fun pendingFirstPage(playlist: NeteasePlaylist): NeteaseFirstPagePreview? = pendingFirstPages[playlistCacheKey(playlist)]
    fun storePendingFirstPage(playlist: NeteasePlaylist, preview: NeteaseFirstPagePreview) {
        pendingFirstPages[playlistCacheKey(playlist)] = preview
    }
    fun takePendingFirstPage(playlist: NeteasePlaylist): NeteaseFirstPagePreview? = pendingFirstPages.remove(playlistCacheKey(playlist))

    fun check(expected: Long = revision.get()) { if (closed || revision.get() != expected) throw CancellationException("网易云任务已失效") }
    fun credential(): String = preferences.getString("session_netease_credential", "").orEmpty()
    fun deviceId(): String = preferences.getString("session_netease_device_id", "").orEmpty().ifBlank {
        NeteaseCrypto.randomDeviceId().also { check(preferences.edit().putString("session_netease_device_id", it).commit()) }
    }
    fun currentAccount() = SourceAccountState(if (expired) SourceSessionStatus.EXPIRED else if (account != null && credential().isNotBlank())
        SourceSessionStatus.AUTHENTICATED else SourceSessionStatus.GUEST, account?.toSourceAccount(), revision.get())
    private fun readAccount(): NeteaseAccount? {
        val id = preferences.getString("session_netease_user_id", "").orEmpty()
        if (id.isBlank() || credential().isBlank()) return null
        return NeteaseAccount(userId = id, nickname = preferences.getString("session_netease_nickname", "").orEmpty(),
            avatarUrl = preferences.getString("session_netease_avatar_url", null), hasVipAccess = preferences.getBoolean("session_netease_vip_access", false),
            backgroundUrl = preferences.getString("session_netease_background_url", null), signature = preferences.getString("session_netease_signature", "").orEmpty(),
            follows = preferences.getInt("session_netease_follows", 0), followers = preferences.getInt("session_netease_followers", 0))
    }
    @Synchronized fun saveSession(cookie: String, value: NeteaseAccount, expected: Long, login: Long? = null, refreshing: Boolean = false) {
        check(expected); if (login != null) check(loginGeneration.get() == login) { "登录已取消" }
        require(neteaseHasLoginCookie(cookie)) { "缺少完整网易云登录凭证" }
        check(preferences.edit().putString("session_netease_credential", cookie).putString("session_netease_user_id", value.userId)
            .putString("session_netease_nickname", value.nickname).putString("session_netease_avatar_url", value.avatarUrl)
            .putBoolean("session_netease_vip_access", value.hasVipAccess).putString("session_netease_background_url", value.backgroundUrl)
            .putString("session_netease_signature", value.signature).putInt("session_netease_follows", value.follows)
            .putInt("session_netease_followers", value.followers).commit()) { "会话写入失败" }
        revision.saved(account?.userId, value.userId, refreshing, expired)
        account = value; expired = false
        if (revision.get() != expected) resetPageData()
    }
    @Synchronized fun logout() {
        check(); loginGeneration.incrementAndGet(); revision.incrementAndGet()
        val editor = preferences.edit()
        preferences.all.keys.filter { it.startsWith("session_netease_") && it != "session_netease_device_id" }.forEach(editor::remove)
        // 空凭证保留用户已退出的选择，不能再次合并旧版账号。
        check(editor.putString("session_netease_credential", "").commit())
        account = null; expired = false; resetPageData(); primary("my")
    }
    fun reloadSession() { account = readAccount(); revision.incrementAndGet(); resetPageData() }
    private fun resetPageData() {
        snapshotRestoreAttempted = false
        homePlaylists.clear(); homeTracks.clear(); library.clear(); homePage = 0
        searchTracks = emptyList(); selectedPlaylist = null; playlistPage = null
        playlistCache.clear()
        dataRevision = revision.get()
    }
    fun open(destination: String) { navigation.open(destination); message = null }
    fun back(): Boolean {
        if (!navigation.back()) return false
        message = null; return true
    }
    fun primary(destination: String) { navigation.primary(destination); message = null }
    fun action(block: suspend () -> Unit): Job = scope.launch {
        try { check(); block() } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { if (!closed) message = error.message ?: "网易云请求失败，请重试" }
    }
    fun refreshHome(next: Boolean = false) {
        check()
        restoreHomeSnapshotIfNeeded()
        val expected = revision.get(); val cookie = credential(); val vip = account?.hasVipAccess == true
        if (next && (homePlaylists.loading || homeTracks.loading)) return
        // 切页回来、从后台返回都会重新触发自动加载；同一天内已有数据就不再刷新（手动换一批 next=true 不受限）。
        if (!next && (homePlaylists.value.isNotEmpty() || homeTracks.value.isNotEmpty()) &&
            isSameDay(lastHomeLoadAtMs, System.currentTimeMillis())) return
        lastHomeLoadAtMs = System.currentTimeMillis()
        if (next) homePage++
        val page = homePage
        homePlaylists.start(scope, expected, revision::get) {
            withContext(Dispatchers.IO) { api.recommendedPlaylists(cookie, page = page) }
                .also { saveHomeSnapshot(freshPlaylists = it) }
        }
        homeTracks.start(scope, expected, revision::get) {
            withContext(Dispatchers.IO) { api.recommendedTracks(cookie, page, hasVipAccess = vip) }
                .also { saveHomeSnapshot(freshTracks = it) }
        }
    }
    fun refreshLibrary(): Job {
        check()
        restoreHomeSnapshotIfNeeded()
        val expected = revision.get(); val cookie = credential(); val user = account?.userId.orEmpty()
        return library.start(scope, expected, revision::get) {
            withContext(Dispatchers.IO) { api.userPlaylists(cookie, user) }
                .also { saveHomeSnapshot(freshLibrary = it) }
        }
    }
    /** 首页“添加自定义歌单”：在网易云账号下新建歌单，成功后刷新 library 让新歌单出现在首页与“我的”页。 */
    fun createMyPlaylist(name: String) {
        action {
            val cookie = credential()
            withContext(Dispatchers.IO) { api.createPlaylist(cookie, name) }
            refreshLibrary().join()
        }
    }
    /** 「我的」页改为手动刷新：只有尚无数据时才自动加载一次，之后进页面不再自己刷新，刷新走页面上的刷新按钮。 */
    fun ensureLibrary() {
        if (account == null || library.value.isNotEmpty() || library.loading) return
        refreshLibrary()
    }
    fun search(query: String) {
        searchQuery = query; searchJob?.cancel()
        searchJob = action {
            val expected = revision.get(); val cookie = credential(); val vip = account?.hasVipAccess == true
            loading = true
            try { val result = withContext(Dispatchers.IO) { api.search(query, cookie, vip) }; currentCoroutineContext().ensureActive(); check(expected); searchTracks = result }
            finally { loading = false }
        }
    }
    fun openPlaylist(value: NeteasePlaylist) {
        environment.host.contentUi?.let { shared ->
            // 「我的」页已改为手动刷新：从歌单页返回时不再自动刷新歌单列表（此前 onClosed 回调会触发一次）。
            shared.openCollection(value.toCollection(account?.userId))
            return
        }
        selectedPlaylist = value; playlistPage = null; open("playlist"); loadPlaylist(false)
    }
    fun loadPlaylist(next: Boolean) = action {
        val playlist = selectedPlaylist ?: return@action
        val previous = if (next) playlistPage else null
        val expected = revision.get(); val cookie = credential(); val vip = account?.hasVipAccess == true
        if (!next) cachedFirstPage(playlist)?.let { cached ->
            playlistPage = cached; selectedPlaylist = cached.playlist; return@action
        }
        loading = true
        try {
            val incoming = withContext(Dispatchers.IO) { api.playlistPage(playlist, cookie, vip, previous?.next) }
            check(expected); if (selectedPlaylist?.id != playlist.id) return@action
            playlistPage = mergePlaylistTrackPage(previous, incoming); selectedPlaylist = playlistPage!!.playlist
            if (!next) storeFirstPage(playlist, playlistPage!!)
        } finally { loading = false }
    }
    fun play(tracks: List<NeteaseTrack>, index: Int = 0) { check(); environment.host.playDetailed(tracks.map { it.toDetails(account?.userId) }, index) }
    /** 私人 FM 入口：交给宿主的电台页（SourceRadioQueue 驱动包内 NeteaseSourceRadio）。 */
    fun openPersonalFm() {
        try {
            val ui = environment.host.ui ?: error("宿主没有提供电台入口")
            ui.openDestination("source-radio", mapOf("sourceId" to NETEASE_SOURCE_ID))
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { environment.host.reportError(error.message ?: "私人 FM 打开失败") }
    }
    override fun close() { if (!closed) { closed = true; loginGeneration.incrementAndGet(); revision.incrementAndGet(); job.cancel(); registration.close() } }
}

internal fun NeteaseAccount.toSourceAccount() = SourceAccount(userId, nickname, avatarUrl,
    if (hasVipAccess) "VIP" else null, backgroundUrl, signature, follows.toLong(), followers.toLong())
