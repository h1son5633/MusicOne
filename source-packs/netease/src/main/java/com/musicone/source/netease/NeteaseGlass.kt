package com.musicone.source.netease

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 包内玻璃填充：宿主的 MusicOneBackdropGlass 靠宿主根层快照采样，包拿不到；
 * 但全局背景图本来就由包的 Store 管理、位图在 visual 手里，于是包自己采样——
 * 把背景图缩略 + 软件模糊（向宿主玻璃的 18dp 看齐）后，按按钮在窗口中的位置、
 * 用与页面背景相同的 Crop 变换对齐绘制，再压一层与原配方同系的罩色。
 * 没有自定义背景图（visual.bitmap == null）时调用方不要用本填充，回退原半透配方。
 */
@Composable
internal fun NeteaseGlassFill(
    visual: NeteaseProfileVisual,
    shape: Shape,
    tintColor: Color,
    modifier: Modifier = Modifier,
) {
    val blurred by rememberBlurredBackgroundBitmap(visual.bitmap)
    var windowRect by remember { mutableStateOf(Rect.Zero) }
    val context = LocalContext.current
    Box(modifier.clip(shape).onGloballyPositioned { windowRect = it.boundsInWindow() }) {
        val sample = blurred
        if (sample != null) {
            val metrics = context.resources.displayMetrics
            Canvas(Modifier.fillMaxSize()) {
                val rect = windowRect
                if (rect.width > 0f && rect.height > 0f && metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    val winW = metrics.widthPixels.toFloat()
                    val winH = metrics.heightPixels.toFloat()
                    // 与页面背景一致的 Crop 铺满变换：整窗位图居中裁剪，按钮只负责把
                    // 自己窗口位置处的那一块平移回来。样本已模糊，像素级误差不可见。
                    val scale = max(winW / sample.width, winH / sample.height)
                    val dispW = sample.width * scale
                    val dispH = sample.height * scale
                    translate(
                        left = (winW - dispW) / 2f - rect.left,
                        top = (winH - dispH) / 2f - rect.top,
                    ) {
                        drawImage(
                            image = sample.asImageBitmap(),
                            dstSize = IntSize(dispW.roundToInt(), dispH.roundToInt()),
                        )
                    }
                }
            }
        }
        Box(Modifier.fillMaxSize().background(tintColor))
    }
}

/** 背景位图 → 缩略模糊样本（IO 线程生成，位图实例变化时才重算，不逐帧处理）。 */
@Composable
private fun rememberBlurredBackgroundBitmap(bitmap: Bitmap?): State<Bitmap?> {
    val context = LocalContext.current
    val density = LocalDensity.current
    return produceState<Bitmap?>(null, bitmap) {
        val source = bitmap
        if (source == null) {
            value = null
            return@produceState
        }
        val windowWidth = context.resources.displayMetrics.widthPixels
        val fullRadiusPx = with(density) { 18.dp.toPx() }
        value = withContext(Dispatchers.IO) { blurredBackgroundSample(source, windowWidth, fullRadiusPx) }
    }
}

private fun blurredBackgroundSample(source: Bitmap, windowWidthPx: Int, fullRadiusPx: Float): Bitmap? =
    runCatching {
        val maxSide = 256
        val largest = max(source.width, source.height)
        val thumb = if (largest > maxSide) {
            val ratio = maxSide.toFloat() / largest
            Bitmap.createScaledBitmap(
                source,
                (source.width * ratio).roundToInt().coerceAtLeast(1),
                (source.height * ratio).roundToInt().coerceAtLeast(1),
                true,
            )
        } else source.copy(Bitmap.Config.ARGB_8888, false)
        // 全屏 18dp 模糊换算到缩略图坐标：半径按 缩略宽/窗口宽 等比缩小。
        val radius = (fullRadiusPx * thumb.width / windowWidthPx.coerceAtLeast(1))
            .roundToInt().coerceIn(1, 48)
        val blurred = softwareBoxBlur(thumb, radius)
        if (thumb !== blurred) thumb.recycle()
        blurred
    }.getOrNull()

/** 三次盒式模糊近似高斯；输入位图不修改，返回新位图。 */
private fun softwareBoxBlur(source: Bitmap, radius: Int): Bitmap {
    if (radius <= 0) return source
    val width = source.width
    val height = source.height
    var pixels = IntArray(width * height)
    source.getPixels(pixels, 0, width, 0, 0, width, height)
    repeat(3) {
        pixels = boxBlurPass(pixels, width, height, radius, horizontal = true)
        pixels = boxBlurPass(pixels, width, height, radius, horizontal = false)
    }
    val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    result.setPixels(pixels, 0, width, 0, 0, width, height)
    return result
}

private fun boxBlurPass(pixels: IntArray, width: Int, height: Int, radius: Int, horizontal: Boolean): IntArray {
    val out = IntArray(pixels.size)
    val window = 2 * radius + 1
    val lines = if (horizontal) height else width
    val length = if (horizontal) width else height
    for (line in 0 until lines) {
        fun pixelAt(index: Int): Int {
            val clamped = index.coerceIn(0, length - 1)
            return if (horizontal) pixels[line * width + clamped] else pixels[clamped * width + line]
        }
        var a = 0
        var r = 0
        var g = 0
        var b = 0
        for (i in -radius..radius) {
            val p = pixelAt(i)
            a += p ushr 24 and 0xFF
            r += p ushr 16 and 0xFF
            g += p ushr 8 and 0xFF
            b += p and 0xFF
        }
        for (x in 0 until length) {
            val value = ((a / window) shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
            if (horizontal) out[line * width + x] = value else out[x * width + line] = value
            val leaving = pixelAt(x - radius)
            val entering = pixelAt(x + radius + 1)
            a += (entering ushr 24 and 0xFF) - (leaving ushr 24 and 0xFF)
            r += (entering ushr 16 and 0xFF) - (leaving ushr 16 and 0xFF)
            g += (entering ushr 8 and 0xFF) - (leaving ushr 8 and 0xFF)
            b += (entering and 0xFF) - (leaving and 0xFF)
        }
    }
    return out
}
