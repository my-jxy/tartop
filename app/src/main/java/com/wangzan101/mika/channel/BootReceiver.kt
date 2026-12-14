package com.wangzan101.mika.channel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机自启（阶段 2）：通道已启用时，BOOT_COMPLETED 后拉起 tsnet 通道服务与
 * 守护进程自举服务。无线调试在真机重启后默认关闭，自举服务会退避等待，
 * 用户重开无线调试后自动接上（系统限制，阶段 4 引导明示）。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON" &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        if (!ChannelConfig.isEnabled(context)) {
            Log.i("MikaBootstrap", "boot: channel disabled, skip")
            return
        }
        Log.i("MikaBootstrap", "boot: starting channel services")
        ChannelConfig.writeEnabledFlag(context)
        // 逐个兜住：一个 FGS 启动被后台限制拦下不能连累另一个；
        // start() 内部已排加急作业自恢复（2026-12-14 覆盖安装实测补）。
        try {
            TsnetService.start(context)
        } catch (t: Throwable) {
            Log.w("MikaBootstrap", "boot TsnetService start failed: ${t.message}")
        }
        try {
            BootstrapService.start(context)
        } catch (t: Throwable) {
            Log.w("MikaBootstrap", "boot BootstrapService start failed: ${t.message}")
        }
    }
}
