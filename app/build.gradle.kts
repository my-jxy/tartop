plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // 插件 manifest/注册表用 kotlinx.serialization(依赖已经在 libs 里,core 也在用)
    alias(libs.plugins.kotlin.serialization)
}

// 关于页上的构建编号:当前提交的短哈希;没有 git(如从源码包编译)时写 dev
val gitHash: String = runCatching {
    providers.exec { commandLine("git", "rev-parse", "--short=7", "HEAD") }.standardOutput.asText.get().trim()
}.getOrNull()?.takeIf { it.isNotEmpty() } ?: "dev"

android {
    namespace = "com.wangzan101.mika"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.an.tartop"
        minSdk = 29
        targetSdk = 35
        versionCode = 62
        versionName = "0.1.61"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
        // 托管端点构建期注入（2026-12-15 小柠檬拍板：公开代码脱敏、打包内置真实值）。
        // 真实值写在未入库的 local.properties（tartop.hostedControlUrl /
        // tartop.provisionUrl）或 -P 属性；未注入时用 example.com 占位，
        // 托管模式不可用但不影响官方/自填模式。注入文件在 .gitignore 内。
        val localProps: Map<String, String> = rootProject.file("local.properties")
            .takeIf { it.exists() }
            ?.readLines()
            ?.mapNotNull { line ->
                val t = line.trim()
                val i = t.indexOf('=')
                if (i > 0 && !t.startsWith("#")) t.substring(0, i).trim() to t.substring(i + 1).trim() else null
            }?.toMap() ?: emptyMap()
        fun injected(name: String, fallback: String): String =
            providers.gradleProperty(name).orNull?.takeIf { it.isNotBlank() }
                ?: localProps[name]?.takeIf { it.isNotBlank() }
                ?: fallback
        val hostedControlUrl = injected("tartop.hostedControlUrl", "https://hs.example.com")
        val provisionUrl = injected("tartop.provisionUrl", "https://prov.example.com")
        buildConfigField("String", "HOSTED_CONTROL_URL", "\"$hostedControlUrl\"")
        buildConfigField("String", "PROVISION_URL", "\"$provisionUrl\"")
        // 关于页版本号后的 Beta 标记;出正式版时改成 false
        buildConfigField("boolean", "BETA", "true")
        buildConfigField("boolean", "ADB_LOGS", "false")
    }

    // 沙箱程序只有 arm64 版本(jniLibs/arm64-v8a);APK 不限 ABI,别的设备照常安装、显示「此设备不支持沙箱」。
    // 沙箱程序要从 nativeLibraryDir 直接执行,安装时必须解到磁盘
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // 按文件名前缀排除(以后版本多出的 sherpa/onnxruntime 库也排除);不整目录排除,ML Kit 等别的库这些架构照常带
        }
    }

    // 发布用的包(perf、release)按架构再出一份:除了全架构包,另出只带 arm64-v8a 原生库的小包。
    // 两个包代码、资源、版本号、签名都一样,只差 lib/ 下的其他架构;各自是完整 APK,不是一起安装的拆分包。
    // 产物:app-universal-<类型>.apk、app-arm64-v8a-<类型>.apk。拆分对所有构建类型生效,
    // 所以只在这次构建要出 perf/release 包时打开,单独构建调试包时产物仍是 app-debug.apk。
    splits {
        abi {
            isEnable = gradle.startParameter.taskNames.any { Regex("(?i)(perf|release)").containsMatchIn(it) }
            reset()
            include("arm64-v8a")
            isUniversalApk = true
        }
    }
    // 自带的运行环境(assets/runtime/rootfs.tar.xz,tools/sandbox/build-runtime.py 生成)已是 xz,不再压一遍
    // 组件库的开发页 assets/miniapp-lib/1/test.html 留在源码里(在那个目录起本地服务器就能打开),不进 APK;
    // 写了这一项就不再套 aapt 的缺省规则,前面几条照抄缺省(隐藏文件、版本库目录、备份文件)
    androidResources {
        noCompress += "xz"
        ignoreAssetsPatterns += listOf(
            "!.svn", "!.git", "!.ds_store", "!*.scc", ".*", "<dir>_*", "!CVS", "!thumbs.db", "!picasa.ini", "!*~",
            "!test.html",
        )
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 评测任务集(仓库根目录 eval/tasks)打进测试包的 assets,真机评测跑器从那里读题
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("eval/tasks"))

    buildTypes {
        // 发布包不可调试（发布清单核死项）：显式写死，不靠 AGP 默认。
        getByName("release") {
            isDebuggable = false
        }
        // 真机验收时并排安装,保留发行版和用户数据;默认构建标识不变。
        if (providers.gradleProperty("devInstall").isPresent) getByName("debug") {
            applicationIdSuffix = ".dev"
            resValue("string", "app_name", "挞控 Dev")
        }
        // 核心打磨(2026-12-10,报告第 16 节第 3 项):debug 包也开 R8 与资源
        // 压缩,并只带 arm64-v8a 原生库。守护进程/客户端与 App 同包,dex 瘦身
        // 直接降每命令进程地板与守护进程的 dex 文件映射(PSS_File);手机只有
        // arm64 一种架构,x86/x86_64/armeabi-v7a 的 MLKit 原生库约 30MB 纯属白带。
        // 字符串拉起的入口类(MikaCtlMain 等)的 keep 规则在 proguard-rules.pro。
        getByName("debug") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 无电脑通道:模拟器测试用 -PemuX86 切 x86_64(Go 子进程不能走 arm 转译)
            if (providers.gradleProperty("emuX86").isPresent) ndk { abiFilters += "x86_64" }
            else ndk { abiFilters += "arm64-v8a" }
        }
        // 看流畅度用的包:和发布版一样不可调试(调试包不做预先编译,界面慢好几倍,手感不作数),
        // 用本机调试签名,能直接覆盖调试包、保留数据;可被性能工具采样。./gradlew :app:assemblePerf
        create("perf") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isProfileable = true
            matchingFallbacks += "release"
            // 真机比较滑动手感也用优化包,仍覆盖 .dev 测试版并保留它的数据。
            if (providers.gradleProperty("devInstall").isPresent) {
                applicationIdSuffix = ".dev"
                resValue("string", "app_name", "挞控 Dev")
            }
        }
        // 本地日志检查包：并排安装，允许 adb run-as，首次启动即记录详细 Trace。
        create("logs") {
            initWith(getByName("perf"))
            applicationIdSuffix = ".logs"
            versionNameSuffix = "-logs"
            isDebuggable = true
            isProfileable = false
            resValue("string", "app_name", "挞控 Logs")
            buildConfigField("boolean", "ADB_LOGS", "true")
            matchingFallbacks += "release"
        }
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
        resValues = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.protobuf.lite)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.window)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    // 两种识别模型都随 APK 安装；首次使用不依赖 Play 服务下载。
    implementation(libs.mlkit.text.recognition)
    implementation(libs.mlkit.text.recognition.chinese)
    // 微信绑定二维码只在本机编码，不调用在线图片服务。
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // 无电脑通道阶段 4:界面壳 Miuix 玻璃栈 + 配对二维码
    implementation(libs.zxing.core)
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc05")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-rc05")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol-android:0.9.5-rc05")
    implementation("top.yukonga.miuix.kmp:miuix-material-android:0.9.5-rc05")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.5-rc05")
    implementation("top.yukonga.miuix.kmp:miuix-squircle-android:0.9.5-rc05")
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:0.9.5-rc05")
    // 无电脑通道阶段 2:无线调试自举(App 内 ADB 客户端 + Conscrypt TLS + 证书生成)
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // 沙箱路径契约(core 的 testFixtures):AndroidSandbox 在 JVM 与真机上都跑同一套
    testImplementation(testFixtures(project(":core")))
    androidTestImplementation(testFixtures(project(":core")))

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    // Compose BOM 的旧传递版本在 Android 17 上调用已移除的 InputManager.getInstance。
    androidTestImplementation(libs.androidx.test.espresso)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.junit)
}

// JVM 单测只在 debug 上跑:release/perf/logs 的代码与 debug 相同,各编一遍、跑一遍只是重复(裸 :app:test 还会因此内存不够)
androidComponents {
    beforeVariants { variant -> if (variant.buildType != "debug") variant.enableUnitTest = false }
}

// 发布包签名:assembleRelease 出包后接着用发布密钥签,并带上从旧证书(早期版本用的本机调试证书)换到发布密钥的
// 证明 signing/mika.lineage,装着旧版的手机能直接覆盖升级。密钥和密码只放在本机 ~/.gradle/gradle.properties
// (mikaReleaseStoreFile / mikaReleaseStorePassword / mikaReleaseKeyAlias / mikaOldStoreFile),缺了就跳过,
// 产物仍只是 *-unsigned.apk。签好的包:outputs/apk/release/Mika-v<版本>.apk、Mika-v<版本>-arm64.apk。说明见 docs/dev/release.md
val releaseSigning: Map<String, String?> =
    listOf("mikaReleaseStoreFile", "mikaReleaseStorePassword", "mikaReleaseKeyAlias", "mikaOldStoreFile")
        .associateWith { providers.gradleProperty(it).orNull }
val signReleaseApks by tasks.registering {
    description = "Signs the release APKs with the release key and the rotation lineage from the old certificate."
    onlyIf { releaseSigning.values.all { it != null } }
    val version = android.defaultConfig.versionName
    val dir = layout.buildDirectory.dir("outputs/apk/release")
    val lineage = file("signing/mika.lineage")
    val apksigner = android.sdkDirectory.resolve("build-tools/${android.buildToolsVersion}/apksigner")
    doLast {
        val out = dir.get().asFile
        mapOf("universal" to "Mika-v$version.apk", "arm64-v8a" to "Mika-v$version-arm64.apk").forEach { (abi, name) ->
            val signed = out.resolve(name)
            val process = ProcessBuilder(
                apksigner.path, "sign",
                // 第一个签名者是旧证书:v1/v2 签名和换钥证明都要它
                "--ks", releaseSigning.getValue("mikaOldStoreFile"), "--ks-pass", "pass:android",
                "--ks-key-alias", "androiddebugkey", "--key-pass", "pass:android",
                "--next-signer", "--ks", releaseSigning.getValue("mikaReleaseStoreFile"),
                "--ks-pass", "env:MIKA_RELEASE_STORE_PASSWORD", "--ks-key-alias", releaseSigning.getValue("mikaReleaseKeyAlias"),
                "--lineage", lineage.path,
                // 默认只在 Android 13+ 换用新密钥;minSdk 29 的手机都认 v3 换钥,统一从 Android 9 起用新密钥
                "--rotation-min-sdk-version", "28",
                "--out", signed.path, out.resolve("app-$abi-release-unsigned.apk").path,
            ).inheritIO()
            process.environment()["MIKA_RELEASE_STORE_PASSWORD"] = releaseSigning.getValue("mikaReleaseStorePassword")
            check(process.start().waitFor() == 0) { "apksigner failed for $name" }
            out.resolve("$name.idsig").delete()
        }
    }
}
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(signReleaseApks) }

// LicensesTest 读仓库的 licenses/THIRD_PARTY_NOTICES.md:让它参与测试的增量判断
tasks.withType<Test>().configureEach {
    inputs.file(rootProject.file("licenses/THIRD_PARTY_NOTICES.md")).withPropertyName("thirdPartyNotices")
}
