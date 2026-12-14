# 挞控阶段四报告：界面壳 + 真机保活

日期：2026-12-14

公开仓副本说明：本文为阶段四报告的公开版，个人域名、节点地址与测试登录链接已脱敏，技术结论与实测数据未改。
范围：界面壳四页、配置 API 全流程、托管联调、官方扫码登录链接、真机保活与 FlClash 共存。未发 Release、未改公开仓版本号。

## 1. 构建修复（AGP 9 脚本 API）

构建树迁 AGP 9.4.1 / Kotlin 2.4.20 / Gradle 9.9.4 后卡在两处脚本 API 移除，`mika-op/app/build.gradle.kts` 按行号修复：

- 第 180 行：`variant.enableUnitTest = false`（AGP 9 已移除）→ `variant.hostTests.values.forEach { it.enable = false }`，保留「非 debug 变体不编单测」的原意。
- 第 196 行：`android.sdkDirectory`（AGP 9 已移除）→ `androidComponents.sdkComponents.sdkDirectory.get().asFile`。

构建纪律：构建与模拟器严格串行，限堆 2GB、max-workers=2、nice，每步先查 free。

续跑补记（2026-12-14 下午）：

- `buildFeatures` 补 `resValues = true`（logs build type 自定义 resValue 报错）。
- AndroidManifest 补 `<uses-sdk tools:overrideLibrary="top.yukonga.miuix.kmp.blur" />`（miuix-blur minSdk 33 高于 app minSdk 29）。
- 补 `implementation(libs.zxing.core)`（ShellActivity 生成二维码用 QRCodeWriter，版本目录已有 zxing 3.5.3 条目）。
- Go 子进程双架构（x86_64 / arm64-v8a）用 NDK 27.2.12479018 clang 重编后入 jniLibs。
- 构建环境：`JAVA_HOME=$HOME/xuniping/mika-build/jdk`（Temurin 17.0.21.1；用 jdk21 会因 Kotlin toolchain 17 缺失失败）、`ANDROID_HOME=$HOME/android-sdk`、构建命令 `./gradlew :app:assembleDebug -PemuX86 --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2048m`（nice -n 10）。
- 产物：`app-debug.apk`（com.an.tartop versionCode 58 / versionName 0.1.57），含双架构 `libtartop_tsnet.so`。

## 2. API 与界面项对照表

界面壳每个设置项在命令通道都有等价 API，改的是同一份 auth.json / 通道配置，互相同步。配对码只在手机端显示，不经 API 返回。

| 界面项 | 界面位置 | 等价 API | 鉴权 |
|---|---|---|---|
| 通道状态总览（节点/配对/令牌/暂停/无障碍/电池） | 主页 | GET /config/status | 无（与 /status 同级） |
| 暂停/恢复通道 | 主页、权限页 | POST /config/pause {paused} | 操控令牌（暂停状态下仍可恢复） |
| 控制面三选一（官方/托管/自填） | 配对页 | POST /config/control-plane {mode, control_url?, auth_key?, hostname?, scope?} | 无（配对前可用） |
| 生成配对码（选授权级别） | 配对页 | POST /config/pair/open {scope} | 无（码只显示在手机端） |
| 关闭配对 | 配对页 | POST /config/pair/close | 无 |
| 提交配对码换令牌 | （Muse 侧） | POST /pair {code, label} | 配对码本身 |
| 令牌分级升/降（只读↔操控） | 权限页 | POST /config/token/scope {id, scope} | 操控令牌 |
| 吊销单个令牌 | 权限页 | POST /config/token/revoke {id} | 操控令牌 |
| 吊销全部令牌 | 权限页 | POST /config/token/revoke-all | 操控令牌 |
| 敏感名单查看 | 权限页 | GET /config/sensitive | 任意有效令牌 |
| 敏感名单加入 | 权限页 | POST /config/sensitive/add {pkg, name, group} | 操控令牌 |
| 敏感名单移除 | 权限页 | POST /config/sensitive/remove {pkg} | 操控令牌 |
| 无障碍/电池/保活状态 | 设置页、主页 | GET /config/status（app 段：a11y_enabled、battery_exempt、mode 等） | 无 |
| 操控命令（open/launch/tap/tree/shot…） | —（壳不提供操控） | POST /cmd {argv} | 按分级（只读/操控） |
| 取截图文件 | — | GET /file | 任意有效令牌 |

注：无障碍开启、电池优化豁免、无线调试开关是系统设置，API 只能读状态、给引导，不能代开（系统限制），界面壳设置页与 Muse 指引都走「读状态→引导用户点一次→回读确认」。

## 3. 模拟器验收

模拟器 tartop35b（-memory 2048 -cores 2 -no-window -no-audio -gpu swiftshader_indirect），试点 headscale 在公司电脑 `~/hs-pilot`（试点局域网地址）。

### 3.1 配置 API 全流程（stage4test）

2026-12-14 16:26:37 CST `STAGE4TEST ALL PASS`，共 28 项 PASS（日志 `stage4-evidence/stage4test-final.log`）：status_ok、status_has_appstate（mode=custom、a11y=true、battery=true）、control_plane_custom、双令牌 pair_open/pair_ok、token_listed、cmd_ping、cmd_open、cmd_launch、cmd_tap_control、scope_to_read、tap_denied_read（403 scope_denied）、scope_to_control、tap_ok_control、pause_set、paused_rejected（403 paused）、pause_cleared、resumed_ping、sensitive_list、sensitive_add、sensitive_launch_denied（403 sensitive_app）、sensitive_remove、sensitive_removed_launch_ok、cmd_close、revoke_ok、revoked_rejected（401 unpaired）、revoke_admin_ok。

验收中发现并修复的产品问题：

- 自填控制面 URL 校验拒了试点 http 地址：`validCustomControlURL` 改为 https 放行、http 仅限私有/环回/链路本地 IP 与 localhost、*.local。
- 控制面切换请求等 ack 20 秒，响应死在子进程重启里（拨号器 60 秒超时）：改为写请求后立即返回（applied:false，轮询 /config/status）。
- 暂停死锁：暂停后所有令牌请求被 403，连恢复请求也被拦：新增 `authenticateMode(allowPaused)`，配置类端点暂停态下放行鉴权，/cmd 等操控端点保持拦截。
- 壳自愈：App 进程被系统回收后粘性服务未重启、通道静默断连约 5 分钟：ShellActivity.onResume 在通道已启用且服务未运行时拉起 TsnetService + BootstrapService。
- ChannelConfig 写配置用 apply() 异步落盘，进程死亡丢写（控制面切换后强停重开回退旧配置）：四处改 commit()。

### 3.2 界面壳四页

截图在 `stage4-evidence/`：`s4-home.png`、`s4-pair.png`、`s4-perm.png`、`s4-settings.png`（浅色，2026-12-14 15:45 CST）、`s4-home-dark.png`、`s4-pair-dark.png`（深色，16:28 CST）。配对页三选一文案正常（官方/托管/自填；托管文案「协调服务器在国内，海外用可能绕、不稳」）。已知界面小问题：托管模式下配对页「使用中」标记曾落在自填行（托管把 hs 地址填进了自填字段展示），2026-12-14 晚已修，真机与模拟器标记均正确。

### 3.3 官方扫码登录链接

2026-12-14 16:29 CST：配对页点官方「选用」后 tsnet.log 出现 `[官方登录链接，测试生成，已脱敏]`，appstate.json 的 login_url 同值，截图 `s4-official-login.png`。该链接为测试生成，未实际登录。

### 3.4 托管联调

托管全流程验收（领钥匙→入网→配对→操控矩阵→隔离）在托管 headscale 报告中记录（`hosted-headscale-report.md`），本节只记阶段四侧结论：托管领钥匙改走 Go 子进程代发（原因见托管报告），壳配对页「托管」选用后通道自动重启入网，配对码经通知与配对页双路显示，托管首配窗口与服务端绑定 TTL 对齐为 10 分钟。

## 4. 真机保活

真机 Xiaomi 17（HyperOS 4 / Android 17），测试包为阶段四 arm64 debug 包（versionCode 58 / 0.1.57，含 IslandService 修复，见 4.3）。验前备份 `/data/local/tmp/tartop-backup-0.1.57.apk` 在位（17.3MB）。通道先走试点 headscale（公司电脑局域网），后因手机离开家庭 WiFi 切托管（见 4.4）。

### 4.1 全矩阵（stage4test，真机）

- 试点网首跑（2026-12-14 17:43 CST）：39 项 PASS、3 项 FAIL。3 项失败同源：测试把 `com.android.settings` 加入敏感名单并预期设置在前台，但 HyperOS 启动设置后前台包名是 `com.miui.securitycenter`，tree/file 按前台包名判定放行——是测试的包名假设不成立，不是拒绝逻辑失效。
- 拨号器改双包名（启动拒绝按目标包 `com.android.settings`、tree/file 拒绝按前台包 `com.miui.securitycenter`，两包都入名单）后在托管网复跑：2026-12-14 18:33:13 CST `STAGE4TEST ALL PASS`，43 项 PASS（日志 `stage4-evidence/phone-stage4-hosted.log`）。
- 产品建议（已落实）：默认敏感名单补各厂商设置/安全中心别名包（小米/ColorOS/华为），2026-12-14 晚已补并复测通过（见第 5 节）。

### 4.2 保活项

- 杀子进程：kill tsnet 子进程后监督循环按退避重启（本轮退避已涨到 30 秒），新子进程恢复 Running 并重新监听 18081。
- 杀 App 进程：kill -9 后 App 与子进程全死，粘性服务重启在约 5 分钟内未发生（HyperOS 对被杀进程的粘性重启不可靠）；经虚拟屏重开壳后 onResume 自愈拉起服务与子进程（18:08:08 CST 恢复）。结论：进程被杀后的恢复靠「用户打开壳」或开机自举，壳不在前台时无自动恢复时延保证——与模拟器观察一致，真机同样成立。
- 息屏 Doze：`dumpsys deviceidle force-idle` 强制深睡 45 秒，App 与子进程 pid 不变、未被杀；解除后通道正常。
- FlClash 共存：真机全程 FlClash 在跑（主组香港家宽、AI 组美国节点分流）。试点网阶段子进程 3 秒入网（局域网直连，tsnet 自带接口绑定绕过 VPN）；托管阶段经移动数据入网并与公司电脑拨号器打洞直连（curaddr 为手机移动数据公网地址）。通道与 FlClash 无冲突。
- 锁屏与重启自举：重启自举已于 2026-12-14 20:16 CST 用户在场补验通过（解锁后约 30 秒内无线调试自开、守护进程自起 pid 15681、托管通道入网、tree 可读；证据 stage4-evidence/bootstrap-observe-result-20261214.md）。锁屏不断连已于同晚 20:58–21:08 CST 补验通过（锁屏 10 分钟 21 次 ping 全通、0 失败，守护进程 pid 全程不变，3 次 tree 冒烟全过；证据 stage4-evidence/lockscreen-test-20261214.md）。

### 4.3 真机新发现：IslandService 前台服务超时崩溃（已修）

试点网矩阵第二轮（2026-12-14 17:48 CST）App 进程连崩三次：`ForegroundServiceDidNotStartInTimeException`（IslandService）。根因：守护进程以 startForegroundService 拉起 IslandService，但 TOGGLE/HIDE 等分支不调用 startForeground 就返回，5 秒超时被系统杀进程，通道子进程被连带杀死。修法：onStartCommand 入口无条件先 startForeground 再分支处理。修复包重跑矩阵暂停/恢复段全过，未再崩。注意：用户现装的 0.1.55 正式版含同一 IslandService 代码路径，此崩溃在日常使用中同样可能触发（守护进程动作脉冲走 TOGGLE/HIDE 时），建议随下个版本带上修复。

### 4.4 托管真机验收（附带）

手机离开家庭 WiFi 后试点局域网控制面不可达（路由走移动数据），切托管：壳配对页选「托管」→ Go 子进程领钥匙 → 3 秒入网（托管节点地址，中继 sfo，非自建中继）→ Muse 侧只带 6 位码领钥匙 → stage3test hosted 矩阵全 PASS（未配对拒绝、错令牌拒绝、错码拒绝、配对、ping、open、敏感启动拒绝、launch/tree/tap，日志 `stage4-evidence/phone-hosted-test.log`）。真机国内移动数据路径上 Go 子进程领钥匙一次成功，Conscrypt 指纹 RST 的绕法在真机成立。

### 4.5 子进程状态残留卡死（已修壳直切路径）

子进程多次重启后出现 `state is NoState. Ignoring authkey`：状态目录残留使 authkey 被忽略，子进程卡在 NeedsLogin/Starting，Up 超时退出、监督循环反复重启也恢复不了；手动清 tsnet-state 目录后一次注册成功。冒烟复现定位到壳直切路径漏清：配置 API 路径靠 TsnetService.pendingStateClear 清状态，壳 restartChannel 此前不清。已修：restartChannel 在停服务后删 `channel/tsnet-state` 再拉起。另在冒烟中发现 stage3-src/main.go 的两处修复（dnscache Forward 接管、provision 模式分发）曾被并行同步覆盖丢失，已补回并重建双架构 .so 与 APK，模拟器托管冒烟 3 秒入网通过。子进程侧「NoState + 有 authkey 时自动清状态重注册」已于 2026-12-14 晚补齐（见第 5 节）。

### 4.6 收尾

2026-12-14 晚收尾轮（用户定保留新包 s4fix9）：真机现装 s4fix9（SHA-256 前缀 79d2e4c9，与构建产物一致）；通道切官方模式并关闭（mode=official、enabled=false）、测试令牌吊销清空（tokens=[]）、虚拟屏全关（仅 Display 0）、岛已收、光圈关（glow_enabled=false、无 overlay 窗）、守护进程与 tsnet 子进程停、adbd 端口 0、mode=virtual、无障碍=1 且组件在列。备份两份在位：`/data/local/tmp/tartop-backup-pres4fix9-20261214.apk`（装 s4fix9 前的 s4fix7）与 `/data/local/tmp/bootstrap-prep-backup-20261214/`。证据：stage4-evidence/stage4-closing-20261214.md。

## 5. 判定与未验项

**阶段四判定：有条件过关**（2026-12-14 晚收尾轮）。界面壳四页、配置 API 全流程、托管联调、真机保活、重启自举、锁屏不断连、审计修复、16KB 对齐、更新后自恢复、权限自检、光圈会话制、UI 卡片间距均已实测通过（收尾证据：stage4-evidence/stage4-closing-20261214.md）。未验项均为需用户账号或长时窗口的项目，列入定版试用补验，不阻塞阶段五开工。

本节原列问题已于 2026-12-14 晚缺口轮+收尾轮逐项关闭：

- 敏感名单 GET 暂停态：已走 allowPaused 鉴权，stage4test `sensitive_get_paused_ok` 真机+模拟器均 PASS。
- 装包更新后通道服务不自恢复：已补四层自恢复（MY_PACKAGE_REPLACED 接收器、FGS 被拦排加急作业、守护进程看门狗、无障碍重连触发）+守护进程按 apk_mtime 自升级；真机覆盖安装 s4fix9 后未开 App、20 秒内服务自起、status 200；模拟器看门狗隔离复测（关无障碍+杀进程）通过。
- 子进程侧 NoState 自动清状态重注册：已修，状态损坏两种场景实测一次重注册成功（坏自填 URL 分支未单独隔离，证据等级：场景实测）。
- 默认敏感名单厂商别名：已补小米/ColorOS/华为设置别名包，stage4test `sensitive_alias_default_denied/restored` 真机+模拟器均 PASS。
- 托管模式配对页「使用中」标记落错行：已修，真机与模拟器托管行标记均正确。
- 16KB 页对齐系统警告：`libtartop_tsnet.so` 已按 16KB max-page-size 重编，真机装修复包无警告对话框、全库 LOAD 对齐 0x4000。
- 权限自检：设置页新增四项自检清单（通知/悬浮窗/无障碍/无线调试自授权）+主页自检行+启用前缺项弹窗，模拟器缺项弹窗与真机四绿均已实测。
- 光圈自动恢复：改为会话制（只在操控时亮），真机三步验证全过。
- 设置页卡片重叠：双卡加 12dp 间距，真机整页截图确认正常。
- 托管网陈旧节点已清理（13→2）；托管相关证书到期日已实测登记，续期提醒已提前设置。

剩余未验项与限制：

- 官方扫码登录只验到登录链接生成，未走完真实账号登录入网（需用户账号扫码，定版试用时补验）。
- 凭据加密存储解锁前通道可用性未隔离（重启自举实测为解锁后约 30 秒全链恢复）。
- 锁屏不断连已验 10 分钟窗口；8 小时长跑未测。
- App 进程被系统回收后粘性服务重启仍无时延保证（真机 kill -9 约 5 分钟未自恢复，见 4.2）；已由四层自恢复兜底，进程死亡后由看门狗/广播层拉回（隔离复测 3 秒内自起），但极端省电策略下仍可能延迟。
- 模拟器 Settings 任务残留主屏时虚拟屏 launch 会把已有任务带到主屏、tap 报 foreground_unknown：复跑验收前需 force-stop Settings 并关残留虚拟屏；真机上同类任务栈行为未验。
- 控制面切换时子进程状态重置靠 TsnetService 的 pendingStateClear 标记（applyConfigRequest 在 control-plane 动作时置位，监督循环在下次拉起子进程前清 tsnet-state）；旧版本升级路径未验。
- 模拟器无线调试自举 mDNS 发现超时（模拟器限制），模拟器守护进程靠 adb shell 手动拉起；真机自举已验通，不影响产品判定。
