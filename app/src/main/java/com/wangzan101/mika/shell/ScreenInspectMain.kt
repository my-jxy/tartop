package com.wangzan101.mika.shell

import androidx.annotation.Keep
import com.wangzan101.mika.cap.phone.shell.ScreenInspect

/**
 * 只读读屏的入口:电脑端 CLI(`mika screen`)的命令里写的是这个全名,不随内部重构改名;实现在手机能力里。
 * `CLASSPATH=<base.apk> app_process /system/bin com.wangzan101.mika.shell.ScreenInspectMain`
 *
 * 注意:MikaCtl 的 tree 命令已不再经此入口——它在 HyperOS 4 / Android 17 上会被系统
 * SIGKILL(连接后约 0.5 秒、无输出),tree 已改走无障碍服务文件桥(见 TreeBridge)。
 * 此类保留给电脑端 CLI 的独立只读巡检,在其他 ROM 上仍可用。
 */
@Keep
object ScreenInspectMain {
    @JvmStatic
    fun main(args: Array<String>) = ScreenInspect.main(args)
}
