package com.musicone

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * CDN 孪生主机容灾（学 Coda）：*.music.126.net 的主机 mN 与 mNc 是同一份内容的两个入口，
 * 某个节点慢/挂时只能等读超时再走整曲重试。这里在打开失败时把主机互换重试一次，
 * 换完仍失败按原样抛错，不改变上层失败阶梯。只介入 open：读中途断流由失败阶梯处理，
 * 而每次新 open（重新取址、整首下载）都会再过一遍本层。
 */
@UnstableApi
internal class TwinHostFallbackDataSource private constructor(
    private val upstreamFactory: DataSource.Factory,
) : DataSource {

    internal class Factory(private val upstreamFactory: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = TwinHostFallbackDataSource(upstreamFactory)
    }

    private var delegate: DataSource? = null
    private val listeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        closeQuietly()
        val first = upstreamFactory.createDataSource()
        listeners.forEach(first::addTransferListener)
        delegate = first
        try {
            return first.open(dataSpec)
        } catch (error: IOException) {
            val swapped = twinHostSpec(dataSpec) ?: throw error
            closeQuietly()
            val second = upstreamFactory.createDataSource()
            listeners.forEach(second::addTransferListener)
            delegate = second
            return second.open(swapped)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(delegate) { "TwinHostFallbackDataSource 尚未 open" }.read(buffer, offset, length)

    override fun getUri() = delegate?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = delegate?.responseHeaders ?: emptyMap()

    override fun close() = closeQuietly()

    private fun closeQuietly() {
        runCatching { delegate?.close() }
        delegate = null
    }

    private companion object {
        val TWIN_HOST = Regex("""(m\d+)(c)?\.music\.126\.net""")

        /** mN → mNc、mNc → mN；不是孪生主机形态返回 null。 */
        fun twinHostSpec(spec: DataSpec): DataSpec? {
            val host = spec.uri.host ?: return null
            val match = TWIN_HOST.matchEntire(host) ?: return null
            val swapped = if (match.groupValues[2].isEmpty()) {
                "${match.groupValues[1]}c.music.126.net"
            } else {
                "${match.groupValues[1]}.music.126.net"
            }
            return spec.buildUpon().setUri(spec.uri.buildUpon().authority(swapped).build()).build()
        }
    }
}
