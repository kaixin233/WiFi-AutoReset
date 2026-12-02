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
 * 两种样式：
 * - 两行经典：上下行各占一行，可拖动到任意位置。
 * - 单行贴顶：上下行同排、水平居中贴在物理屏幕顶端；中间间隔按前摄挖孔宽度撑开，
 *   使「↓」「↑」分列摄像头两侧，既居中又不被挡（v2.18.1）；窗口尺寸随字号实测，
 *   横屏沿用竖屏尺寸；位置固定不可拖动，双击关闭。
 *
 * 定位要点（v2.11.0 起）：
 * 1. HyperOS/MIUI 会对悬浮窗做状态栏避让，FLAG_LAYOUT_IN_SCREEN 下 lp.y = 0
 *    实际显示在状态栏下方；改用 FLAG_LAYOUT_NO_LIMITS 允许 LP 坐标为负，
 *    从而真正覆盖到物理屏幕最顶端。
 * 2. NO_LIMITS 会关闭系统边界约束，因此不能再用 LP 坐标直接 clamp：
 *    每次挂载/拖动/自检都用 getLocationOnScreen 测量「LP 坐标 → 屏幕实际位置」
 *    的偏移，再按 getRealSize 得到的物理屏幕尺寸钳制实际显示位置。
 *    这样既能贴顶，又永远无法把窗口拖出物理屏幕。
 * 3. 两行样式偏好保存的是物理屏幕坐标；旋转时创建全新 View，避开 parent 冲突。
 * 4. Service 与 Activity 双通道触发重布局，兼容部分 ROM 上 Service 配置变化回调不触发。
 * 5. 每秒自检：实际位置越界或偏离目标位置时纠正，窗口丢失则重建，权限撤销则清理开关。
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

    private val compactStyle: Boolean
        get() = getStyle(this) == STYLE_COMPACT_TOP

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
                // 由 Activity 配置变化或样式切换转发而来；确保前台通知仍有效（幂等），再重布局。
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
        val compact = compactStyle
        val view = LayoutInflater.from(this).inflate(
            if (compact) R.layout.overlay_speed_compact else R.layout.overlay_speed,
            null,
        )
        if (compact) {
            // 先套用当前字号再测量，尺寸才会跟着字号走；挂上后由 settleWindow 再校准一次。
            val sp = fontSp(this).toFloat()
            val downView = view.find<TextView>(R.id.overlay_down)
            val upView = view.find<TextView>(R.id.overlay_up)
            downView.textSize = sp
            upView.textSize = sp
            // 关键：用最长可能数值填满两段文本再测量。若用 ↓0/↑0 这类短占位，
            // 窗口宽度会偏窄，运行时 ↓12.3M/↑1.2M 超出固定宽度，上行被裁掉只剩下行。
            downView.text = "↓ ${Utils.COMPACT_WIDTH_PROBE}"
            upView.text = "↑ ${Utils.COMPACT_WIDTH_PROBE}"

            // 把上下行间隔撑开到挖孔宽度：窗口保持整体居中，文字分列摄像头两侧。
            val density = resources.displayMetrics.density
            val baseGapPx = (4 * density).toInt()
            val edgeGapPx = (4 * density).toInt()
            val tmpSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            view.measure(tmpSpec, tmpSpec) // 先量出窗口高度，用于判断挖孔是否与窗口相交
            val windowH = view.measuredHeight.coerceAtLeast(1)
            val gapPx = OverlayPlacement.compactGapPx(
                windowH = windowH,
                cutouts = cutoutRects(wm),
                gapPx = edgeGapPx,
                baseGapPx = baseGapPx,
            )
            view.find<View>(R.id.overlay_gap).layoutParams.width = gapPx
            val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            view.measure(spec, spec)

            // 测量完恢复初始值，避免闪一下占位文本；startMonitor 会立即写入真实速度。
            downView.text = "↓0"
            upView.text = "↑0"
        }
        val lp = WindowManager.LayoutParams(
            if (compact) pinnedWidth(view) else WindowManager.LayoutParams.WRAP_CONTENT,
            if (compact) pinnedHeight(view) else WindowManager.LayoutParams.WRAP_CONTENT,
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
        val w = if (compact) lp.width else measuredWidth(view)
        val h = if (compact) lp.height else measuredHeight(view)
        val prefs = AlarmScheduler.prefs(this)
        // 两行样式：偏好保存物理屏幕坐标，此时偏移未知，先原样写入，挂载后由 settleWindow 校正。
        // 单行贴顶：初始坐标随意，挂载后由 targetPhysical 计算固定位置。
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
            val w = if (view.width > 0) view.width else measuredWidth(view)
            val h = if (view.height > 0) view.height else measuredHeight(view)
            val (sw, sh) = screenSize(wm)
            // 贴顶样式在竖屏时记录真实窗口尺寸，横屏沿用，保证「横屏 = 竖屏窗口大小」。
            if (compactStyle && isPortrait()) savePinnedSize(w, h)
            val (targetX, targetY) = targetPhysical(wm, w, h, sw, sh)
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

    /** 计算窗口在物理屏幕上的目标位置（返回物理坐标，而非 LP 坐标）。 */
    private fun targetPhysical(
        wm: WindowManager,
        w: Int,
        h: Int,
        sw: Int,
        sh: Int,
    ): Pair<Int, Int> {
        val prefs = AlarmScheduler.prefs(this)
        if (!compactStyle) {
            return prefs.getInt(PREF_X, sw - w - edgePx()) to prefs.getInt(PREF_Y, edgePx())
        }
        // 单行贴顶：窗口整体保持水平居中（v2.18.1 修正：此前把整窗右移避让挖孔导致明显不居中），
        // 挖孔改由中间间隔撑开、文字分列两侧解决，因此这里只算居中 + 手动微调。
        // y 保持 0 贴物理屏幕顶端，只改 x、不下移 y。
        val x = OverlayPlacement.compactCenterX(
            screenW = sw,
            windowW = w,
            manualOffsetDp = topOffsetDp(this),
            density = resources.displayMetrics.density,
        )
        return x to 0
    }

    /** 系统报告的顶部挖孔矩形；无挖孔或未报告时返回空列表，保持居中。 */
    private fun cutoutRects(wm: WindowManager): List<OverlayPlacement.Rect> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            val cutout = wm.currentWindowMetrics.windowInsets.displayCutout ?: return emptyList()
            cutout.boundingRects.map { r ->
                OverlayPlacement.Rect(r.left, r.top, r.right, r.bottom)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun isPortrait(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    private fun savePinnedSize(w: Int, h: Int) {
        AlarmScheduler.prefs(this).edit()
            .putInt(PREF_PINNED_W_V2, w)
            .putInt(PREF_PINNED_H_V2, h)
            .apply()
    }

    /**
     * 贴顶窗口宽度：横屏沿用竖屏保存尺寸；竖屏始终按当前字号实测，
     * 这样字号改大后窗口会跟着变宽，文字不会被裁切，也不会按旧尺寸跳动。
     */
    private fun pinnedWidth(view: View): Int {
        if (!isPortrait()) {
            val saved = AlarmScheduler.prefs(this).getInt(PREF_PINNED_W_V2, 0)
            if (saved > 0) return saved
        }
        return if (view.measuredWidth > 0) view.measuredWidth else (88 * resources.displayMetrics.density).toInt()
    }

    private fun pinnedHeight(view: View): Int {
        if (!isPortrait()) {
            val saved = AlarmScheduler.prefs(this).getInt(PREF_PINNED_H_V2, 0)
            if (saved > 0) return saved
        }
        return if (view.measuredHeight > 0) view.measuredHeight else (20 * resources.displayMetrics.density).toInt()
    }

    /**
     * 拖动：仅两行样式可用，以「屏幕实际位置」为钳制对象，
     * 任何方向都无法移出物理屏幕，但可以一直拖到 y = 0（物理屏幕最顶端）。
     * 单行贴顶样式位置固定，只保留双击关闭。
     */
    private fun attachTouch(view: View, wm: WindowManager, lp: WindowManager.LayoutParams) {
        var anchorX = 0f
        var anchorY = 0f
        var baseX = 0
        var baseY = 0
        var moved = false
        var lastTapAt = 0L
        // 单击延后执行以区分双击：期间若再次点击则取消，改为关闭悬浮窗。
        var pendingSingleTap: Runnable? = null

        fun queueSingleTap() {
            pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
            val task = Runnable {
                // 单击：快捷切换智能辅助启停，双击则不会走到这里。
                val nowEnabled = !SmartScheduler.isEnabled(this@OverlayService)
                SmartScheduler.setEnabled(this@OverlayService, nowEnabled)
                // 悬浮窗是常驻前台入口，这里也必须像仪表盘开关一样完整重排采样与保活，
                // 否则单击开启后没有采样闹钟，要等下次进入 App 才生效。
                if (nowEnabled) {
                    SmartScheduler.resetState(this@OverlayService)
                    SmartScheduler.scheduleSample(this@OverlayService, 5_000L)
                } else {
                    SmartScheduler.cancelAll(this@OverlayService)
                    SmartScheduler.resetState(this@OverlayService)
                }
                if (nowEnabled || AlarmScheduler.isEnabled(this@OverlayService)) {
                    KeepAliveService.start(this@OverlayService)
                } else {
                    KeepAliveService.stop(this@OverlayService)
                }
                Notifier.notifyLow(
                    this@OverlayService,
                    if (nowEnabled) "智能辅助已开启" else "智能辅助已暂停",
                    "单击悬浮窗可再次切换，双击关闭悬浮窗",
                )
            }
            pendingSingleTap = task
            mainHandler.postDelayed(task, 350L)
        }

        fun cancelSingleTap() {
            pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
            pendingSingleTap = null
        }

        if (compactStyle) {
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> true
                    MotionEvent.ACTION_UP -> {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTapAt < 350L) {
                            cancelSingleTap()
                            setEnabled(this@OverlayService, false)
                            stopSelf()
                        } else {
                            lastTapAt = now
                            queueSingleTap()
                        }
                        true
                    }
                    else -> false
                }
            }
            return
        }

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
                            cancelSingleTap()
                            setEnabled(this@OverlayService, false)
                            stopSelf()
                        } else {
                            lastTapAt = now
                            queueSingleTap()
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    /** 旋转或样式切换后重建：新建 View，并按当前屏幕尺寸与偏移重新计算安全坐标。 */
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

        // 新建 View：从 SharedPreferences 读取样式与坐标，按新屏幕重新钳制。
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
        val format = if (compactStyle) Utils::formatSpeedCompact else Utils::formatSpeedFixed
        val sp = fontSp(this).toFloat()
        down.textSize = sp
        up.textSize = sp
        // 指数平滑：避免数字每秒剧烈跳动；首次样本直接显示，避免从 0 缓慢爬升。
        var smoothRx = -1f
        var smoothTx = -1f
        monitor = SpeedMonitor { rx, tx ->
            smoothRx = if (smoothRx < 0f) rx.toFloat()
            else SMOOTH_ALPHA * rx + (1f - SMOOTH_ALPHA) * smoothRx
            smoothTx = if (smoothTx < 0f) tx.toFloat()
            else SMOOTH_ALPHA * tx + (1f - SMOOTH_ALPHA) * smoothTx
            down.text = "↓ ${format(smoothRx.toLong())}"
            up.text = "↑ ${format(smoothTx.toLong())}"
        }.also { it.start() }
    }

    /** 每秒自检：实际位置越界或偏离目标位置时纠正，窗口丢失则重建，权限撤销则清理。 */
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
        val (targetX, targetY) = targetPhysical(wm, w, h, sw, sh)
        val (nx, ny) = clampPhysical(targetX - offsetX, targetY - offsetY, w, h, sw, sh)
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

        const val STYLE_TWO_ROWS = 0
        const val STYLE_COMPACT_TOP = 1

        private const val PREF_OVERLAY_ENABLED = "overlay_enabled"
        private const val PREF_STYLE = "overlay_style"
        // 保存的是物理屏幕坐标（含状态栏区域），不是 LP 坐标。
        private const val PREF_X = "overlay_x"
        private const val PREF_Y = "overlay_y"
        // 贴顶样式的竖屏窗口尺寸（px），横屏沿用，避免旋转导致窗口大小变化。
        // v2.14.1 换新键名：避免升级时沿用 v2.14.0 的旧 132dp 宽度。
        private const val PREF_PINNED_W_V2 = "overlay_pinned_w_v2"
        private const val PREF_PINNED_H_V2 = "overlay_pinned_h_v2"
        /** 悬浮窗字号（sp），可在仪表盘自由输入。 */
        private const val PREF_FONT_SP = "overlay_font_sp"
        /** 贴顶样式相对自动避让位置的水平微调（dp），用于 ROM 不上报挖孔时手动避让。 */
        private const val PREF_TOP_OFFSET_DP = "overlay_top_offset_dp"
        const val DEFAULT_FONT_SP = 9
        const val MIN_FONT_SP = 6
        const val MAX_FONT_SP = 24
        /** 指数平滑系数：新样本权重 0.3，约等于 3~5 秒的平滑窗口。 */
        const val SMOOTH_ALPHA = 0.3f

        /** 仅表示本进程内窗口确实已加到 WindowManager；进程被杀或停止后归零。 */
        @Volatile
        private var viewAttached = false

        fun isEnabled(context: Context): Boolean =
            AlarmScheduler.prefs(context).getBoolean(PREF_OVERLAY_ENABLED, false)

        fun getStyle(context: Context): Int =
            AlarmScheduler.prefs(context).getInt(PREF_STYLE, STYLE_TWO_ROWS)

        fun fontSp(context: Context): Int =
            AlarmScheduler.prefs(context).getInt(PREF_FONT_SP, DEFAULT_FONT_SP)
                .coerceIn(MIN_FONT_SP, MAX_FONT_SP)

        /** 改字号后清掉竖屏尺寸缓存，下次重建会按新字号实测窗口大小。 */
        fun setFontSp(context: Context, sp: Int) {
            val fixed = sp.coerceIn(MIN_FONT_SP, MAX_FONT_SP)
            AlarmScheduler.prefs(context).edit()
                .putInt(PREF_FONT_SP, fixed)
                .remove(PREF_PINNED_W_V2)
                .remove(PREF_PINNED_H_V2)
                .apply()
        }

        fun topOffsetDp(context: Context): Int =
            AlarmScheduler.prefs(context).getInt(PREF_TOP_OFFSET_DP, 0).coerceIn(-240, 240)

        fun setTopOffsetDp(context: Context, dp: Int) {
            AlarmScheduler.prefs(context).edit()
                .putInt(PREF_TOP_OFFSET_DP, dp.coerceIn(-240, 240)).apply()
        }

        /** 切换样式；下次创建窗口或触发重布局时立即生效。 */
        fun setStyle(context: Context, style: Int) {
            AlarmScheduler.prefs(context).edit()
                .putInt(PREF_STYLE, if (style == STYLE_COMPACT_TOP) STYLE_COMPACT_TOP else STYLE_TWO_ROWS)
                .apply()
        }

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
         * Activity 配置变化（横竖屏）或样式切换时转发重布局请求。
         * 即使某些 ROM 上没有回调 Service 的 onConfigurationChanged，也能重新布局。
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
