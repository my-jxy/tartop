# 挞控 R8 规则(2026-12-10 核心打磨第 3 项,报告第 16 节)
# 按全名字符串从外部拉起的入口类(app_process 命令行、组件串):类名写死在
# phone.sh / HelperHandoff.HELPER_CLASS / RecoveryPermissions 里,禁止改名裁剪。
-keep class com.wangzan101.mika.shell.MikaCtlMain { *; }
-keep class com.wangzan101.mika.shell.HelperMain { *; }
-keep class com.wangzan101.mika.shell.ScreenInspectMain { *; }
-keep class com.wangzan101.mika.selfcheck.SelfCheckTargetActivity { *; }
-keep class com.wangzan101.mika.a11y.MikaAccessibilityService { *; }

# 自有 @Serializable 类(插件注册表等)与序列化器:保类名与成员,防反射构造失效
-keepattributes *Annotation*, InnerClasses, EnclosingMethod
-keep @kotlinx.serialization.Serializable class com.wangzan101.** { *; }
-keep class com.wangzan101.**$$serializer { *; }
-keepclassmembers class com.wangzan101.** {
    *** Companion;
}
-keepclasseswithmembers class com.wangzan101.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn kotlinx.serialization.**
