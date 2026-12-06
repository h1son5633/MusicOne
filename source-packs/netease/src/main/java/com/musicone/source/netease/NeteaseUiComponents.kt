package com.musicone.source.netease

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.*
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private val images = object : LruCache<String, Bitmap>(16 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = (value.allocationByteCount / 1024).coerceAtLeast(1)
}
/** 网易云 CDN 支持 ?param=宽x高 服务端缩略图：列表与卡片只显示几百像素，原图常有上千像素、几百 KB，
 * 逐张下原图是首页封面加载慢的主因。按解码上限 maxSide 直接向 CDN 要同尺寸的缩略图，字节数降一个数量级。 */
private fun String.neteaseThumbnail(maxSide: Int): String {
    if (!contains("music.126.net") || contains("param=")) return this
    val separator = if (contains('?')) "&" else "?"
    return "$this${separator}param=${maxSide}y$maxSide"
}

/** 封面磁盘缓存上限 64MB，存 cacheDir（系统可回收），按最后访问时间淘汰。 */
private const val ARTWORK_DISK_LIMIT_BYTES = 64L * 1024 * 1024

/** 在途加载去重：一份 key 同时只跑一个完整加载任务（磁盘读/下载/解码全程），其余等待者共享结果。
 * 任务跑在独立作用域上，单个等待者取消（行滚出屏幕）不会取消共享任务；任务结束（含失败、取消）
 * 后在 invokeOnCompletion 里摘除登记，下一次调用会重新加载，失败不会让任何等待者一直挂起。 */
private val artworkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val artworkLock = Any()
private val artworkInFlight = ConcurrentHashMap<String, Deferred<Bitmap?>>()

/** 正在被读取/解码的磁盘文件名，淘汰时跳过，避免删掉正在读的文件。 */
private val artworkReading = ConcurrentHashMap.newKeySet<String>()

private fun artworkDiskDir(context: Context): File =
    File(context.cacheDir, "netease-artwork").apply { mkdirs() }

/** 磁盘文件名 = 完整内存 key（url|refreshKey|maxSide）的 SHA-256：不同图片不会误命中，
 * 同图不同尺寸/刷新代际也不会串。 */
private fun artworkDiskName(key: String): String =
    MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun decodeArtwork(bytes: ByteArray, maxSide: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide * 2) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample })
}

/** 磁盘命中：读文件解码并刷新访问时间；文件损坏（解码失败）删掉并返回 null，调用方自动回源网络。 */
private fun readArtworkDisk(dir: File, name: String, maxSide: Int): Bitmap? {
    val file = File(dir, name)
    if (!file.isFile) return null
    artworkReading.add(name)
    try {
        val bitmap = runCatching { decodeArtwork(file.readBytes(), maxSide) }.getOrNull()
        if (bitmap == null) file.delete() else file.setLastModified(System.currentTimeMillis())
        return bitmap
    } finally {
        artworkReading.remove(name)
    }
}

/** 安全写入：先写临时文件再原子改名，下载/写入中断只留下临时文件，不产生半截缓存。 */
private fun writeArtworkDisk(context: Context, dir: File, name: String, bytes: ByteArray) {
    runCatching {
        val tmp = File(dir, "$name.tmp-${System.nanoTime()}")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(File(dir, name))) tmp.delete()
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
        markArtworkDownloaded(context, name)
        trimArtworkDisk(dir, protect = name)
    }
}

/** 封面新鲜期：超过后旧图先顶上显示、后台回源换新（学 Coda 的 stale 先行），不让用户等网络。 */
private const val ARTWORK_TTL_MS = 30L * 24 * 60 * 60 * 1000

/** 跨尺寸借图时探测的标准尺寸档（与各调用点传入的 maxSide 对齐）。 */
private val ARTWORK_SIZE_TIERS = listOf(1024, 768, 640, 512, 384, 256, 192, 128, 96, 48)

/** 下载时间单独记 prefs：磁盘文件 mtime 被 LRU 当最后访问时间用，不能兼作新鲜度判断。 */
private fun artworkDownloadedAt(context: Context, name: String, file: File): Long =
    context.getSharedPreferences("netease_artwork_meta", Context.MODE_PRIVATE)
        .getLong(name, 0L).takeIf { it > 0 } ?: file.lastModified()

private fun markArtworkDownloaded(context: Context, name: String) {
    context.getSharedPreferences("netease_artwork_meta", Context.MODE_PRIVATE)
        .edit().putLong(name, System.currentTimeMillis()).apply()
}

/** 超过上限时按最后访问时间从旧到新淘汰；正在读的文件与刚写入的文件不删。 */
private fun trimArtworkDisk(dir: File, protect: String) {
    val files = dir.listFiles()?.filter { it.isFile && !it.name.contains(".tmp-") } ?: return
    var total = files.sumOf { it.length() }
    if (total <= ARTWORK_DISK_LIMIT_BYTES) return
    for (file in files.sortedBy { it.lastModified() }) {
        if (total <= ARTWORK_DISK_LIMIT_BYTES) break
        if (file.name == protect || file.name in artworkReading) continue
        val length = file.length()
        if (file.delete()) total -= length
    }
}

/** 后台回源任务（过期换新 / 跨尺寸补精确图）：与主加载分离，图已显示后可再 await 换上新图。 */
private val artworkRefreshes = ConcurrentHashMap<String, Deferred<Bitmap?>>()

private fun requestArtworkRefresh(appContext: Context, url: String, refreshKey: Int?, maxSide: Int, key: String) {
    synchronized(artworkLock) {
        if (artworkRefreshes.containsKey(key) || artworkInFlight.containsKey(key)) return
        val deferred = artworkScope.async {
            runCatchingCancellable { downloadArtwork(appContext, url, refreshKey, maxSide, key) }.getOrNull()
        }
        artworkRefreshes[key] = deferred
        deferred.invokeOnCompletion {
            synchronized(artworkLock) { if (artworkRefreshes[key] === deferred) artworkRefreshes.remove(key) }
        }
    }
}

/** 网络/本地取字节→落盘→解码→进内存缓存；主加载与后台回源共用。 */
private suspend fun downloadArtwork(appContext: Context, url: String, refreshKey: Int?, maxSide: Int, key: String): Bitmap? {
    val dir = artworkDiskDir(appContext)
    val name = artworkDiskName(key)
    val bytes = if (url.startsWith("http")) {
        val connection = URI.create(url.asNeteaseHttpsUrl().neteaseThumbnail(maxSide)).toURL().openConnection() as HttpURLConnection
        try { connection.connectTimeout = 12_000; connection.readTimeout = 25_000; connection.inputStream.use { it.readBytes() } }
        finally { connection.disconnect() }
    } else appContext.contentResolver.openInputStream(Uri.parse(url))?.use { it.readBytes() } ?: return null
    writeArtworkDisk(appContext, dir, name, bytes)
    return decodeArtwork(bytes, maxSide)?.also { images.put(key, it) }
}

/** 精确尺寸未命中时，从磁盘借其他尺寸档的缓存解码当 preview（学 Coda 的跨尺寸借图）。 */
private fun readAnySizeArtworkDisk(appContext: Context, url: String, refreshKey: Int?, maxSide: Int): Bitmap? {
    val dir = artworkDiskDir(appContext)
    for (tier in ARTWORK_SIZE_TIERS) {
        if (tier == maxSide) continue
        readArtworkDisk(dir, artworkDiskName("$url|$refreshKey|$tier"), maxSide)?.let { return it }
    }
    return null
}

/** 同步探内存缓存：组合期直接命中就零闪烁（学 Coda 的 peek 先行）。 */
internal fun peekArtworkBitmap(url: String?, refreshKey: Int?, maxSide: Int): Bitmap? {
    if (url.isNullOrBlank()) return null
    return images.get("$url|$refreshKey|$maxSide")
}

internal fun peekAnyArtworkBitmap(url: String?, refreshKey: Int?): Bitmap? {
    if (url.isNullOrBlank()) return null
    for (tier in ARTWORK_SIZE_TIERS) images.get("$url|$refreshKey|$tier")?.let { return it }
    return null
}

private suspend fun loadArtworkBitmap(appContext: Context, url: String, refreshKey: Int?, maxSide: Int): Bitmap? {
    val key = "$url|$refreshKey|$maxSide"
    images.get(key)?.let { return it }
    val task = synchronized(artworkLock) {
        artworkInFlight[key] ?: artworkScope.async {
            runCatchingCancellable {
                val dir = artworkDiskDir(appContext)
                val name = artworkDiskName(key)
                val diskBitmap = readArtworkDisk(dir, name, maxSide)
                if (diskBitmap != null) {
                    images.put(key, diskBitmap)
                    // 过期先行：旧图立刻返回显示，新鲜图后台回源、由 rememberArtworkBitmap 换上。
                    if (System.currentTimeMillis() - artworkDownloadedAt(appContext, name, File(dir, name)) > ARTWORK_TTL_MS)
                        requestArtworkRefresh(appContext, url, refreshKey, maxSide, key)
                    return@runCatchingCancellable diskBitmap
                }
                // 跨尺寸借图：精确档没缓存时先借别的档顶上，精确图后台补。
                val preview = readAnySizeArtworkDisk(appContext, url, refreshKey, maxSide)
                if (preview != null) {
                    requestArtworkRefresh(appContext, url, refreshKey, maxSide, key)
                    return@runCatchingCancellable preview
                }
                downloadArtwork(appContext, url, refreshKey, maxSide, key)
            }.getOrNull()
        }.also { deferred ->
            artworkInFlight[key] = deferred
            deferred.invokeOnCompletion {
                synchronized(artworkLock) {
                    if (artworkInFlight[key] === deferred) artworkInFlight.remove(key)
                }
            }
        }
    }
    return task.await()
}

@Composable internal fun rememberArtworkBitmap(url: String?, refreshKey: Int? = null, maxSide: Int = 640): State<Bitmap?> {
    val context = LocalContext.current
    // peek 先行：内存里已有（精确档或任意档）直接作初值，首帧不空白。
    return produceState<Bitmap?>(
        peekArtworkBitmap(url, refreshKey, maxSide) ?: peekAnyArtworkBitmap(url, refreshKey),
        url, refreshKey, maxSide,
    ) {
        if (url.isNullOrBlank()) return@produceState
        val appContext = context.applicationContext
        value = loadArtworkBitmap(appContext, url, refreshKey, maxSide) ?: value
        // 过期回源 / 跨尺寸补精确图完成后换上新图（任务在共享作用域，等待者取消不影响它）。
        val key = "$url|$refreshKey|$maxSide"
        artworkRefreshes[key]?.let { pending -> pending.await()?.let { value = it } }
    }
}
@Composable internal fun <T> musicMotion(responseMillis: Int = 320): FiniteAnimationSpec<T> =
    if (responseMillis <= 0 || LocalNeteaseReduceMotion.current) snap() else tween(responseMillis, easing = CubicBezierEasing(.2f, 0f, 0f, 1f))
internal fun musicOneUiAnnotatedString(text: String) = AnnotatedString(text)
internal object ArtworkColorSampler {
    fun sampleBitmap(bitmap: Bitmap): IntArray = IntArray(9) { index ->
        bitmap.getPixel(((index % 3 * 2 + 1) * bitmap.width / 6).coerceIn(0, bitmap.width - 1),
            ((index / 3 * 2 + 1) * bitmap.height / 6).coerceIn(0, bitmap.height - 1))
    }
}
@Composable internal fun SettingsHeader(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "返回") }
        Text(title, style = MaterialTheme.typography.titleLarge)
    }
}
@Composable internal fun AccountAvatar(account: NeteaseAccount?, size: Dp) {
    val bitmap by rememberArtworkBitmap(account?.avatarUrl, maxSide = 256)
    Box(Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap!!.asImageBitmap(), "账号头像", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Default.Person, "账号头像", Modifier.size(size * .5f))
    }
}
@Composable internal fun PlaylistSyncedArtwork(bitmap: Bitmap?, awaitingArtwork: Boolean, imageUrl: String?, start: Long, end: Long,
    mark: String, modifier: Modifier, markSize: TextUnit, shape: androidx.compose.ui.graphics.Shape, sourceKey: String) {
    Box(modifier.clip(shape).background(Brush.linearGradient(listOf(Color(start), Color(end)))), contentAlignment = Alignment.Center) {
        Crossfade(bitmap, animationSpec = musicMotion(240), label = "网易云歌单封面") { ready ->
            if (ready != null) Image(ready.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(mark, fontSize = markSize, color = Color.White) }
        }
    }
}
