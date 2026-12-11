package com.wangzan101.mika.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 虚拟屏实时预览(只看不动):桌面入口,每约 1 秒读守护进程发布的最新帧与状态并刷新。
 *
 * 数据由 MikaCtl 守护进程发布:主份在 /data/local/tmp/mikaop/(shot-latest.png +
 * preview-status.json),另镜像一份到本 App 专属外部目录 files/preview/——App 进程
 * 受 SELinux/权限限制不一定能直读 /data/local/tmp,所以优先读自己目录的镜像,
 * 读不到再退回原件路径。状态缺失、心跳(updatedAtMs)超过 5 秒没更新(守护进程已死)
 * 或 open=false,一律显示「虚拟屏未开启」占位,不崩溃不黑屏。
 * live 模式(悬浮小窗在看)下守护进程停发静态帧,本页改认 status 的
 * liveFrameUpdatedAtMs 并读镜像目录的 live.jpg,不再干等 latest.png。
 *
 * 页面里没有任何针对虚拟屏的操作控件:点按/滑动/输入仍走 MikaCtl 命令接口(见 INTERFACE.md)。
 * 图片用 FIT_CENTER 按原比例完整显示(letterbox),不拉伸。
 *
 * 顶部有一枚「悬浮小窗」开关(唯一与本页自身功能有关的控件):打开后启动
 * [FloatWindowService],把同一份画面放进可拖动/缩放/贴边/全屏的悬浮窗,关掉本页也继续在。
 * 开关状态持久化;悬浮窗权限 SYSTEM_ALERT_WINDOW 未授予时不启动服务,只在开关下
 * 给一行降级提示,不崩溃。
 */
class PreviewActivity : Activity() {
    private lateinit var imageView: ImageView
    private lateinit var placeholderView: TextView
    private lateinit var statusView: TextView
    private lateinit var floatSwitch: Switch
    private lateinit var floatHint: TextView
    private var syncingSwitch = false

    @Volatile private var running = false
    private var worker: Thread? = null
    private var shownFrameAtMs = -1L
    private var shownBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 预览页保持亮屏,省得看着看着灭屏
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        root.addView(
            imageView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        placeholderView = TextView(this).apply {
            text = "虚拟屏未开启"
            setTextColor(Color.LTGRAY)
            textSize = 18f
            gravity = Gravity.CENTER
        }
        root.addView(
            placeholderView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setBackgroundColor(0x66000000)
            setPadding(24, 12, 24, 12)
            text = "虚拟屏未开启"
        }
        root.addView(
            statusView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
        root.addView(buildTopBar(), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        ))
        setContentView(root)
    }

    /** 顶部条:「悬浮小窗」开关 + 未授权时的降级提示行。 */
    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x66000000)
            // targetSdk 35 起窗口强制边到边,顶栏会被状态栏盖住:把状态栏高度让成顶部内边距,
            // 否则「悬浮小窗」开关整段压在状态栏底下,真手指和注入点按都点不到。
            setOnApplyWindowInsetsListener { v, insets ->
                val statusTop = insets.getInsets(WindowInsets.Type.statusBars()).top
                v.setPadding(v.paddingLeft, statusTop, v.paddingRight, v.paddingBottom)
                insets
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 8, 24, 8)
        }
        val label = TextView(this).apply {
            text = "悬浮小窗"
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        floatSwitch = Switch(this)
        row.addView(floatSwitch)
        bar.addView(row)
        floatHint = TextView(this).apply {
            setTextColor(0xFFFFC107.toInt())
            textSize = 12f
            setPadding(24, 0, 24, 12)
            visibility = View.GONE
        }
        bar.addView(floatHint)
        floatSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitch) return@setOnCheckedChangeListener
            if (checked) {
                if (!Settings.canDrawOverlays(this)) {
                    floatHint.text = "悬浮窗未授权:需先用 appops 授予 SYSTEM_ALERT_WINDOW,再打开开关"
                    floatHint.visibility = View.VISIBLE
                    syncingSwitch = true
                    floatSwitch.isChecked = false
                    syncingSwitch = false
                } else {
                    floatHint.visibility = View.GONE
                    FloatWindowService.setEnabledPref(this, true)
                    startFloatService()
                }
            } else {
                floatHint.visibility = View.GONE
                FloatWindowService.setEnabledPref(this, false)
                stopService(Intent(this, FloatWindowService::class.java))
            }
        }
        return bar
    }

    private fun startFloatService() {
        runCatching {
            startForegroundService(Intent(this, FloatWindowService::class.java))
        }
    }

    /** 开关与持久化状态对齐;服务被系统杀掉时顺手拉回来(权限还在的前提下)。 */
    private fun syncFloatSwitch() {
        if (!::floatSwitch.isInitialized) return
        val want = FloatWindowService.isEnabledPref(this)
        syncingSwitch = true
        floatSwitch.isChecked = want
        syncingSwitch = false
        if (want) {
            if (!Settings.canDrawOverlays(this)) {
                floatHint.text = "悬浮窗未授权:需先用 appops 授予 SYSTEM_ALERT_WINDOW,再打开开关"
                floatHint.visibility = View.VISIBLE
            } else {
                floatHint.visibility = View.GONE
                if (!FloatWindowService.running) startFloatService()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncFloatSwitch()
        running = true
        worker = Thread({ refreshLoop() }, "mika-preview-ui").apply { isDaemon = true }
        worker?.start()
    }

    override fun onPause() {
        running = false
        worker?.interrupt()
        worker = null
        super.onPause()
    }

    private fun extPreviewDir(): File? = runCatching { getExternalFilesDir("preview") }.getOrNull()

    private fun readStatus(): JSONObject? {
        val candidates = listOfNotNull(
            extPreviewDir()?.let { File(it, "status.json") },
            File("/data/local/tmp/mikaop/preview-status.json"),
        )
        for (f in candidates) {
            val text = runCatching { if (f.isFile) f.readText() else null }.getOrNull() ?: continue
            return runCatching { JSONObject(text) }.getOrNull() ?: continue
        }
        return null
    }

    private fun frameFile(live: Boolean): File? {
        val candidates = if (live) {
            // live 模式守护进程只往镜像目录发 live.jpg(BASE 目录没有这份),别等 latest.png
            listOfNotNull(extPreviewDir()?.let { File(it, "live.jpg") })
        } else {
            listOfNotNull(
                extPreviewDir()?.let { File(it, "latest.png") },
                File("/data/local/tmp/mikaop/shot-latest.png"),
            )
        }
        return candidates.firstOrNull { runCatching { it.isFile }.getOrDefault(false) }
    }

    private fun refreshLoop() {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        while (running) {
            try {
                tick(fmt)
            } catch (t: Throwable) {
                showClosed()
            }
            try {
                Thread.sleep(1000)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun tick(fmt: SimpleDateFormat) {
        val st = readStatus()
        if (st == null) {
            showClosed()
            return
        }
        val heartbeat = st.optLong("updatedAtMs", 0L)
        if (!st.optBoolean("open", false) || System.currentTimeMillis() - heartbeat > 5000L) {
            showClosed()
            return
        }
        val displayId = st.optInt("displayId", -1)
        val live = st.optBoolean("live", false)
        // live 模式下守护进程停发静态帧、frameUpdatedAtMs 恒为 0:新鲜度改认
        // liveFrameUpdatedAtMs,帧文件也换成镜像目录的 live.jpg(见 frameFile);
        // 非 live 维持原来的 frameUpdatedAtMs + latest.png 行为。
        val frameAt = st.optLong(if (live) "liveFrameUpdatedAtMs" else "frameUpdatedAtMs", 0L)
        if (frameAt <= 0L) {
            runOnUiThread {
                if (!running) return@runOnUiThread
                imageView.visibility = View.GONE
                placeholderView.visibility = View.VISIBLE
                placeholderView.text = "虚拟屏 #$displayId 已开启\n等待画面…"
                statusView.text = "虚拟屏 #$displayId · 等待第一帧"
            }
            return
        }
        if (frameAt != shownFrameAtMs) {
            val bmp = frameFile(live)?.let {
                runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull()
            }
            if (bmp != null) {
                shownFrameAtMs = frameAt
                runOnUiThread {
                    if (!running) {
                        bmp.recycle()
                        return@runOnUiThread
                    }
                    val old = shownBitmap
                    shownBitmap = bmp
                    imageView.setImageBitmap(bmp)
                    imageView.visibility = View.VISIBLE
                    placeholderView.visibility = View.GONE
                    statusView.text = "虚拟屏 #$displayId · 帧更新 ${fmt.format(Date(frameAt))}"
                    old?.recycle()
                }
                return
            }
            // 解码失败(文件刚被替换等):保留当前画面,下一轮再试
        }
        runOnUiThread {
            if (!running) return@runOnUiThread
            if (shownBitmap != null) {
                statusView.text = "虚拟屏 #$displayId · 帧更新 ${fmt.format(Date(frameAt))}"
            }
        }
    }

    private fun showClosed() {
        runOnUiThread {
            if (!running) return@runOnUiThread
            imageView.visibility = View.GONE
            placeholderView.visibility = View.VISIBLE
            placeholderView.text = "虚拟屏未开启"
            statusView.text = "虚拟屏未开启"
        }
    }
}
