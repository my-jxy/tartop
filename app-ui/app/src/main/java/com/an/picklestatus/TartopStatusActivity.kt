package com.an.picklestatus

// Pickle 状态（挞控 tartop 结构预留）
// UI 组件直接使用 LiquidDroid 仓库的液态玻璃组件（NiladriHazra/LiquidDroid，Apache-2.0，
// vendor/liquiddroid 内含 LICENSE 与第三方声明），不仿写玻璃效果。

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.liquiddroid.compose.GlassSettings
import dev.liquiddroid.compose.LiquidDroidApp
import dev.liquiddroid.compose.LiquidGlassHost
import dev.liquiddroid.compose.LiquidPane
import dev.liquiddroid.liquid.GlassAppearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 挞控状态项：以后挞控 app 的状态列表直接复用这个结构。 */
data class TartopStatusItem(val name: String, val desc: String, val on: Boolean?, val detail: String)

/** 挞控状态快照。 */
data class TartopStatusSnapshot(val items: List<TartopStatusItem>, val updatedAt: String, val source: String)

class TartopStatusActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val statusFile = File(getExternalFilesDir(null), "status.json")
        setContent { TartopStatusScreen(statusFile) }
    }
}

private fun tartopSocketUp(port: Int): Boolean = try {
    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 700); true }
} catch (e: Exception) { false }

private suspend fun tartopReadSnapshot(file: File): TartopStatusSnapshot = withContext(Dispatchers.IO) {
    var tunnel: Boolean? = null; var api: Boolean? = null
    var daemon: Boolean? = null; var watcher: Boolean? = null
    var daemonPid = 0; var watcherPid = 0; var fresh = false
    try {
        if (file.exists()) {
            val j = JSONObject(file.readText())
            val age = System.currentTimeMillis() / 1000 - j.optLong("ts", 0)
            if (age in -5..15) {
                fresh = true
                tunnel = j.optInt("tunnel", -1) == 1
                api = j.optInt("api", -1) == 1
                daemon = j.optInt("daemon", -1) == 1
                watcher = j.optInt("watcher", -1) == 1
                daemonPid = j.optInt("daemon_pid", 0)
                watcherPid = j.optInt("watcher_pid", 0)
            }
        }
    } catch (e: Exception) { }
    if (!fresh) {
        // 状态文件过期时本地兜底探接口端口，其余如实标未知
        api = tartopSocketUp(18082)
    }
    val fmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)
    TartopStatusSnapshot(
        listOf(
            TartopStatusItem("隧道", "cloudflared · pickle.mybb-jy.top", tunnel, if (tunnel == true) "入口在线" else if (tunnel == false) "入口离线" else "状态未知"),
            TartopStatusItem("接口", "HTTPS 白名单接口 · 127.0.0.1:18082", api, if (api == true) "端口在听" else if (api == false) "端口未听" else "状态未知"),
            TartopStatusItem("挞控守护进程", "手机操控守护进程", daemon, when { daemon == true && daemonPid > 0 -> "pid $daemonPid"; daemon == true -> "运行中"; daemon == false -> "未运行（用时拉起）"; else -> "状态未知" }),
            TartopStatusItem("监听 watcher", "start 触发监听", watcher, when { watcher == true && watcherPid > 0 -> "pid $watcherPid"; watcher == true -> "运行中"; watcher == false -> "未运行"; else -> "状态未知" })
        ),
        fmt.format(Date()),
        if (fresh) "每 3 秒自动刷新 · 只读" else "状态文件过期 · 每 3 秒自动刷新"
    )
}

@Composable
private fun TartopStatusScreen(statusFile: File) {
    var snap by remember { mutableStateOf<TartopStatusSnapshot?>(null) }
    LaunchedEffect(Unit) {
        while (true) { snap = tartopReadSnapshot(statusFile); delay(3000) }
    }
    // LiquidDroid 仓库组件：LiquidDroidApp 提供玻璃主题，LiquidGlassHost 让玻璃折射背景
    LiquidDroidApp(
        settings = GlassSettings(appearance = GlassAppearance.Dark),
        preserveMaterialTheme = false,
    ) {
        LiquidGlassHost(Modifier.fillMaxSize(), backdrop = { TartopBackdrop() }) {
            Column(
                Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Pickle 状态",
                    style = MaterialTheme.typography.headlineLarge.copy(
                        color = Color.White, fontWeight = FontWeight.Bold
                    )
                )
                Text(
                    snap?.let { "更新于 ${it.updatedAt} · ${it.source}" } ?: "检测中…",
                    style = MaterialTheme.typography.bodyMedium.copy(color = Color.White.copy(alpha = 0.8f))
                )
                Spacer(Modifier.height(4.dp))
                val items = snap?.items ?: listOf("隧道", "接口", "挞控守护进程", "监听 watcher")
                    .map { TartopStatusItem(it, "", null, "检测中") }
                items.forEach { TartopStatusPane(it) }
                Spacer(Modifier.weight(1f))
                Text(
                    "只看状态，不做任何操作",
                    style = MaterialTheme.typography.bodySmall.copy(color = Color.White.copy(alpha = 0.6f)),
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
            }
        }
    }
}

/** 背景层：给 LiquidGlassHost 提供可折射的彩色底，玻璃本身由仓库组件渲染。 */
@Composable
private fun TartopBackdrop() {
    Canvas(Modifier.fillMaxSize()) {
        drawRect(Brush.verticalGradient(listOf(Color(0xFF0B3B39), Color(0xFF0E5A4C), Color(0xFF123B5C))))
        drawCircle(Color(0xFF2EE6A8).copy(alpha = 0.55f), radius = size.width * 0.55f, center = Offset(size.width * 0.85f, size.height * 0.08f))
        drawCircle(Color(0xFF37B6FF).copy(alpha = 0.45f), radius = size.width * 0.6f, center = Offset(size.width * 0.05f, size.height * 0.55f))
        drawCircle(Color(0xFFFFD166).copy(alpha = 0.35f), radius = size.width * 0.45f, center = Offset(size.width * 0.9f, size.height * 0.95f))
    }
}

/** 单项状态卡：直接用仓库的 LiquidPane 玻璃面板。 */
@Composable
private fun TartopStatusPane(item: TartopStatusItem) {
    val dot = when (item.on) {
        true -> Color(0xFF2EE6A8); false -> Color(0xFFFF6B6B); null -> Color(0xFFFFD166)
    }
    LiquidPane(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(14.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    item.name,
                    style = MaterialTheme.typography.titleMedium.copy(
                        color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp
                    )
                )
                if (item.desc.isNotEmpty()) Text(
                    item.desc,
                    style = MaterialTheme.typography.bodySmall.copy(color = Color.White.copy(alpha = 0.75f))
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    when (item.on) { true -> "运行中"; false -> "未运行"; null -> "未知" },
                    style = MaterialTheme.typography.titleMedium.copy(color = dot, fontWeight = FontWeight.Bold)
                )
                Text(
                    item.detail,
                    style = MaterialTheme.typography.bodySmall.copy(color = Color.White.copy(alpha = 0.75f))
                )
            }
        }
    }
}
