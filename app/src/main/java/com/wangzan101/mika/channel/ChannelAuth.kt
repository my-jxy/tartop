package com.wangzan101.mika.channel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 阶段 3 鉴权状态（App 侧正本，与 Go 子进程共享同一 auth.json）：
 * - 配对码：6 位数字，只在本机生成与显示；文件里只存 SHA-256 哈希，5 分钟过期。
 * - 令牌：Go 侧配对成功后写入（哈希存储），本类负责列出与吊销。
 * - 暂停：paused 持久化在文件里，重启不失效；Go 侧每请求现读。
 * 写入一律临时文件+改名，避免 Go 侧读到半截 JSON。
 * 并发纪律（F2 修复）：临时文件用 App 专属名 auth.json.app.tmp（Go 侧用
 * auth.json.go.tmp，防同名交错写）；读-改-写全程持 auth.json.lock 的
 * FileChannel 锁（与 Go 侧 flock 同一文件）；文件存在但解析失败时
 * 一律中止写入并保留原文件，绝不以空状态覆盖（防静默清空令牌）。
 */
object ChannelAuth {

    private const val PAIR_TTL_MS = 5 * 60 * 1000L

    /** 托管首配窗口与 provisioning 服务端绑定 TTL（600s）对齐。 */
    const val HOSTED_PAIR_TTL_MS = 10 * 60 * 1000L

    data class TokenInfo(val id: String, val scope: String, val label: String, val createdAtMs: Long)

    fun authFile(ctx: Context): File = File(File(ctx.filesDir, "channel").apply { mkdirs() }, "auth.json")

    /** 文件不存在返回空状态；存在但解析失败返回 null（调用方必须中止写入）。 */
    @Synchronized
    fun loadOrNull(ctx: Context): JSONObject? {
        val f = authFile(ctx)
        if (!f.exists()) return JSONObject().put("paused", false).put("tokens", JSONArray())
        return try {
            JSONObject(f.readText())
        } catch (_: Exception) {
            null
        }
    }

    /** 只读用：解析失败时返回暂停=true 的保守状态（fail-closed），不供写入。 */
    @Synchronized
    fun load(ctx: Context): JSONObject =
        loadOrNull(ctx) ?: JSONObject().put("paused", true).put("tokens", JSONArray()).put("corrupt", true)

    @Synchronized
    fun save(ctx: Context, st: JSONObject) {
        if (st.optBoolean("corrupt")) return // 解析失败的兜底状态禁止落盘
        val f = authFile(ctx)
        val tmp = File(f.parentFile, "auth.json.app.tmp")
        tmp.writeText(st.toString())
        tmp.renameTo(f)
    }

    /** 持跨进程文件锁做一次读-改-写；解析失败时 fn 不执行、原文件不动，返回 false。 */
    @Synchronized
    fun mutate(ctx: Context, fn: (JSONObject) -> Unit): Boolean {
        val lockFile = File(authFile(ctx).parentFile, "auth.json.lock")
        val ch = java.io.RandomAccessFile(lockFile, "rw").channel
        val lock = ch.lock()
        try {
            val st = loadOrNull(ctx) ?: return false
            android.util.Log.i("ChannelAuth", "mutate before tokens=" + (st.optJSONArray("tokens")?.length() ?: -1))
            fn(st)
            android.util.Log.i("ChannelAuth", "mutate after tokens=" + (st.optJSONArray("tokens")?.length() ?: -1))
            save(ctx, st)
            return true
        } finally {
            lock.release()
            ch.close()
        }
    }

    fun isPaused(ctx: Context): Boolean = load(ctx).optBoolean("paused", false)

    fun setPaused(ctx: Context, paused: Boolean) {
        mutate(ctx) { it.put("paused", paused) }
    }

    /** 开启配对：生成 6 位码（只返回给 UI 显示，落盘只有哈希），返回明文码；写失败返回空串。 */
    fun openPairing(ctx: Context, scope: String, ttlMs: Long = PAIR_TTL_MS): String {
        val code = "%06d".format(SecureRandom().nextInt(1_000_000))
        val ok = mutate(ctx) {
            it.put(
                "pairing", JSONObject()
                    .put("codeHash", sha256hex(code))
                    .put("expiresAtMs", System.currentTimeMillis() + ttlMs)
                    .put("scope", if (scope == "control") "control" else "read")
            )
        }
        return if (ok) code else ""
    }

    fun closePairing(ctx: Context) {
        mutate(ctx) { it.remove("pairing") }
    }

    fun pairingOpen(ctx: Context): Boolean {
        val p = load(ctx).optJSONObject("pairing") ?: return false
        return System.currentTimeMillis() <= p.optLong("expiresAtMs", 0)
    }

    fun tokens(ctx: Context): List<TokenInfo> {
        val arr = load(ctx).optJSONArray("tokens") ?: return emptyList()
        val out = mutableListOf<TokenInfo>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            out.add(
                TokenInfo(
                    t.optString("id"), t.optString("scope"),
                    t.optString("label"), t.optLong("createdAtMs")
                )
            )
        }
        return out
    }

    fun revokeAll(ctx: Context) {
        // pairedOnce 不清除：吊销全部后引导窗口保持关闭（S2）。
        mutate(ctx) {
            it.put("tokens", JSONArray())
            it.remove("pairing")
            it.put("pairedOnce", true)
        }
    }

    fun revoke(ctx: Context, id: String) {
        mutate(ctx) { st ->
            val arr = st.optJSONArray("tokens") ?: JSONArray()
            val kept = JSONArray()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                if (t.optString("id") != id) kept.put(t)
            }
            st.put("tokens", kept)
        }
    }

    fun setTokenScope(ctx: Context, id: String, scope: String): Boolean {
        var found = false
        val ok = mutate(ctx) { st ->
            val arr = st.optJSONArray("tokens") ?: return@mutate
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                if (t.optString("id") == id) {
                    t.put("scope", if (scope == "control") "control" else "read")
                    found = true
                }
            }
        }
        return ok && found
    }

    // ---- 敏感应用禁区（与 Go 闸门共用 auth.json 的 sensitive 字段，壳与 API 改同一份） ----

    /**
     * 当前禁区名单：与 Go 侧 loadAuth 同口径合并——文件名单为底，默认表新增
     * 条目补入，用户主动移除过的默认条目（sensitive_removed）不加回。
     * 文件无 sensitive 字段时用默认表（Go sensitiveList 同口径）。
     */
    fun sensitiveEntries(ctx: Context): List<SensitiveApps.Entry> {
        val st = load(ctx)
        val arr = st.optJSONArray("sensitive") ?: return SensitiveApps.entries
        val removed = removedSet(st)
        val out = mutableListOf<SensitiveApps.Entry>()
        val have = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val pkg = e.optString("pkg")
            if (pkg.isEmpty()) continue
            have.add(pkg)
            out.add(
                SensitiveApps.Entry(
                    pkg,
                    e.optString("name", pkg),
                    e.optString("group", "自定义"),
                )
            )
        }
        SensitiveApps.entries.forEach { d ->
            if (d.pkg !in have && d.pkg !in removed) out.add(d)
        }
        return out
    }

    private fun removedSet(st: JSONObject): Set<String> {
        val arr = st.optJSONArray("sensitive_removed") ?: return emptySet()
        val out = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val p = arr.optString(i)
            if (p.isNotEmpty()) out.add(p)
        }
        return out
    }

    /** 写入用名单数组：文件名单（无则默认表种子）+ 默认表未移除的新增条目，与 Go mutateAuth 的 loadAuth 合并同口径。 */
    private fun sensitiveArray(st: JSONObject): JSONArray {
        val removed = removedSet(st)
        val arr = JSONArray()
        val have = mutableSetOf<String>()
        val existing = st.optJSONArray("sensitive")
        if (existing != null) {
            for (i in 0 until existing.length()) {
                val e = existing.optJSONObject(i) ?: continue
                val pkg = e.optString("pkg")
                if (pkg.isEmpty()) continue
                have.add(pkg)
                arr.put(
                    JSONObject().put("pkg", pkg)
                        .put("name", e.optString("name", pkg))
                        .put("group", e.optString("group", "自定义"))
                )
            }
        }
        SensitiveApps.entries.forEach { d ->
            if (d.pkg !in have && d.pkg !in removed) {
                arr.put(JSONObject().put("pkg", d.pkg).put("name", d.name).put("group", d.group))
            }
        }
        return arr
    }

    fun addSensitive(ctx: Context, pkg: String, name: String, group: String) {
        val ok = mutate(ctx) { st ->
            val arr = sensitiveArray(st)
            var replaced = false
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                if (e.optString("pkg") == pkg) {
                    e.put("name", name.ifEmpty { pkg }).put("group", group.ifEmpty { "自定义" })
                    replaced = true
                }
            }
            if (!replaced) {
                arr.put(
                    JSONObject().put("pkg", pkg)
                        .put("name", name.ifEmpty { pkg })
                        .put("group", group.ifEmpty { "自定义" })
                )
            }
            st.put("sensitive", arr)
            // 重新加入时清掉移除记账（与 Go config.go 同口径，Chunk B-4）。
            val keptRemoved = JSONArray()
            removedSet(st).forEach { if (it != pkg) keptRemoved.put(it) }
            if (keptRemoved.length() > 0) st.put("sensitive_removed", keptRemoved)
            else st.remove("sensitive_removed")
        }
        if (ok) writeSensitiveGuard(ctx)
    }

    fun removeSensitive(ctx: Context, pkg: String) {
        var found = false
        val ok = mutate(ctx) { st ->
            val arr = sensitiveArray(st)
            val kept = JSONArray()
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                if (e.optString("pkg") == pkg) found = true else kept.put(e)
            }
            st.put("sensitive", kept)
            // 默认条目被主动移除时记账（与 Go config.go 同口径，Chunk B-4）：
            // 此前壳删默认条目不记账，Go loadAuth 合并默认表时把条目加回（复活）。
            // 删除只许手机端（壳本路径）；Go 侧 /config/sensitive/remove 对远程
            // 令牌一律回 phone_only 拒绝（2026-12-15 产品决定），API 侧只许添加。
            if (found && SensitiveApps.entries.any { it.pkg == pkg }) {
                val removed = removedSet(st).toMutableSet()
                removed.add(pkg)
                val removedArr = JSONArray()
                removed.forEach { removedArr.put(it) }
                st.put("sensitive_removed", removedArr)
            }
        }
        if (ok && found) writeSensitiveGuard(ctx)
    }

    /**
     * 刷新守护进程第二道闸清单 sensitive-guard.txt（Chunk B-4）：壳改名单后
     * 此前只有 Go 侧写此文件，壳删条目后守护进程仍按旧清单拦截（或反之）。
     * 格式与 Go writeSensitiveGuardFile 同口径：桥目录（App 专属外部目录
     * mikaop-bridge）下一行一个包名、末尾换行，临时文件+改名原子替换。
     */
    private fun writeSensitiveGuard(ctx: Context) {
        try {
            val ext = ctx.getExternalFilesDir(null) ?: return
            val dir = File(ext, "mikaop-bridge").apply { mkdirs() }
            val names = sensitiveEntries(ctx).map { it.pkg }
            // 复审修复：tmp 名带进程标识防与 Go 并发写互覆，改名结果要查
            val tmp = File(dir, "sensitive-guard.txt.app-${android.os.Process.myPid()}.tmp")
            tmp.writeText(names.joinToString("\n") + "\n")
            if (!tmp.renameTo(File(dir, "sensitive-guard.txt"))) {
                android.util.Log.w("ChannelAuth", "sensitive guard rename failed")
                tmp.delete()
            }
        } catch (e: Exception) {
            android.util.Log.w("ChannelAuth", "sensitive guard write: ${e.message}")
        }
    }

    private fun sha256hex(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }
}
