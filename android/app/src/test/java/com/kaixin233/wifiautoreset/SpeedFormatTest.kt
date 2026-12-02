package com.kaixin233.wifiautoreset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 悬浮窗速度格式化与宽度占位测试：确保上行/下行文本都不会被固定窗口宽度裁切。 */
class SpeedFormatTest {

    @Test
    fun compactProbe_coversAllRanges() {
        val samples = listOf(
            0L,
            1L,
            999L,
            1023L,
            1024L,
            512 * 1024L,
            1023 * 1024L,
            1024 * 1024L,
            12 * 1024 * 1024L,
            99 * 1024 * 1024L,
            999 * 1024 * 1024L,
        )
        samples.forEach { bytes ->
            assertTrue(
                "占位文本应覆盖 ${Logic.compactSpeed(bytes)}（$bytes B/s）",
                Logic.compactProbeCovers(bytes),
            )
        }
    }

    @Test
    fun compactProbe_lengthIsSix() {
        assertEquals(6, Logic.COMPACT_WIDTH_PROBE.length)
    }

    @Test
    fun compactSpeed_matchesExpected() {
        assertEquals("0", Logic.compactSpeed(0L))
        assertEquals("999", Logic.compactSpeed(999L))
        assertEquals("1K", Logic.compactSpeed(1024L))
        assertEquals("12M", Logic.compactSpeed(12 * 1024 * 1024L))
        assertEquals("1.5M", Logic.compactSpeed((1.5 * 1024 * 1024).toLong()))
    }
}
