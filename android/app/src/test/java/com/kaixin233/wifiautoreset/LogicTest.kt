package com.kaixin233.wifiautoreset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 纯逻辑单元测试：覆盖免打扰跨夜、中位数建议、自适应阈值、逐秒低速判定、时段高发。 */
class LogicTest {

    @Test
    fun quietHours_sameStartEnd_isAlwaysOff() {
        assertFalse(Logic.isQuietMinute(120, 120, 120))
        assertFalse(Logic.isQuietMinute(0, 120, 120))
    }

    @Test
    fun quietHours_normalRange() {
        // 23:00(1380) ~ 07:00(420) 是跨夜，这里测普通区间 09:00~18:00
        val start = 9 * 60
        val end = 18 * 60
        assertFalse(Logic.isQuietMinute(8 * 60, start, end))
        assertTrue(Logic.isQuietMinute(9 * 60, start, end))
        assertTrue(Logic.isQuietMinute(17 * 60 + 59, start, end))
        assertFalse(Logic.isQuietMinute(18 * 60, start, end))
    }

    @Test
    fun quietHours_crossMidnight() {
        val start = 23 * 60
        val end = 7 * 60
        assertTrue(Logic.isQuietMinute(23 * 60 + 30, start, end))
        assertTrue(Logic.isQuietMinute(0, start, end))
        assertTrue(Logic.isQuietMinute(6 * 60 + 59, start, end))
        assertFalse(Logic.isQuietMinute(7 * 60, start, end))
        assertFalse(Logic.isQuietMinute(22 * 60 + 59, start, end))
    }

    @Test
    fun suggestInterval_requiresThreeSamples() {
        assertEquals(null, Logic.suggestIntervalMinutes(listOf(0L, 60 * 60_000L)))
    }

    @Test
    fun suggestInterval_medianWithTwentyPercentMargin() {
        // 三次重置间隔均为 90 分钟 → 中位数 90 分 → 90*0.8=72 → 向上取整到 75 分
        val base = 1_000_000L
        val times = listOf(
            base,
            base + 90 * 60_000L,
            base + 180 * 60_000L,
            base + 270 * 60_000L,
        )
        assertEquals(75, Logic.suggestIntervalMinutes(times))
    }

    @Test
    fun suggestInterval_filtersOutliers() {
        val base = 1_000_000L
        // 一个 1 分钟的异常间隔会被过滤，剩余 90/90 分的中位数仍为 90 → 75
        val times = listOf(
            base,
            base + 60_000L,
            base + 60_000L + 90 * 60_000L,
            base + 60_000L + 180 * 60_000L,
        )
        assertEquals(75, Logic.suggestIntervalMinutes(times))
    }

    @Test
    fun effectiveThreshold_minOfConfiguredAndBaselineRatio() {
        assertEquals(1024L, Logic.effectiveThresholdKb(1024L, 0L))
        assertEquals(1024L, Logic.effectiveThresholdKb(1024L, 3072L)) // 3072*0.4=1228 > 1024
        assertEquals(400L, Logic.effectiveThresholdKb(1024L, 1000L))  // 1000*0.4=400 < 1024
    }

    @Test
    fun burstThrottled_strictZeroTolerance() {
        // 10 秒 0 容忍：0 秒达标 + 流量达标 → 判定云控；1 秒达标 → 不判定
        assertTrue(Logic.isBurstThrottled(0, 10, 0, 3L * 1024 * 1024, 2L * 1024 * 1024))
        assertFalse(Logic.isBurstThrottled(1, 10, 0, 3L * 1024 * 1024, 2L * 1024 * 1024))
    }

    @Test
    fun burstThrottled_toleranceAllowsPeaks() {
        // 10 秒 20% 容忍：允许 2 秒达标
        assertTrue(Logic.isBurstThrottled(2, 10, 20, 3L * 1024 * 1024, 2L * 1024 * 1024))
        assertFalse(Logic.isBurstThrottled(3, 10, 20, 3L * 1024 * 1024, 2L * 1024 * 1024))
    }

    @Test
    fun burstThrottled_requiresEnoughTraffic() {
        assertFalse(Logic.isBurstThrottled(0, 10, 0, 1L * 1024 * 1024, 2L * 1024 * 1024))
    }

    @Test
    fun peakHours_sortedByCountAndFiltered() {
        val counts = List(24) { 0L }.toMutableList().also {
            it[3] = 5L   // 03 时 5 次
            it[14] = 3L  // 14 时 3 次
            it[20] = 1L  // 20 时 1 次，低于阈值
        }
        assertEquals(listOf(3, 14), Logic.peakHours(counts, 2L))
    }
}
