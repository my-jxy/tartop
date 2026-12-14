package com.wangzan101.mika.channel

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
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

    private fun setChannelEnabled(on: Boolean) {
        if (on) {
            // 权限自检门（2026-12-14 真机实测补）：启用前四项缺哪项明说，
            // 不许静默开启后岛不露脸/读不了界面还查不出原因。
            val missing = ChannelStatus.missingPermissions(ChannelStatus.snapshot(this))
            if (missing.isNotEmpty()) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("权限自检未通过")
                    .setMessage(
                        "还缺 ${missing.size} 项：${missing.joinToString("、")}。\n" +
                            "缺通知岛不露脸，缺悬浮窗光圈与小窗出不来，缺无障碍读不了界面，" +
                            "缺无线调试自授权重启后通道不能自己恢复。\n" +
                            "建议先补齐再开启，也可以仍要开启（自检清单在设置页）。"
                    )
                    .setPositiveButton("去补齐") { _, _ -> page = 3; refresh() }
                    .setNegativeButton("仍要开启") { _, _ -> doSetChannelEnabled(true) }
                    .setNeutralButton("取消", null)
                    .show()
                refresh()
                return
            }
        }
        doSetChannelEnabled(on)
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

    // 配置变更后必须重启服务：子进程环境（控制面/钥匙）在拉起时定死，
    // 只 start 已运行的服务不会让子进程换新配置。
    private fun restartChannel() {
        ChannelConfig.setEnabled(this, true)
        TsnetService.stop(this)
        // 切控制面必须清 tsnet 状态:旧状态的节点密钥是向旧控制面注册的,
        // 带着换控制面会 NoState + authkey 被忽略/判无效,子进程重启循环也恢复不了
        // (2026-12-14 模拟器冒烟实测;配置 API 路径靠 TsnetService.pendingStateClear,
        // 壳直切路径此前漏清)。服务已停、子进程已退出,此时删不会被回写复活。
        java.io.File(filesDir, "channel/tsnet-state").deleteRecursively()
        TsnetService.start(this)
        BootstrapService.start(this)
        refresh()
    }

    private fun applyOfficial() {
        customExpanded = false
        ChannelConfig.setMode(this, ChannelConfig.MODE_OFFICIAL)
        ChannelConfig.save(this, "", "", null)
        restartChannel()
        pairHint = "已切到官方控制面。等几秒后下方会出现登录链接，扫码或点开登录你的 Tailscale 账号。"
    }

    private fun applyCustom() {
        customExpanded = false
        val url = customUrl.trim()
        if (url.isEmpty()) {
            pairHint = "先填你的 headscale 地址（https://…）。"
            return
        }
        ChannelConfig.setMode(this, ChannelConfig.MODE_CUSTOM)
        ChannelConfig.save(this, url, customKey.trim(), customHost.trim().ifEmpty { null })
        restartChannel()
        pairHint = "已保存自填控制面并启动通道。"
    }

    private fun applyHosted() {
        if (hostedBusy) return
        hostedBusy = true
        hostedHint = "正在生成配对码并向托管服务领钥匙…"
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
                    hostedHint = "托管入网钥匙已领到，通道启动中。把上面的配对码告诉你的 Muse 完成配对。"
                } else {
                    hostedHint = "托管服务暂时没通（${HostedProvision.lastResult}）。配对码已生成，可稍后重试，或改用官方扫码登录。"
                }
                refresh()
            }
        }
    }

    private fun openPairing() {
        val scope = if (pairScopeIndex == 0) "control" else "read"
        pairCode = ChannelAuth.openPairing(this, scope)
        pairHint = "配对码 5 分钟内有效。把这 6 位数告诉你的 Muse，它提交校验后拿到令牌。"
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
            item {
                SectionTitle(text = "通道状态", first = true)
                Card {
                    Column {
                        if (s == null) {
                            BasicComponent(title = "正在读取…", summary = "稍等")
                        } else {
                            val freshNote = if (s.statusWrittenAtMs > 0) {
                                "读数更新于 ${ChannelStatus.relTime(s.statusWrittenAtMs, s.takenAtMs)}" +
                                    if (s.statusFresh) "" else "（已过期）"
                            } else {
                                "子进程尚未写出状态"
                            }
                            StatusRow(
                                "尾网节点",
                                when {
                                    !s.channelEnabled -> "通道未开启"
                                    s.selfIps.isNotEmpty() ->
                                        s.selfIps.joinToString("、") +
                                            if (s.relay.isNotEmpty()) " · 中继 ${s.relay}" else " · 直连"
                                    else -> "尚未拿到尾网地址"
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
                                    s.bootstrapRunning -> "自举中（${s.bootstrapLastAction}）"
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
                                            "缺 ${permMissing.size} 项：${permMissing.joinToString("、")}——点这里去补"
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
                                    "暂无（还没有 Muse 经通道发过命令）"
                                },
                                if (s.lastActivityAtMs > 0) 0 else 2,
                            )
                            RowDivider()
                            StatusRow("读数时间", freshNote, if (s.statusFresh) 0 else 2)
                        }
                    }
                }
            }
            if (s != null) {
                val missing = mutableListOf<Pair<String, () -> Unit>>()
                if (!s.a11yEnabled) missing.add("开启无障碍（读界面靠它）" to {
                    openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                })
                if (!s.notifGranted) missing.add("允许通知（配对与保活提醒）" to {
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                })
                if (!s.overlayGranted) missing.add("允许悬浮窗（光圈与小窗靠它）" to {
                    openOverlaySettings()
                })
                if (!s.secureSettingsGranted) missing.add("无线调试自授权（重启后自己恢复通道）" to {
                    openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                })
                if (!s.batteryExempt) missing.add("忽略电池优化（防系统杀通道）" to {
                    requestBatteryExempt()
                })
                if (!s.wirelessDebuggingOn && !s.daemonAlive) missing.add("开启无线调试（守护进程自举）" to {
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
                                    text = "这几步是系统权限，挞控自己开不了，只能带你去设置页点。点完回来会自动刷新。",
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
                        text = "状态读数 ${ChannelStatus.relTime(s.statusWrittenAtMs, s.takenAtMs)}更新" +
                            if (s.statusFresh) "" else "（已过期，通道子进程可能没在跑）",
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
            item {
                SectionTitle(text = "控制面（三选一）", first = true)
                Card {
                    Column {
                        ModeRow(
                            title = "官方 Tailscale 扫码登录",
                            summary = "海外及已有 Tailscale 账号推荐：用你自己的账号入网",
                            selected = s?.mode == ChannelConfig.MODE_OFFICIAL,
                            onClick = { applyOfficial() },
                        )
                        RowDivider()
                        ModeRow(
                            title = "托管（国内推荐）",
                            summary = "不用注册账号，挞控自动入网；协调服务器在北京，海外用可能绕、不稳",
                            selected = s?.mode == ChannelConfig.MODE_HOSTED,
                            onClick = { applyHosted() },
                        )
                        RowDivider()
                        ModeRow(
                            title = "自填 ControlURL",
                            summary = "用你自己的 headscale，进阶选项",
                            selected = s?.mode == ChannelConfig.MODE_CUSTOM,
                            onClick = { customExpanded = true },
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
                                    text = "扫码或点开链接，用你的 Tailscale 账号批准这台手机入网。批准后回到这里，节点会自己上线。",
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
                                    text = "登录链接还没生成。确认通道已开启，等几秒再刷新；一直没有的话检查网络后重开一次通道。",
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
                                text = "托管走挞控在北京的协调服务器，手机自动领钥匙入网，不用注册任何账号。流量端到端加密，协调服务器只管牵线，看不到你的屏幕内容。\n\n" +
                                    "协调在北京不影响速度：真正传数据的路不绕北京——能打洞就直连，打不通走官方中继就近选点。海外用户连北京协调可能绕或不稳，选官方扫码登录更合适。",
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
                SectionTitle(text = "嫌慢？自建中继")
                Card {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "先说清：传数据的路不绕协调服务器。能打洞就直连，打不通走 Tailscale 官方公共 DERP 中继、就近选点，所以选哪个控制面不影响速度。\n\n" +
                                "打洞失败要绕中继时，官方中继在国内没有节点，可能会慢。嫌慢可以自建中继：准备一台有公网 IP 的服务器，部署 derper（开 443 和 UDP 3478、配好域名证书），" +
                                "再用自己的 headscale 把 derpMap 指向这台中继，挞控里选「自填 ControlURL」填你的 headscale 地址即可。",
                            fontSize = 14.sp,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun ModeRow(title: String, summary: String, selected: Boolean, onClick: () -> Unit) {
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
            Button(onClick = onClick) { Text(text = if (selected) "使用中" else "选用") }
        }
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
                                summary = "还没有 Muse 与这台手机配对过",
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
                                        text = "吊销后所有已配对的 Muse 立刻连不上，需要重新配对。",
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
                            summary = "命中名单的应用，通道拒绝读界面、截图与点按，防误操作资金类应用",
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
                                label = "要加入禁区的包名",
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
                        summary = "关掉后尾网连接与守护进程自举都会停，重启手机也不自启",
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
                            summary = if (s?.notifGranted == true) "已允许" else "未允许——岛与配对码输入靠它，缺了岛不露脸",
                            ok = s?.notifGranted == true,
                            button = "去允许",
                            onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        )
                        RowDivider()
                        GuideRow(
                            title = "悬浮窗",
                            summary = if (s?.overlayGranted == true) "已允许" else "未允许——光圈与小窗预览靠它",
                            ok = s?.overlayGranted == true,
                            button = "去允许",
                            onClick = { openOverlaySettings() },
                        )
                        RowDivider()
                        GuideRow(
                            title = "无障碍",
                            summary = if (s?.a11yEnabled == true) "已开启" else "未开启——读界面靠它",
                            ok = s?.a11yEnabled == true,
                            button = "去开启",
                            onClick = { openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) },
                        )
                        RowDivider()
                        GuideRow(
                            title = "无线调试自授权",
                            summary = when {
                                s?.secureSettingsGranted == true && s.wirelessDebuggingOn -> "已拿到自授权，无线调试已开启"
                                s?.secureSettingsGranted == true -> "已拿到自授权，重启后可自己打开无线调试"
                                s?.wirelessDebuggingOn == true -> "无线调试已开，自授权将在首次自举成功后自动拿到"
                                else -> "未拿到——先去开发者选项开一次无线调试完成首次自举"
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
                            summary = if (s?.batteryExempt == true) "已忽略优化" else "未忽略——系统可能杀掉通道",
                            ok = s?.batteryExempt == true,
                            button = "去设置",
                            onClick = { requestBatteryExempt() },
                        )
                        RowDivider()
                        GuideRow(
                            title = "应用设置",
                            summary = "自启动、后台运行等系统开关在这里（各品牌位置不同）",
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
                            text = "重启手机后：无线调试会被系统关掉，这是安卓的系统限制。" +
                                if (s?.secureSettingsGranted == true) {
                                    "挞控已拿到自开无线调试的权限，重启后会自己打开并恢复通道，不用你管。"
                                } else {
                                    "首次自举成功后挞控能自己重开无线调试；在此之前，重启后请到开发者选项里重开一次无线调试，通道会自动接上。"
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
                            summary = "尾网直连手机命令口，不经公网中转；操控在虚拟屏上跑，不占你的主屏",
                        )
                        RowDivider()
                        BasicComponent(
                            title = "桌面图标",
                            summary = "本页就是挞控的控制台。通道服务在后台独立运行，关掉本页不影响操控",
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
