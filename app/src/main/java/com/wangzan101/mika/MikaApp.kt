package com.wangzan101.mika

import android.app.Application
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.settings.AppAccessStore
import java.io.File

/**
 * 操控层最小 Application:只装配手机操控服务([PhoneServices])与应用访问策略([AppAccessStore]),
 * 原版的 agent / 任务 / 教学 / 通话等运行时一概不初始化。
 */
class MikaApp : Application(), PhoneServices.Owner {

    override val phone: PhoneServices by lazy { PhoneServices(this) }

    val appAccess: AppAccessStore by lazy { AppAccessStore(File(filesDir, "app-access.json")) }
}
