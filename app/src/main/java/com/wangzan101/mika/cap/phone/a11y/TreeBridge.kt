package com.wangzan101.mika.cap.phone.a11y

import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import com.wangzan101.mika.cap.phone.shell.ScreenInspect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import org.json.JSONObject
import java.io.File

/**
 * tree 文件桥:守护进程(MikaCtl,shell 身份)要读某块屏的无障碍 UI 树时,把请求写进
 * App 专属外部目录的 bridge/tree-request.json;无障碍服务在本进程内走查对应屏的窗口树
 * (经 [ScreenInspect.captureForDisplay],与旧巡检同一套字段口径和上限),把结果
 * tree-<displayId>.json/.txt 原子写回同目录,守护进程取走后同步到 /data/local/tmp/mikaop。
 *
 * 这条路代替原先守护进程另起 app_process 跑 ScreenInspectMain、用 UiAutomation 连接的做法:
 * 在 HyperOS 4 / Android 17 上那个子进程连接后约 0.5 秒被系统 SIGKILL、无任何输出;
 * 无障碍服务是 Mika 在产线里一直用的读屏路径,稳定得多。
 *
 * 空闲开销:只有一个 FileObserver 盯桥目录,外加自适应兜底存在性检查
 * (FUSE 上 inotify 不一定可靠):最近 2 分钟内有过请求时每 100ms 查一次
 * (智能体连着读树的时段,漏事件也只多等约 50ms),久无请求降到每 500ms
 * 一次(只做一次 stat,不读屏、不查系统状态);只有请求到达时才走查一次。
 * 服务连接/断开时在同目录维护 a11y-status.json,守护进程据此在服务未启用时快速报错。
 */
object TreeBridge {
    private const val TAG = "MikaTreeBridge"
    private const val REQUEST_NAME = "tree-request.json"
    private const val STATUS_NAME = "a11y-status.json"
    /** 兜底轮询:活跃窗内 100ms(漏事件平均多等约 50ms),久空闲 500ms 省电。 */
    private const val FAST_POLL_MS = 100L
    private const val IDLE_POLL_MS = 500L
    private const val FAST_WINDOW_MS = 120_000L

    /** 服务刚连上时可能撞见上一轮残留的请求:超过这个岁数的不再处理(守护进程早已超时放弃)。 */
    private const val STALE_REQUEST_MS = 60_000L

    /** 启用本服务所需的确切组件名(拼进 enabled_accessibility_services 设置项)。 */
    const val COMPONENT = "com.an.tartop/com.wangzan101.mika.a11y.MikaAccessibilityService"

    // 结果 JSON 不再 prettyPrint:整树缩进排版让文件涨数倍,写盘/守护进程
    // 整串重读/解析都跟着慢;人读有 .txt/.compact.txt,JSON 只给机器解析。
    private val compactJson = Json

    /** 最近一次处理请求的时刻(自适应轮询的活跃窗判定)。 */
    @Volatile private var lastActivityMs = 0L

    @Volatile private var service: ScreenAccessibility? = null
    @Volatile private var bridgeDir: File? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var observer: FileObserver? = null

    fun start(svc: ScreenAccessibility) {
        if (service != null) {
            Log.i(TAG, "start ignored: bridge already running, dir=" + bridgeDir?.absolutePath)
            return
        }
        val ext = runCatching { svc.getExternalFilesDir(null) }.getOrNull()
        if (ext == null) {
            Log.w(TAG, "external files dir unavailable; tree bridge disabled")
            return
        }
        val dir = File(ext, "bridge").apply { mkdirs() }
        service = svc
        bridgeDir = dir
        writeStatus(dir, enabled = true)
        val t = HandlerThread("mika-tree-bridge").apply { start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        // 兜底:FUSE 上 FileObserver 可能漏事件,低频查一次请求文件在不在;服务停了就退出循环。
        // 先挂轮询再挂观察者:观察者建不起来也不能把整座桥带走,光轮询一条就够用。
        lastActivityMs = System.currentTimeMillis()
        h.post(object : Runnable {
            private var first = true
            override fun run() {
                if (service == null) return
                if (first) {
                    first = false
                    Log.i(TAG, "fallback poll alive: dir=" + dir.absolutePath)
                }
                handleRequest()
                val active = System.currentTimeMillis() - lastActivityMs < FAST_WINDOW_MS
                h.postDelayed(this, if (active) FAST_POLL_MS else IDLE_POLL_MS)
            }
        })
        runCatching {
            observer = object : FileObserver(dir, FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == REQUEST_NAME) h.post { handleRequest() }
                }
            }.apply { startWatching() }
        }.onFailure { Log.e(TAG, "file observer failed; fallback poll only", it) }
        Log.i(TAG, "tree bridge started: dir=" + dir.absolutePath + " pid=" + Process.myPid() + " uid=" + Process.myUid())
    }

    fun stop(svc: ScreenAccessibility) {
        if (service !== svc) return
        val dir = bridgeDir
        service = null
        bridgeDir = null
        runCatching { observer?.stopWatching() }
        observer = null
        handler?.removeCallbacksAndMessages(null)
        handler = null
        thread?.quitSafely()
        thread = null
        // 状态文件只改成 enabled:false、永不删除:进程被系统杀掉没机会跑到这里时,文件里
        // 留着旧 pid,守护进程靠 /proc 校验识破;文件凭空消失只会是外部清数据,不该是桥自己。
        val statusDir = dir ?: runCatching { svc.getExternalFilesDir(null)?.let { File(it, "bridge") } }.getOrNull()
        if (statusDir != null) writeStatus(statusDir, enabled = false)
        Log.i(TAG, "tree bridge stopped: statusDir=" + statusDir?.absolutePath)
    }

    /** 只在桥线程上跑(FileObserver 事件与兜底检查都投递到同一条 HandlerThread,天然串行)。 */
    private fun handleRequest() {
        val svc = service ?: return
        val dir = bridgeDir ?: return
        val reqFile = File(dir, REQUEST_NAME)
        if (!reqFile.exists()) return
        lastActivityMs = System.currentTimeMillis()
        Log.i(TAG, "request detected: path=" + reqFile.absolutePath + " size=" + reqFile.length() + " modified=" + reqFile.lastModified())
        val text = try {
            reqFile.readText()
        } catch (t: Throwable) {
            // 读不到就无从知道请求号/屏号,写不出对得上的结果文件;异常打全,真机看 logcat 即可定性
            Log.e(TAG, "read request failed: " + reqFile.absolutePath, t)
            return
        }
        val req = try {
            JSONObject(text)
        } catch (t: Throwable) {
            Log.e(TAG, "parse request failed: text=" + text.take(200), t)
            deleteRequest(reqFile)
            return
        }
        val requestId = req.optString("requestId", "")
        val displayId = req.optInt("displayId", -1)
        val requestedAt = req.optLong("requestedAtMs", 0L)
        val ageMs = System.currentTimeMillis() - requestedAt
        Log.i(TAG, "handling request: requestId=$requestId displayId=$displayId ageMs=$ageMs")
        // 桥心跳:开始处理即刷新状态时间戳,守护进程侧可区分「桥忙」与「桥死」
        // (2026-12-16 并行化;重应用走查可达十余秒,心跳在=活着在干活)。
        writeStatus(dir, enabled = true)
        if (requestId.isEmpty() || displayId < 0 || ageMs > STALE_REQUEST_MS) {
            Log.w(TAG, "drop invalid/stale request: requestId=$requestId displayId=$displayId ageMs=$ageMs")
            deleteRequest(reqFile)
            return
        }
        // 先删请求文件再走查:走查期间到的新请求不会被本次清理误删(守护进程串行发请求,不会并发)
        deleteRequest(reqFile)
        // 输入动作请求(中文输入修复):守护进程的 Ctrl+V 粘贴在部分 Compose
        // 搜索框落不进去,改走无障碍的 ACTION_PASTE / ACTION_SET_TEXT,
        // 直接对焦点输入节点动手,不依赖键盘焦点与按键处理。
        val action = req.optString("action", "tree")
        if (action != "tree") {
            val result = try {
                handleInputAction(svc, displayId, requestId, action, req.optString("text", ""), req.optBoolean("replace", false))
            } catch (t: Throwable) {
                Log.e(TAG, "input action failed: action=$action displayId=$displayId", t)
                inputResult(displayId, requestId, action, ok = false, code = "action_failed", textAfter = null, isPassword = false)
            }
            writeResult(dir, displayId, result)
            return
        }
        val result = try {
            val captureStartMs = System.currentTimeMillis()
            val windows = svc.windowsOn(displayId)
            val capture = ScreenInspect.captureForDisplay(displayId, windows)
            val captureMs = System.currentTimeMillis() - captureStartMs
            val nodeCount = (capture["node_count"] as? JsonPrimitive)?.intOrNull ?: -1
            Log.i(TAG, "capture done: displayId=$displayId windows=" + windows.size + " nodes=$nodeCount captureMs=$captureMs")
            if (windows.isEmpty()) {
                errorResult(displayId, requestId, "no_windows")
            } else {
                JsonObject(
                    capture + mapOf(
                        "request_id" to JsonPrimitive(requestId),
                        "captured_at_ms" to JsonPrimitive(System.currentTimeMillis()),
                        "capture_ms" to JsonPrimitive(captureMs),
                    ),
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "capture failed for display $displayId", t)
            errorResult(displayId, requestId, "capture_failed")
        }
        writeResult(dir, displayId, result)
    }

    /** 在指定屏上找焦点输入节点:先 findFocus,找不到再走查 isFocused&&isEditable。 */
    private fun findFocusedInput(svc: ScreenAccessibility, displayId: Int): android.view.accessibility.AccessibilityNodeInfo? {
        for (w in svc.windowsOn(displayId)) {
            val root = w.root ?: continue
            val focused = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null) return focused
            val found = findFocusedEditable(root)
            if (found != null) return found
        }
        return null
    }

    private fun findFocusedEditable(node: android.view.accessibility.AccessibilityNodeInfo): android.view.accessibility.AccessibilityNodeInfo? {
        if (node.isFocused && node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFocusedEditable(child)
            if (found != null) return found
        }
        return null
    }

    /** 找屏上第一个可编辑节点(焦点获取用):优先带搜索提示的,其次任意 editable。 */
    private fun findEditable(svc: ScreenAccessibility, displayId: Int): android.view.accessibility.AccessibilityNodeInfo? {
        var first: android.view.accessibility.AccessibilityNodeInfo? = null
        fun walk(node: android.view.accessibility.AccessibilityNodeInfo): android.view.accessibility.AccessibilityNodeInfo? {
            if (node.isEditable && node.isVisibleToUser) {
                val hint = (node.hintText?.toString() ?: "") + (node.text?.toString() ?: "")
                if (hint.contains("搜索") || hint.contains("Search", ignoreCase = true)) return node
                if (first == null) first = node
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)?.let { return it }
            }
            return null
        }
        for (w in svc.windowsOn(displayId)) {
            val root = w.root ?: continue
            walk(root)?.let { return it }
        }
        return first
    }

    /** 节点真实文本：空 EditText 的无障碍 text 会回 hint 文本（plain
     *  EditText+hint 实测：空密码框回 hint「password」长度 8），直接
     *  当框内文本会把基线抓错、setText 拼接还会把 hint 写进框里。
     *  isShowingHintText 为真时真实文本为空串。 */
    private fun effectiveText(node: android.view.accessibility.AccessibilityNodeInfo?): String? {
        if (node == null) return null
        if (node.isShowingHintText) return ""
        return node.text?.toString() ?: ""
    }

    private fun handleInputAction(
        svc: ScreenAccessibility,
        displayId: Int,
        requestId: String,
        action: String,
        text: String,
        replaceAll: Boolean = false,
    ): JsonObject {
        if (action == "focusEditable") {
            val target = findEditable(svc, displayId)
                ?: return inputResult(displayId, requestId, action, ok = false, code = "no_editable", textAfter = null, isPassword = false)
            val focused = target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
            val clicked = target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            // 焦点注册到无障碍树有延迟(SearchView 实测 >120ms),轮询等它落地
            var after: android.view.accessibility.AccessibilityNodeInfo? = null
            for (i in 0 until 6) {
                Thread.sleep(150)
                after = findFocusedInput(svc, displayId)
                if (after != null) break
            }
            Log.i(TAG, "focusEditable: focus=$focused click=$clicked focusedNow=${after != null}")
            val rect = android.graphics.Rect()
            target.getBoundsInScreen(rect)
            return inputResult(
                displayId, requestId, action,
                ok = after != null, code = if (after != null) "ok" else "focus_failed",
                textAfter = effectiveText(after), isPassword = after?.isPassword ?: false,
                bounds = listOf(rect.left, rect.top, rect.right, rect.bottom),
            )
        }
        var node = findFocusedInput(svc, displayId)
        if (node == null) {
            // 焦点刚切换时树里可能还没注册,短暂轮询再判无焦点
            for (i in 0 until 3) {
                Thread.sleep(150)
                node = findFocusedInput(svc, displayId)
                if (node != null) break
            }
        }
        if (node == null && action == "setTextFocused") {
            // 设文本不要求焦点:焦点注册慢时(SearchView 实测)直接对
            // 可编辑节点 ACTION_SET_TEXT,免得中文输入卡在等焦点
            node = findEditable(svc, displayId)
        }
        node ?: return inputResult(displayId, requestId, action, ok = false, code = "no_focused_input", textAfter = null, isPassword = false)
        val isPassword = node.isPassword
        val ok = when (action) {
            "pasteFocused" -> node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE)
            "setTextFocused" -> {
                // 复审修复：密码框跳过 setText。node.text 是圆点串，拼接写回
                // 会变成字面「•••新文本」或整段覆盖已有密码，且回读无法验
                // 落地。返回 password_skip_settext 让守护进程改走粘贴路。
                if (isPassword) {
                    Log.i(TAG, "input action skipped: action=$action code=password_skip_settext")
                    return inputResult(displayId, requestId, action, ok = false, code = "password_skip_settext", textAfter = null, isPassword = true)
                }
                val current = effectiveText(node) ?: ""
                val selStart = node.textSelectionStart
                val selEnd = node.textSelectionEnd
                // replace=true:整段替换(ASCII 直输丢字后框里是残字,追加会叠错)
                val newText = if (replaceAll) {
                    text
                } else if (selStart in 0..current.length && selEnd in selStart..current.length) {
                    current.substring(0, selStart) + text + current.substring(selEnd)
                } else {
                    current + text
                }
                val args = android.os.Bundle().apply {
                    putCharSequence(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        newText,
                    )
                }
                node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            "focusedText" -> true
            else -> return inputResult(displayId, requestId, action, ok = false, code = "unknown_action", textAfter = null, isPassword = isPassword)
        }
        // 动作后重找节点读回文本作落地证据(原节点可能已失效);
        // 对未聚焦可编辑节点设文本时焦点节点仍为空,回退读可编辑节点
        Thread.sleep(120)
        val after = findFocusedInput(svc, displayId) ?: findEditable(svc, displayId)
        // 空输入框真实文本为空（节点 text 为 null 或回 hint 文本，
        // 见 effectiveText）：节点在场即长度 0，不能报 null 让守护
        // 进程误判「密码框长度读不到」（模拟器 Wi-Fi 密码框实测：
        // 空框 focusedText 回 textAfterLen=null）。
        val textAfter = effectiveText(after)
        Log.i(TAG, "input action done: action=$action ok=$ok textAfterLen=${textAfter?.length}")
        return inputResult(displayId, requestId, action, ok = ok, code = if (ok) "ok" else "perform_failed", textAfter = textAfter, isPassword = isPassword)
    }

    private fun inputResult(
        displayId: Int,
        requestId: String,
        action: String,
        ok: Boolean,
        code: String,
        textAfter: String?,
        isPassword: Boolean,
        bounds: List<Int>? = null,
    ): JsonObject = JsonObject(
        buildMap {
            put("status", JsonPrimitive("ok"))
            put("code", JsonPrimitive(code))
            put("display_id", JsonPrimitive(displayId))
            put("request_id", JsonPrimitive(requestId))
            put("captured_at_ms", JsonPrimitive(System.currentTimeMillis()))
            put("action", JsonPrimitive(action))
            put("ok", JsonPrimitive(ok))
            put("is_password", JsonPrimitive(isPassword))
            // 复审修复：密码框不回传 text_after 明文（圆点串也不回），只给长度；
            // 非密码框 text_after 是落地证据，守护进程读完即擦除结果文件（见 MikaCtl）。
            if (textAfter != null && !isPassword) put("text_after", JsonPrimitive(textAfter))
            if (textAfter != null) put("text_after_len", JsonPrimitive(textAfter.length))
            if (bounds != null) put("bounds", JsonArray(bounds.map { JsonPrimitive(it) }))
            put("windows", JsonArray(emptyList()))
        },
    )

    private fun errorResult(displayId: Int, requestId: String, code: String): JsonObject =
        JsonObject(
            mapOf(
                "status" to JsonPrimitive("error"),
                "code" to JsonPrimitive(code),
                "display_id" to JsonPrimitive(displayId),
                "request_id" to JsonPrimitive(requestId),
                "captured_at_ms" to JsonPrimitive(System.currentTimeMillis()),
                "windows" to JsonArray(emptyList()),
            ),
        )

    /**
     * 桥文件权限:属主+组读写、清 other 位(0660 等价)。
     * 不能用属主独占(0600):桥两端是不同身份——守护进程以 shell 身份写
     * 请求、App 身份读;App 写结果、shell 读。FUSE 层 shell 写的文件属主
     * 不是 App,0600 会让 App 读请求直接 EACCES(模拟器实测,桥全断)。
     * 组位是 FUSE 存储组(ext_data_rw),桥两端都在此组下访问;第三方
     * App 被分区存储的目录隔离挡在桥目录外,够不到文件本身。
     */
    private fun restrictToOwner(f: File) {
        // Os.chmod 精确设 0660;File.setReadable 的 ownerOnly 语义给不出组位。
        runCatching { android.system.Os.chmod(f.absolutePath, 0b110110000) }
    }

    /** 结果必须落地:哪怕内容是 error,也绝不让守护进程干等到超时才知道。
     *  结果含 text_after 落地证据与界面文本,写入即桥权限(0660,清
     *  other 位),不再全局放宽靠守护进程事后擦除(擦除保留作纵深)。 */
    private fun writeResult(dir: File, displayId: Int, result: JsonObject) {
        runCatching {
            val writeStartMs = System.currentTimeMillis()
            val jsonFile = File(dir, "tree-$displayId.json")
            val txtFile = File(dir, "tree-$displayId.txt")
            val compactFile = File(dir, "tree-$displayId.compact.txt")
            writeTextAtomicRestricted(jsonFile, compactJson.encodeToString(JsonObject.serializer(), result))
            writeTextAtomicRestricted(txtFile, renderTree(result))
            // 紧凑版设备侧直出(与 tools/tree-compact.py、通道 Go compactTree
            // 同口径):通道 format=compact 直接读它,不再整树 JSON 解析一遍。
            writeTextAtomicRestricted(compactFile, renderCompact(result))
            Log.i(TAG, "result written: json=" + jsonFile.absolutePath + " bytes=" + jsonFile.length() +
                " compactBytes=" + compactFile.length() + " writeMs=" + (System.currentTimeMillis() - writeStartMs))
        }.onFailure { Log.e(TAG, "write tree result failed", it) }
    }

    /** 紧凑文本:只留有文字/描述或可点/可编辑/可滚动的可见节点,每行带
     *  序号、类名简写、中心坐标与 bounds(口径同 tree-compact.py)。 */
    private fun renderCompact(result: JsonObject): String {
        val sb = StringBuilder()
        val windows = result["windows"] as? JsonArray ?: return ""
        var idx = 0
        for (el in windows) {
            val w = el as? JsonObject ?: continue
            sb.append("== window id=").append(w.intOr("id"))
                .append(" type=").append(w.intOr("type"))
                .append(" title=\"").append(w.strOr("title")).append('"')
                .append(" active=").append(w.boolOr("active"))
                .append(" focused=").append(w.boolOr("focused")).append('\n')
            (w["root"] as? JsonObject)?.let { idx = renderCompactNode(sb, it, idx) }
        }
        return sb.toString().trimEnd('\n')
    }

    private fun renderCompactNode(sb: StringBuilder, node: JsonObject, startIdx: Int): Int {
        var idx = startIdx
        val text = node.strOr("text").trim()
        val desc = node.strOr("description").trim()
        val clickable = node.boolOr("clickable")
        val editable = node.boolOr("editable")
        val scrollable = node.boolOr("scrollable")
        val bounds = (node["bounds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
        val keep = text.isNotEmpty() || desc.isNotEmpty() || clickable || editable || scrollable
        if (keep && node.boolOr("visible", true) && bounds != null && bounds.size == 4) {
            val (l, t, r, b) = bounds
            val cls = node.strOr("class").substringAfterLast('.').ifEmpty { "?" }
            sb.append('[').append(idx).append("] ").append(cls)
            val label = text.ifEmpty { desc }
            if (label.isNotEmpty()) sb.append(" \"").append(label).append('"')
            if (desc.isNotEmpty() && text.isNotEmpty()) sb.append(" desc=\"").append(desc).append('"')
            sb.append(" @").append((l + r) / 2).append(',').append((t + b) / 2)
            val flags = mutableListOf<String>()
            if (clickable) flags += "clickable"
            if (editable) flags += "editable"
            if (scrollable) flags += "scrollable"
            if (node.boolOr("password")) flags += "password"
            if (!node.boolOr("enabled", true)) flags += "disabled"
            if (flags.isNotEmpty()) sb.append(' ').append(flags.joinToString(" "))
            sb.append(" bounds=").append(l).append(',').append(t).append(',').append(r).append(',').append(b)
            sb.append('\n')
            idx++
        }
        val children = node["children"] as? JsonArray ?: return idx
        for (el in children) (el as? JsonObject)?.let { idx = renderCompactNode(sb, it, idx) }
        return idx
    }

    private fun deleteRequest(reqFile: File) {
        if (reqFile.exists() && !reqFile.delete()) {
            Log.w(TAG, "delete request file failed: " + reqFile.absolutePath)
        }
    }

    private fun writeStatus(dir: File, enabled: Boolean) {
        val st = JSONObject()
            .put("enabled", enabled)
            .put("component", COMPONENT)
            .put("pid", Process.myPid())
            .put("updatedAtMs", System.currentTimeMillis())
        runCatching {
            val f = File(dir, STATUS_NAME)
            writeTextAtomic(f, st.toString())
            f.setReadable(true, false)
        }.onFailure { Log.e(TAG, "write a11y status failed", it) }
    }

    /** 原子写:先写同目录临时文件再改名,读方永远读不到写一半的内容。 */
    private fun writeTextAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(target)
    }

    /** 桥版原子写:tmp 先建空文件设桥权限(0660)再写内容,改名后保持。 */
    private fun writeTextAtomicRestricted(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        runCatching { if (!tmp.exists()) tmp.createNewFile() }
        restrictToOwner(tmp)
        tmp.writeText(text)
        tmp.renameTo(target)
        restrictToOwner(target)
    }

    /** 与守护进程旧 renderTree 同格式的缩进文本版(窗口行 + 一行一个节点),便于直接看/grep。 */
    private fun renderTree(result: JsonObject): String {
        val sb = StringBuilder()
        val windows = result["windows"] as? JsonArray ?: return ""
        for (el in windows) {
            val w = el as? JsonObject ?: continue
            sb.append("window id=").append(w.intOr("id"))
                .append(" type=").append(w.intOr("type"))
                .append(" title=").append(w.strOr("title"))
                .append(" bounds=").append(w["bounds"]?.toString() ?: "null")
                .append(" active=").append(w.boolOr("active"))
                .append(" focused=").append(w.boolOr("focused")).append('\n')
            (w["root"] as? JsonObject)?.let { renderNode(sb, it, 1) }
        }
        return sb.toString()
    }

    private fun renderNode(sb: StringBuilder, node: JsonObject, depth: Int) {
        val indent = "  ".repeat(depth)
        sb.append(indent).append((node["class"] as? JsonPrimitive)?.contentOrNull ?: "?")
        node.strOr("resource_id").takeIf { it.isNotEmpty() }?.let { sb.append(" id=").append(it) }
        node.strOr("text").takeIf { it.isNotEmpty() }?.let { sb.append(" text=\"").append(it).append('"') }
        node.strOr("description").takeIf { it.isNotEmpty() }?.let { sb.append(" desc=\"").append(it).append('"') }
        if (node.boolOr("password")) sb.append(" password")
        sb.append(" bounds=").append(node["bounds"]?.toString() ?: "null")
        if (node.boolOr("clickable")) sb.append(" clickable")
        if (node.boolOr("editable")) sb.append(" editable")
        if (!node.boolOr("enabled", true)) sb.append(" disabled")
        if (!node.boolOr("visible", true)) sb.append(" invisible")
        sb.append('\n')
        val children = node["children"] as? JsonArray ?: return
        for (el in children) (el as? JsonObject)?.let { renderNode(sb, it, depth + 1) }
    }

    private fun JsonObject.strOr(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull ?: ""

    private fun JsonObject.intOr(key: String): Int =
        (this[key] as? JsonPrimitive)?.intOrNull ?: 0

    private fun JsonObject.boolOr(key: String, default: Boolean = false): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: default
}
