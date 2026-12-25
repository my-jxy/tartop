package com.wangzan101.mika.cap.phone.shell

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Looper
import android.os.Process
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.KeyEvent
import com.wangzan101.mika.cap.phone.display.AgentDisplay
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/**
 * 工具级操控接口(Mika 步骤③):供电脑侧经手机 shell 通道远程驱动虚拟屏。
 *
 * 形态:一个以 shell 身份(uid 2000)常驻的守护进程 + 一次性客户端,都经
 * `CLASSPATH=<base.apk> app_process /system/bin com.wangzan101.mika.shell.MikaCtlMain` 启动。
 * 守护进程在本进程内直接持有 [ShellService] 与 [AgentDisplay](不经 Binder:
 * ShellService 的调用方校验只在 onTransact 里,同进程直调不经过它),
 * 因此不依赖 Mika App 进程与助手交接,App 不在也能用。
 *
 * 命令通道是文件(不用 socket,避开不同拉起方式下 SELinux 域不一致的坑):
 * 客户端把一行命令写进 /data/local/tmp/mikaop/req/req-<id>.txt(先写 .tmp 再改名),
 * 守护进程轮询执行,把单行 JSON 结果写到 resp/resp-<id>.txt。截图与 UI 树另落固定路径。
 * 命令清单与示例见 mika-op 根目录 INTERFACE.md。
 */
object MikaCtl {
    private const val TAG = "MikaCtl"
    private val BASE = File("/data/local/tmp/mikaop")
    private val REQ_DIR = File(BASE, "req")
    private val RESP_DIR = File(BASE, "resp")
    private const val POLL_MS = 20L
    private const val LIVE_POLL_MS = 100L
    private const val LIVE_JPEG_QUALITY = 72
    private const val LIVE_MAX_SIDE = 1440
    private const val LIVE_FLAG_NAME = "float-live.flag"
    private const val LIVE_JPG_NAME = "live.jpg"
    private const val LIVE_FLAG_FRESH_MS = 5000L

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "daemon") daemon() else client(args)
    }

    // ---------- 守护进程 ----------

    private lateinit var service: ShellService
    private val displays = LinkedHashMap<Int, AgentDisplay>()
    // ---------- 多会话并行(2026-12-16 产品化) ----------
    // 会话:调用方经 --session <名> 标识自己(缺省空名=旧版共享会话,行为兼容)。
    // 屏归属:open 时登记 owner 会话与优先级;closeall 带 --session 只关本会话的屏。
    // 岛仲裁:岛只有一个,按会话优先级(高者胜)再按最近活跃渲染胜者会话的
    // step/status;短标脉冲只发胜者会话的。光圈任一会话开着即亮。
    // 静音引用计数:launch 时按包静音、关屏时按屏释放,计数归零才恢复 allow,
    // 多会话同包互不误恢复(原 phone.sh 侧记账在并行下会互相顶掉)。
    private class SessionState {
        var step: String? = null
        var status: String? = null
        var glow: Boolean = false
        var priority: Int = 0
        var lastActiveMs: Long = 0L
        var mode: String = "virtual"
    }
    private val sessions = HashMap<String, SessionState>()
    private val displayOwner = HashMap<Int, String>()
    private val displayPriority = HashMap<Int, Int>()
    private val displayMutedPkgs = HashMap<Int, MutableSet<String>>()
    private val muteRefCount = HashMap<String, Int>()
    private val sessionLock = Object()
    // 桥互斥:树桥只有一个请求槽文件,fetchTreeJson 与 bridgeInputAction 必须串行;
    // 快速通道与配方线程引入后靠这把锁保槽,不靠单线程假设。
    private val bridgeMutex = Object()
    // 快速通道:shot/top/ping 不碰桥、只读帧与任务信息,走独立线程池,
    // 不被长 tree/type/waitfor 堵在轮询队列里(2026-12-16 实测 20s waitfor
    // 把 shot 堵满 20.12s,叠加桥等待即超客户端 30s 超时)。
    private val fastLane = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "mikaop-fastlane").apply { isDaemon = true }
    }
    // 配方回放专用线程:整条配方同步闭环可达分钟级,不能占轮询线程堵其他会话;
    // 同一时刻只跑一条配方(配方状态文件与录制账是单例)。
    private val recipeLane = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "mikaop-recipe").apply { isDaemon = true }
    }
    @Volatile private var recipeRunning = false
    private val FAST_LANE_CMDS = setOf("shot", "shotjpg", "shotfull", "shrink", "ping", "top")
    private val logFile = File(BASE, "daemon.log")
    private const val LOG_MAX_BYTES = 2L * 1024 * 1024
    private val pidFile = File(BASE, "daemon.pid")
    private val statusFile = File(BASE, "status.json")

    // 实时预览:守护进程把最新帧节流(约 1 秒)同步到 shot-latest.png + preview-status.json,
    // 并镜像一份到 App 专属外部目录,供桌面「虚拟屏预览」Activity 读取显示。
    private val previewStatusFile = File(BASE, "preview-status.json")
    private val latestPngFile = File(BASE, "shot-latest.png")
    private val liveJpgFile = File(BASE, "live.jpg")
    // 悬浮小窗高频帧(协议见 INTERFACE.md 第 9 节):小窗显示期间 App 在预览镜像目录放
    // float-live.flag 并不断刷新其 mtime;守护进程见「标志在且 mtime 在 5 秒内」切高频发布
    // (约 100ms 一轮,JPEG 写主目录 + 镜像目录 live.jpg),标志消失/过期自动回静态模式。
    @Volatile private var liveActive = false
    @Volatile private var liveFrameAtMs = 0L
    private val previewLock = Object()
    // tree 文件桥:等服务回结果的上限与请求号计数(命令都在守护进程的轮询线程上串行执行,普通 var 即可)
    private var treeSeq = 0
    // waitfor 就绪轮询(配方系统原语):设备侧闭环,每轮走树桥现取一份新树,
    // 轮间只歇这个数;单轮树桥预算另有上限(见 waitFor)。
    private const val WAITFOR_POLL_MS = 250L
    private const val WAITFOR_ROUND_BUDGET_MS = 3_000L
    // 录制模式(配方系统):录制期间把动作命令按序记成草稿,stop 后落盘
    // record-draft.json。命令都在守护进程轮询线程上串行执行,普通 var 即可。
    @Volatile private var recording = false
    private var recordEvents = JSONArray()
    private var recordStartedAtMs = 0L
    private var recordSeq = 0
    private val RECORDABLE = setOf("open", "launch", "tap", "swipe", "type", "key", "close")
    // shotjpg 的「画面未变」缓存:帧时间戳+参数都没变时直接回缓存元数据,不重编码
    private val lastJpegStamp = HashMap<Int, Long>()
    private val lastJpegKey = HashMap<Int, String>()
    private val lastJpegMeta = HashMap<Int, JSONObject>()
    private const val TREE_WAIT_MS = 10_000L
    // 主屏 raw 抓帧总长上限(宽高上限 10000 的帧约 400MB,给 128MB 足够真实屏):
    // 超限说明输出失控,杀进程回退 PNG 路径,不拿无界缓冲换 OOM。
    private const val RAW_CAPTURE_MAX_BYTES = 128 * 1024 * 1024
    // 配方内一切等待的钳制上限(与 waitfor 命令同口径):配方写再大的 timeoutMs/postMs 也只等这么久。
    private const val RECIPE_WAIT_MAX_MS = 300_000L
    // 复审修复：配方步间总时长上限。单项等待已钳制，但步数×单项仍可占
    // 单线程守护进程数小时；每步开始前查已耗总时长，超限停步报错
    // （退出码 1）。这是步间上限：单步执行中不中断，实际总时长最多
    // 超出一步的时长（单步等待另有 RECIPE_WAIT_MAX_MS 钳制）。
    private const val RECIPE_TOTAL_MAX_MS = 1_800_000L
    @Volatile private var previewRunning = true
    @Volatile private var previewFinalClosed = false
    @Volatile private var appPackage: String? = null

    private fun daemon(): Nothing {
        val uid = Process.myUid()
        if (uid != ShellContext.SHELL_UID && uid != 0) {
            System.err.println("mikaop daemon must run as shell(2000) or root, uid=$uid")
            exitProcess(2)
        }
        BASE.mkdirs(); REQ_DIR.mkdirs(); RESP_DIR.mkdirs()
        // 让其他身份(adb 拉取、App 兜底直读)能进目录读预览产物;读不到也不会报错
        runCatching { BASE.setReadable(true, false); BASE.setExecutable(true, false) }
        pidFile.takeIf { it.exists() }?.let { f ->
            val old = f.readText().trim().toIntOrNull()
            // 只认「进程还在且 /proc/<pid>/cmdline 确是本守护进程」的 pid 文件:stop 后
            // pid 文件残留、pid 又被别的进程复用时,不能误判已在跑而拒绝启动(真机实证)。
            val alive = old != null && runCatching {
                File("/proc/$old/cmdline").readBytes().toString(Charsets.UTF_8).contains("MikaCtlMain")
            }.getOrDefault(false)
            if (alive) {
                System.err.println("mikaop daemon already running: pid=$old")
                exitProcess(3)
            }
            runCatching { f.delete() }
        }
        pidFile.writeText(Process.myPid().toString())
        // ShellContext 自建 ActivityThread 时要有主线程 Looper(与 HelperProcess 同)
        Looper.prepareMainLooper()
        val app = resolveApp()
        appPackage = app?.first
        service = ShellService(allowedUid = app?.second ?: Process.myUid())
        daemonApkMtime = apkMtime()
        log("daemon started pid=${Process.myPid()} uid=$uid apk_mtime=$daemonApkMtime")
        writeStatus()
        // 岛自动上:守护进程在,岛就在(不带 glow extra → 不开光圈;
        // 光圈由 phone.sh up 经 island step ... glow on 显式开)
        islandShow(step = null, status = null, glow = null)
        // 预览:先写一份「未开启」纠正上次残留的旧状态,再起节流同步线程
        writePreviewStatus(open = false, displayId = -1, frameAtMs = 0L)
        Thread({ previewLoop() }, "mikaop-preview").apply { isDaemon = true }.start()
        val worker = Thread({ pollLoop() }, "mikaop-ctl").apply { isDaemon = false }
        worker.start()
        Looper.loop()
        exitProcess(0)
    }

    /**
     * 取 Mika 本包的 (包名, uid):ShellService 的 allowedUid 决定它认哪个 App
     * (用户号、剪贴板归属等);包名用来定位 App 专属外部目录(预览镜像落点)。
     * 都取不到返回 null,调用方退回本进程 uid。
     */
    private fun resolveApp(): Pair<String, Int>? {
        val pm = ShellContext.create().packageManager
        for (pkg in listOf("com.an.tartop", "com.an.tartop.dev", "com.an.tartop.logs")) {
            val uid = runCatching {
                pm.javaClass.getMethod("getPackageUid", String::class.java, Int::class.javaPrimitiveType)
                    .invoke(pm, pkg, 0) as Int
            }.getOrNull()
            if (uid != null && uid > 0) return pkg to uid
        }
        return null
    }

    // 通道自恢复看门狗（2026-12-14 锁屏测试轮实测补）：覆盖安装后 App 进程被杀，
    // MY_PACKAGE_REPLACED 接收器在 HyperOS 上拉不起前台服务（FGS 后台启动限制），
    // 通道静默中断到手动打开 App。守护进程是 shell 身份、不随装包被杀，
    // 桥活动（BootstrapService 每 20 秒 ping + 通道命令）静默超过阈值且通道
    // 启用标志为 1 时，由守护进程以 shell 身份 am start-foreground-service 拉回
    // 两服务。用户主动关通道时 App 写标志 0 并发 watchdog-off，不会误拉。
    @Volatile private var lastBridgeActivityMs = 0L
    @Volatile private var watchdogArmed = true
    @Volatile private var lastWatchdogTryMs = 0L

    // 守护进程启动时加载的 APK 修改时间（自升级判据）：必须启动时定格，
    // 实时读文件会在装包后立刻变成新包时间，旧代码进程冒充新代码。
    @Volatile private var daemonApkMtime = 0L

    private fun apkMtime(): Long {
        if (daemonApkMtime > 0) return daemonApkMtime
        val pkg = appPackage ?: return 0L
        return runCatching {
            val pm = ShellContext.create().packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            File(info.sourceDir).lastModified()
        }.getOrDefault(0L)
    }

    private fun channelEnabledFlag(): Boolean {
        val bd = bridgeDir() ?: return false
        return runCatching {
            File(bd, "channel-enabled.txt").readText().trim() == "1"
        }.getOrDefault(false)
    }

    private fun watchdogTick() {
        if (!watchdogArmed) return
        val last = lastBridgeActivityMs
        if (last <= 0L) return
        val now = System.currentTimeMillis()
        if (now - last < 150_000L) return
        if (now - lastWatchdogTryMs < 120_000L) return
        if (!channelEnabledFlag()) return
        lastWatchdogTryMs = now
        val pkg = appPackage ?: return
        log("watchdog: bridge silent ${now - last}ms, resurrecting channel services")
        // shell 直接 start-foreground-service 被拒（服务未导出/有权限门，
        // 2026-12-14 模拟器隔离实测 Permission Denial）：改发显式广播到
        // App 的 ChannelRecoverReceiver，由 App 身份拉服务。
        runCatching {
            val p = ProcessBuilder(
                "am", "broadcast",
                "-a", "com.an.tartop.channel.RECOVER",
                "-n", "$pkg/com.wangzan101.mika.channel.ChannelRecoverReceiver",
                "-f", "0x01000000", // FLAG_INCLUDE_STOPPED_PACKAGES：进程被冻结/停止态也能送达
            ).redirectErrorStream(true).start()
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
            log("watchdog: am broadcast RECOVER exit=${p.exitValue()}")
        }.onFailure { log("watchdog: am broadcast failed: ${it.message}") }
    }

    @Volatile private var lastBridgeSweepMs = 0L

    /** 桥结果残留清扫：输入桥超时后迟到的结果文件可能带着 text_after
     *  明文持久留存；每分钟扫一遍桥目录，擦除 60 秒前结果文件里的
     *  text_after 并收紧权限（读完即擦是主路径，这里是超时兜底）。 */
    private fun sweepBridgeResults() {
        val now = System.currentTimeMillis()
        if (now - lastBridgeSweepMs < 60_000L) return
        lastBridgeSweepMs = now
        val pkg = appPackage ?: return
        val bridge = File("/sdcard/Android/data/$pkg/files/bridge")
        val files = bridge.listFiles { f -> f.name.startsWith("tree-") && f.name.endsWith(".json") } ?: return
        for (f in files) {
            if (now - f.lastModified() < 60_000L) continue
            runCatching {
                val raw = f.readText()
                if (raw.contains("\"text_after\"")) {
                    val redacted = JSONObject(raw)
                    redacted.remove("text_after")
                    f.writeText(redacted.toString())
                    restrictBridgePair(f)
                    log("bridge sweep: redacted stale text_after in ${f.name}")
                }
            }
        }
    }

    // 最近一次收到命令的时刻：活跃窗口内密轮询（提速②，固定 20ms 给每条
    // 命令平均添 ~10ms 量化延迟），空闲回落 POLL_MS 省电。
    @Volatile private var lastReqAtMs = 0L

    private fun pollLoop() {
        while (true) {
            try {
                val gotMain = pollReqDir(REQ_DIR)
                // 无电脑通道桥：App 进程被 SELinux 挡在 /data/local/tmp 外，
                // 通道子进程把命令写进 App 专属外部目录的 mikaop-bridge/req，
                // 守护进程同轮询执行；resp 回写主目录（App 能读、SELinux 只挡写）。
                val gotBridge = bridgeDir()?.let { bd ->
                    pollReqDir(File(bd, "req"), isBridge = true)
                } ?: false
                if (gotMain || gotBridge) lastReqAtMs = System.currentTimeMillis()
                watchdogTick()
                sweepBridgeResults()
            } catch (t: Throwable) {
                Log.e(TAG, "poll failed", t)
            }
            val active = System.currentTimeMillis() - lastReqAtMs < 1_000L
            Thread.sleep(if (active) 5L else POLL_MS)
        }
    }

    private fun bridgeDir(): File? {
        val pkg = appPackage ?: return null
        return File("/sdcard/Android/data/$pkg/files/mikaop-bridge")
    }

    /** 返回本轮是否处理了命令（供 pollLoop 自适应轮询间隔）。 */
    private fun pollReqDir(reqDir: File, isBridge: Boolean = false): Boolean {
        // 按 mtime 先来先服务:旧版按文件名排序,请求号是 pid-毫秒,等于按
        // pid 字符串排队,多客户端时后到的低 pid 反而插队,顺序不可预期。
        val reqs = reqDir.listFiles { f -> f.name.startsWith("req-") && f.name.endsWith(".txt") }
            ?.sortedBy { it.lastModified() }.orEmpty()
        var handled = false
        for (req in reqs) {
            val id = req.name.removePrefix("req-").removeSuffix(".txt")
            val line = runCatching { req.readText().trim() }.getOrNull().orEmpty()
            req.delete()
            if (line.isEmpty()) continue
            handled = true
            if (isBridge) lastBridgeActivityMs = System.currentTimeMillis()
            val cmdName = line.substringBefore(' ')
            val dispatch: () -> String = {
                try {
                    execute(line, id)
                } catch (t: Throwable) {
                    // 日志只记命令名与长度:参数里有 type 的输入文本等敏感内容,
                    // 全文进 logcat/daemon.log 会落盘泄露;细节只回给发命令的一方(resp)。
                    Log.e(TAG, "command failed: cmd=$cmdName len=${line.length} err=${t.javaClass.simpleName}")
                    errorJson(t.javaClass.simpleName + ": " + (t.message ?: ""))
                }
            }
            when {
                cmdName in FAST_LANE_CMDS -> fastLane.execute { writeResp(id, dispatch()) }
                cmdName == "recipe" && line.split(Regex("\\s+")).getOrNull(1) == "run" ->
                    recipeLane.execute { writeResp(id, dispatch()) }
                else -> writeResp(id, dispatch())
            }
        }
        return handled
    }

    private fun writeResp(id: String, body: String) {
        val tmp = File(RESP_DIR, "resp-$id.tmp")
        tmp.writeText(body + "\n")
        tmp.renameTo(File(RESP_DIR, "resp-$id.txt"))
    }

    private fun writeStatus() {
        val st = JSONObject()
            .put("pid", Process.myPid())
            .put("displays", JSONArray(displays.keys.toList()))
            .put("updatedAtMs", System.currentTimeMillis())
        val tmp = File(BASE, "status.tmp")
        tmp.writeText(st.toString())
        tmp.renameTo(statusFile)
    }

    // ---------- 实时预览发布 ----------

    /** 原子写文件:先写同目录临时文件再改名,读方永远读不到写一半的内容。
     * tmp 名带纳秒后缀:快速通道引入后同目标可能被两个线程同时写,固定 tmp
     * 名会互踩(2026-12-16 并行化)。 */
    private fun writeBytesAtomic(target: File, bytes: ByteArray, tmpTag: String) {
        val tmp = File(target.parentFile, target.name + ".$tmpTag.${System.nanoTime()}.tmp")
        tmp.writeBytes(bytes)
        // 改名失败时旧文件还在原地,调用方会把旧内容当新结果:删掉目标再改一次,
        // 仍失败就记日志(截图路径另有长度复核兜底,不会把旧图报成功)。
        if (!tmp.renameTo(target)) {
            runCatching { target.delete() }
            if (!tmp.renameTo(target)) log("atomic write rename failed: ${target.name}")
        }
    }

    /** 把文件收紧为属主独占读写(0600 等价):含敏感内容的文件落盘后调用。 */
    private fun restrictToOwner(f: File) {
        runCatching {
            f.setReadable(false, false)
            f.setWritable(false, false)
            f.setExecutable(false, false)
            f.setReadable(true, true)
            f.setWritable(true, true)
        }
    }

    private fun writeTextAtomic(target: File, text: String, tmpTag: String) =
        writeBytesAtomic(target, text.toByteArray(Charsets.UTF_8), tmpTag)

    /**
     * 桥文件权限:属主+组读写、清 other 位(0660)。桥两端是不同身份
     * (守护进程 shell 写请求/App 读,App 写结果/shell 读),FUSE 层
     * shell 写的文件属主不是 App,0600 会让 App 读请求 EACCES、桥全断
     * (模拟器实测)。组位是 FUSE 存储组(ext_data_rw),桥两端都在此组
     * 下访问;第三方 App 被分区存储的目录隔离挡在桥目录外。守护进程
     * 独占的文件(BASE 副本、录制草稿)仍用 restrictToOwner 的 0600。
     */
    private fun restrictBridgePair(f: File) {
        runCatching { android.system.Os.chmod(f.absolutePath, 0b110110000) }
    }

    /** 桥版原子写:tmp 先建空文件设桥权限再写内容,改名后保持桥权限。 */
    private fun writeTextAtomicBridgePair(target: File, text: String, tmpTag: String) {
        val tmp = File(target.parentFile, target.name + ".$tmpTag.tmp")
        runCatching { if (!tmp.exists()) tmp.createNewFile() }
        restrictBridgePair(tmp)
        tmp.writeBytes(text.toByteArray(Charsets.UTF_8))
        if (!tmp.renameTo(target)) {
            runCatching { target.delete() }
            if (!tmp.renameTo(target)) log("bridge atomic write rename failed: ${target.name}")
        }
        restrictBridgePair(target)
    }

    /** 属主独占版原子写：tmp 先建空文件收紧权限再写内容，改名后目标文件
     *  自始至终属主独占，不依赖写后补收紧（守护进程独占文件用）。 */
    private fun writeTextAtomicRestricted(target: File, text: String, tmpTag: String) {
        val tmp = File(target.parentFile, target.name + ".$tmpTag.tmp")
        runCatching { if (!tmp.exists()) tmp.createNewFile() }
        restrictToOwner(tmp)
        tmp.writeBytes(text.toByteArray(Charsets.UTF_8))
        if (!tmp.renameTo(target)) {
            runCatching { target.delete() }
            if (!tmp.renameTo(target)) log("restricted atomic write rename failed: ${target.name}")
        }
        restrictToOwner(target)
    }

    /** App 专属外部目录里的预览镜像目录;App 读自己目录不需要任何权限,是预览 Activity 的主读源。 */
    private fun previewExtDir(): File? {
        val pkg = appPackage ?: return null
        return File("/sdcard/Android/data/$pkg/files/preview")
    }

    private fun writePreviewStatus(open: Boolean, displayId: Int, frameAtMs: Long) {
        synchronized(previewLock) { writePreviewStatusLocked(open, displayId, frameAtMs) }
    }

    /** 调用方须持 previewLock。previewFinalClosed 置位后(stop)拒绝再写 open 状态,防预览线程与 stop 抢写。 */
    private fun writePreviewStatusLocked(open: Boolean, displayId: Int, frameAtMs: Long) {
        if (open && previewFinalClosed) return
        val st = JSONObject()
            .put("open", open)
            .put("displayId", if (open) displayId else -1)
            .put("frameUpdatedAtMs", if (open) frameAtMs else 0L)
            .put("updatedAtMs", System.currentTimeMillis())
            .put("pid", Process.myPid())
            .put("live", liveActive)
            .put("liveFrameUpdatedAtMs", if (liveActive) liveFrameAtMs else 0L)
        val text = st.toString()
        runCatching {
            writeTextAtomic(previewStatusFile, text, "pv")
            previewStatusFile.setReadable(true, false)
        }.onFailure { Log.e(TAG, "write preview status failed", it) }
        runCatching {
            previewExtDir()?.let { dir ->
                dir.mkdirs()
                writeTextAtomic(File(dir, "status.json"), text, "pv")
            }
        }.onFailure { Log.e(TAG, "mirror preview status failed", it) }
    }

    /** 发布一帧到预览位置:mikaop 目录一份(与 shot 命令同路径),App 外部目录再镜像一份。 */
    private fun publishPreviewFrame(displayId: Int, png: ByteArray) {
        runCatching {
            writeBytesAtomic(File(BASE, "shot-$displayId.png"), png, "pv")
            writeBytesAtomic(latestPngFile, png, "pv")
            latestPngFile.setReadable(true, false)
        }.onFailure { Log.e(TAG, "publish preview frame failed", it) }
        runCatching {
            previewExtDir()?.let { dir ->
                dir.mkdirs()
                writeBytesAtomic(File(dir, "latest.png"), png, "pv")
            }
        }.onFailure { Log.e(TAG, "mirror preview frame failed", it) }
    }

    /** 小窗高频标志:文件在、且 mtime 在新鲜期内才算数(小窗进程被杀来不及删时靠过期兜底)。 */
    private fun isLiveRequested(): Boolean {
        val flag = previewExtDir()?.let { File(it, LIVE_FLAG_NAME) } ?: return false
        return runCatching {
            flag.isFile && System.currentTimeMillis() - flag.lastModified() < LIVE_FLAG_FRESH_MS
        }.getOrDefault(false)
    }

    /** 高频帧发布:取整帧位图,过大的等比缩小后 JPEG 编码;主目录与镜像目录各原子写一份 live.jpg。 */
    private fun publishLiveFrame(ad: AgentDisplay) {
        val bmp = runCatching { ad.latestFrameBitmap() }.getOrNull() ?: return
        try {
            val scaled = scaleForLive(bmp)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, LIVE_JPEG_QUALITY, out)
            if (scaled !== bmp) scaled.recycle()
            val bytes = out.toByteArray()
            // 主目录一份是小窗的主读源:镜像目录的文件属主是 shell,App 进程经 FUSE
            // 读不到(真机日志实证),主目录的文件 App 可直读(预览页已实证)。
            runCatching {
                writeBytesAtomic(liveJpgFile, bytes, "lv")
                liveJpgFile.setReadable(true, false)
            }.onFailure { Log.e(TAG, "publish live frame (base) failed", it) }
            runCatching {
                previewExtDir()?.let { dir ->
                    dir.mkdirs()
                    writeBytesAtomic(File(dir, LIVE_JPG_NAME), bytes, "lv")
                }
            }.onFailure { Log.e(TAG, "mirror live frame failed", it) }
            liveFrameAtMs = System.currentTimeMillis()
        } catch (t: Throwable) {
            Log.e(TAG, "publish live frame failed", t)
        } finally {
            bmp.recycle()
        }
    }

    private fun scaleForLive(bmp: Bitmap): Bitmap {
        val maxSide = maxOf(bmp.width, bmp.height)
        if (maxSide <= LIVE_MAX_SIDE) return bmp
        val ratio = LIVE_MAX_SIDE.toFloat() / maxSide
        return Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * ratio).toInt().coerceAtLeast(1),
            (bmp.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    }

    private fun clearLiveFrame() {
        runCatching { liveJpgFile.delete() }
        runCatching { previewExtDir()?.let { File(it, LIVE_JPG_NAME).delete() } }
        liveFrameAtMs = 0L
    }

    /**
     * 预览同步线程:静态模式约每 1 秒一轮;小窗高频标志有效时切约 100ms 一轮的 JPEG 发布
     * (见 isLiveRequested/publishLiveFrame)。有虚拟屏时盯住最后打开的那块:用 AgentDisplay.lastFrameAt()
     * 的帧时间戳判断画面是否变化,没变就不重编码、不落盘;每轮都刷新 preview-status.json 的
     * 心跳 updatedAtMs,预览端据此判断守护进程是否还活着。无屏时写一次 open=false 后静默,
     * 直到有屏再恢复发布。守护进程启动时已先写过一次 closed,故 closedWritten 初始为 true。
     */
    private fun previewLoop() {
        var shownId = -1
        var shownStamp = -1L
        var shownFrameAtMs = 0L
        var closedWritten = true
        var liveStamp = -1L
        var lastStatusWriteMs = 0L
        while (previewRunning) {
            var sleepMs = 1000L
            try {
                val current = synchronized(displays) { displays.entries.lastOrNull() }
                if (current == null) {
                    if (liveActive) {
                        liveActive = false
                        clearLiveFrame()
                        log("preview live mode off (no display)")
                    }
                    shownId = -1; shownStamp = -1L; shownFrameAtMs = 0L; liveStamp = -1L
                    if (!closedWritten) {
                        writePreviewStatus(open = false, displayId = -1, frameAtMs = 0L)
                        closedWritten = true
                        lastStatusWriteMs = System.currentTimeMillis()
                    }
                } else {
                    closedWritten = false
                    val id = current.key
                    val ad = current.value
                    if (id != shownId) { shownId = id; shownStamp = -1L; shownFrameAtMs = 0L; liveStamp = -1L }
                    if (isLiveRequested()) {
                        // 悬浮小窗在看:切高频 JPEG 发布;静态 PNG 同步暂停,省一份编码开销
                        sleepMs = LIVE_POLL_MS
                        if (!liveActive) {
                            liveActive = true
                            liveStamp = -1L
                            log("preview live mode on")
                        }
                        val stamp = runCatching { ad.lastFrameAt() }.getOrNull()
                        var wrote = false
                        if (stamp != null && stamp != liveStamp) {
                            publishLiveFrame(ad)
                            if (liveFrameAtMs > 0L) { liveStamp = stamp; wrote = true }
                        }
                        val now = System.currentTimeMillis()
                        if (wrote || now - lastStatusWriteMs >= 900L) {
                            writePreviewStatus(open = true, displayId = id, frameAtMs = shownFrameAtMs)
                            lastStatusWriteMs = now
                        }
                    } else {
                        if (liveActive) {
                            liveActive = false
                            clearLiveFrame()
                            log("preview live mode off")
                        }
                        val stamp = runCatching { ad.lastFrameAt() }.getOrNull()
                        if (stamp != null && stamp != shownStamp) {
                            val png = runCatching { ad.latestFramePng() }.getOrNull()
                            if (png != null) {
                                publishPreviewFrame(id, png)
                                shownStamp = stamp
                                shownFrameAtMs = System.currentTimeMillis()
                            }
                        }
                        writePreviewStatus(open = true, displayId = id, frameAtMs = shownFrameAtMs)
                        lastStatusWriteMs = System.currentTimeMillis()
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "preview loop failed", t)
            }
            Thread.sleep(sleepMs)
        }
    }

    private val logLock = Object()

    /**
     * 守护进程日志:daemon.log 超过 2MB 轮转一份(daemon.log.1/.2,共留 3 份),
     * 防常驻进程把 /data/local/tmp 写满。轮转与追加同锁,多线程(轮询/预览)不交错。
     */
    private fun log(msg: String) {
        Log.i(TAG, msg)
        synchronized(logLock) {
            runCatching {
                if (logFile.length() > LOG_MAX_BYTES) {
                    val bak2 = File(BASE, "daemon.log.2")
                    val bak1 = File(BASE, "daemon.log.1")
                    runCatching { bak2.delete() }
                    runCatching { bak1.renameTo(bak2) }
                    runCatching { logFile.renameTo(bak1) }
                }
                logFile.appendText("${System.currentTimeMillis()} $msg\n")
            }
        }
    }

    // ---------- 岛自动联动(2026-12-10 app 侧固定,不再靠人工调 island.sh) ----------
    // 守护进程启动自动拉起岛、stop 自动收岛;每个动作命令执行前自动把动作状态报上岛
    // (只写大岛 content 行,不带 text extra,不会冲掉语义标题);任意命令可带
    // --step <base64> 顺带设定语义步骤标题(粘性,直到下一条带 --step 的命令替换)。
    // 通道:Binder 直发 IslandService 意图(islandSend;失败回退 exec am,与 island.sh 同路)。
    @Volatile private var islandStepSent: String? = null
    @Volatile private var islandStatusSent: String? = null
    private val appLabelCache = HashMap<String, String>()

    private fun islandComponent(): String? =
        appPackage?.let { "$it/com.wangzan101.mika.ui.IslandService" }

    private fun islandAm(args: List<String>) {
        runCatching {
            val proc = Runtime.getRuntime().exec(args.toTypedArray())
            if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly()
        }.onFailure { log("island am failed: ${it.message}") }
    }

    @Volatile private var islandAmSvc: Any? = null
    @Volatile private var islandStartMethod: java.lang.reflect.Method? = null
    @Volatile private var islandStopMethod: java.lang.reflect.Method? = null

    /**
     * 经 IActivityManager 直发岛意图(核心打磨第 4 项):am 命令每次都要新起一个
     * app_process 跑完才返回(实测约 100ms/次,一条动作命令最多三次)。am 本人
     * 也是调 IActivityManager.startService(caller=null)——守护进程照抄这条路,
     * 只要一次 Binder 往返(实测毫秒级)。注意不能走 Context.startForegroundService:
     * 它会带上本进程假 ActivityThread 的 IApplicationThread,AMS 查不到这个
     * caller 的应用记录,直接抛 SecurityException(真机实证)。反射句柄缓存复用;
     * 直发失败(签名随版本变等)回退 exec am,不让岛哑掉。
     */
    private fun islandSendDirect(intent: Intent, foreground: Boolean): Boolean {
        return runCatching {
            val svc = islandAmSvc ?: Class.forName("android.app.ActivityManager")
                .getMethod("getService").invoke(null)!!
                .also { islandAmSvc = it }
            if (foreground) {
                val m = islandStartMethod ?: svc.javaClass.methods.firstOrNull {
                    it.name == "startService" && it.parameterCount == 7
                }?.also { islandStartMethod = it } ?: return false
                m.invoke(svc, null, intent, null, true, ShellContext.SHELL_PACKAGE, null, 0)
            } else {
                val m = islandStopMethod ?: svc.javaClass.methods.firstOrNull {
                    it.name == "stopService" && it.parameterCount == 4
                }?.also { islandStopMethod = it } ?: return false
                m.invoke(svc, null, intent, null, 0)
            }
            true
        }.onFailure { log("island direct send failed: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrDefault(false)
    }

    private fun islandSend(intent: Intent, foreground: Boolean, amArgs: List<String>) {
        if (!islandSendDirect(intent, foreground)) islandAm(amArgs)
    }

    /** 给 IslandService 发一次 SHOW;step/status/glow 为 null 表示不带这个 extra(岛侧保持原值)。
     * short/shortFinal 是小岛短标顶替脉冲(见 islandPulseShort),short 为 null 同样不带。 */
    private fun islandShow(step: String?, status: String?, glow: Boolean?,
                           short: String? = null, shortFinal: Boolean = false) {
        val comp = islandComponent() ?: return
        val pkg = appPackage ?: return
        val intent = Intent("com.an.tartop.island.SHOW")
            .setComponent(ComponentName(pkg, "com.wangzan101.mika.ui.IslandService"))
        val args = arrayListOf(
            "am", "start-foreground-service", "-n", comp,
            "-a", "com.an.tartop.island.SHOW",
        )
        if (step != null) { args += listOf("--es", "text", step); intent.putExtra("text", step) }
        if (status != null) { args += listOf("--es", "status", status); intent.putExtra("status", status) }
        if (glow != null) { args += listOf("--ez", "glow", glow.toString()); intent.putExtra("glow", glow) }
        if (short != null) {
            args += listOf("--es", "short", short)
            intent.putExtra("short", short)
            if (shortFinal) {
                args += listOf("--ez", "shortfinal", "true")
                intent.putExtra("shortfinal", true)
            }
        }
        islandSend(intent, foreground = true, amArgs = args)
    }

    /** 设定语义步骤标题(粘性);与上次相同则不重复发。无会话上下文时写共享会话。 */
    private fun islandSetStep(step: String) = islandSetStepFor(currentSession.get(), step)

    /** 当前命令的会话上下文(快速通道/配方线程各自独立,不串会话)。 */
    private val currentSession = ThreadLocal.withInitial { "" }

    private fun sessionState(name: String): SessionState = synchronized(sessionLock) {
        sessions.getOrPut(name) { SessionState() }
    }

    /** 岛仲裁胜者:优先级高者胜,同级最近活跃者胜;无会话时返回共享会话。 */
    private fun islandWinner(): Pair<String, SessionState> = synchronized(sessionLock) {
        sessions.entries.maxWithOrNull(
            compareBy<Map.Entry<String, SessionState>> { it.value.priority }
                .thenBy { it.value.lastActiveMs }
        )?.let { it.key to it.value } ?: ("" to sessions.getOrPut("") { SessionState() })
    }

    /** 按仲裁结果重发岛面:胜者的 step/status + 任一会话的光圈。 */
    private fun islandRender() {
        val (_, win) = islandWinner()
        val anyGlow = synchronized(sessionLock) { sessions.values.any { it.glow } }
        val step = win.step; val status = win.status
        if (step != islandStepSent || status != islandStatusSent || anyGlow != islandGlowSent) {
            islandStepSent = step; islandStatusSent = status; islandGlowSent = anyGlow
            islandShow(step = step, status = status, glow = anyGlow)
        }
    }

    @Volatile private var islandGlowSent: Boolean = false

    private fun islandSetStepFor(session: String, step: String) {
        val st = sessionState(session)
        synchronized(sessionLock) { st.step = step; st.lastActiveMs = System.currentTimeMillis() }
        islandRender()
    }

    private fun islandSetGlowFor(session: String, on: Boolean) {
        val st = sessionState(session)
        synchronized(sessionLock) { st.glow = on; st.lastActiveMs = System.currentTimeMillis() }
        islandRender()
    }

    /** 刷新动作状态行;不带 text extra,不会冲掉语义标题;与上次相同则不重复发。 */
    private fun islandSetStatus(status: String) {
        val st = sessionState(currentSession.get())
        synchronized(sessionLock) { st.status = status; st.lastActiveMs = System.currentTimeMillis() }
        islandRender()
    }

    /**
     * 小岛短标顶替脉冲(2026-12-10 小柠檬定版「动作顶替语义」分时复用):
     * 动作开始发一次(final=false,岛侧点亮短标、执行期靠 30 秒安全窗常驻),
     * 动作结束再发一次(final=true,岛侧自此进入约 2.5 秒安静期后切回语义,
     * 且短标总可见时长不短于约 1.2 秒——时长参数集中在 IslandService 的
     * SHORT_* 常量)。
     * 不做去重:同一动作连续发生也要逐次脉冲,岛侧窗口以最后一个为准顺延。
     */
    private fun islandPulseShort(short: String, final: Boolean) {
        // 短标只发仲裁胜者会话的:多会话并行时非胜者的动作不抢小岛文字位,
        // 否则两个任务的短标会互相顶替、用户看不出谁在干活(2026-12-16)。
        if (islandWinner().first != currentSession.get()) return
        islandShow(step = null, status = null, glow = null, short = short, shortFinal = final)
    }

    /** 短标基础名全集(shortLabelFor 的值域);pulse 命令按中文短标触发时校验用。 */
    private val SHORT_LABELS = listOf(
        "识屏中", "取证中", "滑动", "点击", "输入", "按键",
        "打开", "开屏", "关屏", "读树中", "压图",
    )

    /** 小岛孔右文字位宽度上限(2026-12-10 量尺寸实测:8 个汉字完整显示、
     * 字号不变;≥9 字渲染器尾部渐隐截断,不缩字号、无省略号)。带内容的
     * 短标(打开X/点击X)一律先自截到这个总长,超长取前 MAX-1 字 + "…",
     * 不让渲染器切出半个字。按字符数计,英文数字更窄只会更宽松。 */
    private val SHORT_MAX_CHARS = 8

    /** tap 带目标查树的耗时上限:树桥往返超过这个数就放弃带目标、退回
     * 纯「点击」,不许明显拖慢点按。 */
    private val TAP_TARGET_WAIT_MS = 800L

    /** tap 查目标可复用的树缓存新鲜期:刚读过树的那一下点击直接命中缓存,
     * 零额外等待(正常工作流正是 tree→tap)。 */
    private val TAP_TREE_CACHE_MS = 5_000L

    /** 短标自截:总长 ≤ [SHORT_MAX_CHARS] 原样,超长取前 MAX-1 字 + "…"。 */
    private fun fitShort(text: String): String =
        if (text.length <= SHORT_MAX_CHARS) text
        else text.take(SHORT_MAX_CHARS - 1) + "…"

    /**
     * 外部脉冲口(主屏操作专用):主屏(display 0)注入走 adbd input、不经
     * 守护进程,守护进程感知不到动作,主聊天在主屏动作前后手动调本命令
     * 补顶替——`pulse <动作> [目标] [end]`,无 end=开始脉冲、带 end=结束
     * 脉冲。<动作>可传命令名(tap/swipe/shot/shotjpg/shotfull/tree/type/
     * key/launch/open/close/closeall/shrink)或中文短标本身。
     * <目标>只对「点击」「打开」生效,与守护进程自动短标同规则拼装并自截
     * (如 `pulse tap 签到`→「点击签到」、`pulse launch 小米社区`→
     * 「打开小米社区」);其余动作带了目标也忽略,回执 pulse 字段是最终
     * 短标,可核对。只动小岛短标,不写大岛动作状态行。
     */
    private fun pulseCommand(tokens: List<String>): String {
        val name = tokens.getOrNull(1)
            ?: throw IllegalArgumentException("missing arg 1 for pulse")
        val base = shortLabelFor(name) ?: name.takeIf { it in SHORT_LABELS }
            ?: throw IllegalArgumentException("unknown pulse action: $name")
        var rest = tokens.drop(2)
        var fin = false
        if (rest.lastOrNull() == "end") { fin = true; rest = rest.dropLast(1) }
        val target = rest.joinToString("")
        val label = if (target.isNotEmpty() && (base == "点击" || base == "打开"))
            fitShort(base + target) else base
        islandPulseShort(label, final = fin)
        return okJson("pulse" to label, "final" to fin)
    }

    /** 动作命令 → 小岛孔右短标基础名;非动作命令返回 null。与大岛长文案
     * actionStatusFor 同一命令集,短标只服务小岛那一个文字位的分时复用。 */
    private fun shortLabelFor(cmd: String): String? = when (cmd) {
        "shot", "shotjpg" -> "识屏中"
        "shotfull" -> "取证中"
        "swipe" -> "滑动"
        "tap" -> "点击"
        "type" -> "输入"
        "key" -> "按键"
        "launch" -> "打开"
        "open" -> "开屏"
        "close", "closeall" -> "关屏"
        "tree" -> "读树中"
        "shrink" -> "压图"
        else -> null
    }

    /**
     * 本次动作的最终短标:在基础名上按命令拼内容——
     * launch 拼应用名(「打开小米社区」),tap 拼所点控件的文字
     * (「点击签到」,查法见 tapTargetText);拼不出内容退回基础名。
     * 成品一律过 fitShort 自截。非动作命令返回 null。
     */
    private fun shortLabelWithTarget(cmd: String, t: List<String>): String? {
        val base = shortLabelFor(cmd) ?: return null
        return when (cmd) {
            "launch" -> appLabel(t.getOrNull(2))
                ?.let { fitShort(base + it) } ?: base
            "tap" -> {
                val id = t.getOrNull(1)?.toIntOrNull()
                val x = t.getOrNull(2)?.toIntOrNull()
                val y = t.getOrNull(3)?.toIntOrNull()
                val target = if (id != null && x != null && y != null)
                    runCatching { tapTargetText(id, x, y) }.getOrNull() else null
                if (target != null) fitShort(base + target) else base
            }
            else -> base
        }
    }

    /** 最近一次成功读到的树(按 display 缓存,tree 桥成功时在 fetchTreeJson 里更新)。 */
    private val treeCache = HashMap<Int, Pair<Long, JSONObject>>()

    /**
     * tap 带目标:查 (x,y) 命中的控件文字。先用新鲜缓存(零等待),没有再走
     * 树桥现取一份(上限 [TAP_TARGET_WAIT_MS],超时放弃);查不到/失败/无
     * 文字一律返回 null,调用方退回纯「点击」。命中取法:包含该点的最深
     * 节点起,沿祖先链找最近的非空文字(text 优先,其次 description)——
     * 按钮里嵌无文字图标时,文字在父容器上。
     */
    private fun tapTargetText(displayId: Int, x: Int, y: Int): String? {
        val cached = synchronized(treeCache) { treeCache[displayId] }
        val json = if (cached != null &&
            System.currentTimeMillis() - cached.first <= TAP_TREE_CACHE_MS) cached.second
            else runCatching { fetchTreeJson(displayId, TAP_TARGET_WAIT_MS).first }
                .getOrNull() ?: return null
        return findNodeText(json, x, y)
    }

    /** 取节点字符串字段:树 JSON 里缺文字的节点写的是显式 null,而 org.json 的
     * optString 遇到 JSONObject.NULL 会返回字符串 "null"(既知坑)——曾拼出
     * 「点击null」。这里只认真正的 String,其余一律空串。 */
    private fun nodeStr(node: JSONObject, key: String): String =
        (node.opt(key) as? String) ?: ""

    /** 在树 JSON 里找 (x,y) 命中节点的文字(见 tapTargetText 的取法)。 */
    private fun findNodeText(root: JSONObject, x: Int, y: Int): String? {
        val wins = root.optJSONArray("windows") ?: return null
        var best: String? = null
        for (i in 0 until wins.length()) {
            val r = wins.optJSONObject(i)?.optJSONObject("root") ?: continue
            // 后出现的窗口更靠上层,命中以后者为准
            hitText(r, x, y, null)?.let { best = it }
        }
        return best
    }

    /** DFS:返回命中路径上离命中点最近的非空文字;未命中返回 null。
     * inherited 是祖先链上最近的非空文字,供深层无文字节点回退。 */
    private fun hitText(node: JSONObject, x: Int, y: Int, inherited: String?): String? {
        val b = node.optJSONArray("bounds") ?: return null
        if (b.length() != 4) return null
        val l = b.optInt(0); val t = b.optInt(1); val r = b.optInt(2); val bot = b.optInt(3)
        if (x < l || x >= r || y < t || y >= bot) return null
        if (!node.optBoolean("visible", true)) return null
        val own = nodeStr(node, "text").ifBlank { nodeStr(node, "description") }
            .replace('\n', ' ').trim().ifEmpty { null }
        val near = own ?: inherited
        val kids = node.optJSONArray("children")
        if (kids != null) {
            for (i in 0 until kids.length()) {
                val child = kids.optJSONObject(i) ?: continue
                hitText(child, x, y, near)?.let { return it }
            }
        }
        return near
    }

    private fun islandHide() {
        val comp = islandComponent() ?: return
        val pkg = appPackage ?: return
        islandStepSent = null
        islandStatusSent = null
        islandGlowSent = false
        synchronized(sessionLock) { sessions.values.forEach { it.glow = false } }
        val intent = Intent().setComponent(
            ComponentName(pkg, "com.wangzan101.mika.ui.IslandService"))
        islandSend(intent, foreground = false,
            amArgs = listOf("am", "stopservice", "-n", comp))
    }

    /** 包名 → 应用名(岛动作状态拼文案用,如 抖音);取不到返回 null。带缓存,best effort。 */
    private fun appLabel(pkg: String?): String? {
        if (pkg.isNullOrEmpty()) return null
        synchronized(appLabelCache) { appLabelCache[pkg]?.let { return it } }
        val label = runCatching {
            val pm = ShellContext.create().packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString().takeIf { it.isNotEmpty() && it != pkg }
        }.getOrNull()
        if (label != null) synchronized(appLabelCache) { appLabelCache[pkg] = label }
        return label
    }

    /** 某块屏当前最上方应用的名号后缀(" · 抖音");拿不到就空串。 */
    private fun appSuffix(displayId: Int): String {
        val pkg = runCatching {
            val taskId = service.topTaskId(displayId)
            if (taskId >= 0) service.packageOfTask(taskId) else null
        }.getOrNull()
        return appLabel(pkg)?.let { " · $it" } ?: ""
    }

    /** 动作命令 → 岛上的动作状态文案;非动作命令返回 null(不刷新)。 */
    private fun actionStatusFor(cmd: String, t: List<String>): String? {
        fun idAt(i: Int) = t.getOrNull(i)?.toIntOrNull()
        return when (cmd) {
            "tap" -> idAt(1)?.let { "正在点击" + appSuffix(it) }
            "swipe" -> idAt(1)?.let { "正在滑动" + appSuffix(it) }
            "type" -> idAt(1)?.let { "正在输入" + appSuffix(it) }
            "key" -> idAt(1)?.let { "正在按键" + appSuffix(it) }
            "launch" -> {
                val label = appLabel(t.getOrNull(2))
                if (label != null) "正在打开$label" else "正在打开应用"
            }
            "open" -> "正在开启虚拟屏"
            "close", "closeall" -> "正在关闭虚拟屏"
            "shot", "shotjpg", "shotfull" -> idAt(1)?.let { "正在截图" + appSuffix(it) }
            "tree" -> idAt(1)?.let { "正在读取界面" + appSuffix(it) }
            "shrink" -> "正在处理图片"
            else -> null
        }
    }

    /** island 子命令:step <b64> [glow on|off] / status <b64> / glow on|off / show / hide / mode <virtual|real>。 */
    private fun islandCommand(tokens: List<String>): String {
        fun decode(b64: String?): String? =
            b64?.let { runCatching { String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull() }
        return when (tokens.getOrNull(1)) {
            "step" -> {
                val step = decode(tokens.getOrNull(2)) ?: return errorJson("missing/bad step base64")
                // step 后可跟 glow on|off:一次调用把步骤与光圈一起定下来(phone.sh up 用)
                var glow: Boolean? = null
                val gi = tokens.indexOf("glow")
                if (gi >= 0) glow = tokens.getOrNull(gi + 1) == "on"
                islandSetStepFor(currentSession.get(), step)
                if (glow != null) islandSetGlowFor(currentSession.get(), glow)
                okJson("step" to step)
            }
            "status" -> {
                val status = decode(tokens.getOrNull(2)) ?: return errorJson("missing/bad status base64")
                islandSetStatus(status)
                okJson("status" to status)
            }
            "glow" -> {
                val on = tokens.getOrNull(2) == "on"
                islandSetGlowFor(currentSession.get(), on)
                okJson("glow" to on)
            }
            "mode" -> {
                // 会话级模式:只影响本会话的岛文案口径,不再有全局 mode.txt 竞争;
                // mode.txt 仍作新会话缺省种子(电脑侧兼容)。
                val m = tokens.getOrNull(2)
                if (m != "virtual" && m != "real") return errorJson("mode must be virtual|real")
                val st = sessionState(currentSession.get())
                synchronized(sessionLock) { st.mode = m; st.lastActiveMs = System.currentTimeMillis() }
                okJson("mode" to m, "session" to currentSession.get())
            }
            "show" -> {
                islandRender()
                okJson("shown" to true)
            }
            "hide" -> {
                islandHide()
                okJson("hidden" to true)
            }
            else -> errorJson("unknown island subcommand: ${tokens.getOrNull(1)}")
        }
    }

    // ---------- 命令执行(守护进程侧) ----------

    private fun okJson(vararg pairs: Pair<String, Any?>): String {
        val o = JSONObject().put("ok", true)
        for ((k, v) in pairs) o.put(k, v ?: JSONObject.NULL)
        return o.toString()
    }

    private fun errorJson(msg: String): String =
        JSONObject().put("ok", false).put("error", msg).toString()

    /** 文件指纹(mtime+长度):等桥结果时先比指纹、变了才整串读。旧写法
     *  每 15ms 把上一份几百 KB 的旧结果整串重读一遍等新结果落盘,
     *  纯浪费 IO 与 CPU;指纹没变就只 sleep。mtime 分辨率兜底:调用方
     *  每 500ms 强制读一次,同毫秒同长度的新结果也不会被漏掉。 */
    private fun fileStamp(f: File): Pair<Long, Long> = f.lastModified() to f.length()

    // ---------- 静音引用计数(守护进程侧,2026-12-16 并行化) ----------
    // 虚拟屏启动应用前按包 AppOps PLAY_AUDIO=ignore;计数按包维护、按屏释放:
    // 两个会话同包各开一块屏时,先关的一方不许把另一方的静音恢复掉。
    private fun setAppOpsPlayAudio(pkg: String, mode: String) {
        runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("cmd", "appops", "set", pkg, "PLAY_AUDIO", mode))
            if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly()
        }.onFailure { log("appops set $pkg $mode failed: ${it.message}") }
    }

    private fun muteForDisplay(displayId: Int, pkg: String) {
        var muteNow = false
        synchronized(sessionLock) {
            val set = displayMutedPkgs.getOrPut(displayId) { mutableSetOf() }
            if (set.add(pkg)) {
                val n = (muteRefCount[pkg] ?: 0) + 1
                muteRefCount[pkg] = n
                muteNow = n == 1
            }
        }
        // appops exec 移出 sessionLock:只在计数 0→1 时触发,不在锁内等子进程
        if (muteNow) setAppOpsPlayAudio(pkg, "ignore")
    }

    private fun unmuteDisplay(displayId: Int) {
        val restore = mutableListOf<String>()
        synchronized(sessionLock) {
            val set = displayMutedPkgs.remove(displayId) ?: return
            for (pkg in set) {
                val n = (muteRefCount[pkg] ?: 1) - 1
                if (n <= 0) { muteRefCount.remove(pkg); restore.add(pkg) }
                else muteRefCount[pkg] = n
            }
        }
        for (pkg in restore) setAppOpsPlayAudio(pkg, "allow")
    }

    private fun unmuteAll() {
        val restore: List<String>
        synchronized(sessionLock) {
            restore = muteRefCount.keys.toList()
            muteRefCount.clear(); displayMutedPkgs.clear()
        }
        for (pkg in restore) setAppOpsPlayAudio(pkg, "allow")
    }

    /** 关一块屏的统一收尾:释放静音计数、摘归属、释放虚拟屏。 */
    private fun closeDisplayLocked(id: Int): AgentDisplay? {
        val ad = synchronized(displays) { displays.remove(id) } ?: return null
        unmuteDisplay(id)
        synchronized(sessionLock) { displayOwner.remove(id); displayPriority.remove(id) }
        ad.release()
        return ad
    }

    private fun execute(line: String, requestId: String = ""): String {
        val channel = requestId.startsWith("http-")
        var tokens = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return errorJson("empty command")
        // --session <名> / --priority <n>:多会话并行上下文(2026-12-16)。
        // 与 --step 同样先摘出来,位置参数不受影响;会话名只许安全字符,
        // 优先级决定岛仲裁与 closeall 作用域,缺省 0。
        var sessionName = ""
        var sessionPriority: Int? = null
        run {
            val out = ArrayList<String>()
            var i = 0
            while (i < tokens.size) {
                when (tokens[i]) {
                    "--session" -> { sessionName = tokens.getOrNull(i + 1)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) } ?: ""; i += 2 }
                    "--priority" -> { sessionPriority = tokens.getOrNull(i + 1)?.toIntOrNull()?.coerceIn(-100, 100); i += 2 }
                    else -> { out += tokens[i]; i += 1 }
                }
            }
            tokens = out
        }
        if (tokens.isEmpty()) return errorJson("empty command")
        currentSession.set(sessionName)
        run {
            val st = sessionState(sessionName)
            synchronized(sessionLock) {
                st.lastActiveMs = System.currentTimeMillis()
                if (sessionPriority != null) st.priority = sessionPriority
            }
        }
        // --step <base64>:任意命令可顺带语义步骤;先摘出来设定岛标题(粘性),
        // 余下 token 保持原相对位置再分发,各命令的位置参数不受影响。
        val stepIdx = tokens.indexOf("--step")
        if (stepIdx >= 0) {
            val b64 = tokens.getOrNull(stepIdx + 1)
            if (b64 != null) {
                runCatching {
                    islandSetStep(String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8))
                }.onFailure { log("bad --step base64: ${it.message}") }
            }
            tokens = tokens.filterIndexed { i, _ -> i != stepIdx && i != stepIdx + 1 }
            if (tokens.isEmpty()) return okJson("step" to islandStepSent)
        }
        val cmd = tokens[0]
        // 通道敏感自查（TOCTOU 第二道闸）：Go 侧执行前检查与真正注入之间有竞态，
        // 守护进程对通道请求在注入前再查一次前台包名；清单由 Go 侧写 sensitive-guard.txt。
        if (channel) {
            sensitiveGuardHit(cmd, tokens)?.let { pkg ->
                log("sensitive guard blocked $cmd on $pkg")
                return errorJson("sensitive_app: $pkg")
            }
        }
        // 录制:tap 的目标文字要在点之前取(点完界面就变了)。shortLabelWithTarget
        // 刚为短标算过同一份、树缓存还新鲜,这里再取命中缓存,零额外等待。
        val recTapTarget = if (recording && cmd == "tap") {
            val rid = tokens.getOrNull(1)?.toIntOrNull()
            val rx = tokens.getOrNull(2)?.toIntOrNull()
            val ry = tokens.getOrNull(3)?.toIntOrNull()
            if (rid != null && rx != null && ry != null)
                runCatching { tapTargetText(rid, rx, ry) }.getOrNull() else null
        } else null
        fun arg(i: Int) = tokens.getOrNull(i) ?: throw IllegalArgumentException("missing arg $i for $cmd")
        fun display(id: Int) = requireDisplay(id)
        // 动作命令:先把动作状态报上岛再执行(长动作如 tree/shot 期间岛上就是进行时);
        // 只写状态行,不冲语义标题。island 命令自身不触发,避免递归刷新。
        // 小岛短标顶替:同一命令集另算短标(launch/tap 带内容,见
        // shortLabelWithTarget),开始先脉冲点亮、结束再脉冲收尾,小岛孔右
        // 文字位在语义与短标之间分时复用(回切计时在岛侧)。
        val shortLabel = if (cmd != "island") shortLabelWithTarget(cmd, tokens) else null
        if (cmd != "island") {
            runCatching { actionStatusFor(cmd, tokens)?.let { islandSetStatus(it) } }
                .onFailure { log("island status update failed: ${it.message}") }
            if (shortLabel != null) {
                runCatching { islandPulseShort(shortLabel, final = false) }
                    .onFailure { log("island short pulse failed: ${it.message}") }
            }
        }
        val result = when (cmd) {
            "island" -> islandCommand(tokens)
            "pulse" -> pulseCommand(tokens)
            "waitfor" -> waitFor(tokens)
            "record" -> recordCommand(tokens)
            "recipe" -> recipeCommand(tokens)
            "ping" -> okJson(
                "pid" to Process.myPid(),
                "displays" to JSONArray(synchronized(displays) { displays.keys.toList() }),
                // 多会话并行能力位:电脑侧据此决定静音记账归守护进程还是旧路。
                "sessions" to JSONObject(synchronized(sessionLock) {
                    displayOwner.mapKeys { it.key.toString() }
                }),
                "mute_refcount" to true,
                "parallel" to true,
                // 守护进程自升级判据：报自己加载的 APK 修改时间，App 更新后
                // BootstrapService 发现不一致就重启守护进程换新代码（看门狗等）。
                "apk_mtime" to apkMtime(),
            )
            "watchdog-off" -> {
                watchdogArmed = false
                log("watchdog disarmed by app")
                okJson("watchdog" to false)
            }
            "watchdog-on" -> {
                watchdogArmed = true
                lastBridgeActivityMs = System.currentTimeMillis()
                okJson("watchdog" to true)
            }
            "open" -> {
                val (w, h, dpi) = defaultSize()
                val width = tokens.getOrNull(1)?.toIntOrNull() ?: w
                val height = tokens.getOrNull(2)?.toIntOrNull() ?: h
                val density = tokens.getOrNull(3)?.toIntOrNull() ?: dpi
                displaySizeError(width, height, density)?.let { return errorJson(it) }
                val ad = AgentDisplay(service, width, height, density, service.displayManager)
                synchronized(displays) { displays[ad.displayId] = ad }
                synchronized(sessionLock) {
                    displayOwner[ad.displayId] = sessionName
                    displayPriority[ad.displayId] = sessionState(sessionName).priority
                }
                writeStatus()
                log("opened display ${ad.displayId} ${width}x$height@$density session=$sessionName")
                okJson("displayId" to ad.displayId, "width" to width, "height" to height, "dpi" to density,
                    "session" to sessionName)
            }
            "close" -> {
                val id = arg(1).toInt()
                closeDisplayLocked(id) ?: throw IllegalArgumentException("no such display: $id")
                writeStatus()
                okJson("displayId" to id)
            }
            "closeall" -> {
                // 带 --session 只关本会话的屏(并行下不许误关别人的屏);
                // 无会话上下文保持旧口径全关(单任务旧客户端兼容)。
                val ids = synchronized(displays) { displays.keys.toList() }
                    .filter { sessionName.isEmpty() || synchronized(sessionLock) { displayOwner[it] } == sessionName }
                ids.forEach { closeDisplayLocked(it) }
                writeStatus()
                okJson("closed" to JSONArray(ids), "session" to sessionName)
            }
            "launch" -> {
                val id = arg(1).toInt(); display(id)
                val pkg = arg(2)
                // 虚拟屏静音启动(守护进程侧引用计数,见 muteForDisplay):
                // 先静音再启动,启动失败也保留计数到关屏时释放,不漏恢复。
                muteForDisplay(id, pkg)
                val code = service.startApp(id, pkg)
                okJson("displayId" to id, "package" to pkg, "code" to code, "meaning" to startMeaning(code))
            }
            "shot" -> shotJpeg(tokens)
            "shotfull" -> shotFull(tokens)
            "shotjpg" -> shotJpeg(tokens)
            "shrink" -> shrinkImage(tokens)
            "tree" -> tree(arg(1).toInt())
            "tap" -> {
                val id = arg(1).toInt(); display(id)
                val done = service.injectTap(id, arg(2).toInt(), arg(3).toInt())
                okJson("displayId" to id, "injected" to done)
            }
            "swipe" -> {
                val id = arg(1).toInt(); display(id)
                val x1 = arg(2).toInt(); val y1 = arg(3).toInt()
                val x2 = arg(4).toInt(); val y2 = arg(5).toInt()
                val dur = tokens.getOrNull(6)?.toLongOrNull() ?: 300L
                val (xs, ys, ts) = strokeArrays(x1, y1, x2, y2, dur)
                val done = service.injectStroke(id, xs, ys, ts)
                okJson("displayId" to id, "injected" to done)
            }
            "type" -> typeText(arg(1).toInt(), typeArgB64(tokens))
            "key" -> {
                val id = arg(1).toInt(); display(id)
                val code = keyCodeOf(arg(2)) ?: throw IllegalArgumentException("unknown key: ${arg(2)}")
                val done = service.injectKey(id, code)
                okJson("displayId" to id, "keyCode" to code, "injected" to done)
            }
            "top" -> {
                val id = arg(1).toInt(); display(id)
                okJson(
                    "displayId" to id,
                    "topActivity" to service.topActivity(id),
                    "topTaskId" to service.topTaskId(id),
                )
            }
            "stop" -> {
                val ids = synchronized(displays) { displays.keys.toList() }
                ids.forEach { closeDisplayLocked(it) }
                unmuteAll()
                // 延后还原可能还没到期就停机:同步补一次,不把用户剪贴板留成粘贴文本
                runCatching { service.restoreClip() }
                runCatching { service.releaseAll() }
                writeStatus()
                // pid 文件随停机删掉,免残留 pid 被复用后挡住下次启动(启动侧另有 cmdline 校验兜底)
                runCatching { pidFile.delete() }
                // 预览状态落「未开启」并上锁,预览线程此后不再写 open 状态
                previewRunning = false
                liveActive = false
                synchronized(previewLock) {
                    previewFinalClosed = true
                    writePreviewStatusLocked(open = false, displayId = -1, frameAtMs = 0L)
                }
                log("daemon stopping on request session=${sessionName.ifEmpty { "(shared)" }} displays=$ids")
                // 岛自动收:守护进程停,岛跟着收(phone.sh down 的 island.sh hide 仍作兜底)
                runCatching { islandHide() }
                Thread { Thread.sleep(300); exitProcess(0) }.start()
                okJson("stopped" to true, "closed" to JSONArray(ids))
            }
            else -> errorJson("unknown command: $cmd")
        }
        // 动作结束脉冲:小岛短标自此进入约 2.5 秒安静期(岛侧计时,含约
        // 1.2 秒最低可读下限)后切回语义。异常路径
        // 在此之前已抛给 pollLoop(它兜底 errorJson),走不到这里;岛侧另有
        // 30 秒安全回切兜底,短标不会赖着不走。
        if (shortLabel != null) {
            runCatching { islandPulseShort(shortLabel, final = true) }
                .onFailure { log("island short final pulse failed: ${it.message}") }
        }
        if (recording) {
            runCatching { recordEvent(cmd, tokens, result, recTapTarget) }
                .onFailure { log("record event failed: ${it.message}") }
        }
        return result
    }

    private fun requireDisplay(id: Int): AgentDisplay =
        synchronized(displays) { displays[id] } ?: throw IllegalArgumentException("no such display: $id")

    private fun startMeaning(code: Int): String = when (code) {
        0 -> "started"
        1 -> "in_use_on_main_screen"
        2 -> "no_launcher_entry"
        4 -> "started_cold_ignored"
        else -> "error"
    }

    /**
     * swipe 的点列:时长先钳到注入层上限再算点数。旧实现按未钳制的 dur 直接
     * 分配 IntArray(dur/16),dur 写大即巨额分配 OOM 崩守护进程;钳制后点数
     * 至多 STROKE_MAX_POINTS,注入层(sendStroke)的上限校验也不会再拒。
     */
    private fun strokeArrays(x1: Int, y1: Int, x2: Int, y2: Int, durMs: Long): Triple<IntArray, IntArray, LongArray> {
        val dur = durMs.coerceIn(0L, ShellService.STROKE_MAX_MS)
        val steps = (dur / 16).toInt().coerceIn(2, ShellService.STROKE_MAX_POINTS - 1)
        val xs = IntArray(steps + 1) { x1 + (x2 - x1) * it / steps }
        val ys = IntArray(steps + 1) { y1 + (y2 - y1) * it / steps }
        val ts = LongArray(steps + 1) { dur * it / steps }
        return Triple(xs, ys, ts)
    }

    /**
     * 虚拟屏尺寸校验:宽高须为正、单边不超过主屏长边的两倍(至少 4096)、
     * 总像素不超过 16MP、密度在 72..960。超限直接报错,不把巨额尺寸递给
     * ImageReader/建屏去分配缓冲。不合规返回错误文案,合规为 null。
     */
    private fun displaySizeError(width: Int, height: Int, density: Int): String? {
        val (mw, mh, _) = defaultSize()
        val sideCap = maxOf(maxOf(mw, mh) * 2, 4096)
        if (width !in 1..sideCap || height !in 1..sideCap) {
            return "display size out of range: ${width}x$height (max side $sideCap)"
        }
        if (width.toLong() * height.toLong() > 16_777_216L) {
            return "display size out of range: ${width}x$height (max 16MP)"
        }
        if (density !in 72..960) return "display density out of range: $density"
        return null
    }

    /** 主屏真实尺寸与密度作默认虚拟屏参数;读不到退回 1080x2400@420。 */
    private fun defaultSize(): Triple<Int, Int, Int> {
        val main = runCatching { service.displayManager.getDisplay(0) }.getOrNull()
        if (main != null) {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") main.getRealMetrics(m)
            if (m.widthPixels > 0 && m.heightPixels > 0) return Triple(m.widthPixels, m.heightPixels, m.densityDpi)
        }
        return Triple(1080, 2400, 420)
    }

    /** paste 后剪贴板还原的延后量:与原命令内死等 350ms 同级,目标 App 读完
     * 粘贴内容的余量不变,只是等待不再占着命令(核心打磨第 7 项)。 */
    private val CLIP_RESTORE_DELAY_MS = 300L
    @Volatile private var clipRestoreDueAt = 0L
    @Volatile private var clipRestorerRunning = false
    private val clipRestoreLock = Object()

    /**
     * 延后还原用户剪贴板:还原时刻 = 最后一次粘贴 + [CLIP_RESTORE_DELAY_MS],
     * 连续粘贴只顺延不叠加(还原线程每轮重读到期时刻)。还原本体仍走
     * ShellService.restoreClip 的既有语义(此刻是用户新复制的内容则不动)。
     * 线程退出前发现又有新到期时刻会自续,缝隙里漏掉的还原还有下一次
     * setClipText 的「先还原再覆盖」与 stop 时的同步还原两道兜底。
     */
    private fun scheduleClipRestore() {
        clipRestoreDueAt = System.currentTimeMillis() + CLIP_RESTORE_DELAY_MS
        synchronized(clipRestoreLock) {
            if (clipRestorerRunning) return
            clipRestorerRunning = true
        }
        Thread({
            try {
                while (true) {
                    val wait = clipRestoreDueAt - System.currentTimeMillis()
                    if (wait > 0) {
                        Thread.sleep(wait)
                        continue
                    }
                    runCatching { service.restoreClip() }
                        .onFailure { log("delayed clip restore failed: ${it.message}") }
                    if (clipRestoreDueAt <= System.currentTimeMillis()) break
                }
            } finally {
                synchronized(clipRestoreLock) {
                    clipRestorerRunning = false
                    if (clipRestoreDueAt > System.currentTimeMillis()) scheduleClipRestore()
                }
            }
        }, "mikaop-clip-restore").apply { isDaemon = true }.start()
    }

    /**
     * 输入文字:纯可打印 ASCII 走按键事件逐字直输(sendAsciiTextCounted,只认本屏
     * 最前面的任务);其余(中文等)走剪贴板 + Ctrl+V,直输中途失败时只补粘
     * 未输入的后半段,不整段重粘。粘完延后还原用户剪贴板(见 scheduleClipRestore)。
     */
    /**
     * 经无障碍桥对焦点输入节点做动作(pasteFocused/setTextFocused/focusedText),
     * 返回桥结果 JSON;桥不可用/超时返回 null。结果含 text_after 落地证据。
     */
    private fun bridgeInputAction(displayId: Int, action: String, text: String? = null, replace: Boolean = false): JSONObject? =
        synchronized(bridgeMutex) { bridgeInputActionLocked(displayId, action, text, replace) }

    private fun bridgeInputActionLocked(displayId: Int, action: String, text: String? = null, replace: Boolean = false): JSONObject? {
        val pkg = appPackage ?: return null
        val bridge = File("/sdcard/Android/data/$pkg/files/bridge")
        val status = runCatching { JSONObject(File(bridge, "a11y-status.json").readText()) }.getOrNull()
        if (status == null || !status.optBoolean("enabled")) return null
        val requestId = "${System.currentTimeMillis()}-${Process.myPid()}-${++treeSeq}"
        val req = JSONObject()
            .put("requestId", requestId)
            .put("displayId", displayId)
            .put("requestedAtMs", System.currentTimeMillis())
            .put("action", action)
        if (text != null) req.put("text", text)
        if (replace) req.put("replace", true)
        val reqFile = File(bridge, "tree-request.json")
        // 指纹须在写请求前捕获:桥若在捕获前就回了结果,新结果指纹会被
        // 当成旧的跳过,白等到 500ms 强制读。
        val resultFile = File(bridge, "tree-$displayId.json")
        var seenStamp = fileStamp(resultFile)
        var lastForcedReadMs = System.currentTimeMillis()
        runCatching {
            bridge.mkdirs()
            // 复审修复：请求含输入文本明文，写入即桥权限（0660，清 other
            // 位），不再只 setReadable(true,true) 补 owner 位。
            writeTextAtomicBridgePair(reqFile, req.toString(), "tree")
        }.onFailure { return null }
        // 输入动作等待上限 10s:桥线程串行走查,重应用(Douyin 等)单次走查
        // 实测可达 15s 级排队;旧 4s 在并行争用下必超时并触发 type 回退
        // 放大(2026-12-16 早卡)。截图已走快速通道,不再被桥等待堵住。
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val stamp = fileStamp(resultFile)
            val nowMs = System.currentTimeMillis()
            if (stamp == seenStamp && nowMs - lastForcedReadMs < 500) {
                Thread.sleep(15)
                continue
            }
            seenStamp = stamp
            lastForcedReadMs = nowMs
            val raw = runCatching { resultFile.readText() }.getOrNull()
            if (raw != null && raw.contains(requestId)) {
                val json = runCatching { JSONObject(raw) }.getOrNull()
                if (json != null && json.optString("request_id") == requestId) {
                    // 复审修复：结果文件含 text_after 落地证据，读完即擦除明文，
                    // 不让输入文本在桥文件里持久留存。擦除失败不影响本次结果。
                    runCatching {
                        val redacted = JSONObject(raw)
                        redacted.remove("text_after")
                        resultFile.writeText(redacted.toString())
                    }
                    return json
                }
            }
            Thread.sleep(15)
        }
        log("bridge input action timeout: action=$action displayId=$displayId")
        // 超时残留清理：撤掉未被消费的请求；结果若已迟到落盘，擦除其中
        // text_after 明文，不让输入文本在桥文件里持久留存（pollLoop 另有
        // 周期清扫兜底迟到更久的结果）。
        runCatching { if (reqFile.exists()) reqFile.delete() }
        runCatching {
            val raw = resultFile.readText()
            if (raw.contains(requestId)) {
                val redacted = JSONObject(raw)
                redacted.remove("text_after")
                resultFile.writeText(redacted.toString())
                restrictBridgePair(resultFile)
            }
        }
        return null
    }

    /** 落地判定:焦点框文本包含期望文本;密码框文本不可读,以动作 ok 且
     *  code=ok 且回读长度扣基线后≥期望长度为准(setText 对密码框已跳过并回
     *  password_skip_settext;只看 ok 会把「按键前缀没落地、只粘了后半段」
     *  误判成功——2026-12-15 真机 Wi-Fi 密码框实证 11 字只落 8 字)。
     *  [pwBaseline] 为输入前框内长度:-1=未知。基线已知时判
     *  len>=pwBaseline+expected(不扣基线会让「基线 5 字+落 8/11 字」
     *  的误判复活);基线未知时退回 len>=expected 的弱判定并记日志;
     *  len<0(读不到长度)不可判定,一律判未落地,不直接放行。 */
    private fun inputLanded(result: JSONObject?, expected: String, pwBaseline: Int = -1): Boolean {
        if (result == null) return false
        if (result.optBoolean("is_password")) {
            if (!result.optBoolean("ok") || result.optString("code") != "ok") return false
            val len = result.optInt("text_after_len", -1)
            if (len < 0) {
                log("inputLanded: password length unreadable, treating as not landed")
                return false
            }
            return if (pwBaseline >= 0) {
                len >= pwBaseline + expected.length
            } else {
                log("inputLanded: password baseline unknown, weak check len=$len expected=${expected.length}")
                len >= expected.length
            }
        }
        val after = result.optString("text_after", "")
        return after.contains(expected)
    }

    private fun typeText(displayId: Int, base64: String): String {
        requireDisplay(displayId)
        val text = String(Base64.decode(base64, Base64.DEFAULT), Charsets.UTF_8)
        val taskId = service.topTaskId(displayId)
        // packageOfTask 跨屏枚举在个别版本查不到虚拟屏任务（模拟器实测
        // 回 null、ASCII 直输整段被跳过）：按屏直查顶部包名兜底。
        val pkg = if (taskId >= 0) service.packageOfTask(taskId) ?: service.topPackage(displayId) else null
        if (taskId < 0 || pkg == null) log("type: ascii keys skipped taskId=$taskId pkg=$pkg")
        // 焦点先行:没有焦点输入框时按键与粘贴全打空(2026-12-15 作用域
        // 搜索框实证:点按没拿到焦点,keys 报投递成功但文字没落地)。
        // 桥能确认无焦点时先经无障碍给可编辑节点上焦点再输入。
        var focusCheck = bridgeInputAction(displayId, "focusedText")
        // 点按后无障碍焦点注册有延迟：首查无焦点时先轮询等它落地，
        // 否则 focusEditable 会把焦点抢到第一个可编辑节点（如 Wi-Fi
        // 页的 SSID 框），基线也跟着抓错（模拟器 Wi-Fi 密码框实测）。
        if (focusCheck?.optString("code") == "no_focused_input") {
            for (i in 0 until 4) {
                Thread.sleep(300)
                val retry = bridgeInputAction(displayId, "focusedText")
                if (retry != null && retry.optString("code") != "no_focused_input") {
                    focusCheck = retry
                    break
                }
            }
        }
        // 密码框基线长度：输入前框内已有长度（-1=未知/非密码框）。
        // 部分落地恢复只在基线为 0 时做（清空重粘不会毁用户已有文本）。
        // 复审修复：基线只认 code=ok 的回读。no_focused_input 时
        // text_after 缺失，optString 兜底的 "" 不是已知空基线——误记
        // 空基线后 focusEditable 再失败走坐标真点，replaceAll 分流会
        // 把用户原有文本整段抹掉。
        var pwBaseline = if (focusCheck?.optString("code") == "ok" && focusCheck.optBoolean("is_password")) focusCheck.optInt("text_after_len", -1) else -1
        // 非密码框输入前文本基线：回退粘贴前用回读与基线比对实证零落地，
        // 不再靠「setText ok=false 推定没落地」。null=基线未知（桥不可用
        // 或无焦点回读），未知时不许按空基线处理。
        var baselineText: String? = if (focusCheck?.optString("code") == "ok" && !focusCheck.optBoolean("is_password") && focusCheck.has("text_after")) {
            focusCheck.optString("text_after", "")
        } else null
        if (focusCheck != null && focusCheck.optString("code") == "no_focused_input") {
            val focused = bridgeInputAction(displayId, "focusEditable")
            // 复审修复：只记 ok/code/文本长度，不记结果 JSON 原文（含 text_after 焦点框文本）
            log("type: focusEditable ok=${focused?.optBoolean("ok")} code=${focused?.optString("code")} textAfterLen=${focused?.optInt("text_after_len", -1)}")
            if (focused?.optString("code") == "ok" && focused.optBoolean("is_password")) pwBaseline = focused.optInt("text_after_len", -1)
            if (focused?.optString("code") == "ok" && !focused.optBoolean("is_password") && focused.has("text_after")) {
                baselineText = focused.optString("text_after", "")
            }
            if (focused != null && !focused.optBoolean("ok")) {
                // 无障碍 FOCUS/CLICK 没把焦点注册上时(SearchView 实测),
                // 按可编辑节点坐标真点一次,输入焦点走触摸路落地。
                // 落点取字段下半部（高度 3/4 处）：字段上半部常被动作栏/
                // 浮动工具条等覆盖层挡住（夹具实测中心点被覆盖层吃掉、
                // 焦点不上），下半部命中率更高；x 仍取中心。
                val b = focused.optJSONArray("bounds")
                if (b != null && b.length() == 4) {
                    val cx = (b.optInt(0) + b.optInt(2)) / 2
                    val cy = b.optInt(1) + (b.optInt(3) - b.optInt(1)) * 3 / 4
                    val tapped = service.injectTap(displayId, cx, cy)
                    log("type: focus tap fallback at $cx,$cy ok=$tapped")
                    Thread.sleep(450)
                    // 复审修复：真点后补抓基线。点前无焦点回读、focusEditable
                    // 又失败时基线为 null（未知），不补抓就只能在非空框上
                    // 拒绝输入；补抓只认 code=ok 的回读，抓不到仍为未知。
                    // 真点后焦点注册同样有延迟，轮询等它落地再抓（单发
                    // 450ms 实测不够：模拟器判别性验证中焦点晚于补抓注册，
                    // 基线仍为未知、部分落地只能报错拒绝）。
                    for (i in 0 until 4) {
                        val afterTap = bridgeInputAction(displayId, "focusedText")
                        if (afterTap?.optString("code") == "ok") {
                            if (afterTap.optBoolean("is_password")) {
                                pwBaseline = afterTap.optInt("text_after_len", -1)
                            } else if (afterTap.has("text_after")) {
                                baselineText = afterTap.optString("text_after", "")
                            }
                            break
                        }
                        Thread.sleep(300)
                    }
                }
            }
        }
        // ASCII 直输按已投递字数增量补粘:直输中途失败时前缀已经进框,
        // 整段重粘会把前缀打两遍;只粘未输入的后半段。typed=0 时粘整段。
        var pasteText = text
        var replaceAll = false
        var expectFull = text
        if (!text.all { it.code in 0x20..0x7E }) log("type: non-ascii text (${text.length} chars), using setText/paste path")
        if (text.all { it.code in 0x20..0x7E } && taskId >= 0 && pkg != null) {
            val typed = service.sendAsciiTextCounted(displayId, taskId, pkg, text)
            if (typed == 0) log("ascii keys dispatched 0/${text.length} (taskId=$taskId pkg=$pkg), falling back to paste/setText")
            if (typed == text.length) {
                // 投递≠落地:焦点丢了时按键全打空。回读焦点框确认,没落地
                // 就整段走下面的粘贴/设文本路(此时框里没有这段文本,不会重复)。
                val check = bridgeInputAction(displayId, "focusedText")
                if (check == null || inputLanded(check, text, pwBaseline)) {
                    return okJson("displayId" to displayId, "method" to "keys", "code" to AsciiTextKeys.DISPATCHED, "chars" to text.length)
                }
                log("ascii keys dispatched but not landed, falling back to paste/setText")
                if (check.optBoolean("is_password")) {
                    // 密码框:replaceAll 只影响粘贴路选择,部分/零落地由下方
                    // prePaste 按基线长度分流(基线>0 部分落地拒绝、基线0 清空恢复)
                    replaceAll = true
                    pasteText = text
                } else {
                    // 非密码框按回读与输入前基线分流:整段 replace 会把用户
                    // 原有文本抹掉(模拟器 plain 框实证:基线 12345678 被
                    // replace 成 abcdef 还报成功),只许修到「基线+全文」。
                    val cur = check.optString("text_after", "")
                    val base = baselineText
                    when {
                        base == null && cur.isEmpty() -> { replaceAll = true; pasteText = text }
                        base == null -> {
                            log("type aborted: keys dispatched, baseline unknown and field non-empty (curLen=${cur.length})")
                            return errorJson("type failed: cannot verify baseline after keys dispatch")
                        }
                        cur == base -> { replaceAll = false; pasteText = text } // 零落地实证:追加
                        cur.startsWith(base) -> { replaceAll = true; pasteText = base + text } // 部分落地:修到基线+全文
                        else -> {
                            // 复审修复：框内文本不以基线为前缀，说明内容已被
                            // 基线之外的因素改动（焦点串框/外部编辑），整段
                            // replace 修到「基线+全文」会抹掉未知内容，如实报错。
                            log("type aborted: field content diverged from baseline after keys dispatch (curLen=${cur.length} baseLen=${base.length})")
                            return errorJson("type failed: field content changed unexpectedly after keys dispatch")
                        }
                    }
                }
            }
            if (typed in 1 until text.length) pasteText = text.substring(typed)
            // 复审修复：部分投递（typed 在 1..len-1）落地判定验全文而非后半段，
            // 前缀吞字时 contains(后半段) 会误报成功。
            if (typed in 1 until text.length) expectFull = text
            log("ascii keys typed $typed/${text.length}, pasting remaining ${pasteText.length}")
        }
        // 非 ASCII(中文等)与 ASCII 补粘:剪贴板置好后依次试无障碍粘贴、
        // 无障碍设文本、Ctrl+V,每步回读焦点框文本确认落地才算成功。
        // 旧版只做 Ctrl+V 且不验落地:Compose 搜索框不吃 Ctrl+V 时静默
        // 失败,调用方还以为打进去了(2026-12-15 作用域搜索实证)。
        // setClipText 返回前已回读校验剪贴板确实换成待粘文本;
        // 还原到期时刻在 set 成功后先锚一次、落地后再锚一次:连续粘贴时
        // 上一笔的还原线程可能正卡在本次 set 与粘之间醒来,先锚住它才
        // 不会在目标 App 读剪贴板之前把内容换回原样(真机实测第二笔
        // 粘贴因此丢失)。无障碍粘贴在 performAction 内同步读剪贴板,
        // 落地确认后再还原是安全的。
        // 顺序:先无障碍设文本(不依赖剪贴板,模拟器剪贴板授权失败时
        // 旧顺序会在 setClipText 处硬失败,2026-12-15 模拟器实证),
        // 再剪贴板粘贴,最后 Ctrl+V。
        // ASCII 直输丢字时框里留残字:按基线修到「基线+全文」而非追加,
        // 免得叠成 rmetrimet,也不抹用户原有文本(见上方分流)
        val setText = bridgeInputAction(displayId, "setTextFocused", pasteText, replace = replaceAll)
        if (inputLanded(setText, expectFull, pwBaseline)) {
            return okJson("displayId" to displayId, "method" to "a11y_settext", "chars" to text.length)
        }
        // 复审修复：回退粘贴前以回读实证零落地。setText 部分落地（框里已有
        // 残字）时再整段粘贴会叠字且 contains 误报成功；回读框内文本与
        // 输入前基线比对：与基线一致=零落地实证，粘贴追加安全；与基线
        // 不一致且未整段落地=部分落地，不再回退，如实报错让调用方处理。
        // 基线未知（桥不可用）时退回旧启发式并在日志标注为推定。
        var prePaste = bridgeInputAction(displayId, "focusedText")
        // 复审修复：回读为 null（桥超时）时状态未知，setText 可能已部分
        // 落地、也可能被服务迟到执行，放行粘贴回退正是叠字面。重试一次，
        // 仍读不到就拒绝回退，不拿未知状态赌零落地。
        if (prePaste == null) {
            prePaste = bridgeInputAction(displayId, "focusedText")
        }
        if (prePaste == null) {
            log("type aborted: cannot read back field state before paste fallback (bridge timeout)")
            return errorJson("type failed: cannot verify field state before paste fallback")
        }
        // 密码框长度读不到多为焦点注册延迟：轮询几次再判不可判定
        if (prePaste != null && prePaste.optBoolean("is_password") && prePaste.optInt("text_after_len", -1) < 0) {
            for (i in 0 until 3) {
                Thread.sleep(300)
                val retry = bridgeInputAction(displayId, "focusedText")
                if (retry != null && retry.optInt("text_after_len", -1) >= 0) {
                    prePaste = retry
                    break
                }
            }
        }
        if (prePaste != null && prePaste.optBoolean("is_password")) {
            val len = prePaste.optInt("text_after_len", -1)
            if (inputLanded(prePaste, expectFull, pwBaseline)) {
                return okJson("displayId" to displayId, "method" to "a11y_settext", "chars" to text.length)
            }
            if (pwBaseline >= 0 && len > pwBaseline) {
                // 已有部分字落地：基线 0 走下方清空恢复；基线>0 清空会毁
                // 用户已有文本，如实报错不叠字。
                if (pwBaseline > 0) {
                    log("type aborted: password partial landing with baseline=$pwBaseline len=$len, refusing paste fallback")
                    return errorJson("type failed: partial text landed in password field, refusing paste fallback to avoid duplication")
                }
                return passwordClearRePaste(displayId, text)
            }
            if (len < 0) {
                log("type aborted: password length unreadable before paste fallback")
                return errorJson("type failed: cannot verify password field state before paste fallback")
            }
            if (pwBaseline < 0 && len > 0) {
                // 复审修复：基线未知且框非空，分不清「原有文本零落地」与
                // 「部分落地」，部分粘贴检查不能被基线守卫跳过，拒绝回退。
                // len==0 时框为空即零落地实证（粘贴只增不减），可放行。
                log("type aborted: password baseline unknown with len=$len, cannot prove zero landing before paste fallback")
                return errorJson("type failed: cannot verify password field state before paste fallback")
            }
            // len==pwBaseline（或基线未知且 len==0）：零落地回读实证，继续粘贴路径
        } else if (prePaste != null) {
            val cur = prePaste.optString("text_after", "")
            if (cur.contains(expectFull)) {
                return okJson("displayId" to displayId, "method" to "a11y_settext", "chars" to text.length)
            }
            val base = baselineText
            val partial = if (base != null) {
                // replaceAll 时 setText 应整段替换：框内与基线不同且未整段
                // 落地即部分落地；追加模式同理（框内被改动过）。
                cur != base
            } else {
                // 基线未知：退回推定（setText 报 ok 或 replaceAll 时有残字
                // 视为部分落地），日志标注推定，不冒充实证。
                val risk = replaceAll || (setText?.optBoolean("ok") == true)
                if (risk && cur.isNotEmpty()) log("type: zero-landing check is inferred (no baseline), curLen=${cur.length}")
                risk && cur.isNotEmpty()
            }
            if (partial) {
                log("type aborted: partial landing detected, not falling back to paste (curLen=${cur.length})")
                return errorJson("type failed: partial text landed, refusing paste fallback to avoid duplication")
            }
        }
        val set = service.setClipText(pasteText)
        if (set == 0) {
            scheduleClipRestore()
            Thread.sleep(30)
            if (!replaceAll) {
                val pasted = bridgeInputAction(displayId, "pasteFocused")
                if (inputLanded(pasted, expectFull, pwBaseline)) {
                    scheduleClipRestore()
                    return okJson("displayId" to displayId, "method" to "a11y_paste", "chars" to text.length)
                }
                // 复审修复：paste→Ctrl+V 之间同样要回读确认。paste 部分落地
                // （框里已有残字）时再 Ctrl+V 整段会叠字且 contains 误报；
                // 回读实证零落地才放行 Ctrl+V，部分落地如实报错（密码框
                // 基线 0 走清空恢复）。回读为 null（桥超时）时状态未知——
                // paste 可能已执行甚至被服务迟到执行——不放行 Ctrl+V；
                // pasted 本身为 null（paste 动作桥超时）同理先回读再决定。
                if (pasted == null) log("type: pasteFocused bridge timeout, verifying field state before Ctrl+V fallback")
                run {
                    var afterPaste = bridgeInputAction(displayId, "focusedText")
                    if (afterPaste == null) {
                        afterPaste = bridgeInputAction(displayId, "focusedText")
                    }
                    if (afterPaste == null) {
                        log("type aborted: cannot read back field state after paste (bridge timeout), refusing Ctrl+V fallback")
                        return errorJson("type failed: cannot verify field state after paste")
                    }
                    if (afterPaste.optBoolean("is_password") && afterPaste.optInt("text_after_len", -1) < 0) {
                        for (i in 0 until 3) {
                            Thread.sleep(300)
                            val retry = bridgeInputAction(displayId, "focusedText")
                            if (retry != null && retry.optInt("text_after_len", -1) >= 0) {
                                afterPaste = retry
                                break
                            }
                        }
                    }
                    // 重试循环再赋值后智能转换失效，绑非空局部变量再用
                    val ap = afterPaste ?: return errorJson("type failed: cannot verify field state after paste")
                    if (inputLanded(ap, expectFull, pwBaseline)) {
                        scheduleClipRestore()
                        return okJson("displayId" to displayId, "method" to "a11y_paste", "chars" to text.length)
                    }
                    if (ap.optBoolean("is_password")) {
                        val len = ap.optInt("text_after_len", -1)
                        if (pwBaseline >= 0 && len > pwBaseline) {
                            if (pwBaseline == 0) return passwordClearRePaste(displayId, text)
                            log("type aborted: password partial paste with baseline=$pwBaseline len=$len, refusing Ctrl+V fallback")
                            return errorJson("type failed: partial text landed in password field, refusing Ctrl+V fallback to avoid duplication")
                        }
                        if (len < 0) {
                            log("type aborted: password length unreadable after paste, refusing Ctrl+V fallback")
                            return errorJson("type failed: cannot verify password field state after paste")
                        }
                        if (pwBaseline < 0 && len > 0) {
                            // 复审修复：基线未知且框非空，分不清零落地与部分
                            // 粘贴，部分粘贴检查不能被基线守卫跳过，拒绝回退。
                            log("type aborted: password baseline unknown with len=$len after paste, refusing Ctrl+V fallback")
                            return errorJson("type failed: cannot verify password field state after paste")
                        }
                        // len==pwBaseline（或基线未知且 len==0）：零落地实证，放行 Ctrl+V
                    } else {
                        val cur = ap.optString("text_after", "")
                        // 参考文本：输入前基线优先，其次 setText 后回读；
                        // 两者皆无时 paste 报 ok 却未整段落地按部分落地处理。
                        val ref = baselineText ?: prePaste?.optString("text_after")
                        val partial = if (ref != null) cur != ref else pasted?.optBoolean("ok") == true && cur.isNotEmpty()
                        if (partial) {
                            log("type aborted: partial paste detected, refusing Ctrl+V fallback (curLen=${cur.length})")
                            return errorJson("type failed: partial text landed, refusing Ctrl+V fallback to avoid duplication")
                        }
                    }
                }
            }
        } else {
            log("setClipText failed: $set, paste paths unavailable")
            return errorJson("type failed: text not landed in focused field")
        }
        val paste = service.injectCtrlKey(displayId, KeyEvent.KEYCODE_V)
        Thread.sleep(150)
        val check = bridgeInputAction(displayId, "focusedText")
        scheduleClipRestore()
        if (check == null) {
            // 桥不可用时无法验落地,退回旧口径报投递结果,不假装验过
            return okJson("displayId" to displayId, "method" to "paste_unverified", "code" to paste, "chars" to text.length)
        }
        if (inputLanded(check, expectFull, pwBaseline)) {
            return okJson("displayId" to displayId, "method" to "paste", "code" to paste, "chars" to text.length)
        }
        // 密码框部分落地恢复：基线为 0 时清空（Ctrl+A+Delete）后整段粘贴再验长，
        // 避免「前缀没落地只剩后半段」被报失败后调用方重打叠字。
        if (check.optBoolean("is_password") && pwBaseline == 0) {
            return passwordClearRePaste(displayId, text)
        }
        log("type failed: text not landed displayId=$displayId chars=${text.length} focusedLen=${check.optString("text_after", "").length}")
        return errorJson("type failed: text not landed in focused field")
    }

    /** 密码框基线 0 部分落地恢复：清空后整段粘贴，验长须恰为
     *  text.length（复审修复：>= 会让「清空失败、旧残字+整段粘贴」
     *  的超标长度误报成功；== 才证明框里只有本次整段文本）。
     *  只许基线 0 调用，清空不会毁用户已有文本。 */
    private fun passwordClearRePaste(displayId: Int, text: String): String {
        log("password partial landing, clearing and re-pasting full text (chars=${text.length})")
        service.injectCtrlKey(displayId, KeyEvent.KEYCODE_A)
        Thread.sleep(80)
        service.injectKey(displayId, KeyEvent.KEYCODE_DEL)
        Thread.sleep(80)
        if (service.setClipText(text) == 0) {
            scheduleClipRestore()
            Thread.sleep(30)
            val repasted = bridgeInputAction(displayId, "pasteFocused")
            if (repasted != null && repasted.optBoolean("ok") && repasted.optString("code") == "ok") {
                val len = repasted.optInt("text_after_len", -1)
                if (len == text.length) {
                    scheduleClipRestore()
                    return okJson("displayId" to displayId, "method" to "password_recovery_paste", "chars" to text.length)
                }
                log("password recovery: repaste len=$len expected=${text.length}, clear may have failed, not reporting success")
            }
        }
        log("type failed: password recovery paste did not land displayId=$displayId chars=${text.length}")
        return errorJson("type failed: text not landed in focused field")
    }

    /**
     * 读指定屏的无障碍 UI 树:走 App 进程内无障碍服务的文件桥(见 TreeBridge)。
     * 把请求写进 App 专属外部目录的 bridge/tree-request.json,服务在本进程内走查
     * 对应屏的窗口树,把结果 JSON/txt 写回同目录;这里等带本次请求号的结果出现
     * (超时约 10 秒)再同步一份到 mikaop 目录,落点与返回格式不变。
     * 服务未启用时先看桥目录的 a11y-status.json(服务连接/断开时维护,含进程 pid),
     * 直接报 accessibility service not enabled,不再像旧的 ScreenInspectMain 子进程
     * 路径那样只报一句无输出——那条路在 HyperOS 4 / Android 17 上子进程会被系统
     * SIGKILL,已弃用(见 STRIP-NOTES.md)。
     */
    /** 树桥取数失败(文案与 tree 命令原错误一致,tree() 直接透传,其他调用方吞掉)。 */
    private class TreeException(msg: String) : Exception(msg)

    /**
     * 走树桥现取一份树:写请求、等带本次请求号的结果出现(上限 waitMs),
     * 成功返回 (结果 JSON, 结果原文) 并刷新 treeCache;失败抛 TreeException。
     * tree() 命令用 TREE_WAIT_MS,tap 查目标用 TAP_TARGET_WAIT_MS 短等。
     */
    private fun fetchTreeJson(displayId: Int, waitMs: Long): Pair<JSONObject, String> =
        synchronized(bridgeMutex) { fetchTreeJsonLocked(displayId, waitMs) }

    private fun fetchTreeJsonLocked(displayId: Int, waitMs: Long): Pair<JSONObject, String> {
        val pkg = appPackage ?: throw TreeException("mika app package not found")
        val bridge = File("/sdcard/Android/data/$pkg/files/bridge")
        val status = runCatching { JSONObject(File(bridge, "a11y-status.json").readText()) }.getOrNull()
        if (status == null || !status.optBoolean("enabled")) {
            log("tree: a11y not enabled (bridge=" + bridge.absolutePath + " statusRead=" + (status != null) + ")")
            throw TreeException("accessibility service not enabled")
        }
        val svcPid = status.optInt("pid", -1)
        if (svcPid > 0 && !File("/proc/$svcPid").exists()) {
            log("tree: a11y pid $svcPid not alive")
            throw TreeException("accessibility service not enabled")
        }
        val requestId = "${System.currentTimeMillis()}-${Process.myPid()}-${++treeSeq}"
        val req = JSONObject()
            .put("requestId", requestId)
            .put("displayId", displayId)
            .put("requestedAtMs", System.currentTimeMillis())
        // 指纹须在写请求前捕获,理由同 bridgeInputAction。
        val resultFile = File(bridge, "tree-$displayId.json")
        var seenStamp = fileStamp(resultFile)
        var lastForcedReadMs = System.currentTimeMillis()
        runCatching {
            bridge.mkdirs()
            val reqFile = File(bridge, "tree-request.json")
            // 复审修复：与输入桥同口径，请求文件写入即桥权限（0660），
            // 不再全局放宽。0600 会让 App 读请求 EACCES（模拟器实测），
            // 故桥文件用组位而非属主独占，见 restrictBridgePair。
            writeTextAtomicBridgePair(reqFile, req.toString(), "tree")
        }.onFailure { throw TreeException("write tree request failed: ${it.message}") }
        log("tree request written: bridge=" + bridge.absolutePath + " requestId=$requestId displayId=$displayId svcPid=$svcPid")
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            val stamp = fileStamp(resultFile)
            val nowMs = System.currentTimeMillis()
            if (stamp == seenStamp && nowMs - lastForcedReadMs < 500) {
                Thread.sleep(15)
                continue
            }
            seenStamp = stamp
            lastForcedReadMs = nowMs
            val text = runCatching { resultFile.readText() }.getOrNull()
            // 先用原文子串认请求号,命中才整串解析(核心打磨第 5 项):结果文件里
            // request_id 在末尾,新结果没落盘前文件里是上一份旧结果,原写法每轮
            // 轮询都把几百 KB 的旧 JSON 整串重解析一遍(实测每取一次树白解析
            // 3–4 次、约 25–35ms/次);子串不命中就不解析,顺带当完整性校验
            // (写一半的文件末尾还没有请求号)。
            if (text != null && text.contains(requestId)) {
                val json = runCatching { JSONObject(text) }.getOrNull()
                if (json != null && json.optString("request_id") == requestId) {
                    if (json.optString("status") != "ok") {
                        throw TreeException("tree capture failed: ${json.optString("code", "unknown")}")
                    }
                    synchronized(treeCache) {
                        treeCache[displayId] = System.currentTimeMillis() to json
                    }
                    log("tree ok: requestId=$requestId displayId=$displayId windows=${json.optJSONArray("windows")?.length() ?: 0}")
                    return json to text
                }
            }
            Thread.sleep(15)
        }
        log("tree timeout: requestId=$requestId displayId=$displayId waitMs=$waitMs requestStillThere=" + File(bridge, "tree-request.json").exists() + " resultExists=" + resultFile.exists())
        throw TreeException("accessibility service not responding")
    }

    private fun tree(displayId: Int): String {
        // 主屏(0)不在守护进程的虚拟屏表里,但无障碍桥能按 display 过滤到主屏窗口,不做此校验
        if (displayId != 0) requireDisplay(displayId)
        val fetchStartMs = System.currentTimeMillis()
        val (json, text) = try {
            fetchTreeJson(displayId, TREE_WAIT_MS)
        } catch (e: TreeException) {
            return errorJson(e.message ?: "tree failed")
        }
        val fetchMs = System.currentTimeMillis() - fetchStartMs
        val syncStartMs = System.currentTimeMillis()
        val pkg = appPackage ?: return errorJson("mika app package not found")
        val bridge = File("/sdcard/Android/data/$pkg/files/bridge")
        val jsonOut = File(BASE, "tree-$displayId.json")
        // 树 JSON 含界面文本，同步副本同样属主独占（电脑侧以 shell 身份读）
        writeTextAtomicRestricted(jsonOut, text, "tree")
        val txtOut = File(BASE, "tree-$displayId.txt")
        val txt = runCatching { File(bridge, "tree-$displayId.txt").readText() }.getOrNull()
        // txt 一般由服务一并写回;万一缺失,用同一份 JSON 按同格式现渲染
        if (txt != null) writeTextAtomicRestricted(txtOut, txt, "tree") else {
            txtOut.writeText(renderTree(json))
            restrictToOwner(txtOut)
        }
        // 紧凑版同步(设备侧直出,见 TreeBridge.renderCompact):桥里没有
        // (旧版 App)就删掉 BASE 里的旧份,通道侧据此回退整树解析,
        // 绝不让上一份紧凑文本冒充本次结果。
        val compactOut = File(BASE, "tree-$displayId.compact.txt")
        val compact = runCatching { File(bridge, "tree-$displayId.compact.txt").readText() }.getOrNull()
        if (compact != null) writeTextAtomicRestricted(compactOut, compact, "tree")
        else runCatching { compactOut.delete() }
        val winCount = json.optJSONArray("windows")?.length() ?: 0
        // 响应带真实包名数据（S1）：packages 为树内全部节点包名，foregroundPackage
        // 为活动/焦点窗口根包名，供通道侧做敏感复核，不再只有文件路径。
        val pkgs = treePackages(json)
        val fg = treeForegroundPackage(json)
            ?: runCatching { service.packageOfTask(service.topTaskId(displayId)) }.getOrNull()
        return okJson(
            "displayId" to displayId,
            "jsonPath" to jsonOut.absolutePath,
            "txtPath" to txtOut.absolutePath,
            "compactPath" to if (compact != null) compactOut.absolutePath else "",
            "windows" to winCount,
            "packages" to JSONArray(pkgs),
            "foregroundPackage" to (fg ?: ""),
            // 分段打点(感知优化):fetch=写请求到结果落盘(含桥等待+走查),
            // capture=桥内纯走查,sync=同步副本+包名扫描;真机对比看这三段。
            "fetchMs" to fetchMs,
            "captureMs" to json.optLong("capture_ms", -1L),
            "syncMs" to (System.currentTimeMillis() - syncStartMs),
            "jsonBytes" to text.length,
            "compactBytes" to (compact?.length ?: -1),
        )
    }

    /** 树 JSON 内全部节点包名（去重保序）。 */
    private fun treePackages(root: JSONObject): List<String> {
        val seen = LinkedHashSet<String>()
        fun walk(n: JSONObject) {
            nodeStr(n, "package").takeIf { it.isNotEmpty() }?.let { seen.add(it) }
            val kids = n.optJSONArray("children") ?: return
            for (i in 0 until kids.length()) kids.optJSONObject(i)?.let { walk(it) }
        }
        val wins = root.optJSONArray("windows") ?: return emptyList()
        for (i in 0 until wins.length()) {
            wins.optJSONObject(i)?.optJSONObject("root")?.let { walk(it) }
        }
        return seen.toList()
    }

    /** 活动/焦点窗口的根包名（窗口序已按焦点优先排，取第一个有根包名的活动窗口）。 */
    private fun treeForegroundPackage(root: JSONObject): String? {
        val wins = root.optJSONArray("windows") ?: return null
        var fallback: String? = null
        for (i in 0 until wins.length()) {
            val w = wins.optJSONObject(i) ?: continue
            val pkg = w.optJSONObject("root")?.let { nodeStr(it, "package") }?.takeIf { it.isNotEmpty() }
                ?: continue
            if (fallback == null) fallback = pkg
            if (w.optBoolean("active") || w.optBoolean("focused")) return pkg
        }
        return fallback
    }

    // ---------- 通道敏感自查（Go 侧清单 sensitive-guard.txt） ----------

    private val GUARDED_CMDS = setOf(
        "tree", "shot", "shotjpg", "shotfull", "tap", "swipe", "type", "key", "waitfor", "launch",
    )

    private fun sensitiveGuardList(): Set<String> {
        // Go 侧写桥目录（App 专属外部目录的 mikaop-bridge）；BASE 作兜底
        val candidates = listOfNotNull(
            appPackage?.let { File("/sdcard/Android/data/$it/files/mikaop-bridge/sensitive-guard.txt") },
            File(BASE, "sensitive-guard.txt"),
        )
        for (f in candidates) {
            val list = runCatching {
                f.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }.getOrNull()
            if (!list.isNullOrEmpty()) return list
        }
        return emptySet()
    }

    /**
     * 通道请求注入前自查：前台包名命中清单返回该包名（调用方拒绝执行）。
     * launch 查目标包；其余查该屏前台（topTaskId→packageOfTask）。
     * 查不到前台时返回哨兵 "<unknown>" 同样拒绝（与 Go 侧同口径）。
     */
    private fun sensitiveGuardHit(cmd: String, tokens: List<String>): String? {
        if (cmd !in GUARDED_CMDS) return null
        val list = sensitiveGuardList()
        if (list.isEmpty()) return null
        if (cmd == "launch") {
            val target = tokens.getOrNull(2) ?: return null
            return if (target in list) target else null
        }
        val disp = tokens.getOrNull(1)?.toIntOrNull() ?: return "<unknown>"
        if (disp == 0) return "<unknown>" // 通道不操作主屏（Go 侧亦拒）
        val pkg = runCatching { service.packageOfTask(service.topTaskId(disp)) }.getOrNull()
        if (pkg.isNullOrEmpty()) return "<unknown>"
        return if (pkg in list) pkg else null
    }

    /** type 参数归一：契约调用方（phone.sh/run.py/配方）传标准 base64；
     *  单 token 只有解码成功、重编码与原文逐字一致（带填充的规范形式）
     *  且解出合法 UTF-8 时才按已编码原样传，否则按明文编码——只判
     *  「能解码」会把恰好落在 base64 字母表里的明文（如密码
     *  12345678abc）误当编码解成乱码，静默输入错误文本（模拟器
     *  Wi-Fi 密码框回归实证）。多 token 拼回原文再编码。 */
    private fun typeArgB64(tokens: List<String>): String {
        val rest = tokens.drop(2)
        if (rest.size == 1) {
            val asB64 = runCatching {
                val bytes = Base64.decode(rest[0], Base64.DEFAULT)
                val canonical = Base64.encodeToString(bytes, Base64.NO_WRAP) == rest[0]
                val utf8 = runCatching {
                    Charsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes))
                    true
                }.getOrDefault(false)
                canonical && utf8
            }.getOrDefault(false)
            if (asB64) return rest[0]
        }
        return Base64.encodeToString(rest.joinToString(" ").toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    /**
     * 就绪轮询(配方系统原语,死 sleep 的替代):在设备侧闭环轮询控件树,
     * 任一目标文字在任一节点的 text/description 里以子串命中即返回。
     * 用法:waitfor <displayId> <目标 JSON 数组的 base64> <timeoutMs>。
     * 每轮走树桥现取一份新树(单轮预算 = 剩余时间与 [WAITFOR_ROUND_BUDGET_MS]
     * 的较小者),轮间歇 [WAITFOR_POLL_MS];超时返回 ok=false。
     * 子串命中而非全等:终点文案常带变量(如「已连续签到 230 天」),
     * 目标给稳定片段即可。displayId=0 与 tree 一样走桥读主屏。
     */
    /** waitfor 的一次结果:matched 为命中的目标文字(超时为 null)。 */
    private class WaitOutcome(
        val matched: String?, val waitedMs: Long, val rounds: Int, val lastErr: String?,
    )

    /**
     * 就绪轮询本体(配方 v2 引擎与 waitfor 命令共用):设备侧闭环轮询控件树,
     * 任一目标文字子串命中即返回。单轮树桥预算 = 剩余与 [WAITFOR_ROUND_BUDGET_MS]
     * 的较小者,轮间歇 [WAITFOR_POLL_MS]。
     */
    private fun waitForTexts(displayId: Int, targets: List<String>, timeoutMs: Long): WaitOutcome {
        // 一切等待在此钳制:配方 timeoutMs 写再大也只等 RECIPE_WAIT_MAX_MS,
        // 防坏配方把守护进程轮询线程无限期占住(waitfor 命令本就同口径)。
        val timeout = timeoutMs.coerceIn(0L, RECIPE_WAIT_MAX_MS)
        val start = System.currentTimeMillis()
        val deadline = start + timeout
        var rounds = 0
        var lastErr: String? = null
        while (true) {
            rounds++
            val remaining = deadline - System.currentTimeMillis()
            val json = try {
                fetchTreeJson(displayId, minOf(maxOf(remaining, 1L), WAITFOR_ROUND_BUDGET_MS)).first
            } catch (e: TreeException) {
                lastErr = e.message
                null
            }
            if (json != null) {
                for (t in targets) {
                    if (findTextInTree(json, t)) {
                        return WaitOutcome(t, System.currentTimeMillis() - start, rounds, lastErr)
                    }
                }
            }
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            Thread.sleep(minOf(WAITFOR_POLL_MS, left))
        }
        return WaitOutcome(null, System.currentTimeMillis() - start, rounds, lastErr)
    }

    private fun waitFor(tokens: List<String>): String {
        val displayId = tokens.getOrNull(1)?.toIntOrNull() ?: return errorJson("bad displayId")
        if (displayId != 0) requireDisplay(displayId)
        val b64 = tokens.getOrNull(2) ?: return errorJson("missing targets base64")
        val targets = runCatching {
            val arr = JSONArray(String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8))
            (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotEmpty() }
        }.getOrElse { return errorJson("bad targets: ${it.message}") }
        if (targets.isEmpty()) return errorJson("empty targets")
        val timeoutMs = (tokens.getOrNull(3)?.toLongOrNull() ?: 10_000L).coerceIn(0L, 300_000L)
        val r = waitForTexts(displayId, targets, timeoutMs)
        if (r.matched != null) {
            return okJson(
                "displayId" to displayId, "matched" to r.matched,
                "waitedMs" to r.waitedMs, "rounds" to r.rounds,
            )
        }
        return errorJson(
            "waitfor timeout after ${r.waitedMs}ms " +
                "(rounds=${r.rounds}${r.lastErr?.let { ", last: $it" } ?: ""}): " +
                targets.joinToString("/"),
        )
    }

    /** 树里任一节点的 text/description 含目标子串即命中(密码节点树里本就无文字)。 */
    private fun findTextInTree(root: JSONObject, target: String): Boolean {
        val wins = root.optJSONArray("windows") ?: return false
        for (i in 0 until wins.length()) {
            val r = wins.optJSONObject(i)?.optJSONObject("root") ?: continue
            if (nodeContainsText(r, target)) return true
        }
        return false
    }

    private fun nodeContainsText(node: JSONObject, target: String): Boolean {
        if (nodeStr(node, "text").contains(target) ||
            nodeStr(node, "description").contains(target)) return true
        val kids = node.optJSONArray("children") ?: return false
        for (i in 0 until kids.length()) {
            val child = kids.optJSONObject(i) ?: continue
            if (nodeContainsText(child, target)) return true
        }
        return false
    }

    /**
     * 录制子命令(配方系统):record start|stop|status。
     * start 起录制期间经过守护进程执行的动作命令(open/launch/tap/swipe/
     * type/key/close)按序记账;stop 把草稿落盘 /data/local/tmp/mikaop/
     * record-draft.json,电脑侧拉回去转正式配方。录制只记守护进程动作,
     * 主屏 adbd 动作不经过这里、天然不入账(v1 配方面向虚拟屏)。
     */
    private fun recordCommand(tokens: List<String>): String {
        return when (tokens.getOrNull(1)) {
            "start" -> {
                if (recording) return errorJson("already recording")
                recordEvents = JSONArray()
                recordSeq = 0
                recordStartedAtMs = System.currentTimeMillis()
                recording = true
                log("record start")
                okJson("recording" to true)
            }
            "stop" -> {
                if (!recording) return errorJson("not recording")
                recording = false
                val draft = JSONObject()
                    .put("startedAtMs", recordStartedAtMs)
                    .put("stoppedAtMs", System.currentTimeMillis())
                    .put("durationMs", System.currentTimeMillis() - recordStartedAtMs)
                    .put("events", recordEvents)
                val out = File(BASE, "record-draft.json")
                // 草稿含输入文本(textB64):落盘即收紧为属主独占(0600 等价),
                // 不再全局可读。电脑侧拉取走 shell/root 通道,属主读不受影响;
                // 先收 tmp 权限再改名,避免改名前的短暂全局可读窗口。
                val tmp = File(BASE, "record-draft.json.rec.tmp")
                // 复审修复：先建空文件收权限再写内容，不留先写后收的窗口
                runCatching { tmp.delete() }
                tmp.createNewFile()
                restrictToOwner(tmp)
                tmp.writeText(draft.toString())
                restrictToOwner(tmp)
                if (!tmp.renameTo(out)) {
                    runCatching { out.delete() }
                    tmp.renameTo(out)
                }
                restrictToOwner(out)
                log("record stop: ${recordEvents.length()} events -> ${out.absolutePath}")
                okJson(
                    "recording" to false, "events" to recordEvents.length(),
                    "path" to out.absolutePath,
                    "durationMs" to (System.currentTimeMillis() - recordStartedAtMs),
                )
            }
            "status" -> okJson("recording" to recording, "events" to recordEvents.length())
            else -> errorJson("unknown record subcommand: ${tokens.getOrNull(1)}")
        }
    }

    /** 把一条已执行完的动作命令记进录制草稿;只记 [RECORDABLE] 集合内的命令。 */
    private fun recordEvent(cmd: String, t: List<String>, result: String, tapTarget: String?) {
        if (cmd !in RECORDABLE) return
        fun intAt(i: Int) = t.getOrNull(i)?.toIntOrNull()
        val ev = JSONObject()
            .put("seq", recordSeq + 1)
            .put("offsetMs", System.currentTimeMillis() - recordStartedAtMs)
            .put("cmd", cmd)
        when (cmd) {
            "open" -> {
                val r = runCatching { JSONObject(result) }.getOrNull()
                ev.put("displayId", r?.optInt("displayId", -1) ?: -1)
                r?.let {
                    ev.put("width", it.optInt("width"))
                        .put("height", it.optInt("height"))
                        .put("dpi", it.optInt("dpi"))
                }
            }
            "launch" -> {
                ev.put("displayId", intAt(1) ?: -1).put("package", t.getOrNull(2) ?: "")
                appLabel(t.getOrNull(2))?.let { ev.put("appLabel", it) }
            }
            "tap" -> {
                ev.put("displayId", intAt(1) ?: -1)
                    .put("x", intAt(2) ?: -1).put("y", intAt(3) ?: -1)
                tapTarget?.let { ev.put("target", it) }
            }
            "swipe" -> {
                ev.put("displayId", intAt(1) ?: -1)
                    .put("x1", intAt(2) ?: -1).put("y1", intAt(3) ?: -1)
                    .put("x2", intAt(4) ?: -1).put("y2", intAt(5) ?: -1)
                    .put("durationMs", t.getOrNull(6)?.toLongOrNull() ?: 300L)
            }
            "type" -> {
                // 草稿只留一份文本载体(textB64)加字数,不再另存解码后的明文 text:
                // 电脑侧转正式配方时解 textB64 即可,明文字段只是多一份泄露面。
                val b64 = t.getOrNull(2) ?: ""
                ev.put("displayId", intAt(1) ?: -1).put("textB64", b64)
                val len = runCatching {
                    String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8).length
                }.getOrNull()
                if (len != null) ev.put("textLen", len)
            }
            "key" -> ev.put("displayId", intAt(1) ?: -1).put("key", t.getOrNull(2) ?: "")
            "close" -> ev.put("displayId", intAt(1) ?: -1)
        }
        recordSeq++
        recordEvents.put(ev)
    }

    /** 等比缩到 maxWidth 内(只缩不放)再 JPEG 编码落盘,返回 [宽, 高, 字节数];不回收源位图。 */
    private fun encodeScaledJpeg(bmp: Bitmap, maxWidth: Int, quality: Int, out: File): IntArray {
        var scaled = bmp
        if (bmp.width > maxWidth) {
            val ratio = maxWidth.toFloat() / bmp.width
            scaled = Bitmap.createScaledBitmap(
                bmp, maxWidth, (bmp.height * ratio).toInt().coerceAtLeast(1), true,
            )
        }
        val w = scaled.width
        val h = scaled.height
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (scaled !== bmp) scaled.recycle()
        val bytes = baos.toByteArray()
        writeBytesAtomic(out, bytes, "jpg")
        runCatching { out.setReadable(true, false) }
        return intArrayOf(w, h, bytes.size)
    }

    /**
     * 全图截图(取证用,2026-12-10 从旧 shot 拆出):虚拟屏落 shot-<id>.png 原始 PNG
     * (与预览发布同路径),displayId=0 时经 screencap 抓主屏全图落 shot-0.png。
     * 日常截图请用 shot(瘦身 JPG)。
     */
    private fun shotFull(tokens: List<String>): String {
        val id = tokens.getOrNull(1)?.toIntOrNull() ?: return errorJson("bad displayId")
        if (id == 0) {
            val tmp = File(BASE, "main-cap-full.png")
            // 先删旧 tmp 再跑:screencap 失败时不产文件,残留旧图会被当成本次结果。
            runCatching { tmp.delete() }
            val proc = runCatching {
                Runtime.getRuntime().exec(arrayOf("/system/bin/screencap", "-p", tmp.absolutePath))
            }.getOrElse { return errorJson("screencap exec failed: ${it.message}") }
            val done = runCatching { proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) }
                .getOrDefault(false)
            if (!done) {
                runCatching { proc.destroyForcibly() }
                runCatching { tmp.delete() }
                return errorJson("screencap timeout")
            }
            if (runCatching { proc.exitValue() }.getOrDefault(-1) != 0) {
                runCatching { tmp.delete() }
                return errorJson("screencap failed")
            }
            if (!tmp.isFile || tmp.length() == 0L) return errorJson("screencap produced no file")
            val bytes = tmp.readBytes()
            runCatching { tmp.delete() }
            val out = File(BASE, "shot-0.png")
            writeBytesAtomic(out, bytes, "shot")
            // 落盘复核:长度对不上说明写的是旧文件,报失败不报旧图成功。
            if (out.length() != bytes.size.toLong()) return errorJson("shot write failed")
            runCatching { out.setReadable(true, false) }
            return okJson("displayId" to 0, "path" to out.absolutePath, "bytes" to bytes.size)
        }
        val ad = requireDisplay(id)
        val shotStartMs = System.currentTimeMillis()
        var png: ByteArray? = null
        // 刚建屏/刚启动 App 时可能还没帧:等一小会儿再放弃
        for (i in 0 until 20) {
            png = ad.latestFramePng()
            if (png != null) break
            Thread.sleep(150)
        }
        if (png == null) return errorJson("no frame yet on display $id")
        val frameWaitMs = System.currentTimeMillis() - shotStartMs
        val out = File(BASE, "shot-$id.png")
        writeBytesAtomic(out, png, "shot")
        if (out.length() != png.size.toLong()) return errorJson("shot write failed")
        writeBytesAtomic(latestPngFile, png, "shot")
        return okJson(
            "displayId" to id, "path" to out.absolutePath, "bytes" to png.size,
            "frameWaitMs" to frameWaitMs,
            "totalMs" to (System.currentTimeMillis() - shotStartMs),
        )
    }

    /** 主屏抓帧:先走 raw 路径,失败回退 PNG 路径(见各自注释)。 */
    private fun captureMainScreen(): Bitmap? = captureMainRaw() ?: captureMainPng()

    /**
     * 主屏抓帧·raw 路径(核心打磨第 4 项):screencap 不带 -p、不带文件名时向
     * stdout 写小端头(宽、高、像素格式[,一字保留])+ RGBA_8888 原始像素,
     * 省掉 PNG 路径的「全图 PNG 编码 + 落盘 + 全尺寸解码」三段(基线干活段
     * ≈770ms 的大头)。头长由总长反推(本机实测 16B,旧格式 12B),格式/尺寸/
     * 总长任一不合预期返回 null,调用方回退 PNG 路径,不拿半成品凑数。
     */
    private fun captureMainRaw(): Bitmap? {
        val proc = runCatching { Runtime.getRuntime().exec(arrayOf("/system/bin/screencap")) }
            .getOrNull() ?: return null
        // 读流放单独线程,主线程用 waitFor 带超时等进程:旧实现 deadline 只在
        // read() 返回后查,screencap 卡住不出数据时 read 永久阻塞、守护进程挂死。
        // 超时杀进程,读线程随管道关闭退出。必须边跑边读到底:raw 约 13MB,
        // 管道缓冲只有 64KB,不读会把子进程堵死。
        val out = ByteArrayOutputStream(13 * 1024 * 1024)
        val overflow = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = Thread {
            runCatching {
                proc.inputStream.use { ins ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        synchronized(out) { out.write(buf, 0, n) }
                        if (out.size() > RAW_CAPTURE_MAX_BYTES) {
                            overflow.set(true)
                            runCatching { proc.destroyForcibly() }
                            break
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val done = runCatching { proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) }
            .getOrDefault(false)
        if (!done) {
            runCatching { proc.destroyForcibly() }
            log("raw main capture timeout")
            reader.join(1_000)
            return null
        }
        reader.join(2_000)
        if (overflow.get()) {
            log("raw main capture overflow")
            return null
        }
        if (runCatching { proc.exitValue() }.getOrDefault(-1) != 0) return null
        val bytes = synchronized(out) { out.toByteArray() }
        if (bytes.size < 16) return null
        fun le32(off: Int) = (bytes[off].toInt() and 0xFF) or
            ((bytes[off + 1].toInt() and 0xFF) shl 8) or
            ((bytes[off + 2].toInt() and 0xFF) shl 16) or
            ((bytes[off + 3].toInt() and 0xFF) shl 24)
        val w = le32(0); val h = le32(4); val format = le32(8)
        // format 1 = RGBA_8888;截图 alpha 恒 255,直灌 ARGB_8888 位图与 PNG 解码等价
        if (w <= 0 || h <= 0 || w > 10000 || h > 10000 || format != 1) return null
        val pixelBytes = w * h * 4
        val header = bytes.size - pixelBytes
        if (header != 12 && header != 16) return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(bytes, header, pixelBytes))
        return bmp
    }

    /** 主屏抓帧·PNG 路径(raw 回退):screencap -p 出全图 PNG 落盘再全尺寸解码,慢但稳。 */
    private fun captureMainPng(): Bitmap? {
        val tmp = File(BASE, "main-cap.png")
        // 先删旧 tmp 再跑:screencap 失败时不产文件,残留的旧图会被当成本次结果返回。
        runCatching { tmp.delete() }
        val proc = runCatching {
            Runtime.getRuntime().exec(arrayOf("/system/bin/screencap", "-p", tmp.absolutePath))
        }.getOrNull() ?: return null
        val done = runCatching { proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) }
            .getOrDefault(false)
        if (!done) {
            runCatching { proc.destroyForcibly() }
            runCatching { tmp.delete() }
            return null
        }
        if (runCatching { proc.exitValue() }.getOrDefault(-1) != 0) {
            runCatching { tmp.delete() }
            return null
        }
        if (!tmp.isFile || tmp.length() == 0L) return null
        val bmp = runCatching { BitmapFactory.decodeFile(tmp.absolutePath) }.getOrNull()
        runCatching { tmp.delete() }
        return bmp
    }

    /**
     * 瘦身截图(2026-12-09 为慢链路而加;2026-12-10 起 shot 是本实现的正式名,shotjpg 保留兼容):
     * 手机侧先缩放 + JPEG 编码再落盘,电脑侧只拉小图。
     * 用法:shot <displayId> [maxWidth=720] [quality=60];displayId=0 指主屏(经 screencap 抓)。
     * 虚拟屏的帧时间戳与参数都没变时返回带 unchanged=true 的缓存元数据,不重编码、不重写文件,
     * 电脑侧据此跳过拉取。返回的 origWidth/origHeight 是原始尺寸,供电脑侧把小图坐标换算回点击坐标。
     */
    private fun shotJpeg(tokens: List<String>): String {
        val shotStartMs = System.currentTimeMillis()
        val id = tokens.getOrNull(1)?.toIntOrNull() ?: return errorJson("bad displayId")
        val maxWidth = (tokens.getOrNull(2)?.toIntOrNull() ?: 720).coerceIn(100, 4000)
        val quality = (tokens.getOrNull(3)?.toIntOrNull() ?: 60).coerceIn(10, 95)
        if (id == 0) {
            val bmp = captureMainScreen() ?: return errorJson("main capture failed")
            val ow = bmp.width
            val oh = bmp.height
            val out = File(BASE, "shot-0.jpg")
            val encodeStartMs = System.currentTimeMillis()
            val (w, h, size) = encodeScaledJpeg(bmp, maxWidth, quality, out)
            val encodeMs = System.currentTimeMillis() - encodeStartMs
            bmp.recycle()
            if (out.length() != size.toLong()) return errorJson("shot write failed")
            return okJson(
                "displayId" to 0, "path" to out.absolutePath, "bytes" to size,
                "width" to w, "height" to h, "origWidth" to ow, "origHeight" to oh,
                "captureMs" to (encodeStartMs - shotStartMs), "encodeMs" to encodeMs,
                "totalMs" to (System.currentTimeMillis() - shotStartMs),
            )
        }
        val ad = requireDisplay(id)
        val key = "$maxWidth/$quality"
        val stamp = ad.lastFrameAt()
        // 快速通道引入后同屏截图可能并发:缓存表加锁,编码本身在锁外。
        synchronized(lastJpegMeta) {
            if (stamp != null && lastJpegStamp[id] == stamp && lastJpegKey[id] == key) {
                // 缓存命中还要文件真在且长度对得上:文件被外部删掉/截断时回缓存元数据
                // 会让电脑侧拉到不存在或旧的文件,此时落回重新编码。
                val cached = lastJpegMeta[id]
                val cachedFile = File(BASE, "shot-$id.jpg")
                if (cached != null && cachedFile.isFile &&
                    cachedFile.length() == cached.optLong("bytes", -1L)) {
                    return JSONObject(cached.toString())
                        .put("totalMs", System.currentTimeMillis() - shotStartMs).toString()
                }
            }
        }
        var bmp: Bitmap? = null
        for (i in 0 until 20) {
            bmp = ad.latestFrameBitmap()
            if (bmp != null) break
            Thread.sleep(150)
        }
        if (bmp == null) return errorJson("no frame yet on display $id")
        val frameWaitMs = System.currentTimeMillis() - shotStartMs
        val ow = bmp.width
        val oh = bmp.height
        val out = File(BASE, "shot-$id.jpg")
        val encodeStartMs = System.currentTimeMillis()
        val (w, h, size) = encodeScaledJpeg(bmp, maxWidth, quality, out)
        val encodeMs = System.currentTimeMillis() - encodeStartMs
        bmp.recycle()
        if (out.length() != size.toLong()) return errorJson("shot write failed")
        val meta = JSONObject()
            .put("ok", true)
            .put("displayId", id)
            .put("path", out.absolutePath)
            .put("bytes", size)
            .put("width", w)
            .put("height", h)
            .put("origWidth", ow)
            .put("origHeight", oh)
            .put("frameWaitMs", frameWaitMs)
            .put("encodeMs", encodeMs)
            .put("totalMs", System.currentTimeMillis() - shotStartMs)
        if (stamp != null) {
            synchronized(lastJpegMeta) {
                lastJpegStamp[id] = stamp
                lastJpegKey[id] = key
                lastJpegMeta[id] = JSONObject(meta.toString()).put("unchanged", true)
            }
        }
        return meta.toString()
    }

    /** 把已有图片文件缩放 + JPEG 编码到同名 .jpg(adbd 抓的主屏 PNG 可走这条瘦身)。 */
    private fun shrinkImage(tokens: List<String>): String {
        val src = tokens.getOrNull(1) ?: return errorJson("missing src path")
        val maxWidth = (tokens.getOrNull(2)?.toIntOrNull() ?: 720).coerceIn(100, 4000)
        val quality = (tokens.getOrNull(3)?.toIntOrNull() ?: 60).coerceIn(10, 95)
        val srcFile = File(src)
        if (!srcFile.isFile) return errorJson("no such file: $src")
        val bmp = runCatching { BitmapFactory.decodeFile(srcFile.absolutePath) }.getOrNull()
            ?: return errorJson("decode failed: $src")
        val outPath = if (src.contains('.')) src.substringBeforeLast('.') + ".jpg" else "$src.jpg"
        val out = File(outPath)
        val ow = bmp.width
        val oh = bmp.height
        val (w, h, size) = encodeScaledJpeg(bmp, maxWidth, quality, out)
        bmp.recycle()
        return okJson(
            "path" to out.absolutePath, "bytes" to size,
            "width" to w, "height" to h, "origWidth" to ow, "origHeight" to oh,
        )
    }

    /** 缩进文本版:每行一个节点,带类名、文本/描述、bounds 与可点击/可编辑标记,便于直接 grep/阅读。 */
    private fun renderTree(result: JSONObject): String {
        val sb = StringBuilder()
        val windows = result.optJSONArray("windows") ?: return ""
        for (i in 0 until windows.length()) {
            val w = windows.getJSONObject(i)
            sb.append("window id=").append(w.optInt("id"))
                .append(" type=").append(w.optInt("type"))
                .append(" title=").append(nodeStr(w, "title"))
                .append(" bounds=").append(w.optJSONArray("bounds"))
                .append(" active=").append(w.optBoolean("active"))
                .append(" focused=").append(w.optBoolean("focused")).append('\n')
            val rootNode = w.optJSONObject("root")
            if (rootNode != null) renderNode(sb, rootNode, 1)
        }
        return sb.toString()
    }

    private fun renderNode(sb: StringBuilder, node: JSONObject, depth: Int) {
        val indent = "  ".repeat(depth)
        sb.append(indent).append(nodeStr(node, "class").ifEmpty { "?" })
        nodeStr(node, "resource_id").takeIf { it.isNotEmpty() }?.let { sb.append(" id=").append(it) }
        nodeStr(node, "text").takeIf { it.isNotEmpty() }?.let { sb.append(" text=\"").append(it).append('"') }
        nodeStr(node, "description").takeIf { it.isNotEmpty() }?.let { sb.append(" desc=\"").append(it).append('"') }
        if (node.optBoolean("password")) sb.append(" password")
        sb.append(" bounds=").append(node.optJSONArray("bounds"))
        if (node.optBoolean("clickable")) sb.append(" clickable")
        if (node.optBoolean("editable")) sb.append(" editable")
        if (!node.optBoolean("enabled", true)) sb.append(" disabled")
        if (!node.optBoolean("visible", true)) sb.append(" invisible")
        sb.append('\n')
        val children = node.optJSONArray("children") ?: return
        for (i in 0 until children.length()) renderNode(sb, children.getJSONObject(i), depth + 1)
    }

    private fun keyCodeOf(name: String): Int? = when (name.lowercase()) {
        "back" -> KeyEvent.KEYCODE_BACK
        "home" -> KeyEvent.KEYCODE_HOME
        "enter" -> KeyEvent.KEYCODE_ENTER
        "del", "delete" -> KeyEvent.KEYCODE_DEL
        "tab" -> KeyEvent.KEYCODE_TAB
        "esc", "escape" -> KeyEvent.KEYCODE_ESCAPE
        "up" -> KeyEvent.KEYCODE_DPAD_UP
        "down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "center" -> KeyEvent.KEYCODE_DPAD_CENTER
        "menu" -> KeyEvent.KEYCODE_MENU
        "search" -> KeyEvent.KEYCODE_SEARCH
        "space" -> KeyEvent.KEYCODE_SPACE
        "volume_up" -> KeyEvent.KEYCODE_VOLUME_UP
        "volume_down" -> KeyEvent.KEYCODE_VOLUME_DOWN
        "power" -> KeyEvent.KEYCODE_POWER
        "recent", "app_switch" -> KeyEvent.KEYCODE_APP_SWITCH
        else -> name.toIntOrNull()
    }

    // ---------- 配方回放引擎 v2(设备侧闭环,2026-12-10) ----------
    // v1 回放器在电脑侧逐步驱动,每步都要经中继调一次守护进程(固定地板约
    // 1.0–1.4s/次,占总时大头)。v2 把整条配方下沉到守护进程内执行:电脑侧
    // 只同步配方文件、触发一次、收日志与结果。步骤语义与 v1 完全对齐
    // (RECIPES.md):open/launch(freshStart)/waitfor/tap 锚点优先坐标兜底/
    // swipe/type/key/gate/verify/close,waitBefore/waitAfter/postMs,失败即停
    // +截图存证+报步号,gate 命中验证码标记暂停(exitCode 42)可 --from-step
    // 续跑。执行在守护进程轮询线程上同步闭环(与长 waitfor 同性质),期间
    // 其他命令排队;岛语义/短标由引擎逐步自己发,与 v1 逐步调用时一致。
    // 产物:日志 recipe-logs/<名>-<时间>.log、失败截图 recipe-failures/、
    // 状态 recipe-state.json(续跑接管屏用),都在 BASE 下。
    private val RECIPE_DIR = File(BASE, "recipes")
    private val RECIPE_LOG_DIR = File(BASE, "recipe-logs")
    private val RECIPE_FAIL_DIR = File(BASE, "recipe-failures")
    private val recipeStateFile = File(BASE, "recipe-state.json")

    private class RecipeStepFail(val stepNo: Int, val reason: String) : Exception(reason)
    private class RecipeGatePause(val stepNo: Int, val matched: String) : Exception(matched)

    /** recipe 子命令:run <配方文件名> [fromStep] / status。 */
    private fun recipeCommand(tokens: List<String>): String {
        return when (tokens.getOrNull(1)) {
            "run" -> {
                val fileName = tokens.getOrNull(2) ?: return recipeResultJson(
                    2, null, null, "missing recipe file name", null, null, 0L, JSONArray(), null)
                val fromStep = tokens.getOrNull(3)?.toIntOrNull() ?: 1
                runRecipe(fileName, fromStep)
            }
            "status" -> {
                val st = runCatching { JSONObject(recipeStateFile.readText()) }.getOrNull()
                okJson(
                    "state" to (st ?: JSONObject.NULL),
                    "displays" to JSONArray(displays.keys.toList()),
                )
            }
            else -> errorJson("unknown recipe subcommand: ${tokens.getOrNull(1)}")
        }
    }

    private fun recipeResultJson(
        exitCode: Int, recipe: String?, displayId: Int?, error: String?,
        failedStep: Int?, gateStep: Int?, totalMs: Long, steps: JSONArray,
        logPath: String?, screenshot: String? = null, matchedCaptcha: String? = null,
    ): String {
        val o = JSONObject()
            .put("ok", exitCode == 0)
            .put("exitCode", exitCode)
            .put("recipe", recipe ?: JSONObject.NULL)
            .put("displayId", displayId ?: JSONObject.NULL)
            .put("totalMs", totalMs)
            .put("steps", steps)
            .put("logPath", logPath ?: JSONObject.NULL)
        if (error != null) o.put("error", error)
        if (failedStep != null) o.put("failedStep", failedStep)
        if (gateStep != null) o.put("gateStep", gateStep)
        if (screenshot != null) o.put("screenshot", screenshot)
        if (matchedCaptcha != null) o.put("matchedCaptchaText", matchedCaptcha)
        return o.toString()
    }

    /** 一次回放的记账与日志:逐步耗时分类累计,结尾出链路分解(与 v1 日志同口径)。 */
    private class RecipeRun(val name: String, val title: String) {
        val t0 = System.currentTimeMillis()
        val lines = ArrayList<String>()
        var displayId: Int? = null
        var stepNo = 0
        var waitMs = 0L
        var actionMs = 0L
        var treeMs = 0L
        val stepStats = JSONArray()
        fun nowMs() = System.currentTimeMillis() - t0
        fun log(msg: String) {
            lines.add("[%9.3fs] %s".format(nowMs() / 1000.0, msg))
        }
    }

    private fun writeRecipeState(run: RecipeRun, lastStepDone: Int, extra: JSONObject? = null) {
        val st = JSONObject()
            .put("recipe", run.name)
            .put("displayId", run.displayId ?: JSONObject.NULL)
            .put("lastStepDone", lastStepDone)
            .put("atMs", System.currentTimeMillis())
        if (extra != null) {
            val keys = extra.keys()
            while (keys.hasNext()) { val k = keys.next(); st.put(k, extra.get(k)) }
        }
        runCatching { writeTextAtomic(recipeStateFile, st.toString(), "rcp") }
    }

    /** 失败/gate 存证截图:瘦身 JPG 优先,无帧退全图 PNG;返回手机侧路径或 null。 */
    private fun recipeEvidenceShot(run: RecipeRun, stepNo: Int, gate: Boolean): String? {
        val id = run.displayId ?: return null
        RECIPE_FAIL_DIR.mkdirs()
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val base = if (gate) "gate-${run.name}-step$stepNo-$ts"
                   else "${run.name}-step$stepNo-$ts"
        val jpg = runCatching { JSONObject(shotJpeg(listOf("shot", id.toString()))) }.getOrNull()
        if (jpg != null && jpg.optBoolean("ok")) {
            val dest = File(RECIPE_FAIL_DIR, "$base.jpg")
            runCatching {
                File(jpg.optString("path")).copyTo(dest, overwrite = true)
                dest.setReadable(true, false)
                return dest.absolutePath
            }
        }
        val png = runCatching { JSONObject(shotFull(listOf("shotfull", id.toString()))) }.getOrNull()
        if (png != null && png.optBoolean("ok")) {
            val dest = File(RECIPE_FAIL_DIR, "$base.png")
            runCatching {
                File(png.optString("path")).copyTo(dest, overwrite = true)
                dest.setReadable(true, false)
                return dest.absolutePath
            }
        }
        return null
    }

    /** 锚点查找(与 v1 回放器 find_anchor 同语义):精确匹配优先,其次最深、
     * 其次面积最小;返回 (中心x, 中心y, 命中原文)。 */
    private fun findAnchor(root: JSONObject, anchor: String): Triple<Int, Int, String>? {
        var bestScore: Triple<Int, Int, Int>? = null
        var best: Triple<Int, Int, String>? = null
        fun walk(node: JSONObject, depth: Int, ancestorClickable: Boolean) {
            val clickableHere = ancestorClickable || node.optBoolean("clickable")
            for (key in listOf("text", "description")) {
                val cand = nodeStr(node, key)
                // 审计小注 10：子串命中只认自身/祖先 clickable 的节点，防正文误点；精确命中不受限
                if (cand.isNotEmpty() && (anchor == cand || (clickableHere && cand.contains(anchor)))) {
                    val b = node.optJSONArray("bounds")
                    if (b != null && b.length() == 4 && b.optInt(2) > b.optInt(0) && b.optInt(3) > b.optInt(1)) {
                        val area = (b.optInt(2) - b.optInt(0)) * (b.optInt(3) - b.optInt(1))
                        val score = Triple(if (anchor == cand) 1 else 0, depth, -area)
                        val cur = bestScore
                        if (cur == null || score.first > cur.first ||
                            (score.first == cur.first && (score.second > cur.second ||
                                (score.second == cur.second && score.third > cur.third)))) {
                            bestScore = score
                            best = Triple(
                                (b.optInt(0) + b.optInt(2)) / 2,
                                (b.optInt(1) + b.optInt(3)) / 2, cand)
                        }
                    }
                }
            }
            val kids = node.optJSONArray("children") ?: return
            for (i in 0 until kids.length()) {
                kids.optJSONObject(i)?.let { walk(it, depth + 1, clickableHere) }
            }
        }
        val wins = root.optJSONArray("windows") ?: return null
        for (i in 0 until wins.length()) {
            wins.optJSONObject(i)?.optJSONObject("root")?.let { walk(it, 0, false) }
        }
        return best
    }

    /** 引擎内等待块(waitBefore/waitAfter/waitfor/verify 共用);超时抛 RecipeStepFail。 */
    private fun recipeWait(run: RecipeRun, texts: List<String>, timeoutMs: Long, why: String): String {
        val id = run.displayId ?: throw RecipeStepFail(run.stepNo, "等待时还没有会话屏($why)")
        val r = waitForTexts(id, texts, timeoutMs)
        run.waitMs += r.waitedMs
        if (r.matched == null) {
            run.log("    waitfor($why) 超时: ${texts.joinToString("/")} 未出现 (rounds=${r.rounds})")
            throw RecipeStepFail(run.stepNo, "等待超时($why): ${texts.joinToString("/")} 未出现")
        }
        run.log("    waitfor($why) 命中「${r.matched}」 设备侧等 ${r.waitedMs}ms / ${r.rounds} 轮")
        return r.matched
    }

    private fun recipeWaitSpec(run: RecipeRun, spec: JSONObject?, why: String) {
        if (spec == null) return
        val arr = spec.optJSONArray("texts") ?: return
        val texts = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
        if (texts.isEmpty()) return
        recipeWait(run, texts, spec.optLong("timeoutMs", 15_000L), why)
    }

    /** 步骤的岛短标(与逐步调用时 shortLabelWithTarget 同规则);非动作步返回 null。 */
    private fun recipeShortLabel(step: JSONObject): String? = when (step.optString("type")) {
        "open" -> "开屏"
        "close" -> "关屏"
        "launch" -> appLabel(step.optString("package").ifEmpty { null })
            ?.let { fitShort("打开$it") } ?: "打开"
        "tap" -> step.optString("text").ifEmpty { null }
            ?.let { fitShort("点击$it") } ?: "点击"
        "swipe" -> "滑动"
        "type" -> "输入"
        "key" -> "按键"
        else -> null
    }

    /** 执行单步;失败抛 RecipeStepFail,gate 命中验证码抛 RecipeGatePause。 */
    private fun recipeStep(run: RecipeRun, idx: Int, step: JSONObject) {
        run.stepNo = idx
        val typ = step.optString("type")
        val t = System.currentTimeMillis()
        // 日志脱敏:type 步的 text 不进日志(配方文件本身明文,日志只记字数)
        val shown = if (typ == "type" && step.has("text")) {
            JSONObject(step.toString()).put("text", "<${step.optString("text").length}字,已脱敏>")
        } else step
        run.log("step $idx: $typ ${shown.toString().take(160)}")
        val short = recipeShortLabel(step)
        if (short != null) runCatching { islandPulseShort(short, final = false) }
        try {
            if (typ != "gate" && typ != "verify") {
                recipeWaitSpec(run, step.optJSONObject("waitBefore"), "waitBefore")
            }
            val actT = System.currentTimeMillis()
            val wait0 = run.waitMs
            val tree0 = run.treeMs
            when (typ) {
                "open" -> {
                    val (w, h, dpi) = defaultSize()
                    val width = if (step.has("width")) step.optInt("width") else w
                    val height = if (step.has("height")) step.optInt("height") else h
                    val density = if (step.has("dpi")) step.optInt("dpi") else dpi
                    displaySizeError(width, height, density)?.let { throw RecipeStepFail(idx, it) }
                    val ad = AgentDisplay(service, width, height, density, service.displayManager)
                    synchronized(displays) { displays[ad.displayId] = ad }
                    synchronized(sessionLock) { displayOwner[ad.displayId] = currentSession.get() }
                    run.displayId = ad.displayId
                    writeStatus()
                    run.log("    -> display ${ad.displayId} ${width}x$height@$density")
                }
                "close" -> {
                    val id = run.displayId ?: throw RecipeStepFail(idx, "close 时没有会话屏")
                    closeDisplayLocked(id)
                        ?: throw RecipeStepFail(idx, "close 失败: no such display: $id")
                    run.displayId = null
                    writeStatus()
                }
                "launch" -> {
                    val id = run.displayId ?: throw RecipeStepFail(idx, "launch 时没有会话屏")
                    requireDisplay(id)
                    val pkg = step.optString("package")
                    if (pkg.isEmpty()) throw RecipeStepFail(idx, "launch 缺 package")
                    if (step.optBoolean("freshStart")) {
                        // shell 身份可强停其他应用(与电脑侧 adb am force-stop 同路)
                        runCatching {
                            val p = Runtime.getRuntime().exec(arrayOf("am", "force-stop", pkg))
                            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly()
                        }.onFailure { log("recipe freshStart force-stop failed: ${it.message}") }
                        run.log("    freshStart: 已强停 $pkg,按冷启动打开")
                    }
                    muteForDisplay(id, pkg)
                    val code = service.startApp(id, pkg)
                    if (code !in listOf(0, 4)) {
                        val hint = when (code) {
                            1 -> "用户正在主屏用这个 App"
                            2 -> "没有可启动的入口"
                            3 -> "启动出错"
                            7 -> "这个 App 正在另一块虚拟屏上给别的任务用"
                            8 -> "该用户副本不允许"
                            else -> startMeaning(code)
                        }
                        throw RecipeStepFail(idx, "launch $pkg code=$code ($hint)")
                    }
                }
                "waitfor", "verify" -> {
                    val arr = step.optJSONArray("texts")
                    val texts = if (arr == null) emptyList()
                        else (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
                    if (texts.isEmpty()) throw RecipeStepFail(idx, "$typ 缺 texts")
                    recipeWait(run, texts, step.optLong("timeoutMs", 15_000L), typ)
                }
                "tap" -> {
                    val id = run.displayId ?: throw RecipeStepFail(idx, "tap 时没有会话屏")
                    requireDisplay(id)
                    var x: Int? = if (step.has("x")) step.optInt("x") else null
                    var y: Int? = if (step.has("y")) step.optInt("y") else null
                    val anchor = step.optString("text").ifEmpty { null }
                    if (anchor != null) {
                        val treeT = System.currentTimeMillis()
                        val tree = try {
                            fetchTreeJson(id, TREE_WAIT_MS).first
                        } catch (e: TreeException) {
                            throw RecipeStepFail(idx, "锚点「$anchor」取树失败: ${e.message}")
                        }
                        run.treeMs += System.currentTimeMillis() - treeT
                        val hit = findAnchor(tree, anchor)
                        if (hit != null) {
                            x = hit.first; y = hit.second
                            run.log("    锚点「$anchor」命中「${hit.third}」-> ($x,$y)")
                        } else if (x != null && y != null) {
                            run.log("    锚点「$anchor」未找到,退回坐标兜底 ($x,$y)")
                        } else {
                            throw RecipeStepFail(idx, "锚点「$anchor」在当前界面找不到,且无坐标兜底")
                        }
                    }
                    if (x == null || y == null) throw RecipeStepFail(idx, "tap 缺坐标与锚点")
                    if (!service.injectTap(id, x, y)) throw RecipeStepFail(idx, "tap 注入失败")
                }
                "swipe" -> {
                    val id = run.displayId ?: throw RecipeStepFail(idx, "swipe 时没有会话屏")
                    requireDisplay(id)
                    val x1 = step.optInt("x1"); val y1 = step.optInt("y1")
                    val x2 = step.optInt("x2"); val y2 = step.optInt("y2")
                    val dur = step.optLong("durationMs", 300L)
                    val (xs, ys, ts) = strokeArrays(x1, y1, x2, y2, dur)
                    if (!service.injectStroke(id, xs, ys, ts)) throw RecipeStepFail(idx, "swipe 注入失败")
                }
                "type" -> {
                    val id = run.displayId ?: throw RecipeStepFail(idx, "type 时没有会话屏")
                    val text = step.optString("text")
                    val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    val r = runCatching { JSONObject(typeText(id, b64)) }.getOrNull()
                    if (r == null || !r.optBoolean("ok")) {
                        throw RecipeStepFail(idx, "type 失败: ${r?.optString("error") ?: "无返回"}")
                    }
                }
                "key" -> {
                    val id = run.displayId ?: throw RecipeStepFail(idx, "key 时没有会话屏")
                    requireDisplay(id)
                    val name = step.optString("key")
                    val code = keyCodeOf(name) ?: throw RecipeStepFail(idx, "未知按键: $name")
                    if (!service.injectKey(id, code)) throw RecipeStepFail(idx, "key 注入失败")
                }
                "gate" -> {
                    val id = run.displayId ?: throw RecipeStepFail(idx, "gate 时没有会话屏")
                    fun textsOf(k: String): List<String> {
                        val a = step.optJSONArray(k) ?: return emptyList()
                        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }
                    }
                    val okTexts = textsOf("okTexts")
                    val capTexts = textsOf("captchaTexts")
                    val timeoutMs = step.optLong("timeoutMs", 20_000L)
                    val r = waitForTexts(id, okTexts + capTexts, timeoutMs)
                    run.waitMs += r.waitedMs
                    when {
                        r.matched == null -> throw RecipeStepFail(
                            idx, "gate 等待超时: 正常标记 $okTexts 与验证码标记 $capTexts 都未出现")
                        r.matched in okTexts ->
                            run.log("    gate: 命中正常标记「${r.matched}」,跳过人工步 (等 ${r.waitedMs}ms)")
                        r.matched in capTexts -> throw RecipeGatePause(idx, r.matched)
                        else -> throw RecipeStepFail(idx, "gate 命中未分类文字「${r.matched}」")
                    }
                }
                else -> throw RecipeStepFail(idx, "未知步骤类型: $typ")
            }
            // 动作耗时剔除步内等待与取树,三类不重叠(链路分解才对得上总时)
            run.actionMs += (System.currentTimeMillis() - actT) -
                (run.waitMs - wait0) - (run.treeMs - tree0)
            if (typ != "gate" && typ != "verify") {
                recipeWaitSpec(run, step.optJSONObject("waitAfter"), "waitAfter")
            }
            val post = step.optLong("postMs", 0L).coerceIn(0L, RECIPE_WAIT_MAX_MS)
            if (post > 0) Thread.sleep(post)
            val ms = System.currentTimeMillis() - t
            run.log("    ok (${ms}ms)")
            run.stepStats.put(JSONObject().put("n", idx).put("type", typ).put("ms", ms))
        } finally {
            if (short != null) runCatching { islandPulseShort(short, final = true) }
        }
    }

    /**
     * 设备侧回放主流程:读配方 → (续跑时接管状态文件里的屏) → 逐步执行 →
     * 成功/失败/gate 三种收尾都落日志与状态,返回带 exitCode 的结果 JSON。
     * 失败保留虚拟屏现场不关(与 v1 一致,方便人工看)。
     */
    /**
     * 配方名白名单:只留字母数字与 . _ -,其余换成 _;含 ".." 或清洗后为空的
     * 退回 [fallback]。配方名会拼进日志/存证文件路径,不清洗则 JSON 里的
     * name="../../x" 能把文件写到 BASE 之外(路径穿越)。
     */
    private fun sanitizeRecipeName(raw: String, fallback: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.')
        return if (cleaned.isEmpty() || cleaned.contains("..")) fallback else cleaned
    }

    private fun runRecipe(fileName: String, fromStep: Int): String {
        // 配方单例:状态文件/录制账单例,第二条并发配方直接拒,不排队假装能跑。
        synchronized(sessionLock) {
            if (recipeRunning) return recipeResultJson(2, null, null, "已有配方在运行,请等它结束", null, null, 0L, JSONArray(), null)
            recipeRunning = true
        }
        try {
            return runRecipeInner(fileName, fromStep)
        } finally {
            recipeRunning = false
        }
    }

    private fun runRecipeInner(fileName: String, fromStep: Int): String {
        // 文件名参数只认纯文件名:带路径分隔符或 .. 直接拒,不靠 File().name 默默截断
        if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return recipeResultJson(2, null, null, "配方文件名不合法: $fileName",
                null, null, 0L, JSONArray(), null)
        }
        val safeName = File(fileName).name
        val file = File(RECIPE_DIR, safeName)
        if (!file.isFile) {
            return recipeResultJson(2, null, null, "配方文件不存在: ${file.absolutePath}",
                null, null, 0L, JSONArray(), null)
        }
        val recipe = runCatching { JSONObject(file.readText()) }.getOrNull()
            ?: return recipeResultJson(2, null, null, "配方 JSON 解析失败: $safeName",
                null, null, 0L, JSONArray(), null)
        val name = sanitizeRecipeName(
            recipe.optString("name").ifEmpty { safeName.removeSuffix(".json") },
            safeName.removeSuffix(".json"),
        )
        val title = recipe.optString("title").ifEmpty { name }
        val steps = recipe.optJSONArray("steps")
        if (steps == null || steps.length() == 0) {
            return recipeResultJson(2, name, null, "配方没有步骤", null, null, 0L, JSONArray(), null)
        }
        val run = RecipeRun(name, title)
        RECIPE_LOG_DIR.mkdirs()
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val logFile = File(RECIPE_LOG_DIR, "$name-$ts.log")
        fun finish(exitCode: Int, error: String?, failedStep: Int?, gateStep: Int?,
                   screenshot: String?, matchedCaptcha: String?): String {
            val total = run.nowMs()
            val rest = total - run.actionMs - run.waitMs - run.treeMs
            run.log("链路分解(设备侧): 总 ${total}ms | 动作 ${run.actionMs}ms | " +
                "waitfor 等待 ${run.waitMs}ms | 取树 ${run.treeMs}ms | 其余 $rest" + "ms")
            runCatching {
                writeTextAtomic(logFile, run.lines.joinToString("\n") + "\n", "rcp")
                logFile.setReadable(true, false)
            }
            log("recipe $name exit=$exitCode total=${total}ms log=${logFile.absolutePath}")
            return recipeResultJson(exitCode, name, run.displayId, error, failedStep,
                gateStep, total, run.stepStats, logFile.absolutePath, screenshot, matchedCaptcha)
        }
        run.log("配方「$name」共 ${steps.length()} 步,from-step=$fromStep(设备侧回放 v2)")
        if (fromStep > 1) {
            val st = runCatching { JSONObject(recipeStateFile.readText()) }.getOrNull()
            val did = st?.optInt("displayId", -1) ?: -1
            val alive = did > 0 && synchronized(displays) { displays.containsKey(did) }
            if (st == null || st.optString("recipe") != name || !alive) {
                run.log("续跑但找不到可接管的虚拟屏状态,请从第 1 步重跑")
                return finish(2, "续跑但找不到可接管的虚拟屏状态,请从第 1 步重跑",
                    null, null, null, null)
            }
            run.displayId = did
            run.log("续跑:接管已有虚拟屏 display $did(来自状态文件)")
        }
        // 岛语义设为配方标题(粘性);短标逐步顶替,与 v1 逐步调用一致
        runCatching { islandSetStep(title) }
        try {
            for (i in 0 until steps.length()) {
                val idx = i + 1
                if (idx < fromStep) continue
                if (run.nowMs() > RECIPE_TOTAL_MAX_MS) {
                    throw RecipeStepFail(idx, "配方步间总时长超过上限 ${RECIPE_TOTAL_MAX_MS / 1000}s，步间停步（防单线程守护进程被长配方占死；单步执行中不中断）")
                }
                val step = steps.optJSONObject(i)
                    ?: throw RecipeStepFail(idx, "步骤不是 JSON 对象")
                recipeStep(run, idx, step)
                writeRecipeState(run, idx)
            }
        } catch (g: RecipeGatePause) {
            val shot = recipeEvidenceShot(run, g.stepNo, gate = true)
            writeRecipeState(run, g.stepNo - 1, JSONObject()
                .put("gateStep", g.stepNo)
                .put("matchedCaptchaText", g.matched)
                .put("screenshot", shot ?: JSONObject.NULL)
                .put("resumeFromStep", g.stepNo + 1))
            run.log("GATE 暂停:第 ${g.stepNo} 步命中验证码标记「${g.matched}」;" +
                "现场截图=$shot;人工处理后用 --from-step ${g.stepNo + 1} 续跑")
            return finish(42, null, null, g.stepNo, shot, g.matched)
        } catch (e: RecipeStepFail) {
            val shot = recipeEvidenceShot(run, e.stepNo, gate = false)
            run.log("失败:第 ${e.stepNo} 步 ${e.reason};存证截图=$shot")
            return finish(1, e.reason, e.stepNo, null, shot, null)
        } catch (t: Throwable) {
            Log.e(TAG, "recipe run failed", t)
            val shot = recipeEvidenceShot(run, run.stepNo, gate = false)
            run.log("失败:第 ${run.stepNo} 步 未预期异常 ${t.javaClass.simpleName}: ${t.message};存证截图=$shot")
            return finish(1, "${t.javaClass.simpleName}: ${t.message}", run.stepNo, null, shot, null)
        }
        run.log("配方完成 ✅")
        return finish(0, null, null, null, null, null)
    }

    // ---------- 客户端 ----------

    /** recipe 客户端等待上限:配方各步 timeoutMs/waitBefore/waitAfter 总和 + 3 分钟余量,
     * 下限 3 分钟、上限 30 分钟;配方读不到退 10 分钟。 */
    private fun recipeClientTimeoutMs(args: Array<String>): Long {
        val fallback = 600_000L
        if (args.getOrNull(1) != "run") return 20_000L
        val name = args.getOrNull(2) ?: return fallback
        val recipe = runCatching {
            JSONObject(File(File(BASE, "recipes"), File(name).name).readText())
        }.getOrNull() ?: return fallback
        var sum = 0L
        val steps = recipe.optJSONArray("steps") ?: return fallback
        for (i in 0 until steps.length()) {
            val s = steps.optJSONObject(i) ?: continue
            // 与守护进程侧钳制同口径:每项等待最多按 RECIPE_WAIT_MAX_MS 计
            sum += s.optLong("timeoutMs", 0L).coerceIn(0L, RECIPE_WAIT_MAX_MS)
            sum += (s.optJSONObject("waitBefore")?.optLong("timeoutMs", 0L) ?: 0L).coerceIn(0L, RECIPE_WAIT_MAX_MS)
            sum += (s.optJSONObject("waitAfter")?.optLong("timeoutMs", 0L) ?: 0L).coerceIn(0L, RECIPE_WAIT_MAX_MS)
            sum += s.optLong("postMs", 0L).coerceIn(0L, RECIPE_WAIT_MAX_MS) + 5_000L
        }
        return (sum + 180_000L).coerceIn(180_000L, 1_800_000L)
    }

    private fun client(args: Array<String>): Nothing {
        if (args.isEmpty()) {
            System.err.println("usage: MikaCtlMain <command> [args]  (see INTERFACE.md); 'daemon' starts the daemon")
            exitProcess(2)
        }
        BASE.mkdirs(); REQ_DIR.mkdirs(); RESP_DIR.mkdirs()
        val id = "${Process.myPid()}-${System.currentTimeMillis()}"
        val tmp = File(REQ_DIR, "req-$id.tmp")
        tmp.writeText(args.joinToString(" ") + "\n")
        tmp.renameTo(File(REQ_DIR, "req-$id.txt"))
        val respFile = File(RESP_DIR, "resp-$id.txt")
        val timeoutMs = when (args[0]) {
            "tree" -> 20_000L
            "shot", "shotjpg", "shotfull", "shrink" -> 30_000L
            // waitfor 的守护进程侧超时由它自己的参数定,客户端要比它多留余量
            "waitfor" -> (args.getOrNull(3)?.toLongOrNull() ?: 10_000L) + 15_000L
            // recipe 设备侧整条回放:按配方各步超时总和 + 余量放行(读不到配方退 10 分钟)
            "recipe" -> recipeClientTimeoutMs(args)
            else -> 20_000L
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (respFile.exists()) {
                val body = respFile.readText().trim()
                respFile.delete()
                println(body)
                val json = runCatching { JSONObject(body) }.getOrNull()
                // recipe 结果带 exitCode(0/1/42/2):原样透传,电脑侧靠它分 gate/失败
                val code = json?.optInt("exitCode", -1) ?: -1
                if (code >= 0) exitProcess(code)
                exitProcess(if (json?.optBoolean("ok") == true) 0 else 1)
            }
            Thread.sleep(20)
        }
        File(REQ_DIR, "req-$id.txt").delete()
        println(errorJson("timeout waiting for daemon (is it running? see INTERFACE.md)"))
        exitProcess(1)
    }
}
