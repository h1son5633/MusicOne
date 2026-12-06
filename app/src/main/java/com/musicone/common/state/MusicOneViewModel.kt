package com.musicone

import android.app.Application
import androidx.lifecycle.AndroidViewModel

/** 页面只绑定服务；清理页面不能取消服务正在执行的切歌和解析。 */
class MusicOneViewModel(application: Application) : AndroidViewModel(application) {
    val playback = MusicPlaybackRuntimeOwner.acquire(application, this)
    private val connection = SystemPlaybackConnection(application)
    private val requestConnection = connection::ensureConnected

    init {
        playback.serviceConnectionRequester = requestConnection
        // 不在创建时急切连播放服务：冷启动先出首帧，连接改由前台生命周期回调
        // （PlaybackPresentationLifecycle，首帧组合后）或首次播放意图（PlaybackSessionCoordinator）触发。
        // 桌面歌词与系统媒体通知都在服务侧，不依赖这里先行连接；服务已在后台播放时打开应用，
        // 前台回调会立即补连并接上现有会话。
    }

    override fun onCleared() {
        if (playback.serviceConnectionRequester === requestConnection) playback.serviceConnectionRequester = null
        connection.release()
        MusicPlaybackRuntimeOwner.release(this)
    }
}
