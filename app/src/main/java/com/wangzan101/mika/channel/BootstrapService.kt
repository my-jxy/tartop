package com.wangzan101.mika.channel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.provider.Settings
import android.os.IBinder
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 阶段 2 自举服务：守护进程（MikaCtl，shell 身份）的拉起与自愈。
 *
 * 循环（20s 一轮）：
 * 1. 经文件桥 ping 守护进程（req 写 App 专属外部桥目录、resp 读主目录，与阶段 1
 *    HTTP 桥同一流向；app 写 /data/local/tmp 被 SELinux 拒、读允许）。
 * 2. ping 不通 → AdbBootstrap 连接本机 adbd（无线调试，mDNS 自动发现连接端口）
 *    → shell 身份 setsid 拉起守护进程 → shell 客户端 ping 复核。
 * 3. 连接失败（无线调试被关/未配对）→ 退避等待，状态写 bootstrap.log 与静态字段，
 *    阶段 3 的配对引导界面据此提示用户。
 *
 * 前台服务 specialUse（与 TsnetService 同制）。开机自启见 BootReceiver；
 * 注意系统限制：无线调试在真机重启后默认关闭，需用户重开一次（阶段 4 明示引导），
 * 本服务在无线调试恢复后自动接上，不需要电脑。
 */
class BootstrapService : Service() {

    companion object {
        private const val LTAG = "MikaBootstrap"
        private const val CHANNEL_ID = "tartop_channel"
        private const val NOTIF_ID = 9302
        private const val CTL_MAIN = "com.wangzan101.mika.shell.MikaCtlMain"
        private const val DAEMON_DIR = "/data/local/tmp/mikaop"
        private const val MAX_LOG_BYTES = 1_000_000L

        @Volatile var running = false
        @Volatile var daemonAlive = false
        @Volatile var lastAction = "never"
        @Volatile var relaunchCount = 0
        @Volatile var lastCycleMs = 0L

        fun start(ctx: Context, fromRecover: Boolean = false) {
            val i = Intent(ctx, BootstrapService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (t: Throwable) {
                Log.w(LTAG, "start FGS blocked: ${t.javaClass.simpleName}: ${t.message}")
                if (!fromRecover) ChannelRecoverJobService.schedule(ctx)
                else throw t
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, BootstrapService::class.java))
        }

        /**
         * 经服务配对（不抢前台）：无线调试配对对话框切后台会停配对服务，
         * 故配对必须在服务里完成，用户在设置页看码、在本 App 通知/界面输码时
         * 对话框保持前台（阶段 3 的正式流程走通知 RemoteInput，见 Shizuku 式做法）。
         */
        fun startPair(ctx: Context, code: String, host: String?, port: Int) {
            val i = Intent(ctx, BootstrapService::class.java).apply {
                action = ACTION_PAIR
                putExtra("pairingcode", code)
                putExtra("pairhost", host)
                putExtra("pairport", port)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        const val ACTION_PAIR = "com.wangzan101.mika.channel.PAIR"
    }

    private val stopFlag = AtomicBoolean(false)
    private var worker: Thread? = null
    @Volatile private var lastPairNotifMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotif()
        running = true
        stopFlag.set(false)
        worker = Thread({ loop() }, "bootstrap-watchdog").apply { isDaemon = true; start() }
        log("service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAIR) {
            val code = intent.getStringExtra("pairingcode") ?: ""
            val host = intent.getStringExtra("pairhost")
            val port = intent.getIntExtra("pairport", -1)
            Thread {
                val ok = AdbBootstrap.pair(this, code, host, port)
                log("pair via service result=$ok (${AdbBootstrap.lastPairResult})")
                if (ok) {
                    // 配对成功后立刻走一轮自举，把守护进程拉起来
                    try {
                        cycle()
                    } catch (t: Throwable) {
                        log("post-pair cycle error: ${t.message}")
                    }
                }
            }.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopFlag.set(true)
        running = false
        // 正常停服务（用户关通道）时给守护进程看门狗解防，避免误拉回；
        // 进程被系统/装包直接杀掉不走 onDestroy，看门狗保持武装自恢复。
        if (!ChannelConfig.isEnabled(this)) {
            bridgeSend("watchdog-off")
            // 复审修复：daemonAlive 是静态量，onDestroy 发 watchdog-off 时必须
            // 同步清掉。否则同进程内关→开通道时首次 ping 成功但 daemonAlive
            // 仍为 true，不走跃变重武装，看门狗保持解除（原问题在最常见
            // 路径复现）。清掉后重开时首次 ping 成功必发 watchdog-on。
            daemonAlive = false
        }
        log("service destroyed")
        super.onDestroy()
    }

    /** 文件桥单发命令（不等 resp）：写 req 文件即返回，守护进程轮询执行。 */
    private fun bridgeSend(cmd: String) {
        try {
            val ext = getExternalFilesDir(null) ?: return
            val reqDir = File(ext, "mikaop-bridge/req").apply { mkdirs() }
            val id = "boot-${System.currentTimeMillis()}"
            val tmp = File(reqDir, "req-$id.txt.tmp")
            tmp.writeText(cmd)
            tmp.renameTo(File(reqDir, "req-$id.txt"))
        } catch (t: Throwable) {
            Log.w(LTAG, "bridgeSend $cmd: ${t.message}")
        }
    }

    @Volatile private var lastDaemonRestartForMtime = 0L

    private fun loop() {
        var backoffMs = 20_000L
        while (!stopFlag.get()) {
            val t0 = System.currentTimeMillis()
            try {
                cycle()
                backoffMs = 20_000L
            } catch (t: Throwable) {
                log("cycle error: ${t.javaClass.simpleName}: ${t.message}")
                backoffMs = (backoffMs * 2).coerceAtMost(120_000L)
            }
            lastCycleMs = System.currentTimeMillis() - t0
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun cycle() {
        val pingBody = bridgePingBody()
        if (pingBody != null) {
            // 守护进程自升级：App 覆盖安装后旧守护进程还活着但跑的是旧代码
            // （看门狗等新逻辑不在旧进程里）。ping 报的 apk_mtime 与当前包
            // 不一致就停掉旧守护进程，走下面的拉起路径换新代码。
            val daemonMtime = Regex(""""apk_mtime":(\d+)""").find(pingBody)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val myMtime = File(applicationInfo.sourceDir).lastModified()
            // daemonMtime=0 是加 apk_mtime 字段之前的旧守护进程，同样要换；
            // 同一包只重启一次（新守护进程若仍报 0 不循环重启）。
            if (myMtime > 0 && daemonMtime != myMtime && lastDaemonRestartForMtime != myMtime) {
                lastDaemonRestartForMtime = myMtime
                log("daemon apk_mtime=$daemonMtime != current=$myMtime, restarting daemon for new code")
                bridgeSend("stop")
                Thread.sleep(1500)
            } else {
                // 复审修复（极窄竞态）：worker 卡在 cycle() 里时 onDestroy 可能
                // 已清 daemonAlive 并发 watchdog-off；写回 true/发 watchdog-on
                // 前查 stopFlag，已停服就不再写回，避免关→开路径漏武装复活。
                if (stopFlag.get()) return
                if (!daemonAlive) {
                    log("daemon alive (bridge ping ok)")
                    // 看门狗重武装（评审修复 Chunk B-3）：关通道时 onDestroy 发过
                    // watchdog-off，此前无任何发送方发 watchdog-on，重开通道后守护
                    // 进程看门狗一直解除、服务被杀不再自恢复。首次 ping 成功（
                    // 不通→通的跃变）经同一文件桥通道发 watchdog-on 重武装。
                    bridgeSend("watchdog-on")
                    log("watchdog re-armed (first ping ok)")
                }
                daemonAlive = true
                lastAction = "ping-ok"
                return
            }
        }
        daemonAlive = false
        log("daemon not responding, bootstrapping via wireless debugging")
        ensureWirelessDebugging()
        if (!AdbBootstrap.connect(this)) {
            lastAction = "adb-connect-failed"
            log("adb connect failed: ${AdbBootstrap.lastConnectResult}")
            // 未配对/无线调试未开时发 RemoteInput 通知引导输码（5 分钟节流，避免刷屏）
            val now = System.currentTimeMillis()
            if (now - lastPairNotifMs > 300_000) {
                lastPairNotifMs = now
                PairInputReceiver.postPairNotification(this)
                log("pair notification posted (remoteinput)")
            }
            return
        }
        val apk = applicationInfo.sourceDir
        // sleep 3 让守护进程在会话关闭前完成启动并脱离会话（adbd 会话清理会杀未脱离的子进程）
        val startCmd = "mkdir -p $DAEMON_DIR; " +
            "setsid sh -c \"CLASSPATH=$apk app_process /system/bin $CTL_MAIN daemon\" " +
            ">$DAEMON_DIR/daemon.out 2>&1 < /dev/null & sleep 3; echo launched"
        val out = AdbBootstrap.shell(this, startCmd)
        log("daemon launch shell out=${out?.trim()}")
        // 等守护进程起来后用 shell 客户端 ping 复核（客户端与守护进程同 shell 身份）
        var ok = false
        for (i in 0 until 10) {
            Thread.sleep(1000)
            val ping = AdbBootstrap.shell(
                this, "CLASSPATH=$apk app_process /system/bin $CTL_MAIN ping", 10
            )
            if (ping != null && ping.contains("\"ok\":true")) {
                ok = true
                log("daemon ping ok via shell: ${ping.trim()}")
                break
            }
        }
        if (ok) {
            relaunchCount++
            // 同上竞态守卫：拉起等待期间服务可能已被停，不写回存活标记
            if (stopFlag.get()) return
            daemonAlive = true
            lastAction = "relaunched"
            // 新拉起的守护进程看门狗默认武装，仍显式发 watchdog-on 与 ping 跃变
            // 路径同口径（Chunk B-3），防旧守护进程带 watchdog-off 状态存活时漏武装。
            bridgeSend("watchdog-on")
            log("watchdog re-armed (daemon relaunched)")
            // 顺手给自己 WRITE_SECURE_SETTINGS：重启后无线调试若被关，
            // App 能自己把 adb_wifi_enabled 打开（首次自举的钥匙，之后自给自足）
            val grantOut = AdbBootstrap.shell(
                this,
                "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS; echo granted",
                10
            )
            log("self grant WRITE_SECURE_SETTINGS: ${grantOut?.trim()?.take(40)}")
        } else {
            lastAction = "relaunch-failed"
            log("daemon still not responding after relaunch")
        }
    }

    /**
     * 重启后自开无线调试：持有 WRITE_SECURE_SETTINGS（首次自举时 shell 授予）时，
     * 若 adb_wifi_enabled=0 就自己置 1。真机重启后无线调试默认关、此路可自恢复；
     * 模拟器重启后该值归 0 且可能弹网络信任确认，信任已保存时可直通。
     */
    private fun ensureWirelessDebugging() {
        try {
            val cur = Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0)
            if (cur != 0) return
            val granted = checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                log("wireless debugging off and no WRITE_SECURE_SETTINGS yet (needs one manual enable + pair)")
                return
            }
            val okPut = Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 1)
            log("wireless debugging self-enabled via WRITE_SECURE_SETTINGS: $okPut")
            Thread.sleep(2000)
        } catch (t: Throwable) {
            log("ensureWirelessDebugging: ${t.message}")
        }
    }

    /** 文件桥 ping：req 写外部桥目录（守护进程轮询），resp 读主目录。返回 resp 正文（null=不通）。 */
    private fun bridgePingBody(timeoutMs: Long = 5000): String? {
        return try {
            val ext = getExternalFilesDir(null) ?: return null
            val reqDir = File(ext, "mikaop-bridge/req").apply { mkdirs() }
            val id = "boot-${System.currentTimeMillis()}"
            val tmp = File(reqDir, "req-$id.txt.tmp")
            val req = File(reqDir, "req-$id.txt")
            tmp.writeText("ping")
            if (!tmp.renameTo(req)) return null
            val resp = File("$DAEMON_DIR/resp/resp-$id.txt")
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (resp.exists()) {
                    val txt = resp.readText()
                    return if (txt.contains("\"ok\":true")) txt else null
                }
                Thread.sleep(200)
            }
            null
        } catch (t: Throwable) {
            Log.w(LTAG, "bridgePing: ${t.message}")
            null
        }
    }

    private fun log(msg: String) {
        Log.i(LTAG, msg)
        try {
            val dir = File(filesDir, "channel").apply { mkdirs() }
            val f = File(dir, "bootstrap.log")
            if (f.exists() && f.length() > MAX_LOG_BYTES) {
                val bak = File(dir, "bootstrap.log.1")
                if (bak.exists()) bak.delete()
                f.renameTo(bak)
            }
            val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            FileOutputStream(f, true).use { it.write("$ts $msg\n".toByteArray()) }
        } catch (_: Throwable) {
        }
    }

    private fun startForegroundWithNotif() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "挞控通道", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("挞控")
            .setContentText("守护进程自举中")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }
}
