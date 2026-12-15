package com.wangzan101.mika.channel

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 厂商托管控制面（headscale）入网：手机把配对码哈希与本机 device_id 发给
 * provisioning 服务，换回一次性 pre-auth key 与托管 ControlURL，写入
 * ChannelConfig 后由 TsnetService 拉起子进程入网。Muse 侧凭配对码明文
 * 向同一服务领同用户 key（服务端按哈希绑定校验）。
 *
 * 领钥匙优先走 Go 子进程代发（TS_MODE=provision）：App 侧 Conscrypt 的
 * TLS 指纹在国内路径上对托管域名会被中途 RST（2026-12-14 真机与模拟器
 * 均实测 Connection reset，同路径 Go TLS 通），Kotlin 直连只作兜底。
 */
object HostedProvision {

    @Volatile var lastResult: String = ""

    /** 同步调用（须在后台线程跑）；成功返回 true。 */
    fun provisionPhone(ctx: Context, pairCode: String): Boolean {
        // device_id 不进 logcat（评审修复 Chunk B-9）：只记长度与哈希前几位。
        val devId = ChannelConfig.deviceId(ctx)
        android.util.Log.i(
            "MikaChannel",
            "hosted provision start device_len=${devId.length} device_h=${sha256hex(devId).take(8)}"
        )
        if (provisionViaGo(ctx, pairCode)) return true
        android.util.Log.w("MikaChannel", "hosted provision via Go failed ($lastResult), fallback to direct")
        return provisionDirect(ctx, pairCode)
    }

    /** Go 子进程代发：libtartop_tsnet.so 以 TS_MODE=provision 跑一次 HTTPS。 */
    private fun provisionViaGo(ctx: Context, pairCode: String): Boolean {
        return try {
            val bin = File(ctx.applicationInfo.nativeLibraryDir, "libtartop_tsnet.so")
            if (!bin.exists()) {
                lastResult = "go binary missing"
                return false
            }
            val channelDir = File(ctx.filesDir, "channel").apply { mkdirs() }
            val out = File(channelDir, "provision-out.json")
            out.delete()
            val pb = ProcessBuilder(bin.absolutePath)
            pb.directory(channelDir)
            pb.redirectErrorStream(true)
            pb.environment().apply {
                put("TS_MODE", "provision")
                put("TS_DEVICE_ID", ChannelConfig.deviceId(ctx))
                put("TS_CODE_HASH", sha256hex(pairCode))
                put("TS_PROVISION_URL", ChannelConfig.PROVISION_URL)
                put("TS_PROVISION_OUT", out.absolutePath)
                put("HOME", channelDir.absolutePath)
                put("TMPDIR", ctx.cacheDir.absolutePath)
            }
            val p = pb.start()
            val output = StringBuilder()
            val readerThread = Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(output) { output.append(line).append('\n') }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
            val finished = p.waitFor(45, TimeUnit.SECONDS)
            if (!finished) {
                p.destroy()
                lastResult = "go provision timeout"
                return false
            }
            readerThread.join(2_000)
            val text = if (out.exists()) out.readText() else ""
            out.delete()
            val res = try {
                JSONObject(text)
            } catch (_: Exception) {
                lastResult = "go provision bad output exit=${p.exitValue()}"
                return false
            }
            if (!res.optBoolean("ok", false)) {
                lastResult = "go provision: ${res.optString("error", "unknown")}"
                android.util.Log.w("MikaChannel", "hosted $lastResult")
                return false
            }
            val applied = applyProvisionResult(ctx, res)
            android.util.Log.i("MikaChannel", "hosted provision $lastResult")
            applied
        } catch (e: Exception) {
            lastResult = "go provision error: ${e.message}"
            android.util.Log.e("MikaChannel", "hosted provision via Go error", e)
            false
        }
    }

    /** Kotlin 直连兜底（Conscrypt TLS；国内路径可能被 RST，仅 Go 不可用时试）。 */
    private fun provisionDirect(ctx: Context, pairCode: String): Boolean {
        return try {
            val body = JSONObject()
                .put("device_id", ChannelConfig.deviceId(ctx))
                .put("code_hash", sha256hex(pairCode))
            val conn = (URL(ChannelConfig.PROVISION_URL + "/provision/phone")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
            if (code !in 200..299) {
                lastResult = "http=$code $text"
                android.util.Log.w("MikaChannel", "hosted provision failed: $lastResult")
                return false
            }
            val applied = applyProvisionResult(ctx, JSONObject(text))
            android.util.Log.i("MikaChannel", "hosted provision $lastResult")
            applied
        } catch (e: Exception) {
            lastResult = "error: ${e.message}"
            android.util.Log.e("MikaChannel", "hosted provision error", e)
            false
        }
    }

    /**
     * 落盘前客户端校验（评审修复 Chunk B-9）：服务端返回不可信——auth_key 为空
     * 判失败不落盘；control_url 须 HTTPS 且主机在托管白名单内。校验失败返回
     * false 且不改现有配置。
     */
    private fun applyProvisionResult(ctx: Context, res: JSONObject): Boolean {
        val authKey = res.optString("auth_key").trim()
        if (authKey.isEmpty()) {
            lastResult = "provision response missing auth_key"
            android.util.Log.w("MikaChannel", "hosted $lastResult")
            return false
        }
        val controlUrl = res.optString("control_url").trim()
            .ifEmpty { ChannelConfig.HOSTED_CONTROL_URL }
        val urlError = validateControlUrl(controlUrl)
        if (urlError != null) {
            lastResult = "provision control_url rejected: $urlError"
            android.util.Log.w("MikaChannel", "hosted $lastResult")
            return false
        }
        ChannelConfig.save(ctx, controlUrl, authKey, null)
        ChannelConfig.setMode(ctx, ChannelConfig.MODE_HOSTED)
        lastResult = "ok user=${res.optString("user")}"
        return true
    }

    /** 返回 null=合法；非空=拒绝原因。 */
    private fun validateControlUrl(url: String): String? {
        val u = try {
            URL(url)
        } catch (_: Exception) {
            return "malformed url"
        }
        if (u.protocol != "https") return "not https"
        if (u.userInfo != null) return "userinfo not allowed"
        if (u.query != null || u.ref != null) return "query/fragment not allowed"
        if (u.port != -1 && u.port != 443) return "nonstandard port"
        val host = u.host.lowercase()
        if (!isValidHostname(host)) return "bad hostname"
        // 托管域名为构建注入占位（example.com 系）时无从比对真实白名单，
        // 格式合法即可（Chunk B-9 口径）；正式构建走下方白名单。
        val hostedHost = hostOf(ChannelConfig.HOSTED_CONTROL_URL)
        if (isPlaceholderHost(hostedHost)) return null
        val exact = setOf(hostedHost, hostOf(ChannelConfig.PROVISION_URL))
        if (host in exact) return null
        val parents = exact.mapNotNull { it.substringAfter('.', "").ifEmpty { null } }.toSet()
        if (parents.any { host.endsWith(".$it") }) return null
        return "host not in hosted whitelist"
    }

    private fun hostOf(url: String): String = try {
        URL(url).host.lowercase()
    } catch (_: Exception) {
        ""
    }

    private fun isPlaceholderHost(host: String): Boolean =
        host == "example.com" || host.endsWith(".example.com") ||
            host == "example.org" || host.endsWith(".example.org") ||
            host == "example.net" || host.endsWith(".example.net")

    private fun isValidHostname(host: String): Boolean {
        if (host.length !in 4..253 || !host.contains('.')) return false
        val label = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$")
        return host.split('.').all { it.length in 1..63 && label.matches(it) }
    }

    private fun sha256hex(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }
}
