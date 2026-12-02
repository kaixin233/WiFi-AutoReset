package com.kaixin233.wifiautoreset

import kotlin.math.abs

/**
 * 单行贴顶悬浮窗的水平定位（纯 Kotlin，便于 JVM 单测）。
 *
 * 竖屏前摄挖孔通常在屏幕顶部正中，而贴顶窗口也水平居中，两者必然重叠。
 * 因此这里做「水平避让 + 垂直贴顶」：窗口 y 保持 0，只把 x 挪到离中心最近的
 * 非重叠位置（正中央挖孔时优先右侧，避免历史上「推到左边不居中」的观感）。
 */
object OverlayPlacement {

    data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int)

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
