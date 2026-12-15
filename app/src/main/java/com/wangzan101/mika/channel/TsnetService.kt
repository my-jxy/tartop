package com.wangzan101.mika.channel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.wangzan101.mika.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 无电脑通道前台服务（阶段 1 通道层）：拉起 tsnet 子进程（jniLibs 内的
 * libtartop_tsnet.so，exec 自 nativeLibraryDir），子进程以用户态加入尾网、
 * 仅在尾网接口监听命令口 HTTP。服务负责保活：子进程退出后指数退避重拉
 * （2s 起、30s 封顶），日志落 filesDir/channel/tsnet.log（1MB 轮转）。
 *
 * 前台服务类型 specialUse（与悬浮岛同制）：通道是用户主动开启的常驻连接，
 * 不占系统 VPN 槽位（tsnet 纯用户态 netstack，不建 tun）。
 */
class TsnetService : Service() {

    companion object {
        private const val LTAG = "MikaChannel"
        private const val CHANNEL_ID = "tartop_channel"
        private const val NOTIF_ID = 9301

        private const val BIN_NAME = "libtartop_tsnet.so"
        private const val MAX_LOG_BYTES = 1_000_000L

        @Volatile var running = false
        @Volatile var childAlive = false
        @Volatile var lastExitCode: Int? = null
        @Volatile var restartCount = 0
        @Volatile var lastStartMs = 0L

        @Volatile private var instance: TsnetService? = null

        // 清状态判据（评审修复 Chunk B-2）：带 authkey 连续失败达此次数、且
        // NeedsLogin/NoState 持续达此时长才清 tsnet-state，计数持久化在 prefs
        // 防进程重启清零误判。单次 Up 超时/网络切换杀子进程不清。
        private const val CLEAR_FAIL_MIN_COUNT = 3
        private const val CLEAR_FAIL_MIN_MS = 5 * 60_000L
        private const val KEY_CLEAR_FAIL_COUNT = "clear_fail_count"
        private const val KEY_CLEAR_FAIL_SINCE = "clear_fail_since_ms"
        private const val KEY_CLEAR_FAIL_STATE = "clear_fail_state"
        private const val KEY_CLEAR_FAIL_KEYHASH = "clear_fail_keyhash"

        fun start(ctx: Context, fromRecover: Boolean = false) {
            val i = Intent(ctx, TsnetService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (t: Throwable) {
                // 覆盖安装后广播里拉 FGS 被后台启动限制拦下（HyperOS 实测）：
                // 不静默失败，排加急作业自恢复（作业上下文可拉 FGS）。
                Log.w(LTAG, "start FGS blocked: ${t.javaClass.simpleName}: ${t.message}")
                if (!fromRecover) ChannelRecoverJobService.schedule(ctx)
                else throw t
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, TsnetService::class.java))
        }

        /**
         * 控制面切换的串行入口（评审修复 Chunk B-6）：壳直切此前 stopService 后
         * 立即删状态+start，stop 是异步的、旧子进程可能回写复活旧状态。改走本入口：
         * 服务运行中则置清状态标记并重启子进程，监督循环在子进程退出后清状态再以
         * 新配置拉起（与配置 API 路径同机制）；服务未运行则无子进程写状态，可直接
         * 删状态后启动。
         */
        fun requestRestart(ctx: Context, clearState: Boolean, reason: String) {
            val svc = instance
            if (svc != null && running) {
                if (clearState) svc.pendingStateClear = true
                svc.restartChild(reason)
            } else {
                if (clearState) {
                    File(File(ctx.filesDir, "channel"), "tsnet-state").deleteRecursively()
                }
                start(ctx)
            }
        }

        /** 配对码通知（壳与服务共用）：码只在手机端显示。 */
        fun postPairCodeNotification(ctx: Context, code: String) {
            try {
                val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
                val notif = Notification.Builder(ctx, CHANNEL_ID)
                    .setContentTitle("挞控配对码 $code")
                    .setContentText("把这 6 位数告诉你的 Muse，5 分钟内有效")
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setAutoCancel(true)
                    .build()
                nm.notify(9303, notif)
            } catch (e: Exception) {
                Log.w(LTAG, "pair code notif: ${e.message}")
            }
        }
    }

    private val stopFlag = AtomicBoolean(false)
    private var worker: Thread? = null
    @Volatile private var child: Process? = null
    @Volatile private var serviceStartMs = 0L
    @Volatile private var pendingStateClear = false
    // 本轮子进程是否被我们主动杀掉（网络切换/排队重启/看门狗僵死）：这类退出
    // 不计入清状态失败连串（Chunk B-2）。
    @Volatile private var childKilledByUs = false
    @Volatile private var restartQueued = false
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForegroundWithNotif()
        ChannelConfig.writeEnabledFlag(this)
        running = true
        stopFlag.set(false)
        serviceStartMs = System.currentTimeMillis()
        writeIfaceSnapshot()
        registerNetworkCallback()
        worker = Thread({ supervise() }, "tsnet-supervisor").apply { isDaemon = true; start() }
        Thread({ configLoop() }, "config-watcher").apply { isDaemon = true; start() }
        Log.i(LTAG, "service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        stopFlag.set(true)
        if (instance == this) instance = null
        unregisterNetworkCallback()
        child?.destroy()
        worker?.interrupt()
        running = false
        childAlive = false
        Log.i(LTAG, "service destroyed")
        super.onDestroy()
    }

    private fun startForegroundWithNotif() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "挞控通道", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif: Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("挞控通道运行中")
                .setContentText("尾网连接保持中，Muse 可经通道操控本机")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("挞控通道运行中")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .build()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun channelDir(): File = File(filesDir, "channel").apply { mkdirs() }

    private fun logFile(): File = File(channelDir(), "tsnet.log")

    private fun appendLog(line: String) {
        try {
            val f = logFile()
            if (f.exists() && f.length() > MAX_LOG_BYTES) {
                val old = File(channelDir(), "tsnet.log.1")
                old.delete()
                f.renameTo(old)
            }
            val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            FileOutputStream(f, true).use { it.write("[$ts] $line\n".toByteArray()) }
        } catch (e: Exception) {
            Log.w(LTAG, "log write failed: ${e.message}")
        }
    }

    private fun supervise() {
        var backoffMs = 2_000L
        while (!stopFlag.get()) {
            val bin = File(applicationInfo.nativeLibraryDir, BIN_NAME)
            if (!bin.exists()) {
                appendLog("tsnet binary missing: ${bin.absolutePath}")
                Log.e(LTAG, "tsnet binary missing: ${bin.absolutePath}")
                sleepQuiet(30_000)
                continue
            }
            if (pendingStateClear) {
                File(channelDir(), "tsnet-state").deleteRecursively()
                pendingStateClear = false
                resetClearStreak()
                appendLog("tsnet state cleared (control-plane switch or clear criteria met)")
            }
            val stateDir = File(channelDir(), "tsnet-state").apply { mkdirs() }
            val pb = ProcessBuilder(bin.absolutePath)
            pb.directory(channelDir())
            pb.redirectErrorStream(true)
            pb.environment().apply {
                put("TS_HOSTNAME", ChannelConfig.hostname(this@TsnetService))
                put("TS_DIR", stateDir.absolutePath)
                put("TS_PORT", ChannelConfig.TSNET_PORT.toString())
                put("TS_CONTROL_URL", ChannelConfig.controlUrl(this@TsnetService))
                put("TS_AUTHKEY", ChannelConfig.authKey(this@TsnetService))
                put("TS_IFACES_FILE", File(channelDir(), "ifaces.json").absolutePath)
                val bridge = File(getExternalFilesDir(null), "mikaop-bridge")
                File(bridge, "req").mkdirs()
                File(bridge, "resp").mkdirs()
                File(bridge, "files").mkdirs()
                put("TS_BRIDGE_DIR", bridge.absolutePath)
                put("TS_AUTH_FILE", File(channelDir(), "auth.json").absolutePath)
                put("TS_STATUS_FILE", File(channelDir(), "status.json").absolutePath)
                put("HOME", channelDir().absolutePath)
                put("TMPDIR", cacheDir.absolutePath)
            }
            val authKeyAtStart = ChannelConfig.authKey(this@TsnetService)
            val sawRunning = java.util.concurrent.atomic.AtomicBoolean(false)
            childKilledByUs = false
            try {
                val p = pb.start()
                child = p
                childAlive = true
                lastStartMs = System.currentTimeMillis()
                appendLog("tsnet child started")
                Log.i(LTAG, "tsnet child started")
                // 健康看门狗：子进程曾写出新 status.json（健康过）之后又超过 60 秒
                // 不更新才视为僵死并杀掉重启；从未健康过（如等登录）不杀，
                // 否则登录等待会被反复打断、登录链接不停变。
                // 另：带 authkey 首次入网成功（backend=Running）后清掉 prefs 里的
                // 一次性 authkey，后续重启靠已落盘的节点状态，不再重复用钥匙。
                val watchdog = Thread {
                    var sawFresh = false
                    while (!stopFlag.get() && p.isAlive) {
                        sleepQuiet(15_000)
                        val st = File(channelDir(), "status.json")
                        val mtime = st.lastModified()
                        if (mtime > lastStartMs) sawFresh = true
                        if (sawFresh && !sawRunning.get()) {
                            val backend = try {
                                JSONObject(st.readText()).optString("backend_state", "")
                            } catch (_: Exception) {
                                ""
                            }
                            if (backend == "Running") {
                                sawRunning.set(true)
                                resetClearStreak()
                                if (authKeyAtStart.isNotEmpty()) {
                                    // 清钥匙前核对未被新写入替换（Chunk B-7）：
                                    // 配置切换可能已写入新钥匙，无条件清会误删。
                                    val cleared = ChannelConfig.clearAuthKeyIfCurrent(
                                        this@TsnetService, authKeyAtStart
                                    )
                                    appendLog(
                                        if (cleared) "tsnet Running; one-time authkey cleared"
                                        else "tsnet Running; authkey already replaced, keeping new key"
                                    )
                                }
                            }
                        }
                        val age = System.currentTimeMillis() - mtime
                        if (sawFresh && p.isAlive && age > 60_000) {
                            appendLog("tsnet child stale (status age ${age}ms), killing for restart")
                            Log.w(LTAG, "tsnet child stale, killing")
                            childKilledByUs = true
                            p.destroy()
                            break
                        }
                    }
                }.apply { isDaemon = true; start() }
                val reader = p.inputStream.bufferedReader()
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    appendLog(line!!)
                }
                val code = p.waitFor()
                lastExitCode = code
                childAlive = false
                appendLog("tsnet child exited code=$code")
                Log.w(LTAG, "tsnet child exited code=$code")
                // 状态残留卡死修复（阶段四 4.5，判据经评审收紧 Chunk B-2）：
                // 带 authkey 启动却始终没到 Running 时不再单次就清状态——
                // 单次 Up 超时、网络切换杀子进程都会误删节点身份。改走
                // evaluateStateClear：连续失败达次数且 NeedsLogin/NoState
                // 持续达时长才清。
                evaluateStateClear(authKeyAtStart, sawRunning.get())
            } catch (e: Exception) {
                childAlive = false
                appendLog("tsnet child start failed: ${e.message}")
                Log.e(LTAG, "tsnet child start failed", e)
            }
            if (stopFlag.get()) break
            restartCount++
            appendLog("restart #$restartCount in ${backoffMs}ms")
            sleepQuiet(backoffMs)
            // 退避重置：上次运行稳定超过 5 分钟才崩的，退避回到起点，避免一次抖动后长期慢恢复
            backoffMs = if (System.currentTimeMillis() - lastStartMs > 5 * 60_000L) 2_000L
            else minOf(backoffMs * 2, 30_000L)
        }
    }

    // ---- 清状态判据（评审修复 Chunk B-2） ----

    private fun resetClearStreak() {
        try {
            ChannelConfig.prefs(this).edit()
                .remove(KEY_CLEAR_FAIL_COUNT)
                .remove(KEY_CLEAR_FAIL_SINCE)
                .remove(KEY_CLEAR_FAIL_STATE)
                .remove(KEY_CLEAR_FAIL_KEYHASH)
                .commit()
        } catch (_: Exception) {
        }
    }

    private fun authKeyHash(key: String): String = try {
        val d = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
        d.joinToString("") { "%02x".format(it) }.take(16)
    } catch (_: Exception) {
        ""
    }

    /**
     * 子进程退出后评估是否清 tsnet-state：仅当带 authkey 启动、未到 Running、
     * 且本轮新鲜 status.json 明确为 NeedsLogin/NoState 时计一次失败；
     * 连续 [CLEAR_FAIL_MIN_COUNT] 次且该状态持续 [CLEAR_FAIL_MIN_MS] 才置
     * pendingStateClear。计数与起始时间持久化在 prefs，进程重启不清零；
     * 钥匙更换（哈希变化）重新起算；到 Running 即清零；我们主动杀子进程
     * （网络切换/排队重启/看门狗僵死）的退出不计数也不清零连串。
     */
    private fun evaluateStateClear(authKeyAtStart: String, sawRunning: Boolean) {
        if (sawRunning) {
            resetClearStreak()
            return
        }
        if (stopFlag.get()) return
        if (authKeyAtStart.isEmpty()) return // 交互登录等 NeedsLogin 是预期，不自动清
        if (childKilledByUs) {
            appendLog("child exit was self-inflicted (network/watchdog restart); not counting toward state-clear streak")
            return
        }
        val stFile = File(channelDir(), "status.json")
        val fresh = stFile.exists() && stFile.lastModified() > lastStartMs
        val backend = if (fresh) {
            try {
                JSONObject(stFile.readText()).optString("backend_state", "")
            } catch (_: Exception) {
                ""
            }
        } else {
            ""
        }
        if (backend != "NeedsLogin" && backend != "NoState") {
            appendLog(
                "authkey start did not reach Running but backend='$backend' fresh=$fresh; " +
                    "not counting toward state clear"
            )
            return
        }
        val p = ChannelConfig.prefs(this)
        val now = System.currentTimeMillis()
        val hash = authKeyHash(authKeyAtStart)
        var count = p.getInt(KEY_CLEAR_FAIL_COUNT, 0)
        var since = p.getLong(KEY_CLEAR_FAIL_SINCE, 0L)
        if (p.getString(KEY_CLEAR_FAIL_KEYHASH, "") != hash || since == 0L) {
            count = 0
            since = now
        }
        count += 1
        p.edit()
            .putInt(KEY_CLEAR_FAIL_COUNT, count)
            .putLong(KEY_CLEAR_FAIL_SINCE, since)
            .putString(KEY_CLEAR_FAIL_STATE, backend)
            .putString(KEY_CLEAR_FAIL_KEYHASH, hash)
            .commit()
        appendLog("authkey start stuck $backend: fail streak $count, ${(now - since) / 1000}s")
        if (count >= CLEAR_FAIL_MIN_COUNT && now - since >= CLEAR_FAIL_MIN_MS) {
            pendingStateClear = true
            appendLog(
                "state-clear criteria met ($count failures, $backend for >=${CLEAR_FAIL_MIN_MS / 1000}s); " +
                    "will clear tsnet state and retry"
            )
        }
    }

    // ---- 阶段 4 配置 API 的 App 侧执行器 ----
    // Go 侧 /config/* 把控制面切换、开配对等请求写 config-request.json，
    // 本循环消费请求、应用到 ChannelConfig 并重启子进程，然后写 config-ack.json；
    // 同时周期写 appstate.json（无障碍/电池/无线调试等 App 侧状态），供
    // /config/status 合并返回。壳与 API 改同一份配置，互相同步。

    private fun configLoop() {
        var lastAppStateMs = 0L
        while (!stopFlag.get()) {
            try {
                val reqFile = File(channelDir(), "config-request.json")
                if (reqFile.exists()) {
                    val req = try {
                        JSONObject(reqFile.readText())
                    } catch (_: Exception) {
                        null
                    }
                    reqFile.delete()
                    if (req != null) applyConfigRequest(req)
                }
                val now = System.currentTimeMillis()
                if (now - lastAppStateMs >= 10_000) {
                    lastAppStateMs = now
                    writeAppState()
                }
            } catch (e: Exception) {
                Log.w(LTAG, "config loop: ${e.message}")
            }
            sleepQuiet(3_000)
        }
    }

    private fun applyConfigRequest(req: JSONObject) {
        val action = req.optString("action")
        var ok = true
        var detail = ""
        // 子进程重启会杀掉正在等 ack 的 HTTP 连接：先写 ack、延迟重启，
        // 给 Go 侧留出把响应发回客户端的时间。
        var pendingRestart: String? = null
        try {
            when (action) {
                "control-plane" -> {
                    val mode = req.optString("mode", ChannelConfig.MODE_OFFICIAL)
                    val scope = req.optString("scope", "control")
                    when (mode) {
                        ChannelConfig.MODE_OFFICIAL -> {
                            ChannelConfig.setMode(this, ChannelConfig.MODE_OFFICIAL)
                            ChannelConfig.save(this, "", "", null)
                            ChannelConfig.setEnabled(this, true)
                            BootstrapService.start(this)
                            pendingRestart = "config: official"
                            detail = "official control plane applied"
                        }
                        ChannelConfig.MODE_CUSTOM -> {
                            ChannelConfig.setMode(this, ChannelConfig.MODE_CUSTOM)
                            ChannelConfig.save(
                                this,
                                req.optString("control_url"),
                                req.optString("auth_key"),
                                req.optString("hostname").ifEmpty { null },
                            )
                            ChannelConfig.setEnabled(this, true)
                            BootstrapService.start(this)
                            pendingRestart = "config: custom"
                            detail = "custom control plane applied"
                        }
                        ChannelConfig.MODE_HOSTED -> {
                            val code = ChannelAuth.openPairing(this, scope)
                            if (code.isEmpty()) {
                                ok = false
                                detail = "hosted pairing open failed: auth state write failed"
                                writeJsonAtomic(
                                    File(channelDir(), "config-ack.json"),
                                    JSONObject()
                                        .put("seq", req.optLong("seq", 0))
                                        .put("applied_at_ms", System.currentTimeMillis())
                                        .put("action", action).put("ok", false).put("detail", detail)
                                        .put("mode", ChannelConfig.mode(this)),
                                )
                                writeAppState()
                                return
                            }
                            postPairCodeNotification(code)
                            val provisioned = HostedProvision.provisionPhone(this, code)
                            if (provisioned) {
                                ChannelConfig.setEnabled(this, true)
                                BootstrapService.start(this)
                                pendingRestart = "config: hosted"
                                detail = "hosted provisioned; pairing open"
                            } else {
                                ok = false
                                detail = "hosted provision failed: ${HostedProvision.lastResult}"
                            }
                        }
                        else -> {
                            ok = false
                            detail = "unknown mode $mode"
                        }
                    }
                }
                "pair-open" -> {
                    val code = ChannelAuth.openPairing(this, req.optString("scope", "control"))
                    if (code.isEmpty()) {
                        ok = false
                        detail = "pairing open failed: auth state write failed"
                    } else {
                        postPairCodeNotification(code)
                        detail = "pairing open; code shown on phone"
                    }
                }
                else -> {
                    ok = false
                    detail = "unknown action $action"
                }
            }
        } catch (e: Exception) {
            ok = false
            detail = "apply failed: ${e.message}"
        }
        // 重启守卫诚实 ack（评审修复 Chunk B-7）：服务启动 10 秒守卫内 restart
        // 会被排队而非立即执行，ack 须明说 deferred，不许报 applied 却没重启。
        var restartDeferred = false
        if (ok && pendingRestart != null && child != null) {
            val guardRemainMs = 10_000L - (System.currentTimeMillis() - serviceStartMs)
            if (guardRemainMs > 1_500L) {
                restartDeferred = true
                detail += " (restart queued behind service-start guard, applies within ~${guardRemainMs / 1000}s)"
            }
        }
        appendLog("config request $action ok=$ok $detail")
        writeJsonAtomic(
            File(channelDir(), "config-ack.json"),
            JSONObject()
                .put("seq", req.optLong("seq", 0))
                .put("applied_at_ms", System.currentTimeMillis())
                .put("action", action)
                .put("ok", ok)
                .put("detail", detail)
                .put("restart_deferred", restartDeferred)
                .put("mode", ChannelConfig.mode(this)),
        )
        writeAppState()
        pendingRestart?.let { reason ->
            sleepQuiet(1_500)
            // 切换控制面后旧 tsnet 状态（NoState 残留）会让 authkey 被忽略、
            // 子进程卡在 NeedsLogin：置标记让监督循环在子进程退出后、
            // 下次拉起前清状态目录（先删后杀会被子进程回写复活旧状态）。
            if (action == "control-plane") {
                pendingStateClear = true
            }
            restartChild(reason)
        }
    }

    /** 配对码只在手机端显示：通知栏大字 + 界面壳配对页（壳读 auth.json 倒计时，码本身经通知给用户看）。 */
    private fun postPairCodeNotification(code: String) = postPairCodeNotification(this, code)

    private fun writeAppState() {
        try {
            val s = ChannelStatus.snapshot(this)
            val o = JSONObject()
                .put("written_at_ms", System.currentTimeMillis())
                .put("mode", s.mode)
                .put("control_url", s.controlUrl)
                .put("hostname", s.hostname)
                .put("channel_enabled", s.channelEnabled)
                .put("service_running", s.serviceRunning)
                .put("child_alive", s.childAlive)
                .put("restart_count", s.restartCount)
                .put("daemon_alive", s.daemonAlive)
                .put("bootstrap_running", s.bootstrapRunning)
                .put("bootstrap_last_action", s.bootstrapLastAction)
                .put("a11y_enabled", s.a11yEnabled)
                .put("notifications_granted", s.notifGranted)
                .put("overlay_granted", s.overlayGranted)
                .put("permissions_missing", org.json.JSONArray(ChannelStatus.missingPermissions(s)))
                .put("battery_exempt", s.batteryExempt)
                .put("wireless_debugging_on", s.wirelessDebuggingOn)
                .put("secure_settings_granted", s.secureSettingsGranted)
                .put("login_url", s.loginUrl)
                .put("provision_result", HostedProvision.lastResult)
                .put("version_name", s.versionName)
                .put("version_code", s.versionCode)
            writeJsonAtomic(File(channelDir(), "appstate.json"), o)
        } catch (e: Exception) {
            Log.w(LTAG, "appstate write: ${e.message}")
        }
    }

    private fun writeJsonAtomic(f: File, o: JSONObject) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(f)
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    // ---- 接口快照喂给（安卓三坑①）：app uid 的 netlink 被 SELinux 拒，
    // Go 侧 RegisterInterfaceGetter 读此文件拿接口列表；网络变化时重写。
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    writeIfaceSnapshot()
                    restartChild("network available")
                }
                override fun onLost(network: Network) { writeIfaceSnapshot() }
                override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) {
                    writeIfaceSnapshot()
                    restartChild("link properties changed")
                }
            }
            netCallback = cb
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
        } catch (e: Exception) {
            Log.w(LTAG, "network callback register failed: ${e.message}")
        }
    }

    /**
     * 重启子进程（网络变化/配置切换共用）：接口快照内容不变时（如同 IP 断网重连）
     * tsnet 的 netmon 看不到变化、UDP 绑定可能僵死，重启强制重新绑定与 DERP 归巢；
     * 配置切换靠重启让子进程以新环境拉起。看门狗会在子进程退出后自动重拉。
     *
     * 服务刚启动 10 秒守卫（评审修复 Chunk B-7）：守卫内不再静默吞掉重启——
     * 排队到守卫到期再 destroy（去重，只排一份），调用方据返回值/ack 的
     * restart_deferred 知道是排队而非已执行。无子进程时返回 false：
     * 监督循环下次拉起本就现读配置，无需重启。
     * 返回 true=已立即 destroy；false=已排队或无子进程。
     */
    private fun restartChild(reason: String): Boolean {
        val p = child ?: return false
        val elapsed = System.currentTimeMillis() - serviceStartMs
        if (elapsed < 10_000L) {
            if (!restartQueued) {
                restartQueued = true
                val delay = 10_000L - elapsed + 100L
                appendLog("restart queued ($reason): service-start guard ${elapsed}ms <10s, destroy in ${delay}ms")
                mainHandler.postDelayed({
                    restartQueued = false
                    if (!stopFlag.get()) {
                        appendLog("queued restart firing ($reason)")
                        childKilledByUs = true
                        child?.destroy()
                    }
                }, delay)
            } else {
                appendLog("restart already queued ($reason)")
            }
            return false
        }
        appendLog("restarting tsnet child ($reason)")
        childKilledByUs = true
        p.destroy()
        return true
    }

    private fun unregisterNetworkCallback() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            netCallback?.let { cm?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        }
        netCallback = null
    }

    @Synchronized
    private fun writeIfaceSnapshot() {
        try {
            val arr = JSONArray()
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                var flags = 0
                if (ni.isUp) flags = flags or 1 // FlagUp
                if (ni.isLoopback) flags = flags or 4 // FlagLoopback
                if (ni.isPointToPoint) flags = flags or 8 // FlagPointToPoint
                if (ni.supportsMulticast()) flags = flags or 16 // FlagMulticast
                val addrs = JSONArray()
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address ?: continue
                    addrs.put("${addr.hostAddress}/${ia.networkPrefixLength}")
                }
                arr.put(
                    JSONObject()
                        .put("name", ni.name)
                        .put("index", ni.index)
                        .put("mtu", ni.mtu)
                        .put("flags", flags)
                        .put("addrs", addrs)
                )
            }
            val f = File(channelDir(), "ifaces.json")
            val tmp = File(channelDir(), "ifaces.json.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(f)
            Log.i(LTAG, "iface snapshot written: ${arr.length()} ifaces")
        } catch (e: Exception) {
            Log.e(LTAG, "iface snapshot failed", e)
        }
    }
}
