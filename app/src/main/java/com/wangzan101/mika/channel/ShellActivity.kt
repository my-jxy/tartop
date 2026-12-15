package com.wangzan101.mika.channel

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Face
import top.yukonga.miuix.kmp.icon.symbol.GridView
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 挞控界面壳（阶段 4）：无电脑通道的用户控制台。
 * UI 与 musemask 同套（Miuix 玻璃顶栏 + 悬浮胶囊导航、四页签，参数照 HyperGreeze）。
 * 四页：主页（通道状态总览，读数实时带时间）/ 配对（控制面三选一 + 配对码）/
 * 权限（令牌分级、暂停、吊销、敏感名单）/ 设置（无障碍与保活引导、关于）。
 * 守护进程与通道服务保持无头可运行：壳只是控制台，壳进程被杀不影响通道。
 * 状态读数来自 ChannelStatus 现读（status.json + auth.json + 系统设置），
 * 查不到或过期就明说，不拿缓存冒充实时。
 */
class ShellActivity : ComponentActivity() {

    private var page by mutableStateOf(0)
    private var snap by mutableStateOf<ChannelStatus.Snapshot?>(null)
    private var darkModeIndex by mutableStateOf(0)
    // 光圈样式单选：0 经典光圈 1 沿边跑光（偏好在 island_state，与 IslandService 共读）
    private var glowStyleIndex by mutableStateOf(0)

    // 配对页状态
    private var pairScopeIndex by mutableStateOf(0) // 0 操控 1 只读
    private var pairCode by mutableStateOf("")
    private var pairHint by mutableStateOf("")
    private var customUrl by mutableStateOf("")
    private var customKey by mutableStateOf("")
    private var customHost by mutableStateOf("")
    private var hostedHint by mutableStateOf("")
    private var hostedBusy by mutableStateOf(false)
    // 自填表单展开态：点「选用」只展开表单看/填，不立即切模式；
    // 模式只在点保存（applyCustom）时切换，「使用中」标记始终落在真实模式行。
    private var customExpanded by mutableStateOf(false)

    // 权限页状态
    private var revokeArmed by mutableStateOf(false)
    private var sensPkg by mutableStateOf("")
    private var sensName by mutableStateOf("")

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        darkModeIndex = getSharedPreferences(UI_PREFS, MODE_PRIVATE).getInt(KEY_DARK_MODE, 0)
        glowStyleIndex =
            if (getSharedPreferences("island_state", MODE_PRIVATE).getString("glow_style", "classic") == "edge") 1 else 0
        customUrl = ChannelConfig.controlUrl(this)
        customHost = ChannelConfig.hostname(this)
        page = when (intent?.getStringExtra("shell_page")) {
            "pair" -> 1
            "perm" -> 2
            "settings" -> 3
            else -> 0
        }
        refresh()
        setContent { App() }
    }

    override fun onResume() {
        super.onResume()
        // 自愈：进程被系统回收后粘性服务重启不可靠，壳回到前台时若通道已启用
        // 但服务不在，立即拉起（阶段 4 保活）。
        if (ChannelConfig.isEnabled(this) && !TsnetService.running) {
            TsnetService.start(this)
            BootstrapService.start(this)
        }
        refresh()
    }

    private fun refresh() {
        snap = ChannelStatus.snapshot(this)
    }

    // ---------------- 动作 ----------------

    /**
     * 权限自检门（2026-12-14 小柠檬实测补，评审修复 Chunk B-8 扩到配对页三条
     * 路径）：动作前四项缺哪项明说，不许静默开启后岛不露脸/读不了界面还查不出
     * 原因。缺项时弹窗给「去补齐/仍要继续/取消」，全绿直接执行。
     */
    private fun permissionGate(action: () -> Unit) {
        val missing = ChannelStatus.missingPermissions(ChannelStatus.snapshot(this))
        if (missing.isEmpty()) {
            action()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("权限自检未通过")
            .setMessage(
                "还缺 ${missing.size} 项：${missing.joinToString("、")}。\n" +
                    "缺项会影响岛、光圈、读界面或重启后恢复。可以在设置页逐项补齐。"
            )
            .setPositiveButton("去补齐") { _, _ -> page = 3; refresh() }
            .setNegativeButton("仍要继续") { _, _ -> action() }
            .setNeutralButton("取消", null)
            .show()
        refresh()
    }

    private fun setChannelEnabled(on: Boolean) {
        if (on) permissionGate { doSetChannelEnabled(true) }
        else doSetChannelEnabled(false)
    }

    private fun doSetChannelEnabled(on: Boolean) {
        ChannelConfig.setEnabled(this, on)
        if (on) {
            TsnetService.start(this)
            BootstrapService.start(this)
        } else {
            TsnetService.stop(this)
            BootstrapService.stop(this)
        }
        refresh()
    }

    // 配置变更后必须重启子进程：子进程环境（控制面/钥匙）在拉起时定死，
    // 只 start 已运行的服务不会让子进程换新配置。切控制面必须清 tsnet 状态：
    // 旧状态的节点密钥是向旧控制面注册的，带着换控制面会 NoState + authkey
    // 被忽略/判无效（2026-12-14 模拟器冒烟实测）。
    // 串行切换（评审修复 Chunk B-6）：此前 stopService 后立即删状态+start，
    // stop 是异步的、旧子进程可能回写复活旧状态。改走 TsnetService 串行入口：
    // 运行中置清状态标记+重启子进程，监督循环在子进程退出后清状态再拉起。
    private fun restartChannel() {
        ChannelConfig.setEnabled(this, true)
        TsnetService.requestRestart(this, clearState = true, reason = "shell control-plane switch")
        BootstrapService.start(this)
        refresh()
    }

    private fun applyOfficial() {
        permissionGate { doApplyOfficial() }
    }

    private fun doApplyOfficial() {
        customExpanded = false
        ChannelConfig.setMode(this, ChannelConfig.MODE_OFFICIAL)
        ChannelConfig.save(this, "", "", null)
        restartChannel()
        pairHint = "已切换到官方控制面。登录链接生成后在下方显示，扫码或点开登录 Tailscale 账号。"
    }

    private fun applyCustom() {
        val url = customUrl.trim()
        if (url.isEmpty()) {
            pairHint = "请填写 headscale 地址（https://…）。"
            return
        }
        permissionGate { doApplyCustom(url) }
    }

    private fun doApplyCustom(url: String) {
        customExpanded = false
        ChannelConfig.setMode(this, ChannelConfig.MODE_CUSTOM)
        ChannelConfig.save(this, url, customKey.trim(), customHost.trim().ifEmpty { null })
        restartChannel()
        pairHint = "已保存自填控制面并启动通道。"
    }

    private fun applyHosted() {
        if (hostedBusy) return
        permissionGate { doApplyHosted() }
    }

    private fun doApplyHosted() {
        if (hostedBusy) return
        hostedBusy = true
        hostedHint = "正在生成配对码并向托管服务领取钥匙…"
        val scope = if (pairScopeIndex == 0) "control" else "read"
        val code = ChannelAuth.openPairing(this, scope, ChannelAuth.HOSTED_PAIR_TTL_MS)
        pairCode = code
        if (code.isNotEmpty()) TsnetService.postPairCodeNotification(this, code)
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = HostedProvision.provisionPhone(this@ShellActivity, code)
            runOnUiThread {
                hostedBusy = false
                if (ok) {
                    restartChannel()
                    hostedHint = "入网钥匙已领取，通道启动中。把配对码告诉你的 Muse，完成配对。"
                } else {
                    hostedHint = "托管服务连接失败。配对码已生成，可重试，或改用官方扫码登录。"
                }
                refresh()
            }
        }
    }

    private fun openPairing() {
        val scope = if (pairScopeIndex == 0) "control" else "read"
        pairCode = ChannelAuth.openPairing(this, scope)
        pairHint = "配对码 5 分钟内有效。把 6 位数告诉你的 Muse，校验通过后它会拿到令牌。"
        refresh()
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 通知补齐入口（Chunk B-8）：API>=33 且运行时权限未授时走运行时申请；
     * API<33 无运行时权限、或权限已授但总开关关时，运行时申请弹不出框，
     * 改去应用通知设置页开总开关。
     */
    private fun requestNotifOrSettings() {
        val runtimeGranted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= 33 && !runtimeGranted) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (_: Exception) {
            openAppSettings()
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            openAppSettings()
        }
    }

    private fun requestBatteryExempt() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            openAppSettings()
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
        }
    }

    // ---------------- 界面骨架（照 musemask 参数） ----------------

    @Composable
    private fun App() {
        val mode = when (darkModeIndex) {
            1 -> ColorSchemeMode.Light
            2 -> ColorSchemeMode.Dark
            else -> ColorSchemeMode.System
        }
        MiuixTheme(controller = remember(mode) { ThemeController(mode) }) {
            AppContent()
        }
    }

    @Composable
    private fun AppContent() {
        val surface = MiuixTheme.colorScheme.surface
        val blurActive = remember { isRuntimeShaderSupported() }
        val activeBackdrop = if (blurActive) {
            rememberLayerBackdrop(backgroundColor = surface)
        } else {
            null
        }
        val bandBrush = remember(surface) { GlassTopAppBarDefaults.bandBrush(surface) }
        val density = LocalDensity.current
        val navInset = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
        val barBottomMargin = if (navInset > 0.dp) navInset + 16.dp else 32.dp
        val barClearance = GlassNavigationBarDefaults.Height + barBottomMargin + 16.dp

        // 状态每 5 秒现读一遍（读数带时间戳，过期自会标明）
        LaunchedEffect(Unit) {
            while (true) {
                refresh()
                delay(5_000)
            }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            key(page) {
                val scrollBehavior = MiuixScrollBehavior()
                Scaffold(
                    topBar = {
                        GlassTopAppBar(
                            title = when (page) {
                                1 -> "配对"
                                2 -> "权限"
                                3 -> "设置"
                                else -> "挞控"
                            },
                            expandable = true,
                            progressiveBlur = blurActive,
                            backdrop = activeBackdrop,
                            scrollBehavior = scrollBehavior,
                            bandBrush = bandBrush,
                            actions = {
                                GlassIconButton(onClick = { refresh() }) {
                                    Icon(
                                        painter = rememberSymbolPainter(MiuixIcons.Symbol.Refresh),
                                        contentDescription = "刷新状态",
                                        tint = MiuixTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(28.dp),
                                    )
                                }
                            },
                        )
                    },
                ) { padding ->
                    val layoutDirection = LocalLayoutDirection.current
                    val contentPadding = PaddingValues(
                        start = padding.calculateStartPadding(layoutDirection),
                        top = padding.calculateTopPadding() + 12.dp,
                        end = padding.calculateEndPadding(layoutDirection),
                        bottom = barClearance,
                    )
                    Box(
                        modifier = Modifier.fillMaxSize().then(
                            if (activeBackdrop != null) Modifier.layerBackdrop(activeBackdrop)
                            else Modifier
                        )
                    ) {
                        val mod = Modifier.fillMaxSize()
                            .nestedScroll(scrollBehavior.nestedScrollConnection)
                        when (page) {
                            1 -> PairPage(mod, contentPadding)
                            2 -> PermPage(mod, contentPadding)
                            3 -> SettingsPage(mod, contentPadding)
                            else -> HomePage(mod, contentPadding)
                        }
                    }
                }
            }
            Box(
                modifier = Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = barBottomMargin)
            ) {
                GlassNavigationBar(
                    items = listOf(
                        GlassNavigationItem(
                            icon = MiuixIcons.Symbol.HomeScreen.toImageVector(),
                            label = "主页",
                        ),
                        GlassNavigationItem(
                            icon = MiuixIcons.Symbol.Face.toImageVector(),
                            label = "配对",
                        ),
                        GlassNavigationItem(
                            icon = MiuixIcons.Symbol.GridView.toImageVector(),
                            label = "权限",
                        ),
                        GlassNavigationItem(
                            icon = MiuixIcons.Symbol.Settings.toImageVector(),
                            label = "设置",
                        ),
                    ),
                    selectedIndex = page,
                    onSelect = { index -> page = index },
                    backdrop = activeBackdrop,
                    defaultWindowInsetsPadding = false,
                )
            }
        }
    }

    // ---------------- 共享件 ----------------

    @Composable
    private fun SectionTitle(text: String, first: Boolean = false) {
        SmallTitle(
            text = text,
            insideMargin = PaddingValues(
                start = 16.dp, end = 8.dp,
                top = if (first) 12.dp else 20.dp, bottom = 8.dp,
            ),
        )
    }

    @Composable
    private fun StateDot(state: Int, modifier: Modifier = Modifier) {
        Box(
            modifier = modifier.size(8.dp).background(
                when (state) {
                    0 -> GREEN
                    1 -> RED
                    else -> GREY
                }, CircleShape
            )
        )
    }

    @Composable
    private fun StatusRow(title: String, summary: String, state: Int) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StateDot(state)
            Spacer(Modifier.size(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, fontSize = 16.sp)
                Text(
                    text = summary, fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }

    @Composable
    private fun RowDivider() {
        Box(
            modifier = Modifier.fillMaxWidth().padding(start = 36.dp)
                .height(0.7.dp)
                .background(MiuixTheme.colorScheme.dividerLine)
        )
    }

    // ---------------- 主页 ----------------

    @Composable
    private fun HomePage(modifier: Modifier, padding: PaddingValues) {
        val s = snap
        LazyColumn(modifier = modifier.padding(horizontal = 12.dp), contentPadding = padding) {
            item { StatusHero(s) }
            item { BootstrapBanner(s) }
            item {
                SectionTitle(text = "通道状态", first = true)
                Card {
                    Column {
                        if (s == null) {
                            BasicComponent(title = "正在读取…", summary = "稍等")
                        } else {
                            val freshNote = if (s.statusWrittenAtMs > 0) {
                                "更新于 ${ChannelStatus.relTime(s.statusWrittenAtMs, s.takenAtMs)}" +
                                    if (s.statusFresh) "" else "（已过期）"
                            } else {
                                "暂无状态数据"
                            }
                            StatusRow(
                                "尾网节点",
                                when {
                                    !s.channelEnabled -> "通道未开启"
                                    s.selfIps.isNotEmpty() ->
                                        s.selfIps.joinToString("、") +
                                            if (s.relay.isNotEmpty()) " · 中继 ${s.relay}" else " · 直连"
                                    else -> "暂无尾网地址"
                                },
                                when {
                                    !s.channelEnabled -> 1
                                    !s.statusFresh -> 2
                                    s.nodeOnline -> 0
                                    else -> 1
                                },
                            )
                            RowDivider()
                            StatusRow(
                                "配对",
                                when {
                                    s.paused -> "已暂停（令牌暂时不能用）"
                                    s.tokens.isEmpty() -> "未配对，到「配对」页生成配对码"
                                    else -> "已配对 ${s.tokens.size} 个令牌：" +
                                        s.tokens.joinToString("、") {
                                            (if (it.scope == "control") "操控" else "只读") +
                                                if (it.label.isNotEmpty()) "（${it.label}）" else ""
                                        }
                                },
                                when {
                                    s.paused -> 1
                                    s.tokens.isEmpty() -> 2
                                    else -> 0
                                },
                            )
                            RowDivider()
                            StatusRow(
                                "守护进程",
                                when {
                                    s.daemonAlive -> "运行中，可执行操控"
                                    s.bootstrapRunning -> "自举中：" + when (s.bootstrapLastAction) {
                                        "ping-ok" -> "守护进程已响应"
                                        "adb-connect-failed" -> "无线调试连接失败"
                                        "relaunched" -> "已重新拉起守护进程"
                                        "relaunch-failed" -> "重新拉起失败"
                                        else -> "启动中"
                                    }
                                    else -> "未运行"
                                },
                                if (s.daemonAlive) 0 else 1,
                            )
                            RowDivider()
                            // 权限自检四项（通知/悬浮窗/无障碍/无线调试自授权）：
                            // 缺项红点明说，点行跳设置页逐项补（2026-12-14 补）
                            val permMissing = ChannelStatus.missingPermissions(s)
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { page = 3 }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                StateDot(if (permMissing.isEmpty()) 0 else 1)
                                Spacer(Modifier.size(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(text = "权限自检", fontSize = 16.sp)
                                    Text(
                                        text = if (permMissing.isEmpty()) {
                                            "4/4 已就绪（通知、悬浮窗、无障碍、无线调试自授权）"
                                        } else {
                                            "缺 ${permMissing.size} 项：${permMissing.joinToString("、")}，点此补齐"
                                        },
                                        fontSize = 13.sp,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                            }
                            RowDivider()
                            StatusRow(
                                "最近活动",
                                if (s.lastActivityAtMs > 0) {
                                    "${s.lastActivityDetail} · ${ChannelStatus.relTime(s.lastActivityAtMs, s.takenAtMs)}"
                                } else {
                                    "暂无记录"
                                },
                                if (s.lastActivityAtMs > 0) 0 else 2,
                            )
                            RowDivider()
                            StatusRow("状态更新", freshNote, if (s.statusFresh) 0 else 2)
                        }
                    }
                }
            }
            if (s != null) {
                val missing = mutableListOf<Pair<String, () -> Unit>>()
                if (!s.a11yEnabled) missing.add("开启无障碍" to {
                    openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                })
                if (!s.notifGranted) missing.add("允许通知" to {
                    requestNotifOrSettings()
                })
                if (!s.overlayGranted) missing.add("允许悬浮窗" to {
                    openOverlaySettings()
                })
                if (!s.secureSettingsGranted) missing.add("无线调试自授权" to {
                    openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                })
                if (!s.batteryExempt) missing.add("忽略电池优化" to {
                    requestBatteryExempt()
                })
                if (!s.wirelessDebuggingOn && !s.daemonAlive) missing.add("开启无线调试" to {
                    openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                })
                if (missing.isNotEmpty()) {
                    item {
                        SectionTitle(text = "还差几步")
                        Card {
                            Column(modifier = Modifier.padding(16.dp)) {
                                missing.forEach { (label, act) ->
                                    Button(
                                        onClick = act,
                                        colors = ButtonDefaults.buttonColorsPrimary(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(text = label) }
                                    Spacer(Modifier.height(10.dp))
                                }
                                Text(
                                    text = "这些是系统权限，需在系统设置中开启。完成后返回本页会自动刷新。",
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
                item {
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = { page = 1 },
                            colors = ButtonDefaults.buttonColorsPrimary(),
                            modifier = Modifier.weight(1f),
                        ) { Text(text = "去配对") }
                        Button(
                            onClick = {
                                ChannelAuth.setPaused(this@ShellActivity, !s.paused)
                                refresh()
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(text = if (s.paused) "恢复通道" else "暂停通道") }
                    }
                }
            }
        }
    }

    @Composable
    private fun StatusHero(s: ChannelStatus.Snapshot?) {
        val dark = MiuixTheme.colorScheme.background.luminance() < 0.5f
        val state = s?.overallState ?: 2
        Card(
            colors = CardDefaults.defaultColors(
                color = when (state) {
                    0 -> if (dark) Color(0xFF1A3825) else Color(0xFFDFFAE4)
                    1 -> if (dark) Color(0xFF381D1B) else Color(0xFFFBE9E7)
                    else -> if (dark) Color(0xFF2A2A2A) else Color(0xFFF0F0F0)
                }
            ),
            onClick = { refresh() },
            showIndication = true,
        ) {
            Column(modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp).padding(16.dp, 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StateDot(state, Modifier.size(10.dp))
                    Spacer(Modifier.size(10.dp))
                    Text(
                        text = s?.overallText ?: "正在读取…",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (s == null) {
                        "稍等"
                    } else {
                        "挞控 v${s.versionName} · 节点 ${s.hostname}" +
                            if (s.peerCount > 0) " · 尾网对端 ${s.peersOnline}/${s.peerCount} 在线" else ""
                    },
                    fontSize = 13.sp,
                )
                if (s != null && s.statusWrittenAtMs > 0) {
                    Text(
                        text = "状态更新于 ${ChannelStatus.relTime(s.statusWrittenAtMs, s.takenAtMs)}" +
                            if (s.statusFresh) "" else "（已过期）",
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }

    // ---------------- 配对页 ----------------

    @Composable
    private fun PairPage(modifier: Modifier, padding: PaddingValues) {
        val s = snap
        LazyColumn(modifier = modifier.padding(horizontal = 12.dp), contentPadding = padding) {
            item { BootstrapBanner(s) }
            item {
                SectionTitle(text = "控制面", first = true)
                Card {
                    Column {
                        ModeRow(
                            title = "官方 Tailscale 扫码登录",
                            summary = "用自己的 Tailscale 账号入网，适合海外使用",
                            selected = s?.mode == ChannelConfig.MODE_OFFICIAL,
                            onClick = { applyOfficial() },
                            confirmWhenSelected = "已在使用官方控制面。重新选用会清除登录状态并生成新的登录链接，需要重新扫码登录。",
                        )
                        RowDivider()
                        ModeRow(
                            title = "托管（国内推荐）",
                            summary = "不用注册账号，自动入网；协调服务器在北京，海外使用可能不稳定",
                            selected = s?.mode == ChannelConfig.MODE_HOSTED,
                            onClick = { applyHosted() },
                            confirmWhenSelected = "已在使用托管控制面。重新选用会重新领取钥匙入网，并清除现有入网状态。",
                        )
                        RowDivider()
                        ModeRow(
                            title = "自填 ControlURL",
                            summary = "使用自己的 headscale",
                            selected = s?.mode == ChannelConfig.MODE_CUSTOM,
                            onClick = { customExpanded = true },
                            // 自填行点击只展开表单、不切模式，无需确认。
                            confirmWhenSelected = null,
                        )
                    }
                }
            }
            if (s?.mode == ChannelConfig.MODE_OFFICIAL) {
                item {
                    SectionTitle(text = "官方登录")
                    Card {
                        Column(modifier = Modifier.padding(16.dp)) {
                            if (s.loginUrl.isNotEmpty()) {
                                Text(
                                    text = "扫码或打开链接，用 Tailscale 账号批准这台手机入网。批准后节点自动上线。",
                                    fontSize = 14.sp,
                                )
                                Spacer(Modifier.height(12.dp))
                                QrImage(s.loginUrl)
                                Spacer(Modifier.height(12.dp))
                                Button(
                                    onClick = { openUrl(s.loginUrl) },
                                    colors = ButtonDefaults.buttonColorsPrimary(),
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(text = "打开登录链接") }
                            } else {
                                Text(
                                    text = "登录链接还没生成。确认通道已开启，稍等几秒再刷新；仍没有时检查网络，并重新开启通道。",
                                    fontSize = 14.sp,
                                )
                                Spacer(Modifier.height(12.dp))
                                Button(
                                    onClick = { applyOfficial() },
                                    colors = ButtonDefaults.buttonColorsPrimary(),
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(text = "重新生成登录链接") }
                            }
                        }
                    }
                }
            }
            if (s?.mode == ChannelConfig.MODE_HOSTED) {
                item {
                    SectionTitle(text = "托管入网")
                    Card {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "不用注册账号，手机自动领取钥匙入网。协调服务器在北京，只负责牵线，不传数据；流量端到端加密，协调服务器看不到屏幕内容。\n\n" +
                                    "连接走直连或就近中继，速度不受协调位置影响。海外使用建议选官方扫码登录。",
                                fontSize = 14.sp,
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = { applyHosted() },
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(text = if (hostedBusy) "入网中…" else "生成配对码并入网") }
                            if (hostedHint.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                Text(text = hostedHint, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
            if (s?.mode == ChannelConfig.MODE_CUSTOM || customExpanded) {
                item {
                    SectionTitle(text = "自填控制面")
                    Card {
                        Column(modifier = Modifier.padding(16.dp)) {
                            TextField(
                                value = customUrl,
                                onValueChange = { customUrl = it },
                                label = "headscale 地址（https://…）",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(10.dp))
                            TextField(
                                value = customKey,
                                onValueChange = { customKey = it },
                                label = "预授权密钥（auth key）",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(10.dp))
                            TextField(
                                value = customHost,
                                onValueChange = { customHost = it },
                                label = "节点名",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = { applyCustom() },
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(text = "保存并连接") }
                        }
                    }
                }
            }
            item {
                SectionTitle(text = "配对码")
                Card {
                    Column(modifier = Modifier.padding(16.dp)) {
                        OverlayDropdownPreference(
                            items = listOf("操控（可点按、输入、启动应用）", "只读（只能看界面和截图）"),
                            selectedIndex = pairScopeIndex,
                            title = "授权级别",
                            onSelectedIndexChange = { pairScopeIndex = it },
                        )
                        Spacer(Modifier.height(12.dp))
                        if (pairCode.isNotEmpty() && s?.pairingOpen == true) {
                            Text(
                                text = pairCode.chunked(3).joinToString(" "),
                                fontSize = 40.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.align(Alignment.CenterHorizontally),
                            )
                            val remainS = ((s.pairingExpiresAtMs - s.takenAtMs) / 1000).coerceAtLeast(0)
                            Text(
                                text = "把这 6 位数告诉你的 Muse · ${remainS / 60} 分 ${remainS % 60} 秒后过期",
                                fontSize = 13.sp,
                                modifier = Modifier.align(Alignment.CenterHorizontally),
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = {
                                    ChannelAuth.closePairing(this@ShellActivity)
                                    pairCode = ""
                                    refresh()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(text = "关闭配对") }
                        } else {
                            Button(
                                onClick = { openPairing() },
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(text = "生成配对码") }
                        }
                        if (pairHint.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Text(text = pairHint, fontSize = 13.sp)
                        }
                    }
                }
            }
            item {
                SectionTitle(text = "自建中继")
                Card {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "直连失败时会走 Tailscale 官方中继，国内没有节点，可能偏慢。\n\n" +
                                "可以自己部署 derper（需公网 IP 与域名证书，开放 443 与 UDP 3478），在自建 headscale 中配置 derpMap，再在上方选「自填 ControlURL」填入地址。",
                            fontSize = 14.sp,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun ModeRow(
        title: String,
        summary: String,
        selected: Boolean,
        onClick: () -> Unit,
        confirmWhenSelected: String? = null,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, fontSize = 16.sp)
                Text(
                    text = summary, fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            // 「使用中」误点防护（评审修复 Chunk B-5）：已选中行再点会重走切换
            // 并清登录状态，先弹确认说明后果；未选中行直接选用。
            Button(onClick = {
                if (selected && confirmWhenSelected != null) {
                    android.app.AlertDialog.Builder(this@ShellActivity)
                        .setTitle("已在使用中")
                        .setMessage(confirmWhenSelected)
                        .setPositiveButton("确定继续") { _, _ -> onClick() }
                        .setNegativeButton("取消", null)
                        .show()
                } else {
                    onClick()
                }
            }) { Text(text = if (selected) "使用中" else "选用") }
        }
    }

    /**
     * 引导期明示（评审修复 Chunk B-11）：首次配对完成前（未 pairedOnce 且
     * 零令牌）通道处于引导期，尾网内节点可发起配对；主页与配对页各显一行。
     * 吊销全部后 pairedOnce 保持 true、引导窗口不重开，此时不显示。
     */
    @Composable
    private fun BootstrapBanner(s: ChannelStatus.Snapshot?) {
        if (s == null || s.pairedOnce || s.tokens.isNotEmpty()) return
        Card {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "首次配对前，尾网内节点可发起配对",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "首次配对完成后自动关闭，之后只有持令牌的 Muse 能接入。",
                    fontSize = 13.sp,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    @Composable
    private fun QrImage(content: String) {
        val bmp = remember(content) { qrBitmap(content, 512) }
        if (bmp != null) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Tailscale 登录二维码",
                    modifier = Modifier.size(220.dp).background(Color.White).padding(12.dp),
                )
            }
        }
    }

    private fun qrBitmap(content: String, size: Int): Bitmap? = try {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
        }
        bmp
    } catch (_: Exception) {
        null
    }

    // ---------------- 权限页 ----------------

    @Composable
    private fun PermPage(modifier: Modifier, padding: PaddingValues) {
        val s = snap
        LazyColumn(modifier = modifier.padding(horizontal = 12.dp), contentPadding = padding) {
            item {
                SectionTitle(text = "通道开关", first = true)
                Card {
                    SwitchPreference(
                        checked = s?.paused == true,
                        onCheckedChange = { v ->
                            ChannelAuth.setPaused(this@ShellActivity, v)
                            refresh()
                        },
                        title = "暂停通道",
                        summary = "暂停后所有令牌暂时不能用，重启手机也不会自动恢复；配对不受影响",
                    )
                }
            }
            item {
                SectionTitle(text = "已配对令牌")
                Card {
                    Column {
                        val toks = s?.tokens ?: emptyList()
                        if (toks.isEmpty()) {
                            BasicComponent(
                                title = "暂无令牌",
                                summary = "尚无 Muse 与本机配对",
                            )
                        }
                        toks.forEachIndexed { i, t ->
                            if (i > 0) RowDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = (if (t.scope == "control") "操控" else "只读") +
                                            if (t.label.isNotEmpty()) " · ${t.label}" else "",
                                        fontSize = 16.sp,
                                    )
                                    Text(
                                        text = "令牌 ${t.id} · ${fmtTime(t.createdAtMs)} 配对",
                                        fontSize = 13.sp,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                Button(onClick = {
                                    ChannelAuth.setTokenScope(
                                        this@ShellActivity, t.id,
                                        if (t.scope == "control") "read" else "control"
                                    )
                                    refresh()
                                }) { Text(text = if (t.scope == "control") "降为只读" else "升为操控") }
                                Spacer(Modifier.size(8.dp))
                                Button(onClick = {
                                    ChannelAuth.revoke(this@ShellActivity, t.id)
                                    refresh()
                                }) { Text(text = "吊销") }
                            }
                        }
                        if (toks.isNotEmpty()) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Button(
                                    onClick = {
                                        if (revokeArmed) {
                                            ChannelAuth.revokeAll(this@ShellActivity)
                                            revokeArmed = false
                                            refresh()
                                        } else {
                                            revokeArmed = true
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(text = if (revokeArmed) "再点一次确认吊销全部" else "吊销全部令牌")
                                }
                                if (revokeArmed) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = "吊销后，已配对的 Muse 将无法连接，需重新配对。",
                                        fontSize = 13.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item {
                SectionTitle(text = "敏感应用禁区")
                Card {
                    Column {
                        BasicComponent(
                            title = "银行与支付类应用不许操控",
                            summary = "名单中的应用不允许读取界面、截图或点按",
                        )
                        val entries = ChannelAuth.sensitiveEntries(this@ShellActivity)
                        entries.groupBy { it.group }.forEach { (group, list) ->
                            RowDivider()
                            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                                Text(text = group, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                list.forEach { e ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(text = e.name, fontSize = 14.sp)
                                            Text(
                                                text = e.pkg, fontSize = 12.sp,
                                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            )
                                        }
                                        Button(onClick = {
                                            ChannelAuth.removeSensitive(this@ShellActivity, e.pkg)
                                            refresh()
                                        }) { Text(text = "移除") }
                                    }
                                }
                            }
                        }
                        RowDivider()
                        Column(modifier = Modifier.padding(16.dp)) {
                            TextField(
                                value = sensPkg,
                                onValueChange = { sensPkg = it },
                                label = "包名",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(10.dp))
                            TextField(
                                value = sensName,
                                onValueChange = { sensName = it },
                                label = "应用名（可留空）",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = {
                                    val pkg = sensPkg.trim()
                                    if (pkg.isNotEmpty()) {
                                        ChannelAuth.addSensitive(
                                            this@ShellActivity, pkg, sensName.trim(), "自定义"
                                        )
                                        sensPkg = ""
                                        sensName = ""
                                        refresh()
                                    }
                                },
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(text = "加入禁区") }
                        }
                    }
                }
            }
        }
    }

    private fun glowPrefOn(): Boolean =
        getSharedPreferences("island_state", MODE_PRIVATE).getBoolean("glow_enabled", false)

    private fun toggleGlowFromShell() {
        val i = Intent().setClassName(
            packageName, "com.wangzan101.mika.ui.IslandService",
        ).setAction("com.an.tartop.island.TOGGLE_GLOW")
        runCatching { startForegroundService(i) }
        refresh()
    }

    // ---------------- 设置页 ----------------

    @Composable
    private fun SettingsPage(modifier: Modifier, padding: PaddingValues) {
        val s = snap
        LazyColumn(modifier = modifier.padding(horizontal = 12.dp), contentPadding = padding) {
            item {
                SectionTitle(text = "通道", first = true)
                Card {
                    SwitchPreference(
                        checked = s?.channelEnabled == true,
                        onCheckedChange = { v -> setChannelEnabled(v) },
                        title = "启用无电脑通道",
                        summary = "关闭后尾网连接与守护进程自举停止，重启后不自启",
                    )
                    // 光圈入口（2026-12-15）：岛展开卡动作行上限三个，
                    // 光圈开关在此另设入口，与岛上动作同一 TOGGLE_GLOW 路径。
                    SwitchPreference(
                        checked = glowPrefOn(),
                        onCheckedChange = { toggleGlowFromShell() },
                        title = "操作光圈",
                        summary = "操作时在屏幕边缘显示光圈，岛上也能开关",
                    )
                    // 光圈样式单选（阶段五第 2 步）：写 island_state/glow_style，
                    // IslandService 轮询即时生效；通道暂停时沿边跑光停住变灰。
                    OverlayDropdownPreference(
                        items = listOf("经典光圈", "沿边跑光"),
                        selectedIndex = glowStyleIndex,
                        title = "光圈样式",
                        summary = if (glowStyleIndex == 1) {
                            "蓝色光带沿屏幕边缘跑圈，通道暂停时停住变灰"
                        } else {
                            "整圈流光，操控时常亮"
                        },
                        onSelectedIndexChange = { idx ->
                            glowStyleIndex = idx
                            getSharedPreferences("island_state", MODE_PRIVATE)
                                .edit().putString("glow_style", if (idx == 1) "edge" else "classic").apply()
                        },
                    )
                }
            }
            item {
                SectionTitle(text = "权限自检")
                Card {
                    Column {
                        // 自检汇总：四项全绿才算就绪，缺项红点明说（2026-12-14 补：
                        // 通知权限曾被置未授予致岛不露脸，收尾复核漏查）
                        val permMissing = s?.let { ChannelStatus.missingPermissions(it) } ?: emptyList()
                        StatusRow(
                            "自检结果",
                            if (s == null) {
                                "正在读取…"
                            } else if (permMissing.isEmpty()) {
                                "4/4 已就绪"
                            } else {
                                "缺 ${permMissing.size} 项：${permMissing.joinToString("、")}"
                            },
                            when {
                                s == null -> 2
                                permMissing.isEmpty() -> 0
                                else -> 1
                            },
                        )
                        RowDivider()
                        GuideRow(
                            title = "通知",
                            summary = if (s?.notifGranted == true) "已允许" else "未允许——岛与配对码输入需要通知权限",
                            ok = s?.notifGranted == true,
                            button = "去允许",
                            onClick = { requestNotifOrSettings() },
                        )
                        RowDivider()
                        GuideRow(
                            title = "悬浮窗",
                            summary = if (s?.overlayGranted == true) "已允许" else "未允许——光圈与小窗需要悬浮窗权限",
                            ok = s?.overlayGranted == true,
                            button = "去允许",
                            onClick = { openOverlaySettings() },
                        )
                        RowDivider()
                        GuideRow(
                            title = "无障碍",
                            summary = if (s?.a11yEnabled == true) "已开启" else "未开启——读取界面需要无障碍权限",
                            ok = s?.a11yEnabled == true,
                            button = "去开启",
                            onClick = { openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) },
                        )
                        RowDivider()
                        GuideRow(
                            title = "无线调试自授权",
                            summary = when {
                                s?.secureSettingsGranted == true && s.wirelessDebuggingOn -> "自授权已获取，无线调试已开启"
                                s?.secureSettingsGranted == true -> "自授权已获取，重启后可自动打开无线调试"
                                s?.wirelessDebuggingOn == true -> "无线调试已开启，自授权将在首次自举成功后获取"
                                else -> "未获取——请在开发者选项中开启无线调试，完成首次自举"
                            },
                            ok = s?.secureSettingsGranted == true,
                            button = "去开启",
                            onClick = { openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) },
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Card {
                    Column {
                        GuideRow(
                            title = "电池优化",
                            summary = if (s?.batteryExempt == true) "已忽略优化" else "未忽略——系统可能停止通道",
                            ok = s?.batteryExempt == true,
                            button = "去设置",
                            onClick = { requestBatteryExempt() },
                        )
                        RowDivider()
                        GuideRow(
                            title = "应用设置",
                            summary = "自启动、后台运行等系统开关（位置因品牌而异）",
                            ok = true,
                            button = "打开",
                            onClick = { openAppSettings() },
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Card {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "重启后系统会关闭无线调试。" +
                                if (s?.secureSettingsGranted == true) {
                                    "挞控已获得自动开启无线调试的权限，重启后会自动恢复通道。"
                                } else {
                                    "首次自举成功后，挞控可自动重开无线调试。此前重启后，请在开发者选项中手动开启一次，通道会自动连接。"
                                },
                            fontSize = 14.sp,
                        )
                    }
                }
            }
            item {
                SectionTitle(text = "外观")
                Card {
                    OverlayDropdownPreference(
                        items = listOf("跟随系统", "浅色", "深色"),
                        selectedIndex = darkModeIndex,
                        title = "深色模式",
                        onSelectedIndexChange = { idx ->
                            darkModeIndex = idx
                            getSharedPreferences(UI_PREFS, MODE_PRIVATE)
                                .edit().putInt(KEY_DARK_MODE, idx).apply()
                        },
                    )
                }
            }
            item {
                SectionTitle(text = "关于")
                Card {
                    Column {
                        BasicComponent(
                            title = "挞控",
                            summary = "版本 v${s?.versionName ?: ""}（${s?.versionCode ?: 0}）",
                        )
                        RowDivider()
                        BasicComponent(
                            title = "通道",
                            summary = "尾网直连手机，不经公网中转；操控在虚拟屏运行，不占用主屏",
                        )
                        RowDivider()
                        BasicComponent(
                            title = "桌面图标",
                            summary = "本页是挞控控制台。通道服务在后台独立运行，关闭本页不影响操控",
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun GuideRow(
        title: String,
        summary: String,
        ok: Boolean,
        button: String,
        onClick: () -> Unit,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StateDot(if (ok) 0 else 1)
            Spacer(Modifier.size(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, fontSize = 16.sp)
                Text(
                    text = summary, fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (!ok || title == "应用设置") {
                Button(onClick = onClick) { Text(text = button) }
            }
        }
    }

    private fun fmtTime(ms: Long): String =
        if (ms <= 0) "未知时间" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    companion object {
        private const val UI_PREFS = "shell_ui"
        private const val KEY_DARK_MODE = "dark_mode"
        private val GREEN = Color(0xFF22C55E)
        private val RED = Color(0xFFEF4444)
        private val GREY = Color(0xFF94A3B8)
    }
}
