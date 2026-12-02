package com.kaixin233.wifiautoreset

import org.junit.Assert.assertEquals
import org.junit.Test

/** 单行贴顶定位：验证居中、挖孔避让方向、边界钳制与手动偏移。 */
class OverlayPlacementTest {

    private fun x(
        screenW: Int,
        windowW: Int,
        windowH: Int,
        cutouts: List<OverlayPlacement.Rect>,
        gapPx: Int = 0,
        manualOffsetDp: Int = 0,
        density: Float = 1f,
    ) = OverlayPlacement.compactTopX(screenW, windowW, windowH, cutouts, gapPx, manualOffsetDp, density)

    @Test
    fun noCutout_staysCentered() {
        assertEquals(456, x(1000, 88, 60, emptyList()))
    }

    @Test
    fun centeredCutout_movesRightInsteadOfLeft() {
        // 挖孔 460..540 覆盖居中窗口 456..544；右侧剩余空间充足，应移到 540。
        val cutout = OverlayPlacement.Rect(460, 0, 540, 40)
        assertEquals(540, x(1000, 88, 60, listOf(cutout)))
    }

    @Test
    fun offCenterCutout_picksNearerSide() {
        // 挖孔 400..500 与居中窗口 456..544 重叠；右侧 500 比左侧 312 更接近居中位置。
        val cutout = OverlayPlacement.Rect(400, 0, 500, 40)
        assertEquals(500, x(1000, 88, 60, listOf(cutout)))
    }

    @Test
    fun gapIsRespected() {
        val cutout = OverlayPlacement.Rect(460, 0, 540, 40)
        assertEquals(554, x(1000, 88, 60, listOf(cutout), gapPx = 14))
    }

    @Test
    fun cutoutBelowWindow_doesNotAffect() {
        // 挖孔在屏幕底部，不与贴顶窗口高度相交。
        val cutout = OverlayPlacement.Rect(460, 500, 540, 560)
        assertEquals(456, x(1000, 88, 60, listOf(cutout)))
    }

    @Test
    fun cutoutNotOverlappingCenteredWindow_doesNotAffect() {
        val cutout = OverlayPlacement.Rect(10, 0, 60, 40)
        assertEquals(456, x(1000, 88, 60, listOf(cutout)))
    }

    @Test
    fun noRoomEitherSide_fallsBackToCentered() {
        // 挖孔几乎占满整屏宽，左右都放不下，退回居中而不是越界。
        val cutout = OverlayPlacement.Rect(0, 0, 1000, 40)
        assertEquals(456, x(1000, 88, 60, listOf(cutout)))
    }

    @Test
    fun manualOffsetIsClampedToScreen() {
        assertEquals(912, x(1000, 88, 60, emptyList(), manualOffsetDp = 999))
        assertEquals(0, x(1000, 88, 60, emptyList(), manualOffsetDp = -999))
        assertEquals(500, x(1000, 88, 60, emptyList(), manualOffsetDp = 44, density = 1f))
    }

    @Test
    fun multipleCutouts_avoidTheFurthestRightEdge() {
        val cutouts = listOf(
            OverlayPlacement.Rect(300, 0, 340, 30),
            OverlayPlacement.Rect(460, 0, 540, 40),
        )
        assertEquals(540, x(1000, 88, 60, cutouts))
    }
}
