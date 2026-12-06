package com.musicone

import android.content.Context
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheWriter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class MusicCacheState(
    val playlists: List<MusicPlaylist> = emptyList(),
    val cachedTracks: List<MusicTrack> = emptyList(),
    val statuses: Map<String, String> = emptyMap(),
    val audioDetails: Map<String, CachedAudioDetails> = emptyMap(),
    val blocked: Map<String, String> = emptyMap(),
    val protected: Set<String> = emptySet(),
    val usage: CacheUsage = CacheUsage(),
    val limits: CacheLimits = CacheLimits(),
    val appliedLimits: CacheLimits = CacheLimits(),
    val busyPlaylist: String? = null,
    val busyTrack: String? = null,
    val message: String? = null,
    val loading: Boolean = false,
    val initialized: Boolean = false,
    val directoryRevision: Long = 0,
)

/** 缓存工作与界面生命周期分离，进度变化不替换歌单目录或重启页面入场。 */
@OptIn(FlowPreview::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MusicCacheManager private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val directory = CachePlaylistDirectory(context)
    private val offline = OfflineMusicStore(context)
    private val disk = MusicDiskCache.get(context)
    private val mutable = MutableStateFlow(MusicCacheState(limits = disk.limits.value, appliedLimits = disk.limits.value))
    val state = mutable.asStateFlow()
    @Volatile private var owners = emptyList<Pair<String, String>>()
    private val statusLock = Any()
    private var supplied = emptyList<MusicPlaylist>()
    private var configured = false
    private var batch: Job? = null
    private var loadJob: Job? = null
    private val operationMutex = Mutex()
    private val previewRevision = MutableStateFlow(0L)
    private val previews = CachePlaylistPreviews(directory, offline, mutable, { owners }) { previewRevision.update { it + 1 } }
    @Volatile private var writer: CacheWriter? = null
    private val settingsDraft = CacheSettingsDraft()
    // 任务式下载：持久队列 + 并发处理器。任务落盘后进程重启可恢复（见 DownloadTaskQueue）。
    private val taskStore = DownloadTaskStore(context)
    private val taskLock = Any()
    private val downloadTasks = mutableListOf<DownloadTaskRecord>()
    private val workerJobs = mutableSetOf<Job>()
    private val activeWriters = java.util.concurrent.ConcurrentHashMap<String, CacheWriter>()
    @Volatile private var queuePaused = false
    private val activeWorkerCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val drainFailed = java.util.concurrent.atomic.AtomicInteger(0)
    private val drainCompleted = java.util.concurrent.atomic.AtomicInteger(0)

    @Synchronized fun stageCapacity(independent: Boolean, capacity: CacheCapacity) {
        val next = settingsDraft.select(disk.limits.value, independent, capacity)
        mutable.update { it.copy(limits = next) }
    }

    @Synchronized fun applyPendingSettings() {
        val pending = settingsDraft.consume() ?: return
        scope.launch { disk.applyLimits(pending) }
    }

    fun clear(mode: CacheClearMode) {
        val oldBatch = batch
        cancel()
        scope.launch { oldBatch?.join(); operationMutex.withLock {
            try {
                when (mode) {
                    CacheClearMode.ALL -> disk.clearAll()
                    CacheClearMode.ORDINARY -> disk.clearOrdinary()
                    CacheClearMode.OUTSIDE_PLAYLISTS -> {
                        val requestedOwners = directory.signature()
                        val library = MusicLibraryStore.get(context).state.value.playlists
                        val plan = directory.cleanupPlaylists(offline.recordedSources())
                        clearOutsideConfirmedCachePlaylists(plan) { identities ->
                            disk.clearOutsidePlaylists(identities) {
                                directory.signature() == requestedOwners && MusicLibraryStore.get(context).state.value.playlists == library
                            }
                        }
                    }
                }
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(message = if (error is CacheDirectoryUnconfirmedException)
                error.message else "部分缓存暂时无法清理，已保留缓存，请稍后重试") } }
            refreshStatuses()
        } }
    }

    init {
        // 恢复持久下载队列：上次进程留下的未完成任务重置为 QUEUED，等 configure 给出账号后由处理器续传。
        synchronized(taskLock) {
            downloadTasks += taskStore.load()
            var changed = false
            downloadTasks.forEach { record ->
                if (record.state == DownloadTaskState.DOWNLOADING || record.state == DownloadTaskState.VERIFYING) {
                    record.state = DownloadTaskState.QUEUED
                    changed = true
                }
            }
            if (changed) taskStore.save(downloadTasks)
        }
        scope.launch { previewRevision.debounce(250).collect {
            if (it > 0) { directory.save(mutable.value.playlists); refreshStatuses() }
        } }
        scope.launch { disk.audioRevision.debounce(250).collect { refreshStatuses() } }
        scope.launch { MusicLibraryStore.get(context).state.collect { library ->
            mutable.update { old -> old.copy(playlists = replaceCacheProviderPlaylists(old.playlists, MusicSource.LOCAL, library.playlists)) }
            refreshStatuses()
        } }
    }

    suspend fun configure(source: MusicSource, incoming: List<MusicPlaylist>) = withContext(Dispatchers.IO) {
        val nextOwners = directory.signature()
        ensureActive()
        if (configured && nextOwners == owners && supplied == incoming) { pumpQueue(); return@withContext }
        val accountChanged = owners != nextOwners
        if (accountChanged) cancel()
        configured = true
        supplied = incoming
        owners = nextOwners
        pumpQueue()
        loadJob?.cancel()
        previews.clear()
        loadJob = scope.launch {
            val cached = directory.cached()
            ensureActive()
            if (accountChanged) mutable.update { it.copy(directoryRevision = it.directoryRevision + 1, playlists = cached, cachedTracks = emptyList(), statuses = emptyMap(), audioDetails = emptyMap(), message = null) }
            else mutable.update { it.copy(directoryRevision = it.directoryRevision + 1, playlists = cached) }
            refreshStatuses()
            if (!offline.hasNetwork()) return@launch
            for (provider in directory.networkSources()) {
                try {
                    val remote = directory.remote(provider)
                    ensureActive()
                    if (owners != nextOwners || directory.signature() != nextOwners) return@launch
                    if (remote.isNotEmpty() || directory.signedIn(provider)) {
                        val merged = mergeCacheDirectoryTracks(remote, mutable.value.playlists)
                        mutable.update { it.copy(directoryRevision = it.directoryRevision + 1, playlists = replaceCacheProviderPlaylists(it.playlists, provider, merged)) }
                        directory.save(mutable.value.playlists)
                        refreshStatuses()
                        remote.filter { it.isPrimaryCachePlaylist }.forEach { favorite ->
                            val detail = directory.load(favorite)
                            ensureActive()
                            if (owners == nextOwners) updatePlaylist(detail)
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* 刷新失败保留已保存的目录，打开歌单时可以重试。 */ }
            }
            refreshStatuses()
        }
    }

    suspend fun preview(playlist: MusicPlaylist) = previews.load(playlist)

    fun open(playlist: MusicPlaylist) {
        val requestedOwners = owners
        scope.launch {
            if ((playlist.tracks.size >= playlist.count && playlist.tracks.isNotEmpty()) || !offline.hasNetwork()) {
                refreshStatuses(); return@launch
            }
            mutable.update { it.copy(loading = true, message = null) }
            try {
                val detail = directory.load(playlist)
                if (owners == requestedOwners && directory.signature() == requestedOwners) updatePlaylist(detail)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(message = error.asUserMessage()) } }
            finally { mutable.update { it.copy(loading = false) }; refreshStatuses() }
        }
    }

    suspend fun selectionTracks(playlist: MusicPlaylist): List<MusicTrack> = withContext(Dispatchers.IO) {
        val requestedOwners = owners
        val detail = if (playlist.tracks.size < playlist.count) directory.load(playlist) else playlist
        check(owners == requestedOwners && directory.signature() == requestedOwners) { "账号已变化，请重新打开歌单" }
        check(detail.tracks.size >= detail.count) { "歌单歌曲尚未加载完整，请重试" }
        updatePlaylist(detail)
        detail.tracks.distinctBy { it.cacheIdentity() }
    }

    fun play(playlist: MusicPlaylist, onReady: (MusicPlaylist) -> Unit) {
        val requestedOwners = owners
        scope.launch {
            try {
                val detail = if (offline.hasNetwork() && playlist.tracks.size < playlist.count) directory.load(playlist) else playlist
                if (owners != requestedOwners || directory.signature() != requestedOwners) return@launch
                if (detail.tracks.isEmpty()) { mutable.update { it.copy(message = "暂无可播放歌曲") }; return@launch }
                updatePlaylist(detail)
                withContext(Dispatchers.Main) { onReady(detail) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(message = error.asUserMessage()) } }
        }
    }

    fun cache(playlist: MusicPlaylist) {
        queuePaused = false
        val requestedOwners = owners
        mutable.update { it.copy(busyPlaylist = cachePlaylistKey(playlist), message = null) }
        batch = scope.launch {
            try {
                if (!offline.hasNetwork()) throw PlatformApiException("请联网后缓存歌曲")
                val detail = if (playlist.tracks.size < playlist.count || playlist.tracks.isEmpty()) directory.load(playlist) else playlist
                ensureActive()
                check(directory.signature() == requestedOwners) { "账号已变化，缓存任务已停止" }
                updatePlaylist(detail)
                enqueueDownloadTasks(detail, requestedOwners)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(message = error.asUserMessage()) } }
            finally { updateBusyFromTasks() }
        }
    }

    /** 入队即落盘：本地文件与已完整缓存的直接给状态，其余建/重置一条 QUEUED 任务并启动处理器。 */
    private fun enqueueDownloadTasks(detail: MusicPlaylist, requestedOwners: List<Pair<String, String>>) {
        val signature = ownersSignatureText(requestedOwners)
        val playlistKey = cachePlaylistKey(detail)
        synchronized(taskLock) {
            for (track in detail.tracks.distinctBy { it.cacheIdentity() }) {
                if (track.source == MusicSource.LOCAL) { setStatus(track, "本地文件 · 无需缓存"); continue }
                if (offline.keys(track).any(offline::complete)) { setStatus(track, offline.status(track)); continue }
                val id = track.cacheIdentity()
                val existing = downloadTasks.firstOrNull { it.id == id }
                if (existing == null) {
                    downloadTasks += DownloadTaskRecord(id, playlistKey, track, signature)
                } else if (existing.state == DownloadTaskState.FAILED) {
                    existing.state = DownloadTaskState.QUEUED
                    existing.error = null
                }
                setStatus(track, "等待缓存")
            }
            taskStore.save(downloadTasks)
        }
        pumpQueue()
    }

    private fun ownersSignatureText(values: List<Pair<String, String>> = directory.signature()): String =
        values.joinToString("|") { (source, account) -> "$source=$account" }

    private fun downloadPermits(): Int = if (isMeteredNetwork()) 1 else 2

    private fun isMeteredNetwork(): Boolean = runCatching {
        val manager = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        manager?.isActiveNetworkMetered == true
    }.getOrDefault(false)

    /** 处理器：按网络类型限并发（计量网络 1 条、其余 2 条），从持久队列取 QUEUED 任务逐个执行。 */
    private fun pumpQueue() {
        synchronized(taskLock) {
            if (queuePaused) return
            val signature = ownersSignatureText()
            // 账号已变化时旧账号的任务直接丢弃，不串号续传；签名未知（空）时先不处理恢复任务。
            if (signature.isNotBlank()) {
                val stale = downloadTasks.filter {
                    it.state == DownloadTaskState.QUEUED && it.ownersSignature != signature
                }
                if (stale.isNotEmpty()) {
                    downloadTasks.removeAll(stale)
                    taskStore.save(downloadTasks)
                }
            }
            while (activeWorkerCount.get() < downloadPermits()) {
                val record = downloadTasks.firstOrNull {
                    it.state == DownloadTaskState.QUEUED && (signature.isBlank() || it.ownersSignature == signature)
                } ?: break
                record.state = DownloadTaskState.DOWNLOADING
                taskStore.save(downloadTasks)
                activeWorkerCount.incrementAndGet()
                val job = scope.launch {
                    try { processDownloadTask(record) }
                    finally {
                        activeWorkerCount.decrementAndGet()
                        afterDownloadTask()
                    }
                }
                workerJobs += job
            }
        }
        updateBusyFromTasks()
    }

    private suspend fun processDownloadTask(record: DownloadTaskRecord) {
        val track = record.track
        val requestedOwners = owners
        val taskJob = currentCoroutineContext()[Job]
        mutable.update { it.copy(busyTrack = track.title) }
        try {
            disk.blockReason(track)?.let { throw CacheQuotaException(it) }
            val resolver = PlatformPlaybackResolver(context, requestOrigin = PlaybackRequestOrigin.BATCH_CACHE)
            val preferred = PlaybackQualityPreferences(context).read(track.source)
            val resolved = resolver.resolvePreferred(track, preferred)
            if (resolved.source.trial) throw PlatformApiException("只有试听音源")
            currentCoroutineContext().ensureActive()
            check(directory.signature() == requestedOwners) { "账号已变化，缓存任务已停止" }
            val key = playbackCacheKey(context, resolved.track)
            val url = cacheDownloadUrl(resolved.source)
            val upstream = DefaultDataSource.Factory(context, DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(mapOf("User-Agent" to PlatformHttp.DEFAULT_USER_AGENT))
                .setConnectTimeoutMs(8_000).setReadTimeoutMs(8_000))
            val dataSource = disk.streamingFactory(upstream, strict = true).createDataSource()
            val downloadSpec = cacheDownloadSpec(resolved.source, upstream, disk.audio, key) { write ->
                taskJob?.ensureActive()
                check(directory.signature() == requestedOwners) { "账号已变化，缓存任务已停止" }
                write()
            }
            val currentWriter = CacheWriter(dataSource, downloadSpec, null) { length, bytes, _ ->
                taskJob?.ensureActive()
                setStatus(track, if (length > 0) "正在缓存 ${(bytes * 100 / length).coerceIn(0, 100)}%" else "正在缓存")
            }
            writer = currentWriter
            activeWriters[record.id] = currentWriter
            try { currentWriter.cache() } finally {
                activeWriters.remove(record.id)
                if (writer === currentWriter) writer = null
            }
            currentCoroutineContext().ensureActive()
            if (resolved.source.verificationPending) {
                val duration = cachedAudioDuration(disk.audio, key, url)
                val full = duration != null && mediaDurationMatches(duration, track.durationMs)
                offline.verify(key, full)
                if (!full) { offline.remove(track); throw PlatformApiException("该音源不是完整歌曲") }
            }
            if (!offline.complete(key)) throw PlatformApiException("音频未完整缓存，请重试")
            // 完整性校验：MD5 + 全帧扫描 + 时长比对，不过就删缓存并标失败（断点续传只保证字节齐，不保证内容对）。
            synchronized(taskLock) { record.state = DownloadTaskState.VERIFYING; taskStore.save(downloadTasks) }
            val integrity = verifyCachedAudioIntegrity(disk.audio, key, url, track.durationMs)
            if (integrity == null) {
                offline.remove(track)
                throw PlatformApiException("完整性校验未通过")
            }
            disk.audioChanged()
            synchronized(taskLock) {
                record.md5 = integrity.md5Hex
                record.state = DownloadTaskState.DONE
                record.error = null
                taskStore.save(downloadTasks)
            }
            drainCompleted.incrementAndGet()
            setStatus(track, offline.status(track))
            // 预热的是音源歌词缓存，AI 歌词层不参与。
            try { resolver.sourceLyrics(resolved.track) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* 歌词失败不影响已完成的音频。 */ }
        } catch (cancelled: CancellationException) {
            synchronized(taskLock) {
                if (record.state != DownloadTaskState.DONE) record.state = DownloadTaskState.QUEUED
                taskStore.save(downloadTasks)
            }
            throw cancelled
        } catch (quota: CacheQuotaException) {
            // 配额类失败暂停整个队列，避免把剩余任务逐个撞墙；用户处理后再次点缓存会恢复。
            queuePaused = true
            markTaskFailed(record, quota.message ?: "缓存空间不足")
            setStatus(track, quota.message.orEmpty())
        } catch (error: Exception) {
            if (error.stopsSourcePlaybackFallback()) queuePaused = true
            markTaskFailed(record, error.asUserMessage())
            setStatus(track, "缓存失败 · ${error.asUserMessage()}")
        }
    }

    private fun markTaskFailed(record: DownloadTaskRecord, message: String) {
        synchronized(taskLock) {
            record.state = DownloadTaskState.FAILED
            record.error = message
            taskStore.save(downloadTasks)
        }
        drainFailed.incrementAndGet()
    }

    /** 一条任务收尾后：刷新忙碌态；队列排空时给汇总消息并复位计数，否则继续泵。 */
    private fun afterDownloadTask() {
        synchronized(taskLock) { workerJobs.removeAll { it.isCompleted } }
        val drained = synchronized(taskLock) {
            downloadTasks.none {
                it.state == DownloadTaskState.QUEUED || it.state == DownloadTaskState.DOWNLOADING ||
                    it.state == DownloadTaskState.VERIFYING
            }
        }
        if (drained) {
            val failed = drainFailed.getAndSet(0)
            val completed = drainCompleted.getAndSet(0)
            if (failed > 0) mutable.update { it.copy(message = "$failed 首缓存失败，可重试") }
            else if (completed > 0) mutable.update { it.copy(message = "本次缓存处理完成") }
            updateBusyFromTasks()
            refreshStatuses()
        } else {
            pumpQueue()
        }
    }

    private fun updateBusyFromTasks() {
        val active = synchronized(taskLock) {
            downloadTasks.filter {
                it.state == DownloadTaskState.QUEUED || it.state == DownloadTaskState.DOWNLOADING ||
                    it.state == DownloadTaskState.VERIFYING
            }
        }
        mutable.update { state ->
            state.copy(
                busyPlaylist = active.firstOrNull()?.playlistKey ?: state.busyPlaylist?.takeIf { batch?.isActive == true },
                busyTrack = active.lastOrNull { it.state == DownloadTaskState.DOWNLOADING }?.track?.title
                    ?: state.busyTrack?.takeIf { active.isNotEmpty() },
            )
        }
    }

    fun cacheTrack(track: MusicTrack) = cache(singleTrackPlaylist(track))
    fun removeTrack(track: MusicTrack) = remove(singleTrackPlaylist(track))
    fun cancel() {
        writer?.cancel()
        activeWriters.values.forEach { runCatching { it.cancel() } }
        batch?.cancel()
        synchronized(taskLock) {
            workerJobs.forEach { it.cancel() }
            // 取消不删任务：正在下的回 QUEUED，下次 pump/重启后凭 SimpleCache 跨度断点续传。
            downloadTasks.forEach { record ->
                if (record.state == DownloadTaskState.DOWNLOADING || record.state == DownloadTaskState.VERIFYING) {
                    record.state = DownloadTaskState.QUEUED
                }
            }
            taskStore.save(downloadTasks)
        }
    }
    private fun singleTrackPlaylist(track: MusicTrack) = MusicPlaylist("cache-track:${track.id}", track.source,
        track.title, "", "", 1, track.artworkStart, track.artworkEnd, track.artworkMark, listOf(track), track.artworkUrl)

    fun remove(playlist: MusicPlaylist) {
        removeTracks(playlist.tracks)
    }

    fun removeTracks(tracks: List<MusicTrack>) {
        val oldBatch = batch
        cancel()
        // 任务记录随缓存一起删，避免已移除的歌又被队列恢复下载。
        synchronized(taskLock) {
            val ids = tracks.mapTo(hashSetOf()) { it.cacheIdentity() }
            if (downloadTasks.removeAll { it.id in ids }) taskStore.save(downloadTasks)
        }
        scope.launch {
            oldBatch?.join()
            operationMutex.withLock {
                try {
                    disk.removeTracks(tracks)
                    refreshStatuses()
                    mutable.update { it.copy(message = null) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { mutable.update { it.copy(message = error.asUserMessage()) } }
            }
        }
    }

    private fun updatePlaylist(playlist: MusicPlaylist) {
        if (!isCacheLibraryPlaylist(playlist)) return
        mutable.update { state -> state.copy(playlists = canonicalCachePlaylists(
            state.playlists.filterNot { cachePlaylistKey(it) == cachePlaylistKey(playlist) } + playlist)) }
        directory.save(mutable.value.playlists)
    }

    private fun refreshStatuses() = synchronized(statusLock) {
        val playlists = mutable.value.playlists
        val requestedOwners = owners
        val tracks = (playlists.flatMap { it.tracks } + (MusicSource.entries + offline.recordedSources()).distinct().flatMap(offline::savedTracks))
            .distinctBy { it.cacheIdentity() }
        val protected = disk.protectedIdentities()
        val snapshot = offline.snapshot()
        val cached = tracks.filter { it.source != MusicSource.LOCAL && it.cacheIdentity() in snapshot.cached }
        val statuses = tracks.associate { track -> track.cacheIdentity() to if (track.source == MusicSource.LOCAL) "本地文件 · 无需缓存"
            else when (track.cacheIdentity()) {
                in snapshot.complete -> "已缓存 · ${if (track.cacheIdentity() in protected) "受保护" else "可被清理"}"
                in snapshot.cached -> "部分缓存"
                else -> "未缓存"
            } }
        val usage = disk.usage()
        val blocked = disk.blockReasons(tracks, usage)
        if (owners != requestedOwners || mutable.value.playlists != playlists) return@synchronized
        mutable.update { state -> state.copy(initialized = true, cachedTracks = cached, protected = protected, usage = usage,
            limits = settingsDraft.pending ?: disk.limits.value, appliedLimits = disk.limits.value,
            blocked = blocked, audioDetails = snapshot.audioDetails, statuses = statuses.mapValues { (id, text) ->
                state.statuses[id]?.takeIf { it.startsWith("缓存失败") || (state.busyPlaylist != null && (it.startsWith("正在缓存") || it == "等待缓存")) } ?: text
            }) }
    }
    private fun setStatus(track: MusicTrack, text: String) {
        val id = track.cacheIdentity()
        mutable.update { if (it.statuses[id] == text) it else it.copy(statuses = it.statuses + (id to text)) }
    }

    companion object {
        @Volatile private var instance: MusicCacheManager? = null
        fun get(context: Context): MusicCacheManager = instance ?: synchronized(this) {
            instance ?: MusicCacheManager(context.applicationContext).also { instance = it }
        }
        fun available(): MusicCacheManager? = instance
    }
}
