package com.kaixin233.wifiautoreset

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher

/** 纯原生主界面：标题栏 + 仪表盘 / 独立日志页，在同一 Activity 内切换。 */
class MainActivity : Activity() {

    private var page: PageController? = null
    private var isLogsPage = false
    private var headerBasePaddingTop: Int? = null
    private var containerBasePaddingBottom: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setupEdgeToEdge()

        findViewById<View>(R.id.btn_back).setOnClickListener { showDashboard() }
        findViewById<View>(R.id.btn_about).setOnClickListener { showAbout() }
        showDashboard()

        // 预测式返回（Manifest 的 enableOnBackInvokedCallback=true）下，系统改用
        // OnBackInvokedCallback 派发返回手势，onBackPressed() 不再被调用。
        // 必须在这里接管：日志页消费返回退回仪表盘，主页则显式 finish 退出。
        // 用 PRIORITY_DEFAULT：让 AlertDialog 后注册的回调优先，保证关于弹窗能正常关闭。
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
        ) { handleBack() }

        requestNotificationPermissionIfNeeded()
        // 若任一自动任务已启用但守护服务未运行（如被系统清理后重新进入），补拉一次。
        if (AlarmScheduler.isEnabled(this) || SmartScheduler.isEnabled(this)) {
            KeepAliveService.start(this)
        }
        if (SmartScheduler.isEnabled(this)) SmartScheduler.scheduleSample(this)
    }

    /** 切换页面：先销毁旧页面，再挂载新页面并同步标题栏。 */
    private fun swapPage(next: PageController, titleRes: Int, logs: Boolean) {
        page?.onHide()
        page?.onDestroy()
        val holder = findViewById<ViewGroup>(R.id.container)
        holder.removeAllViews()
        page = next.also { holder.addView(it.view) }
        isLogsPage = logs
        findViewById<TextView>(R.id.toolbar_title).setText(titleRes)
        findViewById<View>(R.id.btn_back).visibility =
            if (logs) View.VISIBLE else View.GONE
        next.onShow()
    }

    private fun showDashboard() {
        val holder = findViewById<ViewGroup>(R.id.container)
        val pageView = layoutInflater.inflate(R.layout.page_dashboard, holder, false)
        swapPage(
            DashboardPage(
                this,
                pageView,
                onOpenLogs = { showLogs() },
                onStatusChanged = { refreshSubtitle() },
            ),
            R.string.title_dashboard,
            false,
        )
        refreshSubtitle()
    }

    /** 标题栏副标题：实时汇总四项运行状态，切换页面与从后台恢复时同步。 */
    private fun refreshSubtitle() {
        val active = listOf(
            AlarmScheduler.isEnabled(this),
            SmartScheduler.isEnabled(this),
            OverlayService.isEnabled(this) && android.provider.Settings.canDrawOverlays(this),
            SmartScheduler.boundBssid(this).isNotBlank(),
        ).count { it }
        findViewById<TextView>(R.id.toolbar_subtitle).text = Logic.statusSummary(active, 4)
    }

    /** 关于弹窗：版本、能力与恢复出厂风险提示集中一处。 */
    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle(R.string.about_title)
            .setMessage(R.string.about_message)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun showLogs() {
        val holder = findViewById<ViewGroup>(R.id.container)
        val pageView = layoutInflater.inflate(R.layout.page_logs, holder, false)
        swapPage(LogsPage(this, pageView), R.string.title_logs, true)
    }

    /**
     * 返回处理统一入口：日志页等子页消费返回退回仪表盘，主页则结束 Activity。
     * 注册了 OnBackInvokedCallback 后系统默认的「结束 Activity」被本回调取代，
     * 因此主页分支必须显式 finish()，否则返回手势会变成无响应。
     * 手势（OnBackInvokedCallback）与三键（onBackPressed）两条通路共用此判断。
     */
    private fun handleBack() {
        if (Logic.backConsumedByPage(isLogsPage)) {
            showDashboard()
        } else {
            finish()
        }
    }

    /** 三键导航兜底；手势导航走 OnBackInvokedCallback，两者不会同时触发。 */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        handleBack()
    }

    override fun onResume() {
        super.onResume()
        page?.onShow()
        page?.onResume()
        refreshSubtitle()
    }

    override fun onPause() {
        page?.onHide()
        super.onPause()
    }

    /**
     * 横竖屏切换：Activity 声明了 configChanges，此回调比 Service 的更可靠。
     * 转发给悬浮窗服务重新按新屏幕尺寸钳制窗口，防止部分 ROM 上 Service 回调不触发导致窗口越界隐藏。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // v2.20.0：Activity 声明了 configChanges，仪表盘需自行在单列 / 双列间切换。
        page?.onConfigurationChanged()
        OverlayService.requestRelayout(this)
    }

    /** 系统文件选择器返回后执行设置导入 / 导出。 */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode != REQ_EXPORT && requestCode != REQ_IMPORT) return
        Utils.async(
            {
                if (requestCode == REQ_EXPORT) {
                    SettingsBackup.export(this, uri)
                } else {
                    val result = SettingsBackup.import(this, uri)
                    applyImportedSettings()
                    result
                }
            },
            { value, error ->
                if (error == null) {
                    Toast.makeText(this, value ?: "已完成", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "操作失败：${error.message}", Toast.LENGTH_LONG).show()
                }
            },
        )
    }

    /** 导入后让闹钟与守护服务立即按新设置生效，无需重启 App。 */
    private fun applyImportedSettings() {
        if (AlarmScheduler.isEnabled(this)) {
            AlarmScheduler.schedule(this)
        } else {
            AlarmScheduler.cancel(this)
        }
        if (SmartScheduler.isEnabled(this)) {
            SmartScheduler.resetState(this)
            SmartScheduler.scheduleSample(this, 5_000L)
        } else {
            SmartScheduler.cancelAll(this)
            SmartScheduler.resetState(this)
        }
        if (AlarmScheduler.isEnabled(this) || SmartScheduler.isEnabled(this)) {
            KeepAliveService.start(this)
        } else {
            KeepAliveService.stop(this)
        }
    }

    /** WiFi 信息权限（绑定设备）授权完成后，提示用户回到设置页重试绑定。 */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_WIFI_INFO &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "权限已授予，请再次点击「绑定当前 MiFi 设备」", Toast.LENGTH_SHORT).show()
        }
    }

    /** Android 13+ 首次进入时申请通知权限，用于定时任务执行结果提示。 */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
    }

    private fun setupEdgeToEdge() {
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lightStatus = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            val lightNav = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val appearance = if (night) 0 else lightStatus or lightNav
            window.insetsController?.setSystemBarsAppearance(appearance, lightStatus or lightNav)

            window.decorView.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                // v2.20.0：insets 必须加给整个标题栏，而不是只加给标题 TextView。
                // 只给标题加内边距时，日志页的返回箭头仍贴在状态栏下方，与标题明显不在同一水平线。
                val toolbar = findViewById<View>(R.id.toolbar)
                val container = findViewById<View>(R.id.container)
                val toolbarTop = headerBasePaddingTop ?: toolbar.paddingTop.also { headerBasePaddingTop = it }
                toolbar.setPadding(toolbar.paddingStart, toolbarTop + bars.top, toolbar.paddingEnd, toolbar.paddingBottom)
                val bottom = containerBasePaddingBottom
                    ?: container.paddingBottom.also { containerBasePaddingBottom = it }
                container.setPadding(container.paddingStart, container.paddingTop, container.paddingEnd, bottom + bars.bottom)
                v.onApplyWindowInsets(insets)
            }
        } else {
            @Suppress("DEPRECATION")
            var flags = window.decorView.systemUiVisibility or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            flags = if (night) {
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            } else {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = flags
        }
    }

    override fun onDestroy() {
        page?.onDestroy()
        page = null
        super.onDestroy()
    }

    companion object {
        private const val REQ_NOTIFICATION = 2001
        const val REQ_WIFI_INFO = 2002
        const val REQ_EXPORT = 2003
        const val REQ_IMPORT = 2004
    }
}
