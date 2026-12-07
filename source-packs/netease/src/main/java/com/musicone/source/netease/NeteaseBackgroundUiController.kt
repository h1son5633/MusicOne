package com.musicone.source.netease

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch

internal class NeteaseBackgroundUiController(
    val visual: NeteaseProfileVisual,
    val hasCustomGlobal: Boolean,
    val playlistRevision: Int,
    val chooseGlobal: () -> Unit,
    val choosePlaylist: (String) -> Unit,
    val restoreGlobal: () -> Unit,
    val restorePlaylist: (String) -> Unit,
    val dialogContent: @Composable () -> Unit,
)

/** 集中管理网易云背景选择、裁剪与保存，避免平台专属状态进入应用根节点。 */
@Composable
internal fun rememberNeteaseBackgroundUiController(onChanged: () -> Unit = {}): NeteaseBackgroundUiController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 全局背景版本号读 Store 的进程内共享状态：搜索浮层等独立组合实例也能被改图动作唤醒重组，
    // 不再用本控制器实例的局部自增（从别的页面改图时局部值永远不动，浮层就会一直显示旧图）。
    val globalRevision = NeteaseProfileBackgroundStore.globalRevision
    // 歌单背景版本号同样读 Store 的共享状态（保存/清除都在 Store 内自增），本控制器不再自维护。
    val playlistRevision = NeteaseProfileBackgroundStore.playlistRevision
    var pendingTarget by remember { mutableStateOf<NeteaseBackgroundTarget?>(null) }
    var cropRequest by remember { mutableStateOf<NeteaseBackgroundCropRequest?>(null) }
    val customGlobal = remember(globalRevision) {
        NeteaseProfileBackgroundStore.currentUri(context)
    }
    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        cropRequest = uri?.let { selected ->
            pendingTarget?.let { target -> NeteaseBackgroundCropRequest(selected, target) }
        }
        pendingTarget = null
    }
    val visual = rememberNeteaseProfileVisual(
        customBackgroundUri = customGlobal,
        customBackgroundRevision = globalRevision,
    )
    val choose: (NeteaseBackgroundTarget) -> Unit = { target ->
        pendingTarget = target
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    val restore: (NeteaseBackgroundTarget) -> Unit = { target ->
        // 「恢复默认背景」= 删光全部自定义背景缓存（全局 + 全部歌单专属 + 残留临时文件）；
        // 单个歌单的「恢复全局背景」仍只删该歌单一份。版本号自增统一在 Store 内完成。
        val cleared = if (target == NeteaseBackgroundTarget.Global) {
            NeteaseProfileBackgroundStore.clearAll(context.applicationContext)
        } else {
            NeteaseProfileBackgroundStore.clear(context.applicationContext, target)
        }
        if (cleared) {
            onChanged()
            val message = if (target == NeteaseBackgroundTarget.Global) "已恢复默认背景" else "已恢复全局背景"
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    return NeteaseBackgroundUiController(
        visual = visual,
        hasCustomGlobal = customGlobal != null,
        playlistRevision = playlistRevision,
        chooseGlobal = { choose(NeteaseBackgroundTarget.Global) },
        choosePlaylist = { choose(NeteaseBackgroundTarget.Playlist(it)) },
        restoreGlobal = { restore(NeteaseBackgroundTarget.Global) },
        restorePlaylist = { restore(NeteaseBackgroundTarget.Playlist(it)) },
        dialogContent = {
            cropRequest?.let { request ->
                NeteaseBackgroundCropDialog(
                    request = request,
                    onDismiss = { cropRequest = null },
                    onConfirm = { bitmap, selection ->
                        cropRequest = null
                        scope.launch {
                            val saved = NeteaseProfileBackgroundStore.saveCrop(
                                context.applicationContext,
                                request.target,
                                bitmap,
                                selection,
                            )
                            if (saved) {
                                onChanged()
                                // 全局/歌单版本号都已由 Store.saveCrop 统一自增。
                                Toast.makeText(context, "背景已更新", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "这张图片无法读取", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                )
            }
        },
    )
}
