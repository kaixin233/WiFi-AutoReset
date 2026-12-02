package com.kaixin233.wifiautoreset

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock

/**
 * 智能策略调控的闹钟接收器。
 *
 * 2 分钟窗口采样 → 连续 2 次低速 → 亮屏 + 大流量应用前台逐秒采样 →
 * 持续低流量确认疑似 → 30 秒空闲检查 → 执行重置，
 * 每一步都由系统闹钟驱动，持有短暂 WakeLock 保证后台执行完成。
 * 逐秒采样最长 120 秒，期间额外拉起前台守护服务提升进程优先级，避免被系统回收。
 * 只在目标设备 MiFi-281F 上工作；重置后先过保护期再核验成效。
 */
class SmartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in setOf(
                SmartScheduler.ACTION_SAMPLE,
                SmartScheduler.ACTION_VERIFY,
                SmartScheduler.ACTION_BURST,
                SmartScheduler.ACTION_CHECK,
                SmartScheduler.ACTION_FINAL,
                SmartScheduler.ACTION_CANCEL,
            )
        ) return

        val app = context.applicationContext
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val lock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WiFiAutoReset:smart")
        try {
            lock?.acquire(5 * 60_000L)
        } catch (_: Exception) {
            // 已持有或系统拒绝，忽略；下方逻辑照常执行。
        }

        Utils.asyncUi(
            {
                try {
                    when (action) {
                        SmartScheduler.ACTION_SAMPLE -> sample(app)
                        SmartScheduler.ACTION_VERIFY -> verify(app)
                        SmartScheduler.ACTION_BURST -> burst(app)
                        SmartScheduler.ACTION_CHECK -> checkIdle(app)
                        SmartScheduler.ACTION_FINAL -> {
                            if (SmartScheduler.prefs(app).getBoolean(SmartScheduler.KEY_PENDING_RESET, false)) {
                                doReset(app)
                            }
                        }
                        SmartScheduler.ACTION_CANCEL -> cancel(app)
                    }
                } catch (e: Exception) {
                    // 单点异常不能中断闹钟链，下个周期仍会继续采样。
                    SmartScheduler.scheduleSample(app)
                } finally {
                    try {
                        if (lock != null && lock.isHeld) lock.release()
                    } catch (_: Exception) {
                        // 超时后系统已自动释放，忽略。
                    }
                }
            },
            { /* 结果均在后台线程处理，UI 回调无需操作 */ },
        )
    }

    /** 仅在用户开启「检测到限速时通知」时提示。 */
    private fun notifyDetect(app: Context, title: String, text: String) {
        if (SmartScheduler.notifyDetect(app)) Notifier.notifyLow(app, title, text)
    }

    /** 每 2 分钟：累计流量差值 → 平均速率。熄屏与保护期不做限速判定。 */
    private fun sample(app: Context) {
        if (!SmartScheduler.isEnabled(app)) return
        // 先排下一次，保证任何分支返回后闹钟链都不断。
        SmartScheduler.scheduleSample(app)
        if (!SmartScheduler.isTargetNetwork(app)) return

        val total = SmartScheduler.totalBytes()
        if (total < 0) return
        val now = System.currentTimeMillis()
        val prefs = SmartScheduler.prefs(app)
        val lastAt = prefs.getLong(SmartScheduler.KEY_LAST_AT, 0L)
        val lastTotal = prefs.getLong(SmartScheduler.KEY_LAST_TOTAL, -1L)
        val gap = now - lastAt

        if (lastAt <= 0L || lastTotal < 0L || total < lastTotal ||
            gap < 60_000L || gap > 10 * 60_000L
        ) {
            prefs.edit()
                .putLong(SmartScheduler.KEY_LAST_AT, now)
                .putLong(SmartScheduler.KEY_LAST_TOTAL, total)
                .apply()
            return
        }

        val bytes = total - lastTotal
        val avg = bytes / (gap / 1000.0)
        prefs.edit()
            .putLong(SmartScheduler.KEY_LAST_AT, now)
            .putLong(SmartScheduler.KEY_LAST_TOTAL, total)
            .apply()

        // 保护期末的成效核验：确认重置是否真的恢复了网速。
        if (now >= SmartScheduler.protectUntil(app) &&
            prefs.getBoolean(SmartScheduler.KEY_VERIFY_PENDING, false)
        ) {
            verifyRecovery(app, bytes, avg)
            return
        }

        // 保护期内不做任何限速判定，也不累积低速计数。
        if (now < SmartScheduler.protectUntil(app)) {
            prefs.edit().putInt(SmartScheduler.KEY_LOW_STREAK, 0).apply()
            return
        }

        // 熄屏后系统可能限制后台网络请求，速率天然偏低，不能作为云控判据（可配置）。
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (SmartScheduler.skipScreenOff(app) && power?.isInteractive == false) {
            prefs.edit().putInt(SmartScheduler.KEY_LOW_STREAK, 0).apply()
            return
        }

        val threshold = SmartScheduler.lowBytesPerSec(app)
        val valid = bytes >= SmartScheduler.VALID_WINDOW_BYTES
        val low = avg < threshold
        if (valid && low) {
            val streak = prefs.getInt(SmartScheduler.KEY_LOW_STREAK, 0) + 1
            prefs.edit().putInt(SmartScheduler.KEY_LOW_STREAK, streak).apply()
            if (streak >= 2) SmartScheduler.scheduleBurst(app)
        } else {
            prefs.edit().putInt(SmartScheduler.KEY_LOW_STREAK, 0).apply()
            if (valid && avg >= SmartScheduler.RECOVER_BYTES_PER_SEC &&
                SmartScheduler.suspectSince(app) > 0L
            ) {
                clearSuspect(app)
                notifyDetect(app, "网速已恢复", "本轮智能重置已取消")
            }
        }
    }

    /**
     * 逐秒采样：在亮屏、大流量应用前台时，连续 N 秒（可配置）确认
     * 没有任何一秒达到限速阈值，且期间确有流量，才判定云控。
     * 任一秒达标、流量不足或前置条件不满足都取消本轮，避免误判。
     */
    private fun burst(app: Context) {
        if (!SmartScheduler.isEnabled(app)) {
            SmartScheduler.clearBurstProgress(app)
            return
        }
        if (!SmartScheduler.isTargetNetwork(app)) {
            clearSuspect(app)
            return
        }
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (SmartScheduler.skipScreenOff(app) && power?.isInteractive == false) {
            SmartScheduler.prefs(app).edit().putInt(SmartScheduler.KEY_LOW_STREAK, 0).apply()
            SmartScheduler.clearBurstProgress(app)
            return
        }

        val heavyPackages = SmartScheduler.heavyPackages(app)
        // 未勾选任何大流量应用时退化为「仅亮屏」判定，避免开关默认开启却永不触发。
        if (SmartScheduler.heavyOnly(app) && heavyPackages.isNotEmpty()) {
            if (!ForegroundApps.isGranted(app)) {
                val prefs = SmartScheduler.prefs(app)
                if (!prefs.getBoolean(SmartScheduler.KEY_USAGE_HINT_SHOWN, false)) {
                    notifyDetect(app, "需要使用情况访问", "授权后才能识别大流量应用前台状态")
                    prefs.edit().putBoolean(SmartScheduler.KEY_USAGE_HINT_SHOWN, true).apply()
                }
                prefs.edit().putInt(SmartScheduler.KEY_LOW_STREAK, 0).apply()
                SmartScheduler.clearBurstProgress(app)
                return
            }
            val foreground = ForegroundApps.currentPackage(app)
            if (foreground == null || foreground !in heavyPackages) {
                // 不在大流量应用中：本轮不判定，等下一个 2 分钟窗口。
                SmartScheduler.prefs(app).edit().putInt(SmartScheduler.KEY_LOW_STREAK, 0).apply()
                SmartScheduler.clearBurstProgress(app)
                return
            }
        }

        val threshold = SmartScheduler.lowBytesPerSec(app)
        val seconds = SmartScheduler.burstSeconds(app)
        val tolerance = SmartScheduler.peakTolerance(app)
        val allowedPeaks = seconds * tolerance / 100.0
        val last = SmartScheduler.totalBytes()
        if (last < 0L) {
            SmartScheduler.clearBurstProgress(app)
            return
        }
        // 逐秒采样期间把进程提升为前台优先级：WakeLock 只防休眠，不提升 OOM 优先级，
        // 长采样（最长 120 秒）时后台进程可能被系统回收，状态机会卡在「疑似限速」。
        // 复用已存在的前台守护服务，采样结束不主动停止（它与固定周期共用，应常驻）。
        KeepAliveService.start(app)
        SmartScheduler.setBurstProgress(app, 0, seconds, 0)
        var previous = last
        var accumulated = 0L
        var peakSeconds = 0
        for (i in 0 until seconds) {
            SystemClock.sleep(1_000L)
            val current = SmartScheduler.totalBytes()
            if (current < 0L || current < previous) {
                SmartScheduler.clearBurstProgress(app)
                return
            }
            val delta = current - previous
            previous = current
            accumulated += delta
            if (delta >= threshold) peakSeconds++
            SmartScheduler.setBurstProgress(app, i + 1, seconds, peakSeconds)
            // 环境变化（切网/关开关）立即中止。
            if (!SmartScheduler.isEnabled(app) || !SmartScheduler.isTargetNetwork(app)) {
                SmartScheduler.clearBurstProgress(app)
                return
            }
        }

        SmartScheduler.clearBurstProgress(app)
        val throttled = Logic.isBurstThrottled(
            peakSeconds, seconds, tolerance, accumulated, SmartScheduler.BURST_MIN_BYTES,
        )
        if (!throttled) {
            SmartScheduler.prefs(app).edit().putInt(SmartScheduler.KEY_LOW_STREAK, 0).apply()
            if (peakSeconds > allowedPeaks) {
                notifyDetect(app, "网速已恢复", "逐秒检测有 $peakSeconds 秒达标（容忍 $tolerance%），本轮不重置")
            }
            // 否则是没有真实大流量请求，无法判定，静默放弃本轮。
            return
        }

        val now = System.currentTimeMillis()
        val prefs = SmartScheduler.prefs(app)
        if (prefs.getLong(SmartScheduler.KEY_SUSPECT_SINCE, 0L) == 0L) {
            prefs.edit().putLong(SmartScheduler.KEY_SUSPECT_SINCE, now).apply()
            SmartScheduler.noteSlowHour(app, now)
            notifyDetect(app, "检测到云控限速", "连续 ${seconds} 秒达标 $peakSeconds 次（容忍 $tolerance%），正在等待你空闲时重置")
        }
        SmartScheduler.scheduleCheck(app)
    }

    /**
     * 重置成效核验：
     * - 窗口流量不足（用户没在上网）→ 无法判断，保留待核验，下个窗口再看；
     * - 速率已恢复 → 退避归零；
     * - 仍然低速 → 累加退避，延长下次重置间隔，避免频繁无效重置。
     */
    private fun verifyRecovery(app: Context, bytes: Long, avg: Double) {
        if (bytes < SmartScheduler.VALID_WINDOW_BYTES) {
            SmartScheduler.scheduleSample(app)
            return
        }
        if (avg >= SmartScheduler.RECOVER_BYTES_PER_SEC) {
            SmartScheduler.markVerified(app)
            // 保护期末实测的正常速率作为自适应阈值基线样本（中位数取值，抗单次异常）。
            SmartScheduler.noteBaseline(app, avg.toLong())
            notifyDetect(app, "重置已生效", "网速已恢复，智能辅助继续监测")
            return
        }
        if (avg < SmartScheduler.lowBytesPerSec(app)) {
            val minutes = SmartScheduler.markUnrecovered(app)
            AppLog.append(app, LogEntry(LogEntry.now(), "重置核验", "未恢复"))
            notifyDetect(app, "重置后网速未恢复", "已暂停自动重置，下次最早在 $minutes 分钟后重试")
            return
        }
        // 介于限速与恢复之间：无法定性，归零退避继续常规监测。
        SmartScheduler.markVerified(app)
    }

    /** 30 秒短窗复核（兼容旧闹钟，当前主流程已由逐秒采样承担）。 */
    private fun verify(app: Context) {
        if (!SmartScheduler.isEnabled(app) || !SmartScheduler.isTargetNetwork(app)) return
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (SmartScheduler.skipScreenOff(app) && power?.isInteractive == false) return
        val total = SmartScheduler.totalBytes()
        if (total < 0) return
        val prefs = SmartScheduler.prefs(app)
        val lastAt = prefs.getLong(SmartScheduler.KEY_LAST_AT, 0L)
        val lastTotal = prefs.getLong(SmartScheduler.KEY_LAST_TOTAL, -1L)
        val gap = System.currentTimeMillis() - lastAt
        if (lastAt <= 0L || lastTotal < 0L || total < lastTotal || gap < 15_000L || gap > 120_000L) return

        val bytes = total - lastTotal
        val avg = bytes / (gap / 1000.0)
        if (bytes >= 1024L * 1024L && avg < SmartScheduler.lowBytesPerSec(app)) {
            if (SmartScheduler.suspectSince(app) == 0L) {
                prefs.edit().putLong(SmartScheduler.KEY_SUSPECT_SINCE, System.currentTimeMillis()).apply()
                notifyDetect(app, "检测到云控限速", "正在等待你空闲时自动重置")
            }
            SmartScheduler.scheduleCheck(app)
        } else {
            prefs.edit().putInt(SmartScheduler.KEY_LOW_STREAK, 0).apply()
        }
    }

    /** 每 30 秒检查是否满足空闲条件，最多等 15 分钟。 */
    private fun checkIdle(app: Context) {
        if (!SmartScheduler.isEnabled(app)) return
        SmartScheduler.scheduleCheck(app)
        if (!SmartScheduler.isTargetNetwork(app)) return
        if (SmartScheduler.suspectSince(app) == 0L) return
        val prefs = SmartScheduler.prefs(app)
        if (prefs.getBoolean(SmartScheduler.KEY_PENDING_RESET, false)) return
        if (!SmartScheduler.canReset(app)) return

        val waited = System.currentTimeMillis() - SmartScheduler.suspectSince(app)
        if (waited > SmartScheduler.MAX_WAIT_MS) {
            clearSuspect(app)
            notifyDetect(app, "智能重置已跳过", "等待空闲超时，本轮不重置")
            return
        }

        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOn = power?.isInteractive ?: true
        val total = SmartScheduler.totalBytes()
        val now = System.currentTimeMillis()
        val checkAt = prefs.getLong(SmartScheduler.KEY_CHECK_AT, 0L)
        val checkTotal = prefs.getLong(SmartScheduler.KEY_CHECK_TOTAL, -1L)
        var idleByTraffic = false
        if (total >= 0 && checkAt > 0L && checkTotal >= 0L && total >= checkTotal) {
            val gap = now - checkAt
            if (gap >= 20_000L) {
                idleByTraffic = (total - checkTotal) / (gap / 1000.0) < SmartScheduler.IDLE_BYTES_PER_SEC
            }
        }
        prefs.edit()
            .putLong(SmartScheduler.KEY_CHECK_AT, now)
            .putLong(SmartScheduler.KEY_CHECK_TOTAL, total)
            .apply()

        // 熄屏也要满足低流量：避免后台有下载/上传时被拦腰重置。
        if (idleByTraffic) {
            if (screenOn && SmartScheduler.confirmUndo(app)) {
                // 屏幕亮着且已空闲：给 10 秒反悔窗口。
                prefs.edit().putBoolean(SmartScheduler.KEY_PENDING_RESET, true).apply()
                Notifier.smartPending(app)
                SmartScheduler.scheduleFinal(app)
            } else {
                doReset(app)
            }
        }
    }

    private fun cancel(app: Context) {
        clearSuspect(app)
        notifyDetect(app, "已取消智能重置", "本轮不会执行重置")
    }

    private fun clearSuspect(app: Context) {
        SmartScheduler.prefs(app).edit()
            .putLong(SmartScheduler.KEY_SUSPECT_SINCE, 0L)
            .putInt(SmartScheduler.KEY_LOW_STREAK, 0)
            .putBoolean(SmartScheduler.KEY_PENDING_RESET, false)
            .apply()
        SmartScheduler.clearBurstProgress(app)
    }

    /** 执行真实恢复出厂，并刷新保护期、冷却与每日计数。 */
    private fun doReset(app: Context) {
        // 执行前最后一道闸门：实时校验目标设备（判定到执行期间可能已切换 WiFi）。
        if (!SmartScheduler.isTargetNetworkFresh(app)) {
            clearSuspect(app)
            return
        }
        // 10 秒反悔窗口可能跨越免打扰边界，执行前再校验一次。
        if (SmartScheduler.isQuietHours(app)) {
            clearSuspect(app)
            return
        }
        try {
            MifiClient.factoryReset()
            AppLog.append(app, LogEntry(LogEntry.now(), "智能重置", "成功"))
            SmartScheduler.noteReset(app)
            Notifier.notify(app, "智能重置已执行", "云控限速已触发恢复出厂，保护期内将核验网速是否恢复")
        } catch (e: Exception) {
            AppLog.append(app, LogEntry(LogEntry.now(), "智能重置", "失败"))
            SmartScheduler.prefs(app).edit()
                .putBoolean(SmartScheduler.KEY_PENDING_RESET, false)
                .apply()
            Notifier.notify(app, "智能重置失败", e.message ?: "未知异常")
            SmartScheduler.scheduleSample(app)
        }
    }
}
