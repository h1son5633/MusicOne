package com.musicone

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 播放诊断日志的最小落点：同时打到 logcat 与私有目录的滚动文件，供卡死看门狗等低频事件留痕。
 * 只保留最近一份，超过上限整体重写，避免长期占用。
 */
internal object PlaybackDiagnosticsFile {
    private const val MAX_BYTES = 512L * 1024
    private val lock = Any()
    @Volatile private var file: File? = null
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        synchronized(lock) {
            if (file == null) file = File(context.applicationContext.cacheDir, "playback_diagnostics.log")
        }
    }

    fun append(tag: String, message: String, priority: Int = Log.INFO) {
        Log.println(priority, tag, message)
        val target = file ?: return
        synchronized(lock) {
            runCatching {
                if (target.length() > MAX_BYTES) target.writeText("")
                target.appendText("${stamp.format(Date())} $tag $message\n")
            }
        }
    }
}
