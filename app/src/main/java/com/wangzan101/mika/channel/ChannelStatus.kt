package com.wangzan101.mika.channel

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONObject
import java.io.File

/**
 * 界面壳状态层（阶段 4）：壳进程够不着尾网接口，状态来自三处本机事实——
 * Go 子进程周期写入的 status.json（节点/中继/最近活动，带 written_at_ms）、
 * App 侧 auth.json（令牌/暂停/配对）、服务静态字段与系统设置现读。
 * 读数一律带时间戳；status.json 超过 [STALE_MS] 没更新就标过期，不拿旧值冒充实时。
 */
object ChannelStatus {

    const val STALE_MS = 45_000L

    data class Snapshot(
        val takenAtMs: Long,
        val channelEnabled: Boolean,
        val serviceRunning: Boolean,
        val childAlive: Boolean,
        val restartCount: Int,
        val lastExitCode: Int?,
        // status.json（null = 子进程还没写过或文件损坏）
        val statusWrittenAtMs: Long,
        val backendState: String,
        val selfIps: List<String>,
        val relay: String,
        val nodeOnline: Boolean,
        val peerCount: Int,
        val peersOnline: Int,
        val lastActivityDetail: String,
        val lastActivityAtMs: Long,
        val lastActivityStatus: Int,
        // auth.json
        val paused: Boolean,
        val pairedOnce: Boolean,
        val pairingOpen: Boolean,
        val pairingExpiresAtMs: Long,
        val tokens: List<ChannelAuth.TokenInfo>,
        // 配置与系统现读
        val mode: String,
        val controlUrl: String,
        val hostname: String,
        val loginUrl: String,
        val daemonAlive: Boolean,
        val bootstrapRunning: Boolean,
        val bootstrapLastAction: String,
        val a11yEnabled: Boolean,
        val notifGranted: Boolean,
        val overlayGranted: Boolean,
        val batteryExempt: Boolean,
        val wirelessDebuggingOn: Boolean,
        val secureSettingsGranted: Boolean,
        val versionName: String,
        val versionCode: Long,
    ) {
        /** status.json 是否新鲜（子进程活着且在周期写）。 */
        val statusFresh: Boolean
            get() = statusWrittenAtMs > 0 && takenAtMs - statusWrittenAtMs <= STALE_MS

        /** 通道总状态：0 在线可操控，1 未就绪（有明确原因），2 未知/过期。 */
        val overallState: Int
            get() = when {
                !channelEnabled -> 1
                !serviceRunning || !childAlive -> 1
                !statusFresh -> 2
                paused -> 1
                nodeOnline && daemonAlive -> 0
                else -> 1
            }

        val overallText: String
            get() = when {
                !channelEnabled -> "通道未开启"
                !serviceRunning -> "通道服务未运行"
                !childAlive -> "尾网子进程未运行"
                !statusFresh -> "状态未知（数据已过期）"
                paused -> "已暂停"
                !nodeOnline -> "节点未上线"
                !daemonAlive -> "守护进程未就绪"
                else -> "在线，可操控"
            }
    }

    fun snapshot(ctx: Context): Snapshot {
        val now = System.currentTimeMillis()
        val st = readStatusJson(ctx)
        val auth = ChannelAuth.load(ctx)
        val pairing = auth.optJSONObject("pairing")
        val pi = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        } catch (_: Exception) {
            null
        }
        val pm = ctx.getSystemService(PowerManager::class.java)
        return Snapshot(
            takenAtMs = now,
            channelEnabled = ChannelConfig.isEnabled(ctx),
            serviceRunning = TsnetService.running,
            childAlive = TsnetService.childAlive,
            restartCount = TsnetService.restartCount,
            lastExitCode = TsnetService.lastExitCode,
            statusWrittenAtMs = st?.optLong("written_at_ms", 0) ?: 0,
            backendState = st?.optString("backend_state", "") ?: "",
            selfIps = st?.optJSONArray("self_ips")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            } ?: emptyList(),
            relay = st?.optString("relay", "") ?: "",
            nodeOnline = st?.optBoolean("online", false) ?: false,
            peerCount = st?.optInt("peer_count", 0) ?: 0,
            peersOnline = st?.optJSONArray("peers")?.let { arr ->
                (0 until arr.length()).count { arr.optJSONObject(it)?.optBoolean("online") == true }
            } ?: 0,
            lastActivityDetail = st?.optJSONObject("last_activity")?.optString("detail", "") ?: "",
            lastActivityAtMs = st?.optJSONObject("last_activity")?.optLong("at_ms", 0) ?: 0,
            lastActivityStatus = st?.optJSONObject("last_activity")?.optInt("status", 0) ?: 0,
            paused = auth.optBoolean("paused", false),
            pairedOnce = auth.optBoolean("pairedOnce", false),
            pairingOpen = pairing != null && now <= pairing.optLong("expiresAtMs", 0),
            pairingExpiresAtMs = pairing?.optLong("expiresAtMs", 0) ?: 0,
            tokens = ChannelAuth.tokens(ctx),
            mode = ChannelConfig.mode(ctx),
            controlUrl = ChannelConfig.controlUrl(ctx),
            hostname = ChannelConfig.hostname(ctx),
            loginUrl = loginUrlFromLog(ctx),
            daemonAlive = BootstrapService.daemonAlive,
            bootstrapRunning = BootstrapService.running,
            bootstrapLastAction = BootstrapService.lastAction,
            a11yEnabled = a11yEnabled(ctx),
            notifGranted = notifGranted(ctx),
            overlayGranted = Settings.canDrawOverlays(ctx),
            batteryExempt = pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false,
            wirelessDebuggingOn = try {
                Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) != 0
            } catch (_: Exception) {
                false
            },
            secureSettingsGranted = ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
                PackageManager.PERMISSION_GRANTED,
            versionName = pi?.versionName ?: "",
            versionCode = pi?.longVersionCode ?: 0,
        )
    }

    private fun readStatusJson(ctx: Context): JSONObject? {
        val f = File(File(ctx.filesDir, "channel"), "status.json")
        if (!f.exists()) return null
        return try {
            JSONObject(f.readText())
        } catch (_: Exception) {
            null
        }
    }

    /** 官方控制面交互登录链接：tsnet 打进 tsnet.log，壳把它拎出来供扫码/点开。 */
    fun loginUrlFromLog(ctx: Context): String {
        val f = File(File(ctx.filesDir, "channel"), "tsnet.log")
        if (!f.exists()) return ""
        val urlRe = Regex("""https://login\.tailscale\.com/\S+""")
        return try {
            f.readLines().asReversed().firstNotNullOfOrNull { urlRe.find(it)?.value } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 权限自检四项（2026-12-14 小柠檬实测补：通知权限被置未授予时岛不露脸，
     * 收尾复核漏查通知）：通知、悬浮窗、无障碍、无线调试自授权。
     * 返回缺项中文名清单，空=四项全绿。壳设置页逐项标红给跳转，
     * 通道启用前缺项明说，appstate 同步给 Muse 侧读。
     */
    fun missingPermissions(s: Snapshot): List<String> {
        val out = mutableListOf<String>()
        if (!s.notifGranted) out.add("通知")
        if (!s.overlayGranted) out.add("悬浮窗")
        if (!s.a11yEnabled) out.add("无障碍")
        if (!s.secureSettingsGranted) out.add("无线调试自授权")
        return out
    }

    /**
     * 通知自检（评审修复 Chunk B-8）：API<33 无 POST_NOTIFICATIONS 运行时权限，
     * checkSelfPermission 恒假红——改以通知总开关 areNotificationsEnabled 为准；
     * API>=33 运行时权限已授但总开关关时同样发不出通知，必须判红（此前假绿）。
     */
    fun notifGranted(ctx: Context): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val masterOn = nm?.areNotificationsEnabled() ?: false
        if (Build.VERSION.SDK_INT < 33) return masterOn
        return masterOn &&
            ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * 无障碍自检（评审修复 Chunk B-8）：此前子串 contains(packageName) 会把
     * 包名前缀相同的其它应用服务误判为已开启。改精确组件匹配：逐项 unflatten
     * 后比对包名与服务类名全等（短形 pkg/.a11y.X 由 unflatten 展开）。
     */
    fun a11yEnabled(ctx: Context): Boolean {
        val enabled = Settings.Secure.getString(
            ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val targetClass = "com.wangzan101.mika.a11y.MikaAccessibilityService"
        return enabled.split(':').any { entry ->
            val cn = ComponentName.unflattenFromString(entry.trim()) ?: return@any false
            cn.packageName == ctx.packageName && cn.className == targetClass
        }
    }

    /** 相对时间文案（读数新鲜度用）。 */
    fun relTime(atMs: Long, nowMs: Long): String {
        if (atMs <= 0) return "暂无"
        val d = nowMs - atMs
        return when {
            d < 5_000 -> "刚刚"
            d < 60_000 -> "${d / 1000} 秒前"
            d < 3_600_000 -> "${d / 60_000} 分钟前"
            d < 86_400_000 -> "${d / 3_600_000} 小时前"
            else -> "${d / 86_400_000} 天前"
        }
    }
}
