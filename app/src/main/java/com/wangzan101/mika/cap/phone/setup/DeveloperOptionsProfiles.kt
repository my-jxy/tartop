package com.wangzan101.mika.cap.phone.setup

import android.os.Build
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class DeveloperOptionsStart { AboutPhone, DeveloperOptions }

internal enum class DeveloperOptionsAction { TapVersion, EnableSwitch }

internal enum class WirelessSetupLayout { Standard, DetailsSwitch, DeveloperOptionsSwitch }

internal data class DeveloperOptionsProfile(
    val start: DeveloperOptionsStart,
    val intermediateLabels: Set<String> = emptySet(),
    val targetLabels: Set<String>,
    val action: DeveloperOptionsAction,
    val targetResourceNames: Set<String> = emptySet(),
    val maxVersionTaps: Int = 9,
    val wirelessLayout: WirelessSetupLayout = WirelessSetupLayout.DetailsSwitch,
)

/**
 * 系统提供的开发者选项入口按 ROM 和大版本选择。认得的 ROM 只在核对过的大版本上协助,其他版本返回 null,由用户手动操作;
 * 认不出的品牌按原生安卓(AOSP)的设置页试,点不到时引导页退回手动步骤。
 */
internal object DeveloperOptionsProfiles {
    private const val HYPER_OS = "ro.mi.os.version.name"
    private const val MIUI = "ro.miui.ui.version.name"
    private const val REALME_UI = "ro.build.version.realmeui"
    private const val OXYGEN_OS = "ro.oxygen.version"
    private const val ORIGIN_OS = "ro.vivo.os.build.display.id"
    private const val PROPERTY_TIMEOUT_MS = 500L

    private val colorOsProperties = listOf(
        "ro.build.version.oplusrom.display",
        "ro.product.version",
        "ro.build.version.oplusrom",
        "ro.build.version.opporom",
    )
    private val magicOsProperties = listOf(
        "ro.honor.version.magic",
        "ro.build.version.magic",
        "ro.build.magic.version",
        "ro.build.version.magicos",
    )
    private val versionPrefix = Regex("""^(?:V|OS)?\s*([0-9]{1,2})(?:$|[.\s_-])""", RegexOption.IGNORE_CASE)
    private val originOcean = Regex("""^OriginOS[\s_-]+Ocean(?:$|[.\s_-])""", RegexOption.IGNORE_CASE)

    private val buildNumberLabels = setOf("Build number", "版本号", "版本號", "版本號碼", "版本編號")
    private val aosp = DeveloperOptionsProfile(
        start = DeveloperOptionsStart.AboutPhone,
        targetLabels = buildNumberLabels,
        action = DeveloperOptionsAction.TapVersion,
        targetResourceNames = setOf("build_number"),
        maxVersionTaps = 7,
        wirelessLayout = WirelessSetupLayout.Standard,
    )
    // 三星 One UI:「版本号」在「关于手机」下的「软件信息」里
    private val oneUi = aosp.copy(intermediateLabels = setOf("Software information", "软件信息", "軟體資訊", "軟件資訊"))
    private val hyperOs = DeveloperOptionsProfile(
        start = DeveloperOptionsStart.AboutPhone,
        targetLabels = setOf("OS version", "OS版本", "OS 版本"),
        action = DeveloperOptionsAction.TapVersion,
    )
    private val miui = DeveloperOptionsProfile(
        start = DeveloperOptionsStart.AboutPhone,
        targetLabels = setOf("MIUI version", "MIUI版本", "MIUI 版本"),
        action = DeveloperOptionsAction.TapVersion,
    )
    private val colorOs = DeveloperOptionsProfile(
        start = DeveloperOptionsStart.AboutPhone,
        intermediateLabels = setOf("Version", "Version information", "Version info", "版本信息", "版本資訊", "版本資料"),
        targetLabels = buildNumberLabels,
        action = DeveloperOptionsAction.TapVersion,
        targetResourceNames = setOf("build_number"),
    )
    private val magicOs = DeveloperOptionsProfile(
        start = DeveloperOptionsStart.AboutPhone,
        targetLabels = buildNumberLabels,
        action = DeveloperOptionsAction.TapVersion,
        targetResourceNames = setOf("build_number"),
    )
    private val originOs = DeveloperOptionsProfile(
        start = DeveloperOptionsStart.DeveloperOptions,
        targetLabels = setOf("Developer options", "开发者选项", "开发人员选项", "開發者選項", "開發人員選項"),
        action = DeveloperOptionsAction.EnableSwitch,
        targetResourceNames = setOf("development_settings_title"),
    )

    suspend fun forDevice(): DeveloperOptionsProfile? = withContext(Dispatchers.IO) {
        resolve(Build.MANUFACTURER, Build.PRODUCT, Build.DISPLAY, Build.VERSION.INCREMENTAL, ::readProperty)
    }

    internal fun resolve(
        manufacturer: String,
        product: String,
        display: String,
        incremental: String,
        property: (String) -> String?,
    ): DeveloperOptionsProfile? {
        val maker = manufacturer.trim().lowercase(Locale.ROOT)
        if (maker == "google" || product.startsWith("sdk_gphone") || product.startsWith("sdk_phone")) return aosp
        fun value(name: String): String? = property(name)?.trim()?.takeIf(String::isNotEmpty)

        return when (maker) {
            "xiaomi", "redmi", "poco" -> {
                val hyperVersion = value(HYPER_OS) ?: display.namedVersion("HyperOS")
                if (hyperVersion != null) return hyperOs.takeIf { major(hyperVersion, "HyperOS").isIn(1..4) }
                val miuiVersion = value(MIUI) ?: display.namedVersion("MIUI") ?: return null
                val miuiMajor = major(miuiVersion, "MIUI") ?: major(incremental, "MIUI")
                when (miuiMajor) {
                    12 -> miui.copy(wirelessLayout = WirelessSetupLayout.DeveloperOptionsSwitch)
                    13, 14 -> miui
                    else -> null
                }
            }
            "oppo", "oneplus", "realme" -> {
                val realmeVersion = value(REALME_UI) ?: display.namedVersion("RealmeUI")
                if (realmeVersion != null) {
                    return when (major(realmeVersion, "RealmeUI") ?: return null) {
                        in 2..6 -> colorOs
                        7 -> colorOs.copy(wirelessLayout = WirelessSetupLayout.DeveloperOptionsSwitch)
                        else -> null
                    }
                }
                if (value(OXYGEN_OS) != null || display.namedVersion("OxygenOS") != null) return null
                val colorVersion = colorOsProperties.firstNotNullOfOrNull(::value) ?: display.namedVersion("ColorOS")
                when (major(colorVersion, "ColorOS") ?: return null) {
                    in 11..15 -> colorOs
                    16, 17 -> colorOs.copy(wirelessLayout = WirelessSetupLayout.DeveloperOptionsSwitch)
                    else -> null
                }
            }
            "honor" -> {
                val magicVersion = magicOsProperties.firstNotNullOfOrNull(::value) ?: display.namedVersion("MagicOS")
                magicOs.takeIf { major(magicVersion, "MagicOS").isIn(7..11) }
            }
            "vivo", "iqoo" -> {
                val originVersion = value(ORIGIN_OS)?.namedVersion("OriginOS") ?: display.namedVersion("OriginOS")
                val originMajor = if (originVersion != null && originOcean.containsMatchIn(originVersion)) 2
                    else major(originVersion, "OriginOS")
                originOs.takeIf { originMajor.isIn(1..7) }
            }
            "samsung" -> oneUi
            else -> aosp
        }
    }

    private fun String.namedVersion(prefix: String): String? = trim().takeIf { it.startsWith(prefix, ignoreCase = true) }

    private fun Int?.isIn(range: IntRange): Boolean = this != null && this in range

    private fun major(raw: String?, romName: String): Int? {
        val version = raw?.trim() ?: return null
        val number = if (version.startsWith(romName, ignoreCase = true)) {
            version.drop(romName.length).trimStart(' ', '_', '-')
        } else {
            version
        }
        return versionPrefix.find(number)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun readProperty(name: String): String? = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", name).start()
        try {
            if (!process.waitFor(PROPERTY_TIMEOUT_MS, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return@runCatching null
            process.inputStream.bufferedReader().use { it.readLine() }
        } finally {
            process.destroy()
        }
    }.getOrNull()
}
