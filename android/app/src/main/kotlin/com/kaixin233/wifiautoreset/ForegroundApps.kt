package com.kaixin233.wifiautoreset

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.widget.Toast

/**
 * 前台应用识别：只在智能辅助「逐秒采样」阶段按需查询一次，不做常驻监听。
 *
 * 使用系统 UsageStats 的 MOVE_TO_FOREGROUND 事件取最近进入前台的包名，
 * 需要用户授权「使用情况访问」（设置页手动开启，无需无障碍权限）。
 */
object ForegroundApps {

    private const val LOOKBACK_MS = 10 * 60_000L

    /** 是否已获得「使用情况访问」权限。 */
    fun isGranted(context: Context): Boolean {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ops.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                ) == AppOpsManager.MODE_ALLOWED
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                ) == AppOpsManager.MODE_ALLOWED
            }
        } catch (_: Exception) {
            false
        }
    }

    /** 最近进入前台的包名；超过 10 分钟没有新事件时返回 null。 */
    fun currentPackage(context: Context): String? {
        if (!isGranted(context)) return null
        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val end = System.currentTimeMillis()
        val events = try {
            manager.queryEvents(end - LOOKBACK_MS, end)
        } catch (_: Exception) {
            return null
        }
        var pkg: String? = null
        var newest = 0L
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            try {
                events.getNextEvent(event)
            } catch (_: Exception) {
                break
            }
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND && event.timeStamp > newest) {
                newest = event.timeStamp
                pkg = event.packageName
            }
        }
        return if (newest > 0L && end - newest <= LOOKBACK_MS) pkg else null
    }

    /** 跳转系统「使用情况访问」授权页。 */
    fun openSettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "未找到使用情况访问设置页", Toast.LENGTH_SHORT).show()
        }
    }
}
