package com.example.yolo26n

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.util.Locale

/**
 * 检测框绘制。OverlayView（屏幕上）和 SnapshotSaver（存盘图上）共用这一份，
 * 保证「看到的」和「存下来的」在框位置、颜色、标签格式上完全一致——
 * 两处各写一份的话，改了阈值或配色之后一定会漂。
 *
 * 坐标换算交给调用方：屏幕上是 FILL_CENTER 裁剪后的映射，存盘图上是整帧直接映射，
 * 两者只差 (offX, offY, scaleX, scaleY) 四个参数。
 */
internal class BoxRenderer {

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val rect = RectF()

    /**
     * @param offX/offY   目标坐标系里的原点偏移（像素）
     * @param scaleX/scaleY 归一化坐标 -> 目标像素的缩放（srcAspect*scale 与 scale）
     * @param strokePx    描边宽度（像素）
     * @param textPx      标签字号（像素）
     * @param suffixes    与 detections 等长的附加文本（屏幕上是米制距离，存盘图不传）
     */
    fun draw(
        canvas: Canvas,
        detections: List<Detection>,
        offX: Float,
        offY: Float,
        scaleX: Float,
        scaleY: Float,
        strokePx: Float,
        textPx: Float,
        suffixes: List<String>? = null
    ) {
        if (detections.isEmpty()) return

        boxPaint.strokeWidth = strokePx
        textPaint.textSize = textPx
        val textH = textPx * 1.4f

        for ((i, d) in detections.withIndex()) {
            // cls 可能超出配色表（换类别数的模型），越界时退回白色而不是崩
            val color = if (d.cls in CocoLabels.COLORS.indices) CocoLabels.COLORS[d.cls] else Color.WHITE
            val name = CocoLabels.NAMES.getOrElse(d.cls) { "#${d.cls}" }

            rect.set(
                offX + d.x1 * scaleX,
                offY + d.y1 * scaleY,
                offX + d.x2 * scaleX,
                offY + d.y2 * scaleY
            )
            boxPaint.color = color
            canvas.drawRect(rect, boxPaint)

            val extra = suffixes?.getOrNull(i).orEmpty()
            val label = String.format(Locale.US, "%s %.2f", name, d.score) +
                if (extra.isNotEmpty()) "  $extra" else ""
            val labelW = textPaint.measureText(label) + textH * 0.4f
            val top = if (rect.top >= textH) rect.top - textH else rect.top
            labelPaint.color = color
            canvas.drawRect(rect.left, top, rect.left + labelW, top + textH, labelPaint)
            canvas.drawText(label, rect.left + textH * 0.2f, top + textH * 0.78f, textPaint)
        }
    }
}
