package com.wangzan101.mika.shell

import androidx.annotation.Keep
import com.wangzan101.mika.cap.phone.shell.MikaCtl

/**
 * 工具级操控接口的稳定入口(Mika 步骤③):shell 命令里写死这个全名,不随内部重构改名。
 * `CLASSPATH=<base.apk> app_process /system/bin com.wangzan101.mika.shell.MikaCtlMain daemon` 起常驻守护进程;
 * 其余参数是一次性客户端命令(见 MikaCtl 与 mika-op 根目录 INTERFACE.md)。
 */
@Keep
object MikaCtlMain {
    @JvmStatic
    fun main(args: Array<String>) = MikaCtl.main(args)
}
