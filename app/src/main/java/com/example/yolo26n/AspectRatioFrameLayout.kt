package com.example.yolo26n

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 强制固定宽高比的容器：竖屏 3:4、横屏 4:3（都是"相机的 4:3 画幅"）。
 *
 * ## 为什么需要它
 *
 * 根布局是 match_parent 的 FrameLayout，PreviewView 铺满整块屏幕。
 * 相机给的是 4:3 的横向缓冲区，`FILL_CENTER` 会把它等比放大到"铺满"：
 * 竖屏 1080×2400 上等于只显示中间那一竖条，左右各切掉一大块。
 * 叠加层的映射用的是同一套公式，所以框和色块仍然对得上，
 * 但**人看到的画面既不是 4:3，也不是全画幅**。
 *
 * ## 为什么跟着方向切 3:4 / 4:3
 *
 * MainActivity 没有锁方向。分析帧是**摆正后**的位图：
 * 竖屏时 sensor 的 640×480 被旋转 90°，实际是 480×640（3:4）；
 * 横屏时保持 640×480（4:3）。容器必须用同一个比例，
 * 否则内容宽高比与容器不一致，还是会补边或裁剪。
 *
 * 宽高比相等时，PreviewView 的 FILL_CENTER 与 FIT_CENTER 等价，
 * 叠加层 `scale = max(width/aspect, height)` 也退化成 1:1 铺满。
 *
 * 双方向都夹：横屏 2400×1080 若只按宽度算高度会溢出屏幕，所以取两侧约束的较小者。
 */
class AspectRatioFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /** 竖屏容器宽高比。0.75 = 完全不裁；越小越高、裁得越多 */
        private const val PORTRAIT_RATIO = 0.70f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)

        // 竖屏：内容是被旋转过的 3:4，但按 3:4 排会上下各留一条大黑边。
        // 这里刻意收窄到 0.70 —— 高度多出约 7%，代价是左右各裁掉约 3.3% 的视野。
        // 这是有意的取舍（用户要求"预览再大一点"），不是算错：
        // 叠加层的映射本身就是 FILL_CENTER 公式，裁多少它跟着算多少，框不会偏。
        val ratio = if (maxH >= maxW) PORTRAIT_RATIO else 4f / 3f

        var w = maxW
        var h = (w / ratio).toInt()
        if (h > maxH) {
            h = maxH
            w = (h * ratio).toInt()
        }
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
    }
}
