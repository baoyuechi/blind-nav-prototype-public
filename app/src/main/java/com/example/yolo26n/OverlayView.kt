package com.example.yolo26n

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * 叠加层。两件事：画走廊分割的色块（在下），画检测框与距离文字（在上）。
 * 只负责把归一化坐标映射到 PreviewView 的实际显示区域。
 *
 * PreviewView 用 FILL_CENTER（默认），所以这里用同样的规则反算：
 * 等比放大到铺满，超出的部分被裁掉。前提是 Preview 与分析流的宽高比一致
 * （MainActivity 里两者都锁 4:3），否则横向/纵向会有系统性偏移。
 *
 * 分割掩码本身是 128×128 的小图，放大到显示区域由 FILTER_BITMAP_FLAG 处理；
 * 它带自己的 alpha，不要在这里再乘一遍。
 *
 * 实际的画框动作在 [BoxRenderer] 里，与存盘图共用一份实现。
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var detections: List<Detection> = emptyList()
    private var suffixes: List<String> = emptyList()
    private var srcAspect = 0f // 摆正后图像 width / height
    private var mask: Bitmap? = null

    private val density = resources.displayMetrics.density
    private val renderer = BoxRenderer()
    // 掩码本身是不透明色，透明感由 Paint 的 alpha 给——Canvas 假定位图是预乘 alpha，
    // 直接在颜色里写 alpha 会偏亮
    private val maskPaint = Paint().apply { alpha = 150; isFilterBitmap = true }
    private val dst = RectF()
    private val srcRect = Rect()

    fun update(
        dets: List<Detection>,
        srcWidth: Int,
        srcHeight: Int,
        space: List<String> = emptyList(),
        maskBitmap: Bitmap? = null
    ) {
        detections = dets
        suffixes = space
        mask = maskBitmap
        srcAspect = srcWidth.toFloat() / srcHeight
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (srcAspect <= 0f) return

        val scale = max(width / srcAspect, height.toFloat())
        val offX = (width - srcAspect * scale) / 2f
        val offY = (height - scale) / 2f

        // 先铺分割色块，再压检测框——框必须看得见
        mask?.let { bmp ->
            dst.set(offX, offY, offX + srcAspect * scale, offY + scale)
            // **必须传显式 src 矩形**：`drawBitmap(bmp, null, dst, paint)` 的 null-src
            // 快速路径在小米 13 上会把 97% 透明的掩码画成整屏紫（实测，非推测）。
            canvas.drawBitmap(bmp, srcRect.also { it.set(0, 0, bmp.width, bmp.height) }, dst, maskPaint)
        }

        if (detections.isEmpty()) return
        renderer.draw(
            canvas, detections,
            offX, offY,
            srcAspect * scale, scale,
            strokePx = 3f * density,
            textPx = 11f * density,
            suffixes = suffixes
        )
    }
}
