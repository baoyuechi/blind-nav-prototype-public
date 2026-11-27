package com.example.yolo26n

/**
 * 一个检测结果。坐标是「摆正后的整帧图像」上的归一化 xyxy（0..1），
 * 绘制时由 OverlayView 再映射到 View 坐标。
 */
data class Detection(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val score: Float,
    val cls: Int
)

/** 单帧结果 + 三个阶段耗时（毫秒，浮点以便看小数） */
class FrameResult(
    val detections: List<Detection>,
    val preMs: Float,
    val inferMs: Float,
    val postMs: Float
)
