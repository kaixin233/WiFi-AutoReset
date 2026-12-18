package com.kaixin233.wifiautoreset

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** 单页仪表盘：实时网速、悬浮窗、定时任务、设备操作与后台保活；执行日志独立成页。 */
class DashboardPage(
    private val activity: Activity,
    override val view: View,
    private val onOpenLogs: () -> Unit,
    private val onStatusChanged: () -> Unit = {},
) : PageController {

    private var monitor: SpeedMonitor? = null
    private var automation: AutomationController? = null
    private var pendingOverlayPermission = false
    private var updatingOverlaySwitch = false
    /** 本次进入页面以来的上下行峰值，随采样刷新展示。 */
    private var peakDown = 0L
    private var peakUp = 0L
    /** 实时网速采样开关状态，持久化到 SharedPreferences，默认开启。 */
    private var speedEnabled = true

    /** 首次访问时（布局仍是竖屏单列）缓存卡片 View，之后重排都复用这些实例与固定顺序。 */
    private val dashboardCards: List<View> by lazy {
        val host = view.find<LinearLayout>(R.id.dashboard_cards)
        (0 until host.childCount).map { host.getChildAt(it) }
    }

    init {
        applyColumns()
        speedEnabled = AlarmScheduler.prefs(activity).getBoolean(KEY_SPEED_ENABLED, true)
        monitor = SpeedMonitor { rx, tx ->
            activity.runOnUiThread {
                if (!speedEnabled) return@runOnUiThread
                view.find<TextView>(R.id.text_speed_down).text =
                    Logic.speedText(true, Utils.formatSpeed(rx))
                view.find<TextView>(R.id.text_speed_up).text =
                    Logic.speedText(true, Utils.formatSpeed(tx))
                if (rx > peakDown) peakDown = rx
                if (tx > peakUp) peakUp = tx
                view.find<TextView>(R.id.text_speed_peak).text = Logic.peakText(
                    Utils.formatSpeed(peakDown),
                    Utils.formatSpeed(peakUp),
                )
                syncOverlaySwitch()
            }
        }

        view.find<Button>(R.id.btn_factory).setOnClickListener {
            confirm(
                "恢复出厂设置",
                "仅在当前 WiFi 为 MiFi-281F 时执行。此操作会清空随身 WiFi 全部配置并重启，手机将断网。确认继续？",
                action = {
                    val app = activity.applicationContext
                    val check = SmartScheduler.diagnoseTargetFresh(app)
                    if (!check.ok) {
                        // 给出具体原因，而不是笼统一句「不是 MiFi-281F」。
                        throw IllegalStateException(targetIssueMessage(check.issue, check.detail))
                    }
                    val body = MifiClient.factoryReset()
                    // 手动重置成功后刷新计时基准并重新排程：倒计时从这一刻重新开始。
                    AlarmScheduler.markReset(app)
                    SmartScheduler.noteExternalReset(app)
                    if (AlarmScheduler.isEnabled(app)) AlarmScheduler.schedule(app)
                    body
                },
                onFailure = { error ->
                    val dialog = AlertDialog.Builder(activity)
                        .setTitle("重置失败")
                        .setMessage(error.message.orEmpty().ifBlank { "未知原因，请稍后重试" })
                        .setNegativeButton("关闭", null)
                    // 校验类失败可直接跳到智能设置里重新绑定 / 解除绑定。
                    if (error is IllegalStateException) {
                        dialog.setPositiveButton("打开智能设置") { _, _ ->
                            SmartSettingsController(activity).show()
                        }
                    }
                    dialog.show()
                },
            )
        }
        view.find<Button>(R.id.btn_open_web).setOnClickListener { openManagementPage() }
        view.find<Button>(R.id.btn_open_logs).setOnClickListener { onOpenLogs() }

        setupSpeedSwitch()
        setupOverlaySwitch()
        setupOverlayStyle()
        automation = AutomationController(activity, view, onStateChanged = { refreshStatusOverview() })
        refreshStatusOverview()
    }

    /**
     * 实时网速开关：关闭时真正停掉采样（省电省流量），数值区改为占位符与提示，
     * 状态落盘到 SharedPreferences，重进 App 保持用户上次选择。
     */
    private fun setupSpeedSwitch() {
        applySpeedDisplay()
        view.find<Switch>(R.id.switch_speed).setOnCheckedChangeListener { _, checked ->
            if (checked == speedEnabled) return@setOnCheckedChangeListener
            speedEnabled = checked
            AlarmScheduler.prefs(activity).edit()
                .putBoolean(KEY_SPEED_ENABLED, checked).apply()
            if (checked) {
                peakDown = 0L
                peakUp = 0L
                monitor?.start()
            } else {
                monitor?.stop()
            }
            applySpeedDisplay()
        }
    }

    /** 按当前开关状态刷新网速卡：关闭时隐藏数值区、显示占位与提示。 */
    private fun applySpeedDisplay() {
        view.find<Switch>(R.id.switch_speed).isChecked = speedEnabled
        view.find<View>(R.id.speed_values).visibility =
            if (speedEnabled) View.VISIBLE else View.GONE
        val peak = view.find<TextView>(R.id.text_speed_peak)
        if (speedEnabled) {
            peak.text = Logic.peakText(
                Utils.formatSpeed(peakDown),
                Utils.formatSpeed(peakUp),
            )
        } else {
            peak.text = Logic.speedHintText(false, "")
        }
        // 关闭后回到前台不自动恢复采样，由 onShow 依据 speedEnabled 决定。
    }

    override fun onShow() {
        if (speedEnabled) monitor?.start()
        automation?.onShow()
        syncOverlaySwitch()
        refreshStatusOverview()
        // 划掉任务卡片后服务可能被回收：开关仍开时补拉，避免开关显示打开却没有悬浮窗。
        OverlayService.ensureRunning(activity)
    }

    override fun onHide() {
        monitor?.stop()
        automation?.onHide()
    }

    override fun onResume() {
        automation?.onResume()
        syncOverlaySwitch()
        refreshStatusOverview()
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
        monitor = null
    }

    /** 旋转时重新分列：Activity 声明了 configChanges，系统不会自动重建布局。 */
    override fun onConfigurationChanged() = applyColumns()

    /**
     * 横屏两列、竖屏单列，完全可逆。卡片 View 实例与顺序始终复用，
     * 因此倒计时、开关状态、点击监听在旋转后都不会丢失或错序。
     */
    private fun applyColumns() {
        val cards = dashboardCards
        if (cards.isEmpty()) return
        val host = view.find<LinearLayout>(R.id.dashboard_cards)
        // 先逐个从旧父容器摘下，再清空 host（可能残留临时列容器），最后统一重新挂载。
        cards.forEach { card -> (card.parent as? ViewGroup)?.removeView(card) }
        host.removeAllViews()

        val landscape = activity.resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        host.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (!landscape) {
            cards.forEach { host.addView(it) }
            return
        }

        val groups = DashboardLayout.assignColumns(CARD_WEIGHTS.take(cards.size))
        groups.forEachIndexed { columnIndex, indexes ->
            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f,
                ).apply { if (columnIndex == 0) marginEnd = dp(6) }
            }
            indexes.forEach { index -> column.addView(cards[index]) }
            host.addView(column)
        }
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun setupOverlaySwitch() {
        val switch = view.find<Switch>(R.id.switch_overlay)
        setOverlaySwitch(OverlayService.isEnabled(activity) && Settings.canDrawOverlays(activity))
        switch.setOnCheckedChangeListener { _, checked ->
            if (updatingOverlaySwitch) return@setOnCheckedChangeListener
            if (!checked) {
                OverlayService.stop(activity)
                refreshStatusOverview()
                return@setOnCheckedChangeListener
            }
            if (Settings.canDrawOverlays(activity)) {
                OverlayService.start(activity)
                refreshStatusOverview()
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
            fontButton.text = "字号：${OverlayService.fontSp(activity)}sp"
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
            offsetButton.text = "水平微调：${OverlayService.topOffsetDp(activity)}dp"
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

    /** 刷新顶部四项运行状态圆点与文案，并同步标题栏汇总。 */
    private fun refreshStatusOverview() {
        val overlayOn = OverlayService.isEnabled(activity) && Settings.canDrawOverlays(activity)
        val bound = SmartScheduler.boundBssid(activity).isNotBlank()
        val items = listOf(
            Triple(R.id.dot_fixed, R.id.text_fixed_state, AlarmScheduler.isEnabled(activity)),
            Triple(R.id.dot_smart, R.id.text_smart_state, SmartScheduler.isEnabled(activity)),
            Triple(R.id.dot_overlay, R.id.text_overlay_state, overlayOn),
            Triple(R.id.dot_device, R.id.text_device_state, bound),
        )
        val onColor = activity.resources.getColor(R.color.success, activity.theme)
        val offColor = activity.resources.getColor(R.color.nav_unchecked, activity.theme)
        items.forEach { (dotId, textId, on) ->
            view.find<View>(dotId).backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (on) onColor else offColor,
            )
            view.find<TextView>(textId).text = if (on) "已开启" else "已关闭"
        }
        // 设备绑定项单独文案，避免和开关项混用「已开启」。
        view.find<TextView>(R.id.text_device_state).text = if (bound) "已绑定" else "未绑定"
        onStatusChanged()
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

    /** 用系统浏览器打开随身 WiFi 管理页，不再在 App 内嵌 WebView。 */
    private fun openManagementPage() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://192.168.1.1"))
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, "未找到可用浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirm(
        title: String,
        message: String,
        action: () -> String,
        onFailure: ((Exception) -> Unit)? = null,
    ) {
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
                            if (onFailure != null) {
                                onFailure(error)
                            } else {
                                Toast.makeText(activity, "失败：${error.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                )
            }
            .show()
    }

    companion object {
        /** 实时网速采样开关是否开启，默认 true。 */
        private const val KEY_SPEED_ENABLED = "speed_monitor_enabled"
        /** 六张卡的预估相对高度：运行状态最矮、定时+智能最高，贪心分列时保持视觉均衡。 */
        private val CARD_WEIGHTS = listOf(2, 3, 4, 6, 3, 2)
    }
}
