package com.wangzan101.mika.channel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 通道自恢复广播入口（2026-12-14 模拟器隔离实测补）：守护进程看门狗以
 * shell 身份 am start-foreground-service 拉服务被拒——TsnetService 未导出、
 * BootstrapService 有权限门，shell 都进不去。改为守护进程发显式广播到本
 * 接收器（导出、无权限门），接收器在 App 身份内按启用偏好拉两服务；
 * FGS 被后台限制拦下时 start() 内部排加急作业。通道未启用时直接忽略，
 * 任意 App 误发此广播也无副作用（服务本就该在跑或本就不该跑）。
 */
class ChannelRecoverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RECOVER) return
        if (!ChannelConfig.isEnabled(context)) {
            Log.i("MikaRecover", "recover broadcast: channel disabled, skip")
            return
        }
        Log.i("MikaRecover", "recover broadcast: starting channel services")
        ChannelConfig.writeEnabledFlag(context)
        try {
            TsnetService.start(context)
        } catch (t: Throwable) {
            Log.w("MikaRecover", "TsnetService start failed: ${t.message}")
        }
        try {
            BootstrapService.start(context)
        } catch (t: Throwable) {
            Log.w("MikaRecover", "BootstrapService start failed: ${t.message}")
        }
    }

    companion object {
        const val ACTION_RECOVER = "com.an.tartop.channel.RECOVER"
    }
}
