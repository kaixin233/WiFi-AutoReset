package com.kaixin233.wifiautoreset

import org.junit.Assert.assertEquals
import org.junit.Test

/** UI 展示层纯逻辑单测：日志着色/筛选、时间缩写、倒计时进度、状态摘要、峰值文案。 */
class UiLogicTest {

    @Test
    fun logCategory_successFailuresAndNeutral() {
        assertEquals(Logic.LogCategory.SUCCESS, Logic.logCategory("成功"))
        assertEquals(Logic.LogCategory.SUCCESS, Logic.logCategory("重置成功"))
        assertEquals(Logic.LogCategory.SUCCESS, Logic.logCategory("已开启"))
        // 开启日志实际写入的 result 是「成功」，动作名「日志已开启」不在分类范围。
        assertEquals(Logic.LogCategory.INFO, Logic.logCategory("日志已开启"))
        assertEquals(Logic.LogCategory.FAILURE, Logic.logCategory("失败"))
        assertEquals(Logic.LogCategory.FAILURE, Logic.logCategory("重置失败：超时"))
        assertEquals(Logic.LogCategory.INFO, Logic.logCategory("已关闭"))
        assertEquals(Logic.LogCategory.INFO, Logic.logCategory("未知"))
    }

    @Test
    fun logCategory_failureWinsWhenBothWordsPresent() {
        // 形如「撤销失败（原成功）」应按失败着色，避免误导用户。
        assertEquals(Logic.LogCategory.FAILURE, Logic.logCategory("成功但撤销失败"))
    }

    @Test
    fun shortTime_fullTimestamp() {
        assertEquals("12-03 21:49", Logic.shortTime("2026-12-03 21:49:00"))
    }

    @Test
    fun shortTime_shortInputUnchanged() {
        assertEquals("--:--", Logic.shortTime("--:--"))
        assertEquals("12-03", Logic.shortTime("12-03"))
    }

    @Test
    fun countdownProgress_midpoint() {
        // 起点 0、终点 100、now=50 → 50%
        assertEquals(50, Logic.countdownProgress(50L, 0L, 100L))
        assertEquals(25, Logic.countdownProgress(25L, 0L, 100L))
    }

    @Test
    fun countdownProgress_clampedAtBothEnds() {
        assertEquals(0, Logic.countdownProgress(-10L, 0L, 100L))
        assertEquals(0, Logic.countdownProgress(0L, 0L, 100L))
        assertEquals(100, Logic.countdownProgress(100L, 0L, 100L))
        assertEquals(100, Logic.countdownProgress(999L, 0L, 100L))
    }

    @Test
    fun countdownProgress_invalidRangeIsFull() {
        assertEquals(100, Logic.countdownProgress(50L, 100L, 100L))
        assertEquals(100, Logic.countdownProgress(50L, 200L, 100L))
    }

    @Test
    fun countdownProgress_realInterval() {
        // 10:00 起、11:00 止，10:30 → 50%
        val start = 1_000_000L
        val hour = 3_600_000L
        assertEquals(50, Logic.countdownProgress(start + hour / 2, start, start + hour))
    }

    @Test
    fun statusSummary_counts() {
        assertEquals("0/4 项运行中", Logic.statusSummary(0, 4))
        assertEquals("3/4 项运行中", Logic.statusSummary(3, 4))
        assertEquals("4/4 项运行中", Logic.statusSummary(4, 4))
        assertEquals("状态未知", Logic.statusSummary(0, 0))
    }

    @Test
    fun peakText_layout() {
        assertEquals("本次峰值 ↓1.2 MB/s · ↑300 KB/s", Logic.peakText("1.2 MB/s", "300 KB/s"))
    }

    @Test
    fun backConsumedByPage_logsConsumesDashboardReleases() {
        // 日志页等子页消费返回（退回仪表盘），主页放行（退出应用）。
        // 回归锁：一旦子页分支漏判，手势返回会直接回桌面。
        assertEquals(true, Logic.backConsumedByPage(true))
        assertEquals(false, Logic.backConsumedByPage(false))
    }

    @Test
    fun speedText_enabledKeepsValueDisabledShowsPlaceholder() {
        // 开关关闭时用占位符替换真实采样值，避免残留旧数值造成「还在采样」错觉。
        assertEquals("1.2 MB/s", Logic.speedText(true, "1.2 MB/s"))
        assertEquals(Logic.SPEED_OFF_PLACEHOLDER, Logic.speedText(false, "1.2 MB/s"))
        assertEquals(Logic.SPEED_OFF_PLACEHOLDER, Logic.speedText(false, "0 B/s"))
    }

    @Test
    fun speedHintText_enabledShowsPeakDisabledShowsHint() {
        assertEquals("本次峰值 ↓1.2 MB/s · ↑300 KB/s",
            Logic.speedHintText(true, "本次峰值 ↓1.2 MB/s · ↑300 KB/s"))
        assertEquals("实时网速已关闭，开启开关后恢复采样",
            Logic.speedHintText(false, "本次峰值 ↓1.2 MB/s · ↑300 KB/s"))
    }
}
