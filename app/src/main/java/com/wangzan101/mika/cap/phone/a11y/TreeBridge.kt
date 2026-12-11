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
 * 空闲开销:只有一个 FileObserver 盯桥目录,外加每 2 秒一次的兜底存在性检查
 * (FUSE 上 inotify 不一定可靠),不读屏、不查系统状态;只有请求到达时才走查一次。
 * 服务连接/断开时在同目录维护 a11y-status.json,守护进程据此在服务未启用时快速报错。
 */
object TreeBridge {
    private const val TAG = "MikaTreeBridge"
    private const val REQUEST_NAME = "tree-request.json"
    private const val STATUS_NAME = "a11y-status.json"
    private const val FALLBACK_POLL_MS = 2_000L

    /** 服务刚连上时可能撞见上一轮残留的请求:超过这个岁数的不再处理(守护进程早已超时放弃)。 */
    private const val STALE_REQUEST_MS = 60_000L

    /** 启用本服务所需的确切组件名(拼进 enabled_accessibility_services 设置项)。 */
    const val COMPONENT = "com.an.tartop/com.wangzan101.mika.a11y.MikaAccessibilityService"

    private val prettyJson = Json { prettyPrint = true }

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
        h.post(object : Runnable {
            private var first = true
            override fun run() {
                if (service == null) return
                if (first) {
                    first = false
                    Log.i(TAG, "fallback poll alive: dir=" + dir.absolutePath)
                }
                handleRequest()
                h.postDelayed(this, FALLBACK_POLL_MS)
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
        if (requestId.isEmpty() || displayId < 0 || ageMs > STALE_REQUEST_MS) {
            Log.w(TAG, "drop invalid/stale request: requestId=$requestId displayId=$displayId ageMs=$ageMs")
            deleteRequest(reqFile)
            return
        }
        // 先删请求文件再走查:走查期间到的新请求不会被本次清理误删(守护进程串行发请求,不会并发)
        deleteRequest(reqFile)
        val result = try {
            val windows = svc.windowsOn(displayId)
            val capture = ScreenInspect.captureForDisplay(displayId, windows)
            val nodeCount = (capture["node_count"] as? JsonPrimitive)?.intOrNull ?: -1
            Log.i(TAG, "capture done: displayId=$displayId windows=" + windows.size + " nodes=$nodeCount")
            if (windows.isEmpty()) {
                errorResult(displayId, requestId, "no_windows")
            } else {
                JsonObject(
                    capture + mapOf(
                        "request_id" to JsonPrimitive(requestId),
                        "captured_at_ms" to JsonPrimitive(System.currentTimeMillis()),
                    ),
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "capture failed for display $displayId", t)
            errorResult(displayId, requestId, "capture_failed")
        }
        writeResult(dir, displayId, result)
    }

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

    /** 结果必须落地:哪怕内容是 error,也绝不让守护进程干等到超时才知道。 */
    private fun writeResult(dir: File, displayId: Int, result: JsonObject) {
        runCatching {
            val jsonFile = File(dir, "tree-$displayId.json")
            val txtFile = File(dir, "tree-$displayId.txt")
            writeTextAtomic(jsonFile, prettyJson.encodeToString(JsonObject.serializer(), result))
            writeTextAtomic(txtFile, renderTree(result))
            // 守护进程以 shell 身份读 App 外部目录,放宽读权限兜底(与预览镜像同理)
            jsonFile.setReadable(true, false)
            txtFile.setReadable(true, false)
            Log.i(TAG, "result written: json=" + jsonFile.absolutePath + " bytes=" + jsonFile.length())
        }.onFailure { Log.e(TAG, "write tree result failed", it) }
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
