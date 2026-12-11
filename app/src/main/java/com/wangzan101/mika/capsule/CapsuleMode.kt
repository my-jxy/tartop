package com.wangzan101.mika.capsule

/** 从 CapsuleModel 拆出:操控层只需要这个模式枚举,胶囊运行模型本体已删。 */
enum class CapsuleMode {
    Off, DuringTasks, Always;

    companion object {
        val DEFAULT = Always
        fun parse(name: String?): CapsuleMode = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
