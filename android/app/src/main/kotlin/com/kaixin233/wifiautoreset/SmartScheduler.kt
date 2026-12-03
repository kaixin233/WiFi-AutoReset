package com.kaixin233.wifiautoreset

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 智能策略调控：默认以「上下行合计 < 1 MB/s」判定云控限速，
 * 且在大流量应用前台、亮屏时逐秒确认没有超过容忍比例的秒数达到阈值，才判定被云控。
 *
 * 三道安全闸门：
 * 1. 仅在 MiFi-281F（固件指纹 realm=Highwmg，可选 BSSID 绑定）下检测与重置，其它 WiFi 完全不介入；
 * 2. 重置后保护期 + 成效核验，连续无效则指数退避；
 * 3. 逐秒采样要求大流量应用前台且确有流量，避免后台低流量误判。
 *
 * 采样用非精确闹钟 + 内核计数器差值，无常驻轮询；设备指纹探测带缓存。
 */
object SmartScheduler {
    const val ACTION_SAMPLE = "com.kaixin233.wifiautoreset.ACTION_SMART_SAMPLE"
    const val ACTION_VERIFY = "com.kaixin233.wifiautoreset.ACTION_SMART_VERIFY"
    const val ACTION_BURST = "com.kaixin233.wifiautoreset.ACTION_SMART_BURST"
    const val ACTION_CHECK = "com.kaixin233.wifiautoreset.ACTION_SMART_CHECK"
    const val ACTION_FINAL = "com.kaixin233.wifiautoreset.ACTION_SMART_FINAL"
    const val ACTION_CANCEL = "com.kaixin233.wifiautoreset.ACTION_SMART_CANCEL"

    /** 默认限速阈值：上下行合计 1 MB/s。 */
    const val DEFAULT_LOW_KB = 1024L
    /** 有效窗口：2 分钟内至少 10 MB 流量，排除待机与轻浏览。 */
    const val VALID_WINDOW_BYTES = 10L * 1024L * 1024L
    /** 恢复判定：1.5 MB/s。 */
    const val RECOVER_BYTES_PER_SEC = 1536L * 1024L
    /** 判定为空闲的低流量门槛：30 KB/s。 */
    const val IDLE_BYTES_PER_SEC = 30L * 1024L
    /** 逐秒采样时，至少要有 2 MB 流量才认为是真的在大流量使用。 */
    const val BURST_MIN_BYTES = 2L * 1024L * 1024L

    const val SAMPLE_INTERVAL_MS = 2 * 60_000L
    const val VERIFY_DELAY_MS = 30_000L
    const val CHECK_INTERVAL_MS = 30_000L
    const val USER_DELAY_MS = 10_000L
    /** 默认保护期：30 分钟。 */
    const val DEFAULT_PROTECT_MINUTES = 30
    const val MAX_COOLDOWN_MS = 12 * 60 * 60_000L
    const val MAX_INVALID_STREAK = 5
    const val MAX_WAIT_MS = 15 * 60_000L
    const val DEFAULT_DAILY_LIMIT = 3
    /** 设备指纹缓存：命中时 15 分钟；未命中时 2 分钟，便于设备重启后快速恢复。 */
    const val TARGET_TTL_MS = 15 * 60_000L
    const val TARGET_FAIL_TTL_MS = 2 * 60_000L
    /** 自学习保留最近 10 次重置时间。 */
    const val MAX_RESET_HISTORY = 10

    /** 可选项：限速阈值 KB/s、持续低速秒数、保护期分钟、每日上限、峰值容忍百分比。 */
    val THRESHOLD_OPTIONS = longArrayOf(512L, 1024L, 2048L, 3072L)
    val BURST_SECONDS_OPTIONS = intArrayOf(5, 10, 20, 30, 60, 120)
    val PROTECT_MINUTES_OPTIONS = intArrayOf(15, 30, 60, 120)
    val DAILY_LIMIT_OPTIONS = intArrayOf(1, 2, 3, 5, 8)
    val PEAK_TOLERANCE_OPTIONS = intArrayOf(0, 10, 20, 30)

    private const val REQ_SAMPLE = 2101
    private const val REQ_VERIFY = 2102
    private const val REQ_CHECK = 2103
    private const val REQ_FINAL = 2104
    private const val REQ_CANCEL = 2105
    private const val REQ_BURST = 2106

    const val KEY_SMART_ENABLED = "smart_enabled"
    const val KEY_LAST_TOTAL = "smart_last_total"
    const val KEY_LAST_AT = "smart_last_at"
    const val KEY_LOW_STREAK = "smart_low_streak"
    const val KEY_SUSPECT_SINCE = "smart_suspect_since"
    const val KEY_CHECK_TOTAL = "smart_check_total"
    const val KEY_CHECK_AT = "smart_check_at"
    const val KEY_DAILY_COUNT = "smart_daily_count"
    const val KEY_DAILY_DAY = "smart_daily_day"
    const val KEY_PENDING_RESET = "smart_pending_reset"
    const val KEY_LAST_SMART_RESET = "smart_last_reset_at"
    const val KEY_INVALID_STREAK = "smart_invalid_streak"
    const val KEY_PROTECT_UNTIL = "smart_protect_until"
    const val KEY_VERIFY_PENDING = "smart_verify_pending"
    const val KEY_TARGET_OK = "smart_target_ok"
    const val KEY_TARGET_AT = "smart_target_at"

    // 细粒度设置
    const val KEY_LOW_KB = "smart_low_kb"
    const val KEY_BURST_SECONDS = "smart_burst_seconds"
    const val KEY_PROTECT_MINUTES = "smart_protect_minutes"
    const val KEY_DAILY_LIMIT = "smart_daily_limit"
    const val KEY_HEAVY_ONLY = "smart_heavy_only"
    const val KEY_SKIP_SCREEN_OFF = "smart_skip_screenoff"
    const val KEY_NOTIFY_DETECT = "smart_notify_detect"
    const val KEY_CONFIRM_UNDO = "smart_confirm_undo"
    const val KEY_HEAVY_PACKAGES = "smart_heavy_packages"
    const val KEY_USAGE_HINT_SHOWN = "smart_usage_hint_shown"

    // 逐秒检测进度（仪表盘实时展示）
    const val KEY_BURST_STEP = "smart_burst_step"
    const val KEY_BURST_TARGET = "smart_burst_target"
    const val KEY_BURST_PEAKS = "smart_burst_peaks"

    // 峰值容忍、自学习、设备绑定、免打扰
    const val KEY_PEAK_TOLERANCE = "smart_peak_tolerance"
    const val KEY_RESET_HISTORY = "smart_reset_history"
    const val KEY_BOUND_BSSID = "smart_bound_bssid"
    const val KEY_BOUND_SSID = "smart_bound_ssid"
    const val KEY_DND_ENABLED = "smart_dnd_enabled"
    const val KEY_DND_START_MIN = "smart_dnd_start_min"
    const val KEY_DND_END_MIN = "smart_dnd_end_min"

    // 自适应阈值：基于保护期后实测正常速率，动态收紧限速判定
    const val KEY_ADAPTIVE = "smart_adaptive"
    /** 正常速率基线样本（KB/s，逗号分隔，最近若干次）。 */
    const val KEY_BASELINE_SAMPLES = "smart_baseline_samples"
    /** 基线占正常速率的比例：阈值取 min(设定值, 基线×0.4)。 */
    const val ADAPTIVE_RATIO = 0.4
    /** 最多保留 6 个基线样本。 */
    const val MAX_BASELINE_SAMPLES = 6

    // 限速时段学习：记录每次确认限速的小时（0-23），共 24 个计数
    const val KEY_SLOW_HOURS = "smart_slow_hours"
    /** 某小时至少出现这么多次限速才纳入高发时段建议。 */
    const val SLOW_HOUR_MIN_COUNT = 2

    /** 下次采样检测时间（毫秒），供仪表盘显示倒计时。 */
    const val KEY_NEXT_SAMPLE_AT = "smart_next_sample_at"

    fun prefs(context: Context) = AlarmScheduler.prefs(context)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SMART_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SMART_ENABLED, enabled).apply()
    }

    private fun intPref(context: Context, key: String, default: Int): Int =
        prefs(context).getInt(key, default)

    /** 当前限速阈值（字节/秒）。开启自适应时取 min(设定值, 正常基线×0.4)。 */
    fun lowBytesPerSec(context: Context): Long {
        val configured = prefs(context).getLong(KEY_LOW_KB, DEFAULT_LOW_KB).coerceIn(128L, 8192L) * 1024L
        if (!adaptive(context)) return configured
        val baseline = baselineBytesPerSec(context)
        return Logic.effectiveThresholdKb(
            configured / 1024L,
            baseline / 1024L,
            ADAPTIVE_RATIO,
        ) * 1024L
    }

    fun lowKb(context: Context): Long = lowBytesPerSec(context) / 1024L

    /** 是否启用自适应阈值，默认关闭（需真实基线样本才生效）。 */
    fun adaptive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ADAPTIVE, false)

    /** 记录一次保护期末实测的正常速率作为基线样本。 */
    fun noteBaseline(context: Context, rateBytesPerSec: Long) {
        if (rateBytesPerSec <= 0L) return
        val kb = (rateBytesPerSec / 1024L).coerceIn(128L, 10240L)
        val samples = baselineSamples(context).toMutableList()
        samples.add(kb)
        while (samples.size > MAX_BASELINE_SAMPLES) samples.removeAt(0)
        prefs(context).edit().putString(KEY_BASELINE_SAMPLES, samples.joinToString(",")).apply()
    }

    private fun baselineSamples(context: Context): List<Long> {
        val raw = prefs(context).getString(KEY_BASELINE_SAMPLES, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.split(",").mapNotNull { it.trim().toLongOrNull() }.filter { it > 0 }
    }

    /** 正常速率基线（字节/秒），取样本中位数，避免单次异常拉偏。 */
    fun baselineBytesPerSec(context: Context): Long {
        val samples = baselineSamples(context).sorted()
        if (samples.isEmpty()) return 0L
        val median = if (samples.size % 2 == 1) samples[samples.size / 2]
        else (samples[samples.size / 2 - 1] + samples[samples.size / 2]) / 2
        return median * 1024L
    }

    /** 供仪表盘显示基线（KB/s），0 表示尚无样本。 */
    fun baselineKb(context: Context): Long = baselineBytesPerSec(context) / 1024L

    /** 当前实际生效阈值的说明文本。 */
    fun thresholdText(context: Context): String {
        val configured = prefs(context).getLong(KEY_LOW_KB, DEFAULT_LOW_KB).coerceIn(128L, 8192L)
        val effective = lowKb(context)
        return if (adaptive(context) && effective < configured) {
            "阈值 $effective KB/s（自适应，设定 $configured）"
        } else {
            "阈值 $configured KB/s"
        }
    }

    fun burstSeconds(context: Context): Int =
        intPref(context, KEY_BURST_SECONDS, 10).coerceIn(5, 120)

    fun protectMinutes(context: Context): Int =
        intPref(context, KEY_PROTECT_MINUTES, DEFAULT_PROTECT_MINUTES).coerceIn(5, 240)

    fun protectMs(context: Context): Long = protectMinutes(context) * 60_000L

    fun dailyLimit(context: Context): Int =
        intPref(context, KEY_DAILY_LIMIT, DEFAULT_DAILY_LIMIT).coerceIn(1, 8)

    /** 逐秒检测允许的"达标秒数"百分比，默认 0（零容忍）。 */
    fun peakTolerance(context: Context): Int =
        intPref(context, KEY_PEAK_TOLERANCE, 0).coerceIn(0, 50)

    fun heavyOnly(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HEAVY_ONLY, true)

    fun skipScreenOff(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SKIP_SCREEN_OFF, true)

    fun notifyDetect(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NOTIFY_DETECT, true)

    fun confirmUndo(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CONFIRM_UNDO, true)

    fun heavyPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_HEAVY_PACKAGES, emptySet()) ?: emptySet()

    fun setHeavyPackages(context: Context, packages: Set<String>) {
        prefs(context).edit().putStringSet(KEY_HEAVY_PACKAGES, packages).apply()
    }

    /** 写入逐秒检测进度：当前秒 / 目标秒 / 达标秒数。 */
    fun setBurstProgress(context: Context, step: Int, target: Int, peaks: Int) {
        prefs(context).edit()
            .putInt(KEY_BURST_STEP, step)
            .putInt(KEY_BURST_TARGET, target)
            .putInt(KEY_BURST_PEAKS, peaks)
            .apply()
    }

    fun clearBurstProgress(context: Context) {
        prefs(context).edit()
            .remove(KEY_BURST_STEP)
            .remove(KEY_BURST_TARGET)
            .remove(KEY_BURST_PEAKS)
            .apply()
    }

    /**
     * 当前是否连着 WiFi；不是 WiFi 时不做任何限速判断。
     *
     * v2.19.0：不能只看 activeNetwork。随身 WiFi 被限速 / 断流时系统会把它判为
     * 「无互联网」并把默认网络切到蜂窝，但 WiFi 本身仍然连着，此时依然应该允许重置。
     */
    fun isWifi(context: Context): Boolean = WifiRoute.isConnected(context)

    /** 读取 WiFi 名称 / BSSID 所需权限：Android 13+ 用「附近设备」，低版本用定位。 */
    fun wifiInfoPermissions(): Array<String> = arrayOf(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
    )

    fun hasWifiInfoPermission(context: Context): Boolean =
        wifiInfoPermissions().all {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    fun minuteLabel(minute: Int): String =
        String.format(Locale.getDefault(), "%02d:%02d", minute / 60, minute % 60)

    /** 当前 WiFi 的 BSSID（路由器 MAC）；无权限或不可用时返回 null。 */
    private fun currentBssid(context: Context): String? {
        if (!isWifi(context)) return null
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        val info = try {
            @Suppress("DEPRECATION")
            wifi.connectionInfo
        } catch (_: Exception) {
            null
        } ?: return null
        return try {
            @Suppress("DEPRECATION")
            val bssid = info.bssid
            if (bssid.isNullOrBlank() || bssid.startsWith("02:") || bssid == "00:00:00:00:00:00") null
            else bssid
        } catch (_: SecurityException) {
            null
        }
    }

    /** 当前 WiFi 的 SSID，仅用于界面显示。 */
    private fun currentSsid(context: Context): String {
        if (!isWifi(context)) return ""
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return ""
        return try {
            @Suppress("DEPRECATION")
            wifi.connectionInfo?.ssid?.trim('"') ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /** 已绑定的 BSSID（空串表示只按固件指纹判定）。 */
    fun boundBssid(context: Context): String =
        prefs(context).getString(KEY_BOUND_BSSID, "").orEmpty()

    /** 绑定当前设备：保存 BSSID 与 SSID，后续只在该 WiFi 下重置。 */
    fun bindCurrentDevice(context: Context): Boolean {
        val bssid = currentBssid(context) ?: return false
        prefs(context).edit()
            .putString(KEY_BOUND_BSSID, bssid)
            .putString(KEY_BOUND_SSID, currentSsid(context))
            .apply()
        return true
    }

    fun clearBoundDevice(context: Context) {
        prefs(context).edit()
            .remove(KEY_BOUND_BSSID)
            .remove(KEY_BOUND_SSID)
            .apply()
    }

    /**
     * 未绑定时返回 true；已绑定则必须与当前 BSSID 一致。
     *
     * v2.19.0：读不到当前 BSSID（权限被系统回收、ROM 不返回、WiFi 无互联网）时，
     * 「无法校验」不再被当成「不匹配」而一票否决；此时降级为固件指纹判定，
     * 由 realm=Highwmg 继续保证只操作 MiFi-281F。
     */
    fun matchesBoundDevice(context: Context): Boolean {
        val verdict = bssidCheck(boundBssid(context), currentBssid(context))
        return allowsFingerprintFallback(verdict)
    }

    /** 设置页展示用：当前设备绑定状态。 */
    fun boundDeviceText(context: Context): String {
        val bound = boundBssid(context)
        if (bound.isBlank()) return "设备绑定：未绑定（仅按固件指纹识别）"
        val ssid = prefs(context).getString(KEY_BOUND_SSID, "").orEmpty()
        val match = matchesBoundDevice(context)
        return "设备绑定：${if (ssid.isNotBlank()) "$ssid · " else ""}$bound（${if (match) "当前匹配" else "当前不匹配"}）"
    }

    /**
     * 是否连在目标设备 MiFi-281F 上：WiFi + 固件指纹匹配 + 可选 BSSID 绑定。
     * 指纹结果带缓存；探测失败只缓存 2 分钟，避免设备重启后长时间误判为"非目标"。
     */
    fun isTargetNetwork(context: Context): Boolean {
        if (!isWifi(context) || !matchesBoundDevice(context)) return false
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        val at = prefs.getLong(KEY_TARGET_AT, 0L)
        val ok = prefs.getBoolean(KEY_TARGET_OK, false)
        val ttl = if (ok) TARGET_TTL_MS else TARGET_FAIL_TTL_MS
        if (at > 0L && now - at < ttl) return ok
        return refreshTarget(context)
    }

    /** 强制实时探测目标设备：所有重置入口执行前使用，避免缓存导致切网后误重置。 */
    fun isTargetNetworkFresh(context: Context): Boolean = diagnoseTargetFresh(context).ok

    /**
     * 分层诊断：把「不能重置」拆成具体原因，界面据此给出可操作的提示。
     * 安全约束不变：仍必须确认固件指纹为 MiFi-281F 才放行。
     */
    fun diagnoseTargetFresh(context: Context): TargetCheck {
        if (!isWifi(context)) {
            saveTargetResult(context, false)
            return TargetCheck.fail(TargetIssue.NO_WIFI)
        }
        val bound = boundBssid(context)
        if (bound.isNotBlank()) {
            val verdict = bssidCheck(bound, currentBssid(context))
            if (verdict == BssidVerdict.MISMATCH) {
                saveTargetResult(context, false)
                return TargetCheck.fail(TargetIssue.BSSID_MISMATCH, "（已绑定 $bound）")
            }
            // UNREADABLE：无法读取 BSSID，降级为固件指纹判定，不再一票否决。
        }
        MifiClient.attach(context)
        val probe = MifiClient.probeTargetDevice()
        saveTargetResult(context, probe == ProbeResult.OK)
        if (probe == ProbeResult.OK) return TargetCheck.ok()
        val detail = if (probe == ProbeResult.ERROR) "（网关无响应）" else ""
        return TargetCheck.fail(probeIssue(probe), detail)
    }

    private fun refreshTarget(context: Context): Boolean {
        MifiClient.attach(context)
        val fresh = MifiClient.isTargetDevice()
        saveTargetResult(context, fresh)
        return fresh
    }

    private fun saveTargetResult(context: Context, ok: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_TARGET_OK, ok)
            .putLong(KEY_TARGET_AT, System.currentTimeMillis())
            .apply()
    }

    /** UI 展示用：只读缓存，绝不发网络请求（状态每秒刷新）。 */
    fun isTargetCached(context: Context): Boolean {
        if (!isWifi(context) || !matchesBoundDevice(context)) return false
        val prefs = prefs(context)
        val at = prefs.getLong(KEY_TARGET_AT, 0L)
        if (at <= 0L) return true
        val ok = prefs.getBoolean(KEY_TARGET_OK, false)
        val ttl = if (ok) TARGET_TTL_MS else TARGET_FAIL_TTL_MS
        return if (System.currentTimeMillis() - at < ttl) ok else true
    }

    /** 纯 WiFi 收发字节（扣除移动数据）；设备不支持时返回 -1。 */
    fun totalBytes(): Long = WifiTraffic.total()

    private fun pending(context: Context, action: String, code: Int): PendingIntent {
        val intent = Intent(context, SmartReceiver::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, code, intent, flags)
    }

    private fun alarm(
        context: Context,
        action: String,
        code: Int,
        delayMillis: Long,
    ) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val trigger = System.currentTimeMillis() + delayMillis.coerceAtLeast(1_000L)
        // 智能检测不需要精确到秒，允许系统合并唤醒以省电。
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pending(context, action, code))
    }

    fun scheduleSample(context: Context, delayMillis: Long = SAMPLE_INTERVAL_MS) {
        alarm(context, ACTION_SAMPLE, REQ_SAMPLE, delayMillis)
        prefs(context).edit()
            .putLong(KEY_NEXT_SAMPLE_AT, System.currentTimeMillis() + delayMillis.coerceAtLeast(1_000L))
            .apply()
    }

    /** 今日已执行的自动重置次数（含智能与固定周期，按 DATE 分日）。 */
    fun todayResetCount(context: Context): Int {
        val prefs = prefs(context)
        val today = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
        if (prefs.getString(KEY_DAILY_DAY, "") != today) return 0
        return prefs.getInt(KEY_DAILY_COUNT, 0)
    }

    /** 距离下次采样的倒计时（秒）；未启用或无记录返回 0。 */
    fun nextSampleSeconds(context: Context): Long {
        val at = prefs(context).getLong(KEY_NEXT_SAMPLE_AT, 0L)
        if (at <= 0L) return 0L
        return ((at - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
    }

    /** 保护期剩余分钟；不在保护期返回 0。 */
    fun protectRemainingMinutes(context: Context): Long {
        val remaining = prefs(context).getLong(KEY_PROTECT_UNTIL, 0L) - System.currentTimeMillis()
        return if (remaining > 0L) remaining / 60_000L + 1 else 0L
    }

    fun scheduleVerify(context: Context, delayMillis: Long = VERIFY_DELAY_MS) =
        alarm(context, ACTION_VERIFY, REQ_VERIFY, delayMillis)

    fun scheduleBurst(context: Context, delayMillis: Long = 2_000L) =
        alarm(context, ACTION_BURST, REQ_BURST, delayMillis)

    fun scheduleCheck(context: Context, delayMillis: Long = CHECK_INTERVAL_MS) =
        alarm(context, ACTION_CHECK, REQ_CHECK, delayMillis)

    fun scheduleFinal(context: Context, delayMillis: Long = USER_DELAY_MS) =
        alarm(context, ACTION_FINAL, REQ_FINAL, delayMillis)

    fun cancelAll(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        listOf(
            pending(context, ACTION_SAMPLE, REQ_SAMPLE),
            pending(context, ACTION_VERIFY, REQ_VERIFY),
            pending(context, ACTION_BURST, REQ_BURST),
            pending(context, ACTION_CHECK, REQ_CHECK),
            pending(context, ACTION_FINAL, REQ_FINAL),
            pending(context, ACTION_CANCEL, REQ_CANCEL),
        ).forEach { manager.cancel(it) }
    }

    /** 清空一次判定周期的全部状态。 */
    fun resetState(context: Context) {
        prefs(context).edit()
            .putLong(KEY_LAST_TOTAL, -1L)
            .putLong(KEY_LAST_AT, 0L)
            .putInt(KEY_LOW_STREAK, 0)
            .putLong(KEY_SUSPECT_SINCE, 0L)
            .putLong(KEY_CHECK_TOTAL, -1L)
            .putLong(KEY_CHECK_AT, 0L)
            .putBoolean(KEY_PENDING_RESET, false)
            .putInt(KEY_INVALID_STREAK, 0)
            .putLong(KEY_PROTECT_UNTIL, 0L)
            .putBoolean(KEY_VERIFY_PENDING, false)
            .remove(KEY_BURST_STEP)
            .remove(KEY_BURST_TARGET)
            .remove(KEY_BURST_PEAKS)
            .apply()
    }

    fun suspectSince(context: Context): Long =
        prefs(context).getLong(KEY_SUSPECT_SINCE, 0L)

    fun invalidStreak(context: Context): Int =
        prefs(context).getInt(KEY_INVALID_STREAK, 0)

    fun protectUntil(context: Context): Long =
        prefs(context).getLong(KEY_PROTECT_UNTIL, 0L)

    /** 连续核验失败越多，下次允许重置的间隔越长（保护期起算，×2 递增，上限 12 时）。 */
    fun cooldownMs(context: Context): Long {
        val streak = invalidStreak(context).coerceIn(0, MAX_INVALID_STREAK)
        return (protectMs(context) shl streak).coerceAtMost(MAX_COOLDOWN_MS)
    }

    /** 记录最近 N 次重置时间，用于自学习固定周期建议。 */
    fun noteResetHistory(context: Context, now: Long = System.currentTimeMillis()) {
        val prefs = prefs(context)
        val history = prefs.getString(KEY_RESET_HISTORY, "").orEmpty()
            .split(',')
            .mapNotNull { it.toLongOrNull() }
            .filter { it > 0L }
            .takeLast(MAX_RESET_HISTORY - 1)
            .toMutableList()
        history.add(now)
        prefs.edit().putString(KEY_RESET_HISTORY, history.joinToString(",")).apply()
    }

    /**
     * 自学习周期建议：取最近重置间隔的中位数，再留出 20% 余量（提前重置），
     * 过滤掉过短（<5 分钟）与离群（>24 小时）的间隔。至少 3 次重置才给建议。
     */
    fun suggestIntervalMinutes(context: Context): Int? {
        val times = prefs(context).getString(KEY_RESET_HISTORY, "").orEmpty()
            .split(',')
            .mapNotNull { it.toLongOrNull() }
            .filter { it > 0L }
            .sorted()
        return Logic.suggestIntervalMinutes(
            times,
            minInterval = AlarmScheduler.MIN_INTERVAL_MINUTES,
            maxInterval = AlarmScheduler.MAX_INTERVAL_MINUTES,
        )
    }

    fun suggestIntervalText(context: Context): String {
        val minutes = suggestIntervalMinutes(context)
            ?: return "自学习建议 · 至少 3 次重置后可用"
        return "自学习建议：${Utils.intervalLabel(minutes)}（点击应用）"
    }

    /** 记录一次确认限速发生的小时，用于学习高发时段。 */
    fun noteSlowHour(context: Context, atMillis: Long = System.currentTimeMillis()) {
        val cal = Calendar.getInstance().apply { timeInMillis = atMillis }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val counts = slowHourCounts(context).toMutableList()
        while (counts.size < 24) counts.add(0L)
        counts[hour] = (counts[hour] + 1).coerceAtMost(999L)
        prefs(context).edit().putString(KEY_SLOW_HOURS, counts.joinToString(",")).apply()
    }

    private fun slowHourCounts(context: Context): MutableList<Long> {
        val raw = prefs(context).getString(KEY_SLOW_HOURS, "").orEmpty()
        if (raw.isBlank()) return MutableList(24) { 0L }
        val list = raw.split(",").map { it.trim().toLongOrNull() ?: 0L }.toMutableList()
        while (list.size < 24) list.add(0L)
        return list
    }

    /** 高发限速时段（小时列表），按出现次数降序，至少达到最小次数。 */
    fun peakSlowHours(context: Context): List<Int> =
        Logic.peakHours(slowHourCounts(context), SLOW_HOUR_MIN_COUNT.toLong())

    /** 仪表盘时段建议文本；无足够样本时返回空串。 */
    fun slowHourText(context: Context): String {
        val hours = peakSlowHours(context)
        if (hours.isEmpty()) return ""
        val label = hours.take(3).joinToString("、") { String.format(Locale.getDefault(), "%02d时", it) }
        return "限速高发：$label · 建议在这些时段前主动重置"
    }

    /** 免打扰：默认 23:00 ~ 07:00，可配置；跨夜时段正确处理。 */
    fun dndEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DND_ENABLED, false)

    fun dndStartMinute(context: Context): Int =
        intPref(context, KEY_DND_START_MIN, 23 * 60).coerceIn(0, 1439)

    fun dndEndMinute(context: Context): Int =
        intPref(context, KEY_DND_END_MIN, 7 * 60).coerceIn(0, 1439)

    fun isQuietHours(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        if (!dndEnabled(context)) return false
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return Logic.isQuietMinute(minute, dndStartMinute(context), dndEndMinute(context))
    }

    /** 保护期内、冷却中、免打扰或今日已达上限时，不允许执行自动重置。 */
    fun canReset(context: Context): Boolean {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        if (now < prefs.getLong(KEY_PROTECT_UNTIL, 0L)) return false
        if (isQuietHours(context, now)) return false
        val last = prefs.getLong(KEY_LAST_SMART_RESET, 0L)
        if (now - last < cooldownMs(context)) return false
        val today = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
        if (prefs.getString(KEY_DAILY_DAY, "") != today) return true
        return prefs.getInt(KEY_DAILY_COUNT, 0) < dailyLimit(context)
    }

    /** 记录一次智能重置：进入保护期，并安排在保护期末做成效核验。 */
    fun noteReset(context: Context) {
        val prefs = prefs(context)
        val today = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
        val sameDay = prefs.getString(KEY_DAILY_DAY, "") == today
        val count = if (sameDay) prefs.getInt(KEY_DAILY_COUNT, 0) + 1 else 1
        val now = System.currentTimeMillis()
        val protect = protectMs(context)
        prefs.edit()
            .putLong(KEY_LAST_SMART_RESET, now)
            .putString(KEY_DAILY_DAY, today)
            .putInt(KEY_DAILY_COUNT, count)
            .putInt(KEY_LOW_STREAK, 0)
            .putLong(KEY_SUSPECT_SINCE, 0L)
            .putBoolean(KEY_PENDING_RESET, false)
            .putLong(KEY_PROTECT_UNTIL, now + protect)
            .putBoolean(KEY_VERIFY_PENDING, true)
            .putLong(KEY_LAST_TOTAL, totalBytes())
            .putLong(KEY_LAST_AT, now)
            .remove(KEY_BURST_STEP)
            .remove(KEY_BURST_TARGET)
            .remove(KEY_BURST_PEAKS)
            .apply()
        noteResetHistory(context, now)
        AlarmScheduler.markReset(context, now)
        // 智能重置是固定周期之外的提前重置：同步把周期基准推到此刻，
        // 并重新排程固定闹钟，避免旧的周期闹钟在保护期内重复触发。
        if (AlarmScheduler.isEnabled(context)) AlarmScheduler.schedule(context)
        scheduleSample(context, protect)
    }

    /** 手动重置或固定周期重置后：刷新保护期与计数，并从新的起点开始核验。 */
    fun noteExternalReset(context: Context) {
        val now = System.currentTimeMillis()
        val protect = protectMs(context)
        prefs(context).edit()
            .putLong(KEY_LAST_SMART_RESET, now)
            .putInt(KEY_LOW_STREAK, 0)
            .putLong(KEY_SUSPECT_SINCE, 0L)
            .putBoolean(KEY_PENDING_RESET, false)
            .putInt(KEY_INVALID_STREAK, 0)
            .putLong(KEY_PROTECT_UNTIL, now + protect)
            .putBoolean(KEY_VERIFY_PENDING, true)
            .putLong(KEY_LAST_TOTAL, totalBytes())
            .putLong(KEY_LAST_AT, now)
            .remove(KEY_BURST_STEP)
            .remove(KEY_BURST_TARGET)
            .remove(KEY_BURST_PEAKS)
            .apply()
        noteResetHistory(context, now)
        if (isEnabled(context)) scheduleSample(context, protect)
    }

    /** 核验成功：网速已恢复，退避计数归零。 */
    fun markVerified(context: Context) {
        prefs(context).edit()
            .putInt(KEY_INVALID_STREAK, 0)
            .putBoolean(KEY_VERIFY_PENDING, false)
            .apply()
    }

    /** 核验失败：网速仍低，累加退避计数并返回当前冷却分钟数。 */
    fun markUnrecovered(context: Context): Int {
        val prefs = prefs(context)
        val streak = (prefs.getInt(KEY_INVALID_STREAK, 0) + 1).coerceAtMost(MAX_INVALID_STREAK)
        prefs.edit()
            .putInt(KEY_INVALID_STREAK, streak)
            .putBoolean(KEY_VERIFY_PENDING, false)
            .apply()
        return (cooldownMs(context) / 60_000L).toInt()
    }

    /**
     * 配置冲突提示：列出当前会导致「静默不动作」的配置问题，供打开设置时提醒用户。
     * 1. 仅大流量应用已开但列表为空；
     * 2. 免打扰时段长度 ≥ 固定周期，自动重置几乎全被跳过；
     * 3. 已绑定其它 MiFi 设备，当前 WiFi 不匹配。
     */
    fun configWarnings(context: Context): List<String> {
        val warnings = mutableListOf<String>()
        if (heavyOnly(context) && heavyPackages(context).isEmpty()) {
            warnings += "已开启「仅大流量应用」但未勾选任何应用，当前退化为「仅亮屏」判定"
        }
        if (dndEnabled(context)) {
            val start = dndStartMinute(context)
            val end = dndEndMinute(context)
            if (start != end) {
                val length = if (start < end) end - start else (1440 - start) + end
                if (length >= AlarmScheduler.getIntervalMinutes(context)) {
                    warnings += "免打扰时段（${length} 分钟）不短于固定周期，自动重置可能被全部跳过"
                }
            }
        }
        if (boundBssid(context).isNotBlank() && isWifi(context) && !matchesBoundDevice(context)) {
            warnings += "已绑定其它 MiFi 设备，当前 WiFi 不匹配，不会执行重置；请重新绑定或解除绑定"
        }
        if (boundBssid(context).isNotBlank() && isWifi(context) && !hasWifiInfoPermission(context)) {
            warnings += "缺少「附近设备」权限，读不到当前 BSSID：绑定校验已降级为固件指纹识别；建议授予权限或解除绑定"
        }
        return warnings
    }

    /** 仪表盘展示用状态。智能策略是固定周期之外的辅助检测。 */
    fun statusText(context: Context): String {
        if (!isEnabled(context)) return "智能辅助 · 未启用"
        if (!isTargetCached(context)) return "非目标 WiFi · 未监测"
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        val protect = prefs.getLong(KEY_PROTECT_UNTIL, 0L)
        if (protect > 0L && now < protect) {
            return "保护期 · 剩余 ${(protect - now) / 60_000L + 1} 分钟"
        }
        val last = prefs.getLong(KEY_LAST_SMART_RESET, 0L)
        val remaining = cooldownMs(context) - (now - last)
        if (last > 0L && remaining > 0L) {
            val extra = if (invalidStreak(context) > 0) "（重置未恢复，已延长）" else ""
            return "冷却中 · 剩余 ${remaining / 60_000L + 1} 分钟$extra"
        }
        if (isQuietHours(context, now)) return "免打扰时段 · 不自动重置"
        val step = prefs.getInt(KEY_BURST_STEP, 0)
        val target = prefs.getInt(KEY_BURST_TARGET, 0)
        if (step > 0 && target > 0) {
            val peaks = prefs.getInt(KEY_BURST_PEAKS, 0)
            val tolerance = peakTolerance(context)
            return "逐秒检测中 · $step/$target 秒 · 达标 $peaks 次（容忍 $tolerance%）"
        }
        val suspect = suspectSince(context)
        if (suspect > 0L) {
            val waited = now - suspect
            return "疑似限速 · 等待空闲 ${waited / 60_000L + 1} 分钟"
        }
        return "正常 · 正在监测"
    }

    /**
     * 仪表盘状态补充：今日已重置次数 / 保护期剩余 / 下次检测倒计时。
     * 未启用智能辅助时返回空串由界面隐藏。
     */
    fun statusDetailText(context: Context): String {
        if (!isEnabled(context)) return ""
        val parts = mutableListOf<String>()
        parts += "今日已重置 ${todayResetCount(context)}/${dailyLimit(context)} 次"
        val protect = protectRemainingMinutes(context)
        if (protect > 0L) parts += "保护期剩余 $protect 分钟"
        val next = nextSampleSeconds(context)
        if (next > 0L) {
            parts += if (next >= 60) "下次检测 ${next / 60} 分 ${next % 60} 秒后"
            else "下次检测 ${next} 秒后"
        }
        return parts.joinToString(" · ")
    }
}
