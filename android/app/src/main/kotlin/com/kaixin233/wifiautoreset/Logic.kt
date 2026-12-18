package com.kaixin233.wifiautoreset

import java.util.Locale

/**
 * 纯逻辑判定函数：不依赖 Android / Context，便于 JVM 单元测试。
 * SmartScheduler / SmartReceiver 复用这里的实现，避免「界面逻辑」与「测试断言」两套代码漂移。
 */
object Logic {

    /**
     * 免打扰时段判定（支持跨夜）。
     * @param minute 当前时刻的分钟数（0~1439）
     * @return 是否处于免打扰；start == end 表示未设置，恒 false
     */
    fun isQuietMinute(minute: Int, start: Int, end: Int): Boolean {
        if (start == end) return false
        return if (start < end) minute in start until end else minute >= start || minute < end
    }

    /**
     * 自学习周期建议：取重置间隔中位数留 20% 余量，向上取整到 5 分钟。
     * @param timesMs 重置时间列表（毫秒），至少需要 3 个
     * @return 建议分钟数，样本不足返回 null
     */
    fun suggestIntervalMinutes(
        timesMs: List<Long>,
        minGapMs: Long = 5 * 60_000L,
        maxGapMs: Long = 24 * 60 * 60_000L,
        minInterval: Int = 5,
        maxInterval: Int = 1440,
    ): Int? {
        val sorted = timesMs.filter { it > 0L }.sorted()
        if (sorted.size < 3) return null
        val gaps = sorted.zipWithNext { a, b -> b - a }
            .filter { it >= minGapMs && it <= maxGapMs }
        if (gaps.isEmpty()) return null
        val median = gaps.sorted()[gaps.size / 2]
        val minutes = Math.ceil(median * 0.8 / (5 * 60_000L)).toInt() * 5
        return minutes.coerceIn(minInterval, maxInterval)
    }

    /**
     * 自适应阈值：正常基线 × 比例，与设定值取较小者。
     * @return 生效阈值（KB/s）；基线 <= 0 时返回设定值
     */
    fun effectiveThresholdKb(configuredKb: Long, baselineKb: Long, ratio: Double = 0.4): Long {
        if (baselineKb <= 0L) return configuredKb
        return minOf(configuredKb, (baselineKb * ratio).toLong())
    }

    /**
     * 逐秒采样低速判定：达标秒数不超过容忍比例、且累计流量达标，才确认云控。
     */
    fun isBurstThrottled(
        peakSeconds: Int,
        totalSeconds: Int,
        tolerancePercent: Int,
        accumulatedBytes: Long,
        minBytes: Long,
    ): Boolean {
        if (totalSeconds <= 0) return false
        val allowedPeaks = totalSeconds * tolerancePercent / 100.0
        if (peakSeconds > allowedPeaks) return false
        return accumulatedBytes >= minBytes
    }

    /**
     * 限速时段高发判定：某小时出现次数达到阈值即纳入。
     */
    fun peakHours(hourCounts: List<Long>, minCount: Long = 2): List<Int> =
        hourCounts.mapIndexed { hour, count -> hour to count }
            .filter { it.second >= minCount }
            .sortedByDescending { it.second }
            .map { it.first }

    /** 单行悬浮窗宽度测量占位数值，须不短于 compactSpeed 的任何输出。 */
    const val COMPACT_WIDTH_PROBE = "888.8M"

    /** 紧凑速度文本（纯 JVM，可单测）：如 12M / 999K / 0，最长 5 字符。 */
    fun compactSpeed(bytes: Long): String = when {
        bytes <= 0 -> "0"
        bytes < 1024 -> bytes.toString()
        bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.0fK", bytes / 1024.0)
        bytes >= 10 * 1024 * 1024 -> String.format(Locale.ROOT, "%.0fM", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.ROOT, "%.1fM", bytes / (1024.0 * 1024.0))
    }

    /** 占位文本能否覆盖某速度的紧凑输出，供单元测试断言防止上行被裁回归。 */
    fun compactProbeCovers(bytes: Long): Boolean =
        compactSpeed(bytes).length <= COMPACT_WIDTH_PROBE.length

    /** 日志结果分类：成功 / 失败 / 中性。日志页着色与筛选共用，避免字符串匹配散落多处。 */
    enum class LogCategory { SUCCESS, FAILURE, INFO }

    fun logCategory(result: String): LogCategory = when {
        result.contains("失败") -> LogCategory.FAILURE
        result.contains("成功") || result == "已开启" -> LogCategory.SUCCESS
        else -> LogCategory.INFO
    }

    /** 日志行时间缩写：「2026-12-03 21:49:00」→「12-03 21:49」，为操作名腾出横向空间。 */
    fun shortTime(time: String): String =
        if (time.length >= 14) time.substring(5, 16) else time

    /**
     * 周期倒计时进度百分比（0~100）。
     * lastReset 为周期起点、next 为下次执行时刻；now 落在区间内时按经过比例，
     * 越界钳制到两端，防止时钟回拨或闹钟漂移导致进度条越界 / 倒退。
     */
    fun countdownProgress(now: Long, lastReset: Long, next: Long): Int {
        val total = next - lastReset
        if (total <= 0L) return 100
        val elapsed = now - lastReset
        return (elapsed * 100 / total).toInt().coerceIn(0, 100)
    }

    /** 运行状态摘要：n 项启用时返回「n/total 项运行中」，供工具栏副标题使用。 */
    fun statusSummary(activeCount: Int, total: Int): String =
        if (total <= 0) "状态未知" else "$activeCount/$total 项运行中"

    /** 峰值行文案：本次会话内上下行峰值，单位沿用 Utils.formatSpeed 传入的字符串。 */
    fun peakText(down: String, up: String): String = "本次峰值 ↓$down · ↑$up"

    /**
     * 返回手势的归属判断：在日志页时消费返回并退回仪表盘，否则把返回交还系统退出应用。
     * 抽成纯函数供 OnBackInvokedCallback 与 onBackPressed 两条返回通路共用，
     * 并用单元测试锁定「子页消费、主页放行」语义，防止其中一条通路漏改再次回桌面。
     */
    fun backConsumedByPage(onSubPage: Boolean): Boolean = onSubPage

    /** 实时网速关闭时的占位符：避免显示残留的旧采样值造成「还在跑」的错觉。 */
    const val SPEED_OFF_PLACEHOLDER = "—"

    /** 网速卡数值：关闭时统一返回占位符，开启时用真实采样值。 */
    fun speedText(enabled: Boolean, formatted: String): String =
        if (enabled) formatted else SPEED_OFF_PLACEHOLDER

    /** 网速卡副文案：关闭时给出明确提示，开启时返回峰值行。 */
    fun speedHintText(enabled: Boolean, peakText: String): String =
        if (enabled) peakText else "实时网速已关闭，开启开关后恢复采样"
}
