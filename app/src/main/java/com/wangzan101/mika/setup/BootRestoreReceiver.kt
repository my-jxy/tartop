package com.wangzan101.mika.setup

import com.wangzan101.mika.cap.phone.setup.BootRestoreHandler

/** 开机广播的入口:清单里登记的是这个全名;实现在手机能力里。操控层只做助手恢复,原版顺带重挂的计划任务、远程监听、通话运行时一概去掉。 */
class BootRestoreReceiver : BootRestoreHandler()
