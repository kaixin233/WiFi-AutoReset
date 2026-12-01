package com.kaixin233.wifiautoreset

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.view.View
import android.widget.Switch
import android.widget.TextView

/**
 * 智能辅助的细粒度设置弹窗：阈值、持续低速时长、保护期、每日上限、
 * 大流量应用与各项检测开关。修改立即写入 SharedPreferences，下个采样周期生效。
 */
class SmartSettingsController(private val activity: Activity) {

    fun show() {
        val view = activity.layoutInflater.inflate(R.layout.dialog_smart_settings, null)
        refresh(view)

        bindSwitch(view, R.id.switch_heavy_only, SmartScheduler.heavyOnly(activity)) {
            SmartScheduler.prefs(activity).edit()
                .putBoolean(SmartScheduler.KEY_HEAVY_ONLY, it).apply()
        }
        bindSwitch(view, R.id.switch_skip_screenoff, SmartScheduler.skipScreenOff(activity)) {
            SmartScheduler.prefs(activity).edit()
                .putBoolean(SmartScheduler.KEY_SKIP_SCREEN_OFF, it).apply()
        }
        bindSwitch(view, R.id.switch_notify_detect, SmartScheduler.notifyDetect(activity)) {
            SmartScheduler.prefs(activity).edit()
                .putBoolean(SmartScheduler.KEY_NOTIFY_DETECT, it).apply()
        }
        bindSwitch(view, R.id.switch_confirm_undo, SmartScheduler.confirmUndo(activity)) {
            SmartScheduler.prefs(activity).edit()
                .putBoolean(SmartScheduler.KEY_CONFIRM_UNDO, it).apply()
        }

        view.find<TextView>(R.id.text_threshold).setOnClickListener {
            val options = SmartScheduler.THRESHOLD_OPTIONS
            val labels = options.map { "${it} KB/s${if (it == 1024L) "（默认）" else ""}" }
                .toTypedArray()
            choose(
                "限速阈值",
                labels,
                options.indexOf(SmartScheduler.lowKb(activity)).coerceAtLeast(0),
            ) { index ->
                SmartScheduler.prefs(activity).edit()
                    .putLong(SmartScheduler.KEY_LOW_KB, options[index]).apply()
                refresh(view)
            }
        }
        view.find<TextView>(R.id.text_burst).setOnClickListener {
            val options = SmartScheduler.BURST_SECONDS_OPTIONS
            val labels = options.map { "${it} 秒${if (it == 10) "（默认）" else ""}" }.toTypedArray()
            choose(
                "持续低速时长",
                labels,
                options.indexOf(SmartScheduler.burstSeconds(activity)).coerceAtLeast(0),
            ) { index ->
                SmartScheduler.prefs(activity).edit()
                    .putInt(SmartScheduler.KEY_BURST_SECONDS, options[index]).apply()
                refresh(view)
            }
        }
        view.find<TextView>(R.id.text_protect).setOnClickListener {
            val options = SmartScheduler.PROTECT_MINUTES_OPTIONS
            val labels = options.map { "$it 分钟" }.toTypedArray()
            choose(
                "重置后保护期",
                labels,
                options.indexOf(SmartScheduler.protectMinutes(activity)).coerceAtLeast(0),
            ) { index ->
                SmartScheduler.prefs(activity).edit()
                    .putInt(SmartScheduler.KEY_PROTECT_MINUTES, options[index]).apply()
                refresh(view)
            }
        }
        view.find<TextView>(R.id.text_daily).setOnClickListener {
            val options = SmartScheduler.DAILY_LIMIT_OPTIONS
            val labels = options.map { "$it 次" }.toTypedArray()
            choose(
                "每日智能重置上限",
                labels,
                options.indexOf(SmartScheduler.dailyLimit(activity)).coerceAtLeast(0),
            ) { index ->
                SmartScheduler.prefs(activity).edit()
                    .putInt(SmartScheduler.KEY_DAILY_LIMIT, options[index]).apply()
                refresh(view)
            }
        }
        view.find<TextView>(R.id.text_heavy_apps).setOnClickListener {
            activity.startActivity(Intent(activity, HeavyAppsActivity::class.java))
        }

        AlertDialog.Builder(activity)
            .setTitle("智能辅助设置")
            .setView(view)
            .setPositiveButton("完成", null)
            .show()
    }

    private fun bindSwitch(view: View, id: Int, checked: Boolean, onChanged: (Boolean) -> Unit) {
        view.find<Switch>(id).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, value -> onChanged(value) }
        }
    }

    private fun choose(
        title: String,
        labels: Array<String>,
        checked: Int,
        onPicked: (Int) -> Unit,
    ) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                onPicked(which)
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refresh(view: View) {
        view.find<TextView>(R.id.text_threshold).text =
            "限速阈值：${SmartScheduler.lowKb(activity)} KB/s（上下行合计）"
        view.find<TextView>(R.id.text_burst).text =
            "持续低速时长：${SmartScheduler.burstSeconds(activity)} 秒"
        view.find<TextView>(R.id.text_protect).text =
            "重置后保护期：${SmartScheduler.protectMinutes(activity)} 分钟"
        view.find<TextView>(R.id.text_daily).text =
            "每日智能重置上限：${SmartScheduler.dailyLimit(activity)} 次"
        view.find<TextView>(R.id.text_heavy_apps).text =
            "选择大流量应用（已选 ${SmartScheduler.heavyPackages(activity).size} 个）"
    }
}
