package com.wangzan101.mika.a11y

import android.util.Log
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.channel.BootstrapService
import com.wangzan101.mika.channel.ChannelConfig
import com.wangzan101.mika.channel.TsnetService

/** 系统按这个全名找 Mika 的无障碍服务(清单、系统设置里存的就是它);实现在手机能力里。 */
class MikaAccessibilityService : ScreenAccessibility() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 通道自恢复触发点（2026-12-14 覆盖安装实测补）：装包更新后 HyperOS
        // 不把 MY_PACKAGE_REPLACED 送到接收器（广播派发完成但 onReceive 未执行），
        // 但系统会立刻重绑无障碍服务（进程即为此拉起）。借这个必达的连接点
        // 把通道两服务拉回：start() 被后台限制拦下时内部排加急作业，
        // 守护进程看门狗再兜一层。通道未启用时什么都不做。
        try {
            if (ChannelConfig.isEnabled(this)) {
                ChannelConfig.writeEnabledFlag(this)
                if (!TsnetService.running) {
                    Log.i("MikaBootstrap", "a11y connected: recovering channel services")
                    TsnetService.start(this)
                }
                if (!BootstrapService.running) {
                    BootstrapService.start(this)
                }
            }
        } catch (t: Throwable) {
            Log.w("MikaBootstrap", "a11y recover failed: ${t.message}")
        }
    }
}
