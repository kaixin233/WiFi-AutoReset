package com.kaixin233.wifiautoreset

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** 单页仪表盘：实时网速、悬浮窗、定时任务、设备操作、后台保活与执行日志。 */
class DashboardPage(
    private val activity: Activity,
    override val view: View,
) : PageController {

    private var monitor: SpeedMonitor? = null
    private var automation: AutomationController? = null
    private var logs: LogSectionController? = null
    private var pendingOverlayPermission = false
    private var updatingOverlaySwitch = false

    init {
        monitor = SpeedMonitor { rx, tx ->
            activity.runOnUiThread {
                view.find<TextView>(R.id.text_speed_down).text = Utils.formatSpeed(rx)
                view.find<TextView>(R.id.text_speed_up).text = Utils.formatSpeed(tx)
                syncOverlaySwitch()
            }
        }

        view.find<Button>(R.id.btn_factory).setOnClickListener {
            confirm("恢复出厂设置", "仅在当前 WiFi 为 MiFi-281F 时执行。此操作会清空随身 WiFi 全部配置并重启，手机将断网。确认继续？") {
                if (!SmartScheduler.isTargetNetworkFresh(activity.applicationContext)) {
                    throw IllegalStateException("当前不是 MiFi-281F 的 WiFi，已取消重置")
                }
                val body = MifiClient.factoryReset()
                // 手动重置成功后刷新计时基准并重新排程：倒计时从这一刻重新开始。
                val app = activity.applicationContext
                AlarmScheduler.markReset(app)
                SmartScheduler.noteExternalReset(app)
                if (AlarmScheduler.isEnabled(app)) AlarmScheduler.schedule(app)
                body
            }
        }
        view.find<Button>(R.id.btn_open_web).setOnClickListener { openManagementPage() }
        view.find<Button>(R.id.btn_device_status).setOnClickListener { showDeviceStatus() }

        setupOverlaySwitch()
        setupOverlayStyle()
        automation = AutomationController(activity, view)
        logs = LogSectionController(activity, view)
    }

    override fun onShow() {
        monitor?.start()
        automation?.onShow()
        logs?.onShow()
        syncOverlaySwitch()
        // 划掉任务卡片后服务可能被回收：开关仍开时补拉，避免开关显示打开却没有悬浮窗。
        OverlayService.ensureRunning(activity)
    }

    override fun onHide() {
        monitor?.stop()
        automation?.onHide()
    }

    override fun onResume() {
        automation?.onResume()
        logs?.onResume()
        syncOverlaySwitch()
        if (pendingOverlayPermission) {
            pendingOverlayPermission = false
            if (Settings.canDrawOverlays(activity)) {
                setOverlaySwitch(true)
                OverlayService.start(activity)
                Toast.makeText(activity, "悬浮窗已开启", Toast.LENGTH_SHORT).show()
            } else {
                setOverlaySwitch(false)
                Toast.makeText(activity, "未获得悬浮窗权限", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        onHide()
        automation?.onDestroy()
        automation = null
        logs = null
        monitor = null
    }

    private fun setupOverlaySwitch() {
        val switch = view.find<Switch>(R.id.switch_overlay)
        setOverlaySwitch(OverlayService.isEnabled(activity) && Settings.canDrawOverlays(activity))
        switch.setOnCheckedChangeListener { _, checked ->
            if (updatingOverlaySwitch) return@setOnCheckedChangeListener
            if (!checked) {
                OverlayService.stop(activity)
                return@setOnCheckedChangeListener
            }
            if (Settings.canDrawOverlays(activity)) {
                OverlayService.start(activity)
            } else {
                pendingOverlayPermission = true
                Toast.makeText(activity, "请允许本应用显示悬浮窗", Toast.LENGTH_LONG).show()
                try {
                    activity.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${activity.packageName}"),
                        ),
                    )
                } catch (_: ActivityNotFoundException) {
                    pendingOverlayPermission = false
                    setOverlaySwitch(false)
                    Toast.makeText(activity, "未找到悬浮窗设置页", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun setupOverlayStyle() {
        val button = view.find<Button>(R.id.btn_overlay_style)
        fun refreshLabel() {
            button.text = when (OverlayService.getStyle(activity)) {
                OverlayService.STYLE_COMPACT_TOP -> "悬浮窗样式：单行贴顶（固定）"
                else -> "悬浮窗样式：两行（可拖动）"
            }
        }
        refreshLabel()
        button.setOnClickListener {
            val labels = arrayOf("两行（可拖动）", "单行贴顶（固定，居中）")
            AlertDialog.Builder(activity)
                .setTitle("选择悬浮窗样式")
                .setSingleChoiceItems(labels, OverlayService.getStyle(activity)) { dialog, which ->
                    if (which != OverlayService.getStyle(activity)) {
                        OverlayService.setStyle(activity, which)
                        refreshLabel()
                        OverlayService.requestRelayout(activity)
                        Toast.makeText(activity, "样式已切换", Toast.LENGTH_SHORT).show()
                    }
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        val fontButton = view.find<Button>(R.id.btn_overlay_font)
        fun refreshFontLabel() {
            fontButton.text = "悬浮窗字号：${OverlayService.fontSp(activity)}sp（自由设置）"
        }
        refreshFontLabel()
        fontButton.setOnClickListener {
            val input = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(OverlayService.fontSp(activity).toString())
                setSelection(text.length)
            }
            AlertDialog.Builder(activity)
                .setTitle("悬浮窗字号")
                .setMessage(
                    "可输入 ${OverlayService.MIN_FONT_SP} ~ ${OverlayService.MAX_FONT_SP} 之间的任意数值，" +
                        "窗口尺寸会随字号自动调整。",
                )
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定") { _, _ ->
                    val sp = input.text.toString().trim().toIntOrNull()
                    if (sp == null || sp !in OverlayService.MIN_FONT_SP..OverlayService.MAX_FONT_SP) {
                        Toast.makeText(
                            activity,
                            "请输入 ${OverlayService.MIN_FONT_SP} ~ ${OverlayService.MAX_FONT_SP} 之间的数字",
                            Toast.LENGTH_SHORT,
                        ).show()
                    } else {
                        OverlayService.setFontSp(activity, sp)
                        refreshFontLabel()
                        OverlayService.requestRelayout(activity)
                    }
                }
                .show()
        }

        val offsetButton = view.find<Button>(R.id.btn_overlay_offset)
        fun refreshOffsetLabel() {
            offsetButton.text = "贴顶水平微调：${OverlayService.topOffsetDp(activity)}dp"
        }
        refreshOffsetLabel()
        offsetButton.setOnClickListener {
            val input = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(OverlayService.topOffsetDp(activity).toString())
                setSelection(text.length)
            }
            AlertDialog.Builder(activity)
                .setTitle("贴顶水平微调")
                .setMessage(
                    "仅单行贴顶生效：正数向右、负数向左，范围 -240 ~ 240dp。\n" +
                        "系统会自动避让前摄挖孔；若你的机型仍被遮挡，可在这里手动挪开。",
                )
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定") { _, _ ->
                    val dp = input.text.toString().trim().toIntOrNull()
                    if (dp == null || dp !in -240..240) {
                        Toast.makeText(activity, "请输入 -240 ~ 240 之间的数字", Toast.LENGTH_SHORT).show()
                    } else {
                        OverlayService.setTopOffsetDp(activity, dp)
                        refreshOffsetLabel()
                        OverlayService.requestRelayout(activity)
                    }
                }
                .show()
        }
    }

    private fun syncOverlaySwitch() {
        val enabled = OverlayService.isEnabled(activity)
        val permitted = Settings.canDrawOverlays(activity)
        // 用户在系统设置里撤销权限后，及时清理残留的前台服务与开关状态。
        if (enabled && !permitted) OverlayService.stop(activity)
        setOverlaySwitch(enabled && permitted)
    }

    private fun setOverlaySwitch(checked: Boolean) {
        val switch = view.find<Switch>(R.id.switch_overlay)
        if (switch.isChecked == checked) return
        updatingOverlaySwitch = true
        switch.isChecked = checked
        updatingOverlaySwitch = false
    }

    /** 按需读取设备只读状态（电量/信号/在线数/运行时长），不做任何轮询。 */
    private fun showDeviceStatus() {
        if (!SmartScheduler.isTargetNetworkFresh(activity.applicationContext)) {
            Toast.makeText(activity, "当前不是 MiFi-281F，无法读取设备状态", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(activity, "正在读取…", Toast.LENGTH_SHORT).show()
        Utils.async<Pair<List<DeviceStatusParser.Item>, List<DeviceStatusParser.Item>>>(
            {
                val status = try {
                    DeviceStatusParser.parse(MifiClient.statusInfo())
                } catch (e: Exception) {
                    listOf(DeviceStatusParser.Item("实时状态", "读取失败：${e.message}", true))
                }
                val info = try {
                    DeviceStatusParser.parse(MifiClient.deviceInfo())
                } catch (e: Exception) {
                    listOf(DeviceStatusParser.Item("设备信息", "读取失败：${e.message}", true))
                }
                status to info
            },
            { result, error ->
                if (error != null || result == null) {
                    Toast.makeText(
                        activity,
                        "读取失败：${error?.message ?: "无数据"}",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    showStatusDialog(result.first, result.second)
                }
            },
        )
    }

    /** 两段式 key-value 排版：字段中文名在左、值在右，失败项标红。 */
    private fun showStatusDialog(
        status: List<DeviceStatusParser.Item>,
        info: List<DeviceStatusParser.Item>,
    ) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 4, 0, 4)
        }

        fun addSection(title: String, items: List<DeviceStatusParser.Item>) {
            container.addView(TextView(activity).apply {
                text = title
                textSize = 14f
                setTextColor(activity.resources.getColor(R.color.primary, activity.theme))
                setPadding(0, 10, 0, 4)
            })
            items.forEach { item ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 5, 0, 5)
                }
                row.addView(TextView(activity).apply {
                    text = item.label
                    textSize = 13f
                    setTextColor(activity.resources.getColor(R.color.text_muted, activity.theme))
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
                })
                row.addView(TextView(activity).apply {
                    text = item.value
                    textSize = 13f
                    val color = if (item.failed) R.color.danger else R.color.text_primary
                    setTextColor(activity.resources.getColor(color, activity.theme))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                })
                container.addView(row)
            }
        }

        addSection("实时状态", status)
        addSection("设备信息", info)
        val scroll = ScrollView(activity).apply { addView(container) }
        AlertDialog.Builder(activity)
            .setTitle("设备状态（MiFi-281F）")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 用系统浏览器打开随身 WiFi 管理页，不再在 App 内嵌 WebView。 */
    private fun openManagementPage() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://192.168.1.1"))
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, "未找到可用浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirm(title: String, message: String, action: () -> String) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认执行") { _, _ ->
                Toast.makeText(activity, "正在执行…", Toast.LENGTH_SHORT).show()
                Utils.asyncUi(
                    { action() },
                    { error ->
                        if (error == null) {
                            AppLog.append(activity, LogEntry(LogEntry.now(), title, "成功"))
                            Toast.makeText(activity, "已执行", Toast.LENGTH_SHORT).show()
                        } else {
                            AppLog.append(activity, LogEntry(LogEntry.now(), title, "失败"))
                            Toast.makeText(activity, "失败：${error.message}", Toast.LENGTH_LONG).show()
                        }
                    },
                )
            }
            .show()
    }
}
