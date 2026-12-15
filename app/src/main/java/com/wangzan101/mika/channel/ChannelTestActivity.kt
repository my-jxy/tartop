package com.wangzan101.mika.channel

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/**
 * 通道测试/配对入口（阶段 3）：配对码开启、暂停/吊销、无障碍引导都在此页；
 * 正式版将并入主界面设置。intent extras 供 adb 自动化验收：
 *   action=pair-open --es scope control|read   开配对，状态文本回显 6 位码（仅测试入口）
 *   action=pause --ez value true|false
 *   action=revoke
 *   action=pair-notif   发无线调试配对码通知（RemoteInput）
 *   其余 start/stop/bootstrap/pair 同阶段 1/2。
 *
 * 导出面（评审修复 Chunk B-1）：Manifest 加 DUMP 权限门——adb shell 持有
 * DUMP、验收照常；第三方应用拿不到 DUMP、发 Intent 被拒。exported=false
 * 或签名权限都会连 adb shell 一并拒掉，故不用（取舍见 Manifest 注释）。
 */
class ChannelTestActivity : Activity() {

    private lateinit var statusTv: TextView
    private var lastPairCode: String = ""

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent.getStringExtra("action") ?: "status"
        ChannelConfig.save(
            this,
            intent.getStringExtra("controlurl"),
            intent.getStringExtra("authkey"),
            intent.getStringExtra("hostname"),
        )
        when (action) {
            "start" -> {
                ChannelConfig.setEnabled(this, true)
                TsnetService.start(this)
            }
            "stop" -> {
                ChannelConfig.setEnabled(this, false)
                TsnetService.stop(this)
            }
            "pair" -> {
                val code = intent.getStringExtra("pairingcode") ?: ""
                val host = intent.getStringExtra("pairhost")
                val port = intent.getIntExtra("pairport", -1)
                BootstrapService.startPair(this, code, host, port)
            }
            "bootstrap" -> {
                ChannelConfig.setEnabled(this, true)
                TsnetService.start(this)
                BootstrapService.start(this)
            }
            "bootstrap-stop" -> BootstrapService.stop(this)
            "pair-open" -> {
                lastPairCode = ChannelAuth.openPairing(this, intent.getStringExtra("scope") ?: "control")
            }
            "mode-official" -> {
                ChannelConfig.setMode(this, ChannelConfig.MODE_OFFICIAL)
                ChannelConfig.save(this, "", "", null)
                ChannelConfig.setEnabled(this, true)
                TsnetService.start(this)
            }
            "mode-custom" -> ChannelConfig.setMode(this, ChannelConfig.MODE_CUSTOM)
            "hosted-pair" -> {
                lastPairCode = ChannelAuth.openPairing(this, intent.getStringExtra("scope") ?: "control")
                val code = lastPairCode
                Thread {
                    if (HostedProvision.provisionPhone(this, code)) {
                        ChannelConfig.setEnabled(this, true)
                        TsnetService.start(this)
                        BootstrapService.start(this)
                    }
                }.start()
            }
            "pause" -> ChannelAuth.setPaused(this, intent.getBooleanExtra("value", true))
            "revoke" -> ChannelAuth.revokeAll(this)
            "pair-notif" -> PairInputReceiver.postPairNotification(this)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        fun btn(text: String, onClick: () -> Unit) {
            root.addView(Button(this).apply {
                this.text = text
                setOnClickListener { onClick(); refreshStatus(action) }
            })
        }
        btn("开启配对（操控级别）") { lastPairCode = ChannelAuth.openPairing(this, "control") }
        btn("开启配对（只读级别）") { lastPairCode = ChannelAuth.openPairing(this, "read") }
        root.addView(TextView(this).apply {
            textSize = 14f
            text = "控制面（三选一）"
        })
        btn("官方 Tailscale 扫码登录（默认）") {
            ChannelConfig.setMode(this, ChannelConfig.MODE_OFFICIAL)
            ChannelConfig.save(this, "", "", null)
            ChannelConfig.setEnabled(this, true)
            TsnetService.start(this)
        }
        btn("托管（国内推荐）·配对入网") {
            lastPairCode = ChannelAuth.openPairing(this, "control")
            val code = lastPairCode
            Thread {
                if (HostedProvision.provisionPhone(this, code)) {
                    ChannelConfig.setEnabled(this, true)
                    TsnetService.start(this)
                    BootstrapService.start(this)
                }
            }.start()
        }
        btn("自填 ControlURL") { ChannelConfig.setMode(this, ChannelConfig.MODE_CUSTOM) }
        root.addView(TextView(this).apply {
            textSize = 13f
            text = "直连失败时会走 Tailscale 官方中继，国内没有节点，可能偏慢。\n" +
                "可以自己部署 derper（需公网 IP 与域名证书，开放 443 与 UDP 3478），" +
                "在自建 headscale 中配置 derpMap，再选「自填 ControlURL」填入地址。"
        })
        btn("暂停通道") { ChannelAuth.setPaused(this, true) }
        btn("恢复通道") { ChannelAuth.setPaused(this, false) }
        btn("吊销全部令牌") { ChannelAuth.revokeAll(this) }
        btn("无线调试配对码通知") { PairInputReceiver.postPairNotification(this) }
        btn("打开无障碍设置") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        statusTv = TextView(this).apply { textSize = 13f }
        root.addView(statusTv)
        setContentView(ScrollView(this).apply { addView(root) })
        refreshStatus(action)
    }

    private fun refreshStatus(action: String) {
        statusTv.text = statusText(action)
    }

    private fun a11yEnabled(): Boolean = ChannelStatus.a11yEnabled(this)

    /** 官方控制面交互登录：tsnet 把登录链接打进 tsnet.log，状态页把它拎出来供扫码/点开。 */
    private fun loginUrlFromLog(): String {
        val f = File(File(filesDir, "channel"), "tsnet.log")
        if (!f.exists()) return ""
        val urlRe = Regex("""https://login\.tailscale\.com/\S+""")
        return f.readLines().asReversed().firstNotNullOfOrNull { urlRe.find(it)?.value } ?: ""
    }

    private fun statusText(action: String): String {
        val sb = StringBuilder()
        sb.appendLine("action=$action")
        sb.appendLine("pairCode=$lastPairCode")
        sb.appendLine("pairingOpen=${ChannelAuth.pairingOpen(this)}")
        sb.appendLine("paused=${ChannelAuth.isPaused(this)}")
        val toks = ChannelAuth.tokens(this)
        sb.appendLine("tokenCount=${toks.size}")
        toks.forEach { sb.appendLine("token id=${it.id} scope=${it.scope} label=${it.label}") }
        sb.appendLine("a11yEnabled=${a11yEnabled()}")
        if (!a11yEnabled()) {
            sb.appendLine("无障碍未开启——读取界面与截图需要此权限。点「打开无障碍设置」，找到挞控并开启。")
        }
        sb.appendLine("enabled=${ChannelConfig.isEnabled(this)}")
        sb.appendLine("serviceRunning=${TsnetService.running}")
        sb.appendLine("childAlive=${TsnetService.childAlive}")
        sb.appendLine("restartCount=${TsnetService.restartCount}")
        sb.appendLine("lastExitCode=${TsnetService.lastExitCode}")
        sb.appendLine("controlUrl=${ChannelConfig.controlUrl(this)}")
        sb.appendLine("mode=${ChannelConfig.mode(this)}")
        sb.appendLine("deviceId=${ChannelConfig.deviceId(this)}")
        sb.appendLine("provisionResult=${HostedProvision.lastResult}")
        sb.appendLine("loginUrl=${loginUrlFromLog()}")
        sb.appendLine("hostname=${ChannelConfig.hostname(this)}")
        sb.appendLine("authKeySet=${ChannelConfig.authKey(this).isNotEmpty()}")
        sb.appendLine("bootstrapRunning=${BootstrapService.running}")
        sb.appendLine("daemonAlive=${BootstrapService.daemonAlive}")
        sb.appendLine("bootstrapLastAction=${BootstrapService.lastAction}")
        sb.appendLine("relaunchCount=${BootstrapService.relaunchCount}")
        sb.appendLine("pairResult=${AdbBootstrap.lastPairResult}")
        sb.appendLine("connectResult=${AdbBootstrap.lastConnectResult}")
        sb.appendLine("shellResult=${AdbBootstrap.lastShellResult}")
        sb.appendLine("nativeLibDir=${applicationInfo.nativeLibraryDir}")
        sb.appendLine("--- tsnet.log tail ---")
        val f = File(File(filesDir, "channel"), "tsnet.log")
        if (f.exists()) {
            val lines = f.readLines()
            sb.append(lines.takeLast(40).joinToString("\n"))
        } else {
            sb.append("(no log yet)")
        }
        return sb.toString()
    }
}
