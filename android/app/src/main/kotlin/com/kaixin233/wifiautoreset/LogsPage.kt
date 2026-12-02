package com.kaixin233.wifiautoreset

import android.app.Activity
import android.app.AlertDialog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/** 独立执行日志页：整页显示最近 100 条记录，支持开关记录与一键清空。 */
class LogsPage(
    private val activity: Activity,
    override val view: View,
) : PageController {

    private val logList = view.find<LinearLayout>(R.id.log_list)

    init {
        val switchLogs = view.find<Switch>(R.id.switch_logs)
        switchLogs.isChecked = AppLog.isEnabled(activity)
        switchLogs.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                AppLog.setEnabled(activity, true)
                AppLog.append(activity, LogEntry(LogEntry.now(), "日志已开启", "成功"))
            } else {
                AppLog.append(activity, LogEntry(LogEntry.now(), "日志已关闭", "成功"))
                AppLog.setEnabled(activity, false)
            }
            refresh()
        }

        view.find<View>(R.id.btn_clear).setOnClickListener {
            AlertDialog.Builder(activity)
                .setTitle("清空日志")
                .setMessage("确定要清空全部执行记录吗？此操作不可撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ ->
                    AppLog.clear(activity)
                    refresh()
                }
                .show()
        }
        refresh()
    }

    override fun onShow() = refresh()

    override fun onResume() = refresh()

    private fun refresh() {
        val logs = AppLog.read(activity).take(MAX_VISIBLE)
        logList.removeAllViews()
        logs.forEach { entry ->
            val row = LayoutInflater.from(activity).inflate(R.layout.item_log, logList, false)
            row.find<TextView>(R.id.log_time).text = entry.time
            row.find<TextView>(R.id.log_action).text = entry.action
            val badge = row.find<TextView>(R.id.log_result)
            badge.text = entry.result
            val color = when {
                entry.result.contains("失败") -> R.color.danger
                entry.result.contains("成功") || entry.result == "已开启" -> R.color.success
                else -> R.color.nav_unchecked
            }
            badge.setTextColor(activity.resources.getColor(color, activity.theme))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 8 }
            logList.addView(row, lp)
        }
        view.find<View>(R.id.text_empty).visibility =
            if (logs.isEmpty()) View.VISIBLE else View.GONE
        view.find<View>(R.id.text_logs_hint).visibility =
            if (AppLog.isEnabled(activity)) View.GONE else View.VISIBLE
    }

    companion object {
        private const val MAX_VISIBLE = 100
    }
}
