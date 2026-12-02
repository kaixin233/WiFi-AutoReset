package com.kaixin233.wifiautoreset

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.view.View
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 智能辅助的细粒度设置弹窗：阈值、持续低速时长、峰值容忍度、保护期、每日上限、
 * 大流量应用、免打扰时段、设备绑定、设置导入导出与各项检测开关。
 * 修改立即写入 SharedPreferences，下个采样周期生效。
 */
class SmartSettingsController(private val activity: Activity) {

    fun show() {
        val warnings = SmartScheduler.configWarnings(activity)
        if (warnings.isNotEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle("配置提示")
                .setMessage(warnings.joinToString("\n\n") { "• $it" })
                .setPositiveButton("知道了，继续设置") { _, _ -> showPanel() }
                .setNegativeButton("返回", null)
                .show()
            return
        }
        showPanel()
    }

    private fun showPanel() {
        val view = activity.layoutInflater.inflate(R.layout.dialog_smart_settings, null)
        refresh(view)

        bindSwitch(view, R.id.switch_adaptive, SmartScheduler.adaptive(activity)) {
            SmartScheduler.prefs(activity).edit()
                .putBoolean(SmartScheduler.KEY_ADAPTIVE, it).apply()
            refresh(view)
        }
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
        bindSwitch(view, R.id.switch_dnd, SmartScheduler.dndEnabled(activity)) {
            SmartScheduler.prefs(activity).edit()
                .putBoolean(SmartScheduler.KEY_DND_ENABLED, it).apply()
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
        view.find<TextView>(R.id.text_peak).setOnClickListener {
            val options = SmartScheduler.PEAK_TOLERANCE_OPTIONS
            val labels = options.map {
                if (it == 0) "0%（严格：任一秒达标即放弃）" else "$it%（允许少量瞬时峰值）"
            }.toTypedArray()
            choose(
                "峰值容忍度",
                labels,
                options.indexOf(SmartScheduler.peakTolerance(activity)).coerceAtLeast(0),
            ) { index ->
                SmartScheduler.prefs(activity).edit()
                    .putInt(SmartScheduler.KEY_PEAK_TOLERANCE, options[index]).apply()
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
        view.find<TextView>(R.id.text_dnd_start).setOnClickListener {
            pickTime(SmartScheduler.dndStartMinute(activity)) { minute ->
                SmartScheduler.prefs(activity).edit()
                    .putInt(SmartScheduler.KEY_DND_START_MIN, minute).apply()
                refresh(view)
            }
        }
        view.find<TextView>(R.id.text_dnd_end).setOnClickListener {
            pickTime(SmartScheduler.dndEndMinute(activity)) { minute ->
                SmartScheduler.prefs(activity).edit()
                    .putInt(SmartScheduler.KEY_DND_END_MIN, minute).apply()
                refresh(view)
            }
        }
        view.find<TextView>(R.id.text_bound_device).setOnClickListener {
            if (!SmartScheduler.hasWifiInfoPermission(activity)) {
                activity.requestPermissions(
                    SmartScheduler.wifiInfoPermissions(),
                    MainActivity.REQ_WIFI_INFO,
                )
                Toast.makeText(activity, "请先授予「附近设备 / 位置信息」权限以读取 WiFi 名称", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val ok = SmartScheduler.bindCurrentDevice(activity)
            Toast.makeText(
                activity,
                if (ok) "已绑定当前 WiFi 设备，之后仅在该设备下重置" else "读取不到当前 WiFi，请连接后重试",
                Toast.LENGTH_SHORT,
            ).show()
            refresh(view)
        }
        view.find<TextView>(R.id.text_unbind_device).setOnClickListener {
            SmartScheduler.clearBoundDevice(activity)
            Toast.makeText(activity, "已解除绑定，恢复仅按固件指纹识别", Toast.LENGTH_SHORT).show()
            refresh(view)
        }
        view.find<TextView>(R.id.text_export).setOnClickListener {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "wifi_auto_reset_settings.json")
            }
            activity.startActivityForResult(intent, MainActivity.REQ_EXPORT)
        }
        view.find<TextView>(R.id.text_import).setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
            }
            activity.startActivityForResult(intent, MainActivity.REQ_IMPORT)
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

    private fun pickTime(initialMinute: Int, onPicked: (Int) -> Unit) {
        TimePickerDialog(
            activity,
            { _, hour, minute -> onPicked(hour * 60 + minute) },
            initialMinute / 60,
            initialMinute % 60,
            true,
        ).show()
    }

    private fun refresh(view: View) {
        view.find<TextView>(R.id.text_threshold).text =
            "限速阈值：${SmartScheduler.thresholdText(activity)}（上下行合计）"
        val baseline = SmartScheduler.baselineKb(activity)
        view.find<TextView>(R.id.text_baseline).text = if (baseline > 0L) {
            "正常速率基线：$baseline KB/s（自适应阈值 = 基线×40%，与设定值取较小）"
        } else {
            "正常速率基线 · 暂无样本（保护期核验成功后自动学习）"
        }
        view.find<TextView>(R.id.text_burst).text =
            "持续低速时长：${SmartScheduler.burstSeconds(activity)} 秒"
        view.find<TextView>(R.id.text_peak).text =
            "峰值容忍度：${SmartScheduler.peakTolerance(activity)}%"
        view.find<TextView>(R.id.text_protect).text =
            "重置后保护期：${SmartScheduler.protectMinutes(activity)} 分钟"
        view.find<TextView>(R.id.text_daily).text =
            "每日智能重置上限：${SmartScheduler.dailyLimit(activity)} 次"
        view.find<TextView>(R.id.text_heavy_apps).text =
            "选择大流量应用（已选 ${SmartScheduler.heavyPackages(activity).size} 个）"
        view.find<TextView>(R.id.text_dnd_start).text =
            "免打扰开始：${SmartScheduler.minuteLabel(SmartScheduler.dndStartMinute(activity))}"
        view.find<TextView>(R.id.text_dnd_end).text =
            "免打扰结束：${SmartScheduler.minuteLabel(SmartScheduler.dndEndMinute(activity))}"
        view.find<TextView>(R.id.text_bound_device).text = SmartScheduler.boundDeviceText(activity)
    }
}
