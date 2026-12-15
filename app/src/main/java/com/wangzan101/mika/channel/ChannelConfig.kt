package com.wangzan101.mika.channel

import android.content.Context

/**
 * 无电脑通道配置（阶段 1）：ControlURL 可配置，默认自建 headscale（阶段 0 定版），
 * 空 ControlURL = 官方控制面。auth key 只存本机 SharedPreferences，阶段 3 配对流程接管后
 * 改为配对码换发令牌，此处不落盘明文日志。
 */
object ChannelConfig {
    const val PREFS = "channel"
    const val KEY_CONTROL_URL = "control_url"
    const val KEY_AUTH_KEY = "auth_key"
    const val KEY_HOSTNAME = "hostname"
    const val KEY_ENABLED = "enabled"
    const val KEY_MODE = "mode"
    const val KEY_DEVICE_ID = "device_id"

    /** 控制面三选一：官方扫码登录（默认）/ 自填 ControlURL / 厂商托管。 */
    const val MODE_OFFICIAL = "official"
    const val MODE_CUSTOM = "custom"
    const val MODE_HOSTED = "hosted"
    // 托管端点构建期注入（公开代码脱敏）：真实值在未入库的 local.properties
    // 经 BuildConfig 注入，未注入时为 example.com 占位（托管模式不可用）。
    val HOSTED_CONTROL_URL: String = com.wangzan101.mika.BuildConfig.HOSTED_CONTROL_URL
    val PROVISION_URL: String = com.wangzan101.mika.BuildConfig.PROVISION_URL

    /** 阶段 0 定版默认：自建 headscale。正式化域名待发布前拍板，测试期由配对/测试入口写入。 */
    const val DEFAULT_CONTROL_URL = ""
    const val DEFAULT_HOSTNAME = "tartop"
    const val TSNET_PORT = 18081

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun controlUrl(ctx: Context): String =
        prefs(ctx).getString(KEY_CONTROL_URL, DEFAULT_CONTROL_URL) ?: DEFAULT_CONTROL_URL

    fun authKey(ctx: Context): String = prefs(ctx).getString(KEY_AUTH_KEY, "") ?: ""

    fun hostname(ctx: Context): String =
        prefs(ctx).getString(KEY_HOSTNAME, DEFAULT_HOSTNAME) ?: DEFAULT_HOSTNAME

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)

    @Synchronized
    fun save(ctx: Context, controlUrl: String?, authKey: String?, hostname: String?) {
        val e = prefs(ctx).edit()
        if (controlUrl != null) e.putString(KEY_CONTROL_URL, controlUrl)
        if (authKey != null) e.putString(KEY_AUTH_KEY, authKey)
        if (hostname != null) e.putString(KEY_HOSTNAME, hostname)
        e.commit()
    }

    /**
     * 一次性 authkey 入网成功后清除（评审修复 Chunk B-7）：只在当前钥匙仍等于
     * 子进程启动时那把时才清。看门狗判定 Running 与配置写入（壳/配置 API 换新钥匙）
     * 在不同线程，若无条件清会把刚写入的新钥匙误删。与 save 同锁，比对+清除原子完成。
     * 返回 true=已清除；false=当前钥匙已被替换（新钥匙保留）或本就为空。
     */
    @Synchronized
    fun clearAuthKeyIfCurrent(ctx: Context, expected: String): Boolean {
        if (expected.isEmpty()) return false
        if (authKey(ctx) != expected) return false
        save(ctx, null, "", null)
        return true
    }

    fun setEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, v).commit()
        writeEnabledFlag(ctx)
    }

    /**
     * 通道启用标志（守护进程看门狗读）：App 专属外部目录 mikaop-bridge/
     * channel-enabled.txt，守护进程 shell 身份可读。覆盖安装后 App 进程
     * 被杀、广播拉不起 FGS 时，守护进程凭此标志判断该不该拉回两服务；
     * 用户关通道写 0，不会误拉（2026-12-14 锁屏测试轮补）。
     */
    fun writeEnabledFlag(ctx: Context) {
        try {
            val ext = ctx.getExternalFilesDir(null) ?: return
            val dir = java.io.File(ext, "mikaop-bridge").apply { mkdirs() }
            java.io.File(dir, "channel-enabled.txt")
                .writeText(if (isEnabled(ctx)) "1" else "0")
        } catch (_: Exception) {
        }
    }

    fun mode(ctx: Context): String =
        prefs(ctx).getString(KEY_MODE, MODE_OFFICIAL) ?: MODE_OFFICIAL

    fun setMode(ctx: Context, mode: String) {
        prefs(ctx).edit().putString(KEY_MODE, mode).commit()
    }

    /** 托管配对用的稳定设备标识：首次生成随机 UUID 后持久化。 */
    fun deviceId(ctx: Context): String {
        val p = prefs(ctx)
        val existing = p.getString(KEY_DEVICE_ID, "") ?: ""
        if (existing.isNotEmpty()) return existing
        val id = java.util.UUID.randomUUID().toString()
        p.edit().putString(KEY_DEVICE_ID, id).commit()
        return id
    }
}
