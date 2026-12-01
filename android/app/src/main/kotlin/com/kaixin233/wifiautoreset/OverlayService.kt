package com.kaixin233.wifiautoreset

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

/**
 * 实时网速悬浮窗：前台服务承载一个透明小窗，显示下载 / 上传速率。
 *
 * v2.11.0 重构要点（解决 HyperOS3 竖屏无法拖到屏幕顶部）：
 * 1. HyperOS/MIUI 会对悬浮窗做状态栏避让，FLAG_LAYOUT_IN_SCREEN 下 lp.y = 0
 *    实际显示在状态栏下方；改用 FLAG_LAYOUT_NO_LIMITS 允许 LP 坐标为负，
 *    从而真正覆盖到物理屏幕最顶端。
 * 2. NO_LIMITS 会关闭系统边界约束，因此不能再用 LP 坐标直接 clamp：
 *    每次挂载/拖动/自检都用 getLocationOnScreen 测量「LP 坐标 → 屏幕实际位置」
 *    的偏移，再按 getRealSize 得到的物理屏幕尺寸钳制实际显示位置。
 *    这样既能贴顶，又永远无法把窗口拖出物理屏幕。
 * 3. 偏好保存的是物理屏幕坐标而非 LP 坐标，横竖屏切换后按新的偏移反推，
 *    视觉位置保持稳定；旋转时创建全新 View，避开 parent 冲突。
 * 4. Service 与 Activity 双通道触发重布局，兼容部分 ROM 上 Service 配置变化回调不触发。
 * 5. 每秒自检：实际位置越界则钳制，窗口丢失则重建，权限撤销则清理开关。
 * 6. 省电：仅每秒采样一次 TrafficStats，无网络请求、无常驻轮询线程。
 */
class OverlayService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var monitor: SpeedMonitor? = null
    private var selfCheckStarted = false

    /**
     * LP 坐标与「屏幕上实际显示位置」的差值。
     * HyperOS 强制避让状态栏时 offsetY ≈ 状态栏高度：LP 的 y = -offsetY 才对应屏幕顶端。
     */
    private var offsetX = 0
    private var offsetY = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 少数 ROM 在配置变化时重建服务，此时 onStartCommand 不会再次调用。
        if (isEnabled(this) && Settings.canDrawOverlays(this)) {
            startForegroundNotification()
            showOverlay()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELAYOUT -> {
                // 由 Activity 配置变化转发而来；确保前台通知仍有效（幂等），再重布局。
                startForegroundNotification()
                if (isEnabled(this) && Settings.canDrawOverlays(this)) relayoutForRotation(0L)
                return START_STICKY
            }
        }
        if (!isEnabled(this) || !Settings.canDrawOverlays(this)) {
            setEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundNotification()
        showOverlay()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转动画期间屏幕指标可能尚未稳定，延迟重建并按新尺寸重新钳制坐标。
        relayoutForRotation(400L)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // MIUI 划掉任务卡片时可能顺带清掉进程；只要开关仍开启就尝试恢复。
        if (isEnabled(this) && Settings.canDrawOverlays(this)) ensureRunning(this)
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                Notifier.OVERLAY_NOTIFICATION_ID,
                Notifier.overlayNotification(this),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(Notifier.OVERLAY_NOTIFICATION_ID, Notifier.overlayNotification(this))
        }
    }

    /** 首次创建并挂载窗口。 */
    private fun showOverlay() {
        if (overlayView != null) return
        if (!Settings.canDrawOverlays(this)) {
            setEnabled(this, false)
            stopSelf()
            return
        }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val (view, lp) = createWindow(wm)
        windowManager = wm
        overlayView = view
        overlayParams = lp
        try {
            wm.addView(view, lp)
            viewAttached = true
        } catch (_: Exception) {
            viewAttached = false
            setEnabled(this, false)
            stopSelf()
            return
        }
        settleWindow(view, lp, wm)
        startMonitor(view)
        startSelfCheck()
    }

    /**
     * 创建全新的窗口 View 与参数。
     * 每次重建都用新 View，彻底避开 remove/add 同一 View 的 parent 冲突。
     */
    private fun createWindow(wm: WindowManager): Pair<View, WindowManager.LayoutParams> {
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_speed, null)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                // 允许负坐标，抵消 HyperOS 的状态栏避让，才能贴到物理屏幕顶部。
                // 出屏风险由下面的物理坐标闭环钳制兜底。
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 整窗轻微透明；布局本身为全透明背景，不遮挡背后内容。
            alpha = 0.92f
        }

        val (sw, sh) = screenSize(wm)
        val w = measuredWidth(view)
        val h = measuredHeight(view)
        val prefs = AlarmScheduler.prefs(this)
        // 偏好保存的是物理屏幕坐标；此时偏移未知，先原样写入，挂载后由 settleWindow 校正。
        lp.x = prefs.getInt(PREF_X, sw - w - edgePx())
        lp.y = prefs.getInt(PREF_Y, edgePx())

        attachTouch(view, wm, lp)
        return view to lp
    }

    /**
     * 窗口挂载后测量 ROM 引入的坐标偏移，按物理屏幕坐标重新钳制。
     * 必须在 View 完成 layout 后执行，否则 getLocationOnScreen 拿到的是 0,0。
     */
    private fun settleWindow(view: View, lp: WindowManager.LayoutParams, wm: WindowManager) {
        view.post {
            if (!view.isAttachedToWindow) return@post
            measureOffset(view, lp)
            val (sw, sh) = screenSize(wm)
            val w = if (view.width > 0) view.width else measuredWidth(view)
            val h = if (view.height > 0) view.height else measuredHeight(view)
            val prefs = AlarmScheduler.prefs(this@OverlayService)
            // 目标物理坐标来自偏好；减去偏移得到 LP 应使用的坐标。
            val targetX = prefs.getInt(PREF_X, sw - w - edgePx())
            val targetY = prefs.getInt(PREF_Y, edgePx())
            val (nx, ny) = clampPhysical(targetX - offsetX, targetY - offsetY, w, h, sw, sh)
            if (nx != lp.x || ny != lp.y) {
                lp.x = nx
                lp.y = ny
                try {
                    wm.updateViewLayout(view, lp)
                } catch (_: Exception) {
                    // 窗口刚被系统回收，自检会重建。
                }
            }
        }
    }

    /** 测量「LP 坐标 → 屏幕实际位置」的偏移，兼容 ROM 状态栏避让。 */
    private fun measureOffset(view: View, lp: WindowManager.LayoutParams) {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        offsetX = loc[0] - lp.x
        offsetY = loc[1] - lp.y
    }

    /**
     * 拖动：以「屏幕实际位置」为钳制对象，任何方向都无法移出物理屏幕，
     * 但可以一直拖到 y = 0（物理屏幕最顶端，覆盖状态栏）。
     */
    private fun attachTouch(view: View, wm: WindowManager, lp: WindowManager.LayoutParams) {
        var anchorX = 0f
        var anchorY = 0f
        var baseX = 0
        var baseY = 0
        var moved = false
        var lastTapAt = 0L
        view.setOnTouchListener { v, event ->
            val touched = v ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    anchorX = event.rawX
                    anchorY = event.rawY
                    baseX = lp.x
                    baseY = lp.y
                    // 旋转后 ROM 的偏移可能变化，拖动开始时重新测量。
                    if (touched.isAttachedToWindow) measureOffset(touched, lp)
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - anchorX).toInt()
                    val dy = (event.rawY - anchorY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) moved = true
                    val (sw, sh) = screenSize(wm)
                    val w = if (touched.width > 0) touched.width else measuredWidth(touched)
                    val h = if (touched.height > 0) touched.height else measuredHeight(touched)
                    val (nx, ny) = clampPhysical(baseX + dx, baseY + dy, w, h, sw, sh)
                    lp.x = nx
                    lp.y = ny
                    try {
                        wm.updateViewLayout(touched, lp)
                    } catch (_: Exception) {
                        // 窗口可能已被系统移除，自检会重建。
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        // 保存物理屏幕坐标，而非受 ROM 偏移影响的 LP 坐标。
                        AlarmScheduler.prefs(this@OverlayService).edit()
                            .putInt(PREF_X, lp.x + offsetX)
                            .putInt(PREF_Y, lp.y + offsetY)
                            .apply()
                    } else {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTapAt < 350L) {
                            setEnabled(this@OverlayService, false)
                            stopSelf()
                        } else {
                            lastTapAt = now
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    /** 旋转后重建：新建 View，并按当前屏幕尺寸与偏移重新计算安全坐标。 */
    private fun relayoutForRotation(delayMs: Long) {
        mainHandler.removeCallbacks(relayoutTask)
        if (delayMs > 0L) mainHandler.postDelayed(relayoutTask, delayMs)
        else relayoutTask.run()
    }

    private val relayoutTask = Runnable {
        if (!isEnabled(this@OverlayService) || !Settings.canDrawOverlays(this@OverlayService)) {
            stopSelf()
            return@Runnable
        }
        val wm = windowManager ?: getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        // 移除旧窗口（可能已被系统回收，忽略异常）。
        overlayView?.let { old ->
            try {
                wm.removeViewImmediate(old)
            } catch (_: Exception) {
                // 忽略：已不在 WindowManager 中。
            }
        }
        monitor?.stop()
        monitor = null
        viewAttached = false
        overlayView = null
        overlayParams = null

        // 新建 View：从 SharedPreferences 读取物理坐标并按新屏幕重新钳制。
        val (view, lp) = createWindow(wm)
        overlayView = view
        overlayParams = lp
        try {
            wm.addView(view, lp)
            viewAttached = true
        } catch (_: Exception) {
            viewAttached = false
        }
        settleWindow(view, lp, wm)
        startMonitor(view)
    }

    private fun startMonitor(view: View) {
        monitor?.stop()
        val down = view.find<TextView>(R.id.overlay_down)
        val up = view.find<TextView>(R.id.overlay_up)
        monitor = SpeedMonitor { rx, tx ->
            down.text = "↓ ${Utils.formatSpeedFixed(rx)}"
            up.text = "↑ ${Utils.formatSpeedFixed(tx)}"
        }.also { it.start() }
    }

    /** 每秒自检：实际位置越界则钳制，窗口丢失则重建，权限撤销则清理。 */
    private fun startSelfCheck() {
        if (selfCheckStarted) return
        selfCheckStarted = true
        mainHandler.post(object : Runnable {
            override fun run() {
                if (!selfCheckStarted) return
                selfCheck()
                mainHandler.postDelayed(this, 1000L)
            }
        })
    }

    private fun selfCheck() {
        if (!isEnabled(this) || !Settings.canDrawOverlays(this)) {
            setEnabled(this, false)
            stopSelf()
            return
        }
        val wm = windowManager ?: return
        val view = overlayView
        val lp = overlayParams
        if (view == null || lp == null) {
            relayoutForRotation(0L)
            return
        }
        if (!viewAttached || !view.isAttachedToWindow) {
            relayoutForRotation(0L)
            return
        }
        // 每秒重新测量偏移，防止 ROM 动态改变状态栏避让量。
        measureOffset(view, lp)
        val (sw, sh) = screenSize(wm)
        val w = if (view.width > 0) view.width else measuredWidth(view)
        val h = if (view.height > 0) view.height else measuredHeight(view)
        val (nx, ny) = clampPhysical(lp.x, lp.y, w, h, sw, sh)
        if (nx != lp.x || ny != lp.y) {
            lp.x = nx
            lp.y = ny
            try {
                wm.updateViewLayout(view, lp)
            } catch (_: Exception) {
                // 下一次自检会再次校正；窗口确实丢失时会走上面的重建分支。
            }
        }
    }

    /**
     * 把窗口限制在物理屏幕内。入参与返回值都是 LP 坐标，
     * 但钳制依据是「LP 坐标 + offset」得到的屏幕实际位置。
     * 因此允许 LP 坐标为负（贴到物理屏幕顶端），却不会真的移出屏幕。
     */
    private fun clampPhysical(
        x: Int, y: Int, w: Int, h: Int, screenW: Int, screenH: Int,
    ): Pair<Int, Int> {
        val px = (x + offsetX).coerceIn(0, (screenW - w).coerceAtLeast(0))
        val py = (y + offsetY).coerceIn(0, (screenH - h).coerceAtLeast(0))
        return (px - offsetX) to (py - offsetY)
    }

    /** 物理屏幕尺寸（包含状态栏与导航栏），竖屏 1220×2712、横屏 2712×1220。 */
    @Suppress("DEPRECATION")
    private fun screenSize(wm: WindowManager): Pair<Int, Int> {
        val point = Point()
        try {
            wm.defaultDisplay.getRealSize(point)
            if (point.x > 0 && point.y > 0) return point.x to point.y
        } catch (_: Exception) {
            // 极端情况下再回退窗口指标与系统资源。
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun measuredWidth(view: View): Int =
        if (view.width > 0) view.width else (104 * resources.displayMetrics.density).toInt()

    private fun measuredHeight(view: View): Int =
        if (view.height > 0) view.height else (48 * resources.displayMetrics.density).toInt()

    private fun edgePx(): Int = (12 * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        selfCheckStarted = false
        mainHandler.removeCallbacksAndMessages(null)
        monitor?.stop()
        monitor = null
        overlayView?.let { v ->
            try {
                windowManager?.removeViewImmediate(v)
            } catch (_: Exception) {
                // 窗口可能已被系统移除，忽略。
            }
        }
        overlayView = null
        windowManager = null
        overlayParams = null
        viewAttached = false
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.kaixin233.wifiautoreset.ACTION_STOP_OVERLAY"
        const val ACTION_RELAYOUT = "com.kaixin233.wifiautoreset.ACTION_RELAYOUT_OVERLAY"
        private const val PREF_OVERLAY_ENABLED = "overlay_enabled"
        // 保存的是物理屏幕坐标（含状态栏区域），不是 LP 坐标。
        private const val PREF_X = "overlay_x"
        private const val PREF_Y = "overlay_y"

        /** 仅表示本进程内窗口确实已加到 WindowManager；进程被杀或停止后归零。 */
        @Volatile
        private var viewAttached = false

        fun isEnabled(context: Context): Boolean =
            AlarmScheduler.prefs(context).getBoolean(PREF_OVERLAY_ENABLED, false)

        /** 供界面判断开关是否真实生效；服务启动到挂上窗口之间短暂为 false。 */
        fun isRunning(): Boolean = viewAttached

        fun setEnabled(context: Context, enabled: Boolean) {
            AlarmScheduler.prefs(context).edit().putBoolean(PREF_OVERLAY_ENABLED, enabled).apply()
        }

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            setEnabled(context, true)
            launch(context)
        }

        /**
         * 再次进入应用时补拉：开关开着、权限还在但窗口没挂上（进程/服务被清理），
         * 就重新启动服务；已正常显示时不做任何事。
         */
        fun ensureRunning(context: Context) {
            if (viewAttached) return
            if (!isEnabled(context) || !Settings.canDrawOverlays(context)) return
            launch(context)
        }

        /**
         * Activity 配置变化（横竖屏）时转发重布局请求。
         * 即使某些 ROM 上没有回调 Service 的 onConfigurationChanged，也能重新钳制窗口。
         */
        fun requestRelayout(context: Context) {
            if (!viewAttached || !isEnabled(context) || !Settings.canDrawOverlays(context)) return
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_RELAYOUT)
            try {
                context.startService(intent)
            } catch (_: Exception) {
                // 后台启动受限时忽略：Service 自身配置变化回调仍会处理。
            }
        }

        fun stop(context: Context) {
            setEnabled(context, false)
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_STOP)
            context.stopService(intent)
        }

        private fun launch(context: Context) {
            val intent = Intent(context, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
