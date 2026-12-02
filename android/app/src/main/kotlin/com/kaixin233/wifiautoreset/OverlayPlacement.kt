package com.kaixin233.wifiautoreset

import kotlin.math.abs

/**
 * 单行贴顶悬浮窗的水平定位（纯 Kotlin，便于 JVM 单测）。
 *
 * v2.18.1 起改为「窗口整体居中 + 文字分列挖孔两侧」：
 * 前摄挖孔通常在顶部正中，若把整个窗口右移会明显不居中。现在保持窗口水平居中，
 * 把上下行之间的间隔撑开到挖孔宽度，让「↓」落在挖孔左侧、「↑」落在右侧，
 * 既居中又不被遮挡。y 仍为 0 贴住物理屏幕顶端。
 */
object OverlayPlacement {

    data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** 居中窗口的左上角 x，叠加手动微调并钳制在屏幕内。 */
    fun compactCenterX(
        screenW: Int,
        windowW: Int,
        manualOffsetDp: Int = 0,
        density: Float = 1f,
    ): Int {
        val maxX = (screenW - windowW).coerceAtLeast(0)
        val centered = (screenW - windowW) / 2
        return (centered + (manualOffsetDp * density).toInt()).coerceIn(0, maxX)
    }

    /**
     * 计算上下行之间的间隔宽度（px），使间隔横跨顶部挖孔：
     * 返回「挖孔宽度 + 两侧各一个 gap」，无重叠挖孔时返回基础间隔。
     */
    fun compactGapPx(
        windowH: Int,
        cutouts: List<Rect>,
        gapPx: Int,
        baseGapPx: Int,
    ): Int {
        val overlapping = cutouts.filter { cutout ->
            cutout.bottom > 0 && cutout.top < windowH.coerceAtLeast(1)
        }
        if (overlapping.isEmpty()) return baseGapPx
        val left = overlapping.minOf { it.left }
        val right = overlapping.maxOf { it.right }
        return (right - left) + 2 * gapPx
    }

    /**
     * 计算贴顶窗口的左上角 x（物理屏幕坐标）。
     *
     * @param screenW 物理屏幕宽度
     * @param windowW 窗口宽度
     * @param windowH 窗口高度（贴顶时占 y = 0..windowH）
     * @param cutouts 系统报告的顶部挖孔矩形
     * @param gapPx 与挖孔之间保留的间距（px）
     * @param manualOffsetDp 用户手动微调（dp），在自动避让基础上叠加
     * @param density 屏幕密度，用于把 dp 偏移换算成 px
     */
    fun compactTopX(
        screenW: Int,
        windowW: Int,
        windowH: Int,
        cutouts: List<Rect>,
        gapPx: Int = 0,
        manualOffsetDp: Int = 0,
        density: Float = 1f,
    ): Int {
        val maxX = (screenW - windowW).coerceAtLeast(0)
        val centered = (screenW - windowW) / 2
        val base = avoidCutout(screenW, windowW, windowH, cutouts, gapPx, centered, maxX)
        val shifted = base + (manualOffsetDp * density).toInt()
        return shifted.coerceIn(0, maxX)
    }

    /** 只考虑与贴顶窗口高度有交集、且与居中位置水平重叠的挖孔。 */
    private fun avoidCutout(
        screenW: Int,
        windowW: Int,
        windowH: Int,
        cutouts: List<Rect>,
        gapPx: Int,
        centered: Int,
        maxX: Int,
    ): Int {
        val overlapping = cutouts.filter { cutout ->
            cutout.bottom > 0 && cutout.top < windowH.coerceAtLeast(1) &&
                cutout.right > centered && cutout.left < centered + windowW
        }
        if (overlapping.isEmpty()) return centered.coerceIn(0, maxX)

        val rightX = overlapping.maxOf { it.right } + gapPx
        val leftX = overlapping.minOf { it.left } - gapPx - windowW
        val candidates = buildList {
            if (rightX in 0..maxX) add(rightX)
            if (leftX in 0..maxX) add(leftX)
        }
        if (candidates.isEmpty()) return centered.coerceIn(0, maxX)
        // 离中心更近者优先；正中央挖孔两侧等距时取右侧（候选顺序即右侧在前）。
        return candidates.minBy { abs(it - centered) }
    }
}
