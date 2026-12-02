package com.kaixin233.wifiautoreset

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 单行贴顶定位（v2.18.1）：窗口整体居中 + 中间间隔撑开到挖孔宽度，
 * 使上下行文字分列摄像头两侧。验证居中、间隔计算、边界钳制与手动偏移。
 */
class OverlayPlacementTest {

    private fun centerX(
        screenW: Int,
        windowW: Int,
        manualOffsetDp: Int = 0,
        density: Float = 1f,
    ) = OverlayPlacement.compactCenterX(screenW, windowW, manualOffsetDp, density)

    private fun gap(
        windowH: Int,
        cutouts: List<OverlayPlacement.Rect>,
        gapPx: Int = 4,
        baseGapPx: Int = 4,
    ) = OverlayPlacement.compactGapPx(windowH, cutouts, gapPx, baseGapPx)

    @Test
    fun noCutout_staysCentered() {
        assertEquals(456, centerX(1000, 88))
    }

    @Test
    fun centeredCutout_doesNotShiftWindow() {
        // 窗口始终按几何居中计算，不受挖孔影响（避让改由中间间隔承担）。
        assertEquals(400, centerX(1000, 200))
        assertEquals(456, centerX(1000, 88))
    }

    @Test
    fun manualOffsetIsClampedToScreen() {
        assertEquals(912, centerX(1000, 88, manualOffsetDp = 999))
        assertEquals(0, centerX(1000, 88, manualOffsetDp = -999))
        assertEquals(500, centerX(1000, 88, manualOffsetDp = 44, density = 1f))
    }

    @Test
    fun noCutout_usesBaseGap() {
        assertEquals(4, gap(60, emptyList()))
    }

    @Test
    fun centeredCutout_expandsGapToCutoutWidth() {
        // 挖孔 460..540（宽 80），两侧各留 4px → 间隔 88。
        val cutout = OverlayPlacement.Rect(460, 0, 540, 40)
        assertEquals(88, gap(60, listOf(cutout)))
    }

    @Test
    fun gapUsesEdgeSpacing() {
        val cutout = OverlayPlacement.Rect(460, 0, 540, 40)
        assertEquals(108, gap(60, listOf(cutout), gapPx = 14))
    }

    @Test
    fun cutoutBelowWindow_doesNotAffectGap() {
        // 挖孔在屏幕底部，不与贴顶窗口高度相交。
        val cutout = OverlayPlacement.Rect(460, 500, 540, 560)
        assertEquals(4, gap(60, listOf(cutout)))
    }

    @Test
    fun multipleCutouts_spanFromLeftmostToRightmost() {
        val cutouts = listOf(
            OverlayPlacement.Rect(300, 0, 340, 30),
            OverlayPlacement.Rect(460, 0, 540, 40),
        )
        // 左 300 到右 540 共 240，两侧各 4 → 248。
        assertEquals(248, gap(60, cutouts))
    }

    @Test
    fun cutoutAtTopEdge_zeroTopStillCounts() {
        // 挖孔 top=0（贴屏幕顶）仍与窗口相交，应撑开间隔。
        val cutout = OverlayPlacement.Rect(460, 0, 540, 36)
        assertEquals(88, gap(60, listOf(cutout)))
    }
}
