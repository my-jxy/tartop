package com.wangzan101.mika.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.wangzan101.mika.R
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * 虚拟屏悬浮小窗(纯观看):把守护进程发布的虚拟屏画面放进一个可拖动、可缩放、
 * 可贴边收起、可全屏的悬浮窗。窗体依附本 App 进程,以前台服务承载(从预览页开关启动,
 * 关掉预览页也继续在)。点按/滑动/输入一律不穿透——操作仍走 MikaCtl 命令接口,
 * 窗体只处理自己的拖动、缩放与按钮。
 *
 * 帧流协议(与 MikaCtl 守护进程约定的文件协议):
 * - 本服务显示期间在 App 专属外部目录 files/preview/ 写标志文件 float-live.flag 并约
 *   每 2 秒刷新其 mtime;守护进程见「标志存在且 mtime 在 5 秒内」就把帧发布切到高频
 *   模式:约 100ms 一轮,新帧编码 JPEG 写 live.jpg 并在状态里置 live=true、更新
 *   liveFrameUpdatedAtMs。标志消失/过期,守护进程自动回约 1 秒一轮的 PNG 静态模式。
 *   本服务被系统杀掉时来不及删标志,靠 mtime 过期兜底,不会让高频成为常驻开销。
 * - 状态与帧走候选制(与 PreviewActivity 同制):守护进程写进镜像目录的文件属主是
 *   shell、权限 -rw-rw----,App 进程经 FUSE 读不到(真机 MikaFloat 日志实证恒为
 *   reason=status_null),故主读源是守护进程主目录 /data/local/tmp/mikaop/——状态先
 *   读 preview-status.json、live 帧先读 live.jpg、静态帧先读 shot-latest.png,读不到
 *   再退镜像目录的 status.json/live.jpg/latest.png。
 * - 本服务渲染只认状态:status 读不到/open=false/updatedAtMs 心跳超过 20 秒才显示
 *   「虚拟屏未开启」占位;open 时 live 读 live.jpg、否则读静态 PNG。
 *   帧时间戳(frameUpdatedAtMs/liveFrameUpdatedAtMs)不做任何新鲜度门控——静态画面
 *   本来就不产新帧,时间戳停住是正常的;选图只认文件自身有没有新版本,解码失败或
 *   文件暂时读不到就保持上一帧(没画过就维持占位),不闪黑、不积压。
 * - 诊断日志 tag 为 MikaFloat:服务启动打一行实际使用的预览目录绝对路径;渲染线程
 *   约每秒打一行(status 读没读到、open/live、updatedAtMs 距今毫秒、选了哪张图及
 *   分支原因、解码成败与文件长度),真机排查占位问题时看 logcat 定位。
 *
 * 悬浮窗权限 SYSTEM_ALERT_WINDOW 未授予时服务直接自停(预览页开关处有降级提示)。
 */
class FloatWindowService : Service() {

    companion object {
        const val PREFS = "floatwin"
        const val KEY_ENABLED = "enabled"
        private const val CHANNEL_ID = "float_window"
        private const val NOTIF_ID = 9201
        private const val FLAG_FILE = "float-live.flag"
        private const val LTAG = "MikaFloat"
        private const val BASE_DIR_PATH = "/data/local/tmp/mikaop"

        @Volatile var running = false

        fun isEnabledPref(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

        fun setEnabledPref(ctx: Context, value: Boolean) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, value).apply()
        }
    }

    private enum class Mode { NORMAL, COLLAPSED_LEFT, COLLAPSED_RIGHT, FULLSCREEN }

    private lateinit var wm: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var root: FrameLayout
    private lateinit var card: FrameLayout
    private lateinit var handleBar: TextView
    private lateinit var imageView: ImageView
    private lateinit var placeholderView: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var resizeHandle: TextView
    private lateinit var tabLabel: TextView
    private lateinit var tabIcon: ImageView
    private var controlsShown = false
    private val hideControlsRunnable = Runnable { setControlsShown(false) }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mode = Mode.NORMAL
    private var screenW = 0
    private var screenH = 0
    // 贴边/全屏前保存的几何,还原时用
    private var savedGeom: IntArray? = null
    private var userResized = false
    private var aspectFitted = false

    @Volatile private var renderRunning = false
    private var renderThread: Thread? = null
    private var shownLiveAt = -1L
    private var shownPngAt = -1L
    private var shownBitmap: Bitmap? = null
    private var lastFlagTouchMs = 0L
    private var lastDiagMs = 0L
    // 最近一轮读状态实际命中的文件绝对路径(诊断用);两个候选都没读到为 null
    @Volatile private var statusHitPath: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 诊断(tag MikaFloat):把本服务实际使用的预览目录绝对路径打出来,与守护进程的
        // 镜像落点、预览页的读点对不对得上,真机看 logcat 一行便知。
        Log.i(LTAG, "service onCreate: previewDir=${previewDir()?.absolutePath} baseDir=$BASE_DIR_PATH")
        if (!Settings.canDrawOverlays(this)) {
            // 未授权不硬上:关掉持久化开关,预览页会给出降级提示
            setEnabledPref(this, false)
            stopSelf()
            return
        }
        startForegroundCompat()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        updateScreenSize()
        buildWindow()
        writeFlag()
        running = true
        renderRunning = true
        renderThread = Thread({ renderLoop() }, "mika-floatwin").apply { isDaemon = true }
        renderThread?.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        renderRunning = false
        renderThread?.interrupt()
        renderThread = null
        deleteFlag()
        if (::root.isInitialized) runCatching { wm.removeView(root) }
        shownBitmap?.recycle()
        shownBitmap = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenSize()
        if (::root.isInitialized && mode != Mode.FULLSCREEN) {
            params.x = params.x.coerceIn(-params.width / 2, screenW - params.width / 2)
            params.y = params.y.coerceIn(0, (screenH - params.height).coerceAtLeast(0))
            runCatching { wm.updateViewLayout(root, params) }
        } else if (::root.isInitialized) {
            params.width = screenW; params.height = screenH; params.x = 0; params.y = 0
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    // ---------- 前台服务 ----------

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "虚拟屏悬浮小窗", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val openPreview = PendingIntent.getActivity(
            this, 0,
            Intent(this, PreviewActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif: Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("虚拟屏悬浮小窗")
            .setContentText("正在显示虚拟屏画面,点此打开预览页")
            .setContentIntent(openPreview)
            .setOngoing(true)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }.onFailure {
            // 类型受限等情况下退回无类型前台;再失败就裸奔(窗体在进程活着时仍可用)
            runCatching { startForeground(NOTIF_ID, notif) }
        }
    }

    // ---------- 窗体构建 ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun updateScreenSize() {
        val metrics = resources.displayMetrics
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels
        runCatching {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            screenW = metrics.widthPixels
            screenH = metrics.heightPixels
        }
    }

    private fun windowBackground(radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        setColor(0xF2141418.toInt())
        cornerRadius = dp(radiusDp.toInt()).toFloat()
        setStroke(dp(1), 0x33FFFFFF)
    }

    private fun styleCard(radiusDp: Int) {
        card.background = windowBackground(radiusDp.toFloat())
        card.clipToOutline = true
        card.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(radiusDp).toFloat())
            }
        }
        card.elevation = dp(16).toFloat()
    }

    private fun setControlsShown(show: Boolean) {
        controlsShown = show
        mainHandler.removeCallbacks(hideControlsRunnable)
        val target = if (show && mode == Mode.NORMAL) 1f else 0f
        topBar.animate().alpha(target).setDuration(160).start()
        if (::handleBar.isInitialized) handleBar.animate().alpha(if (show) 0f else 1f).setDuration(160).start()
        resizeHandle.animate().alpha(target).setDuration(160).start()
        topBar.isClickable = show
        resizeHandle.isClickable = show
        if (show) mainHandler.postDelayed(hideControlsRunnable, 2600)
    }

    private fun buildWindow() {
        root = FrameLayout(this).apply {
            setPadding(dp(14), dp(14), dp(14), dp(14))
            clipChildren = false
            clipToPadding = false
        }
        card = FrameLayout(this)
        styleCard(24)
        root.addView(card, FrameLayout.LayoutParams(-1, -1))
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        card.addView(imageView, FrameLayout.LayoutParams(-1, -1))
        placeholderView = TextView(this).apply {
            text = "虚拟屏未开启"
            setTextColor(Color.LTGRAY)
            textSize = 14f
            gravity = Gravity.CENTER
        }
        card.addView(placeholderView, FrameLayout.LayoutParams(-1, -1))

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(0xE62B2B30.toInt())
            }
            elevation = dp(8).toFloat()
            alpha = 0f
        }
        val btnFull = TextView(this).apply {
            text = "▣"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { toggleFullscreen() }
        }
        val btnClose = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                setEnabledPref(this@FloatWindowService, false)
                stopSelf()
            }
        }
        topBar.addView(btnFull)
        topBar.addView(btnClose)
        card.addView(topBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(10) })

        handleBar = TextView(this).apply {
            text = "•••"
            setTextColor(0xE6FFFFFF.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), 0x99000000.toInt())
            setOnClickListener { setControlsShown(true) }
        }
        card.addView(handleBar, FrameLayout.LayoutParams(dp(52), dp(24), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(2)
        })

        resizeHandle = TextView(this).apply {
            text = "⤢"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }
            setPadding(dp(8), dp(4), dp(8), dp(4))
            alpha = 0f
        }
        card.addView(resizeHandle, FrameLayout.LayoutParams(dp(44), dp(36), Gravity.BOTTOM or Gravity.END))

        tabLabel = TextView(this).apply {
            text = "屏"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        card.addView(tabLabel, FrameLayout.LayoutParams(-1, -1))
        tabIcon = ImageView(this).apply {
            setImageResource(R.drawable.island_avatar)
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
        }
        card.addView(tabIcon, FrameLayout.LayoutParams(dp(54), dp(54), Gravity.CENTER))

        val startW = (screenW * 0.45f).toInt().coerceAtLeast(dp(160))
        val startH = (startW * 1.6f).toInt().coerceAtMost((screenH * 0.62f).toInt())
        params = WindowManager.LayoutParams(
            startW, startH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(96)
        }
        attachGestures()
        wm.addView(root, params)
    }

    // ---------- 手势:拖动 / 缩放 / 贴边 / 点回 ----------

    private fun attachGestures() {
        // 机身拖动(贴边状态下只许竖直挪 + 点按弹回;全屏禁拖)
        val bodyTouch = View.OnTouchListener { _, ev ->
            when (mode) {
                Mode.FULLSCREEN -> false
                Mode.COLLAPSED_LEFT, Mode.COLLAPSED_RIGHT -> collapsedTouch(ev)
                Mode.NORMAL -> dragTouch(ev, allowSnap = true)
            }
        }
        imageView.setOnTouchListener(bodyTouch)
        placeholderView.setOnTouchListener(bodyTouch)
        tabLabel.setOnTouchListener(bodyTouch)
        tabIcon.setOnTouchListener(bodyTouch)
        card.setOnTouchListener(bodyTouch)
        // 右下角缩放手柄
        resizeHandle.setOnTouchListener { _, ev ->
            if (mode != Mode.NORMAL) return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartW = params.width; resizeStartH = params.height
                    resizeStartX = ev.rawX; resizeStartY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val minW = dp(150); val minH = dp(200)
                    params.width = (resizeStartW + (ev.rawX - resizeStartX).toInt()).coerceIn(minW, screenW)
                    params.height = (resizeStartH + (ev.rawY - resizeStartY).toInt()).coerceIn(minH, screenH)
                    params.x = params.x.coerceIn(0, (screenW - params.width).coerceAtLeast(0))
                    params.y = params.y.coerceIn(0, (screenH - params.height).coerceAtLeast(0))
                    userResized = true
                    runCatching { wm.updateViewLayout(root, params) }
                    true
                }
                else -> true
            }
        }
    }

    private var dragStartX = 0; private var dragStartY = 0
    private var dragStartRawX = 0f; private var dragStartRawY = 0f
    private var resizeStartW = 0; private var resizeStartH = 0
    private var resizeStartX = 0f; private var resizeStartY = 0f
    private var collapsedStartY = 0; private var collapsedStartRawY = 0f
    private var collapsedMoved = false
    private var dragMoved = false

    private fun dragTouch(ev: MotionEvent, allowSnap: Boolean): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = params.x; dragStartY = params.y
                dragStartRawX = ev.rawX; dragStartRawY = ev.rawY
                dragMoved = false
                setControlsShown(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.rawX - dragStartRawX) > dp(6) || abs(ev.rawY - dragStartRawY) > dp(6)) dragMoved = true
                params.x = (dragStartX + (ev.rawX - dragStartRawX).toInt())
                    .coerceIn(-params.width / 3, screenW - params.width * 2 / 3)
                params.y = (dragStartY + (ev.rawY - dragStartRawY).toInt())
                    .coerceIn(0, (screenH - params.height).coerceAtLeast(0))
                runCatching { wm.updateViewLayout(root, params) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (allowSnap) maybeCollapse()
                if (mode == Mode.NORMAL) setControlsShown(true)
            }
        }
        return true
    }

    /** 松手时窗体中心贴近左右边缘(48dp 内)就收起到那侧。 */
    private fun maybeCollapse() {
        val center = params.x + params.width / 2
        val edge = dp(48)
        when {
            center < edge -> collapse(Mode.COLLAPSED_LEFT)
            center > screenW - edge -> collapse(Mode.COLLAPSED_RIGHT)
        }
    }

    private fun collapse(to: Mode) {
        savedGeom = intArrayOf(params.x, params.y, params.width, params.height)
        // 系统小窗式贴边:胶囊本体 56×56dp,中心压在屏幕边缘,只露半截与半个图标。
        // root 四周有 14dp 透明阴影边距,故窗口 84×84dp,横向再外移 42dp。
        val tabW = dp(84); val tabH = dp(84)
        params.width = tabW
        params.height = tabH
        params.y = params.y.coerceIn(0, (screenH - tabH).coerceAtLeast(0))
        params.x = if (to == Mode.COLLAPSED_LEFT) -dp(42) else screenW - dp(42)
        mode = to
        imageView.visibility = View.GONE
        placeholderView.visibility = View.GONE
        topBar.visibility = View.GONE
        resizeHandle.visibility = View.GONE
        tabLabel.visibility = View.GONE
        tabIcon.visibility = View.VISIBLE
        handleBar.visibility = View.GONE
        setControlsShown(false)
        styleCard(28)
        runCatching { wm.updateViewLayout(root, params) }
    }

    private fun expand() {
        val g = savedGeom ?: return
        params.width = g[2]; params.height = g[3]
        params.y = g[1].coerceIn(0, (screenH - params.height).coerceAtLeast(0))
        params.x = if (mode == Mode.COLLAPSED_LEFT) dp(8) else (screenW - params.width - dp(8)).coerceAtLeast(0)
        mode = Mode.NORMAL
        tabLabel.visibility = View.GONE
        tabIcon.visibility = View.GONE
        handleBar.visibility = View.VISIBLE
        topBar.visibility = View.VISIBLE
        resizeHandle.visibility = View.VISIBLE
        styleCard(24)
        setControlsShown(true)
        runCatching { wm.updateViewLayout(root, params) }
    }

    /** 贴边小条的手势:竖直拖动换位置,轻点弹回。 */
    private fun collapsedTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                collapsedStartY = params.y; collapsedStartRawY = ev.rawY; collapsedMoved = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.rawY - collapsedStartRawY
                if (abs(dy) > dp(6)) collapsedMoved = true
                if (collapsedMoved) {
                    params.y = (collapsedStartY + dy.toInt()).coerceIn(0, (screenH - params.height).coerceAtLeast(0))
                    runCatching { wm.updateViewLayout(root, params) }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!collapsedMoved) expand()
            }
        }
        return true
    }

    private fun toggleFullscreen() {
        if (mode == Mode.FULLSCREEN) {
            val g = savedGeom ?: return
            params.x = g[0]; params.y = g[1]; params.width = g[2]; params.height = g[3]
            mode = Mode.NORMAL
            resizeHandle.visibility = View.VISIBLE
            handleBar.visibility = View.VISIBLE
            root.setPadding(dp(14), dp(14), dp(14), dp(14))
            styleCard(24)
        } else if (mode == Mode.NORMAL) {
            savedGeom = intArrayOf(params.x, params.y, params.width, params.height)
            params.x = 0; params.y = 0; params.width = screenW; params.height = screenH
            mode = Mode.FULLSCREEN
            resizeHandle.visibility = View.GONE
            handleBar.visibility = View.GONE
            setControlsShown(false)
            root.setPadding(0, 0, 0, 0)
            styleCard(0)
            card.setBackgroundColor(Color.BLACK)
        } else {
            return
        }
        runCatching { wm.updateViewLayout(root, params) }
    }

    // ---------- 帧流 ----------

    private fun previewDir(): File? = runCatching { getExternalFilesDir("preview") }.getOrNull()

    private fun flagFile(): File? = previewDir()?.let { File(it, FLAG_FILE) }

    private fun writeFlag() {
        runCatching {
            previewDir()?.mkdirs()
            flagFile()?.writeText(System.currentTimeMillis().toString())
            lastFlagTouchMs = System.currentTimeMillis()
        }
    }

    private fun touchFlagIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastFlagTouchMs < 2000L) return
        lastFlagTouchMs = now
        runCatching { flagFile()?.setLastModified(now) }
    }

    private fun deleteFlag() {
        runCatching { flagFile()?.delete() }
    }

    /** 状态候选:先守护进程主目录 preview-status.json,再退镜像目录 status.json。 */
    private fun statusCandidates(): List<File> = listOfNotNull(
        File(BASE_DIR_PATH, "preview-status.json"),
        previewDir()?.let { File(it, "status.json") },
    )

    /** 帧候选:live 先主目录 live.jpg 再退镜像;静态先主目录 shot-latest.png 再退镜像 latest.png。 */
    private fun frameCandidates(live: Boolean): List<File> =
        if (live) {
            listOfNotNull(
                File(BASE_DIR_PATH, "live.jpg"),
                previewDir()?.let { File(it, "live.jpg") },
            )
        } else {
            listOfNotNull(
                File(BASE_DIR_PATH, "shot-latest.png"),
                previewDir()?.let { File(it, "latest.png") },
            )
        }

    private fun readStatus(): JSONObject? {
        for (f in statusCandidates()) {
            val text = runCatching { if (f.isFile) f.readText() else null }.getOrNull() ?: continue
            val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
            statusHitPath = f.absolutePath
            return json
        }
        statusHitPath = null
        return null
    }

    private fun renderLoop() {
        while (renderRunning) {
            try {
                touchFlagIfNeeded()
                tick()
            } catch (t: Throwable) {
                // 单轮失败不带走线程
            }
            try {
                Thread.sleep(90)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    /** 诊断日志(节流约 1 秒一行,tag MikaFloat):记录每轮的状态取值与选图分支,真机排查用。 */
    private fun diag(now: Long, msg: String) {
        if (now - lastDiagMs < 1000L) return
        lastDiagMs = now
        Log.i(LTAG, msg)
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val st = readStatus()
        // 占位只认三件事:status 读不到、open=false、updatedAtMs 心跳过期(守护进程写
        // status 的间隔约 10 秒,阈值放 20 秒)。帧时间戳一律不参与判定:live 模式下守护
        // 进程暂停静态帧发布,frameUpdatedAtMs 恒为 0;静态画面也不产新帧,拿帧时间戳
        // 当心跳会把「开着但画面没动」误判成「未开启」(真机实证的 bug)。
        val open = st?.optBoolean("open", false) ?: false
        val live = st?.optBoolean("live", false) ?: false
        val updatedAtMs = st?.optLong("updatedAtMs", 0L) ?: 0L
        val ageMs = if (st == null) -1L else now - updatedAtMs
        if (st == null || !open || ageMs > 20000L) {
            val reason = when {
                st == null -> "status_null"
                !open -> "open_false"
                else -> "heartbeat_stale"
            }
            diag(now, "pick=placeholder reason=$reason status=${statusHitPath ?: "none"} open=$open live=$live updatedAgeMs=$ageMs")
            showPlaceholder()
            return
        }
        val candidates = frameCandidates(live)
        if (candidates.isEmpty()) {
            diag(now, "pick=none reason=dir_null status=${statusHitPath ?: "none"} open=$open live=$live updatedAgeMs=$ageMs")
            return
        }
        // 候选按优先级排,取第一个实际存在的文件;都不在则拿首选走 no_file 分支报路径
        val file = candidates.firstOrNull { runCatching { it.isFile }.getOrDefault(false) } ?: candidates.first()
        // 选图只看文件自身版本(mtime+长度),与已画的那张相同就跳过,省得每 90ms 重复
        // 解码同一张图;文件暂时读不到/解码失败(正被原子替换等)就直接返回,保持上一帧
        // (从没画成功过则维持占位),不闪黑、不清屏。stamp 只在解码成功后才记下,
        // 失败下一轮会重试同一版本。
        val fileLen = runCatching { file.length() }.getOrDefault(-1L)
        val stamp = runCatching { file.lastModified() * 1000003L + file.length() }.getOrDefault(0L)
        if (stamp == 0L) {
            diag(now, "pick=${file.absolutePath} len=$fileLen skip=no_file status=${statusHitPath ?: "none"} open=$open live=$live updatedAgeMs=$ageMs")
            return
        }
        if (stamp == if (live) shownLiveAt else shownPngAt) {
            diag(now, "pick=${file.absolutePath} len=$fileLen skip=same_stamp status=${statusHitPath ?: "none"} open=$open live=$live updatedAgeMs=$ageMs")
            return
        }
        val bmp = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
        if (bmp == null) {
            diag(now, "pick=${file.absolutePath} len=$fileLen decode=fail status=${statusHitPath ?: "none"} open=$open live=$live updatedAgeMs=$ageMs")
            return
        }
        diag(now, "pick=${file.absolutePath} len=$fileLen decode=ok status=${statusHitPath ?: "none"} open=$open live=$live updatedAgeMs=$ageMs")
        if (live) shownLiveAt = stamp else shownPngAt = stamp
        showBitmap(bmp)
    }

    private fun showPlaceholder() {
        mainHandler.post {
            if (!renderRunning || mode == Mode.COLLAPSED_LEFT || mode == Mode.COLLAPSED_RIGHT) return@post
            imageView.visibility = View.GONE
            placeholderView.visibility = View.VISIBLE
        }
    }

    private fun showBitmap(bmp: Bitmap) {
        mainHandler.post {
            if (!renderRunning) {
                bmp.recycle()
                return@post
            }
            val old = shownBitmap
            shownBitmap = bmp
            if (mode != Mode.COLLAPSED_LEFT && mode != Mode.COLLAPSED_RIGHT) {
                imageView.setImageBitmap(bmp)
                imageView.visibility = View.VISIBLE
                placeholderView.visibility = View.GONE
            }
            old?.recycle()
            fitAspectOnce(bmp)
        }
    }

    /** 第一帧到达时,若用户还没手动缩放过,按画面比例校正一次窗高,省得上下黑边太多。 */
    private fun fitAspectOnce(bmp: Bitmap) {
        if (aspectFitted || userResized || mode != Mode.NORMAL) return
        if (bmp.width <= 0 || bmp.height <= 0) return
        aspectFitted = true
        val targetH = (params.width.toFloat() * bmp.height / bmp.width).toInt()
        val clamped = targetH.coerceIn(dp(200), (screenH * 0.75f).toInt())
        if (abs(clamped - params.height) > dp(8)) {
            params.height = clamped
            params.y = params.y.coerceIn(0, (screenH - params.height).coerceAtLeast(0))
            runCatching { wm.updateViewLayout(root, params) }
        }
    }
}
