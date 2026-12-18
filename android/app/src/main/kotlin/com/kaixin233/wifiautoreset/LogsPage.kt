package com.kaixin233.wifiautoreset

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** 独立执行日志页：统计 + 成功/失败筛选 + 复制，整页显示最近 100 条记录。 */
class LogsPage(
    private val activity: Activity,
    override val view: View,
) : PageController {

    private val logList = view.find<LinearLayout>(R.id.log_list)
    private var filter = Filter.ALL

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

        view.find<View>(R.id.btn_copy).setOnClickListener { copyVisible() }

        listOf(
            R.id.log_filter_all to Filter.ALL,
            R.id.log_filter_success to Filter.SUCCESS,
            R.id.log_filter_fail to Filter.FAILURE,
        ).forEach { (id, value) ->
            view.find<RadioButton>(id).setOnClickListener {
                filter = value
                refresh()
            }
        }
        refresh()
    }

    override fun onShow() = refresh()

    override fun onResume() = refresh()

    private fun visibleLogs(): List<LogEntry> {
        val all = AppLog.read(activity).take(MAX_VISIBLE)
        return when (filter) {
            Filter.ALL -> all
            Filter.SUCCESS -> all.filter { Logic.logCategory(it.result) == Logic.LogCategory.SUCCESS }
            Filter.FAILURE -> all.filter { Logic.logCategory(it.result) == Logic.LogCategory.FAILURE }
        }
    }

    private fun refresh() {
        val all = AppLog.read(activity).take(MAX_VISIBLE)
        val success = all.count { Logic.logCategory(it.result) == Logic.LogCategory.SUCCESS }
        val failure = all.count { Logic.logCategory(it.result) == Logic.LogCategory.FAILURE }
        view.find<TextView>(R.id.text_log_stats).text = "共 ${all.size} 条 · 成功 $success · 失败 $failure"

        val logs = visibleLogs()
        logList.removeAllViews()
        logs.forEach { entry ->
            val row = LayoutInflater.from(activity).inflate(R.layout.item_log, logList, false)
            row.find<TextView>(R.id.log_time).text = Logic.shortTime(entry.time)
            row.find<TextView>(R.id.log_action).text = entry.action
            val badge = row.find<TextView>(R.id.log_result)
            badge.text = entry.result
            val color = when (Logic.logCategory(entry.result)) {
                Logic.LogCategory.FAILURE -> R.color.danger
                Logic.LogCategory.SUCCESS -> R.color.success
                Logic.LogCategory.INFO -> R.color.nav_unchecked
            }
            badge.setTextColor(activity.resources.getColor(color, activity.theme))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 8 }
            logList.addView(row, lp)
        }
        view.find<View>(R.id.empty_view).visibility =
            if (logs.isEmpty() && AppLog.isEnabled(activity)) View.VISIBLE else View.GONE
        view.find<View>(R.id.text_logs_hint).visibility =
            if (AppLog.isEnabled(activity)) View.GONE else View.VISIBLE
    }

    /** 复制当前筛选结果，时间用完整时间戳，便于粘贴到工单排查。 */
    private fun copyVisible() {
        val logs = visibleLogs()
        if (logs.isEmpty()) {
            Toast.makeText(activity, "当前筛选下没有记录", Toast.LENGTH_SHORT).show()
            return
        }
        val text = logs.joinToString("\n") { "${it.time}  ${it.action}  ${it.result}" }
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            Toast.makeText(activity, "复制失败：剪贴板不可用", Toast.LENGTH_SHORT).show()
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("执行日志", text))
        Toast.makeText(activity, "已复制 ${logs.size} 条记录", Toast.LENGTH_SHORT).show()
    }

    private enum class Filter { ALL, SUCCESS, FAILURE }

    companion object {
        private const val MAX_VISIBLE = 100
    }
}
