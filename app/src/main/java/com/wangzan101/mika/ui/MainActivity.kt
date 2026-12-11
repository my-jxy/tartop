package com.wangzan101.mika.ui

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import com.wangzan101.mika.cap.phone.PhoneServices

/** 操控层最小调试入口:能打开、能装配 [PhoneServices] 即达标;真正的操控走助手进程与 ScreenInspect。 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val phone = runCatching { PhoneServices.of(this) }.getOrNull()
        setContentView(TextView(this).apply {
            text = if (phone != null) "Mika Op: operation layer ready" else "Mika Op: PhoneServices unavailable"
            textSize = 18f
            setPadding(48, 48, 48, 48)
        })
    }
}
