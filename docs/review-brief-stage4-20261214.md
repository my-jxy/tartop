# 挞控阶段四评审简报（给小号）

仓库：https://github.com/my-jxy/tartop
待审提交：`b0e32e5`（main，阶段四收尾：无电脑通道全量入仓）
对应真机包：s4fix9（versionCode 58 / 0.1.57，2026-12-14 晚装机验证）

## 项目一句话

挞控是给 Muse 用户用的安卓操控 App：App 提供原语（虚拟屏、读控件树、点按、配方回放），判断层由使用者的 Muse 按随附技能包执行。阶段四给它加了无电脑通道，普通用户不用常开电脑、不用 root，手机装上 App 就能让云端 Muse 经尾网连进来操控。

## 阶段四做了什么

通道由两部分组成：App 内的 Go 子进程（tsnet 加入尾网，在尾网接口监听 HTTP 命令通道）和 Kotlin 侧的配置、配对与自恢复逻辑。控制面三选一：官方 Tailscale 扫码登录、厂商托管 headscale、自填 ControlURL。配对走 6 位码换令牌，令牌分只读和操控两级，配对码只在手机端显示，不经 API 返回。

本轮还做了这些：

- 界面壳四页（主页、配对、权限、设置），每个设置项在命令通道都有等价 API，改的是同一份配置。
- 安全审计一轮，修了敏感禁区可绕过、零令牌改配置窗口、状态接口未鉴权泄露、请求 id 碰撞串话、暂停后无法恢复、auth.json 竞态与损坏静默清空、type 输入不了空格等问题。修复后真机验收矩阵 46 项全过，模拟器 45 项全过。
- 16KB 页对齐：Go 子进程按 16KB max-page-size 重编，真机无系统警告。
- 自恢复四层：覆盖安装广播接收器、FGS 后台启动受限时排加急作业、守护进程看门狗、无障碍重连触发；守护进程按 apk_mtime 自升级。真机覆盖安装后未打开 App，20 秒内通道服务自起。
- 权限自检：通知、悬浮窗、无障碍、无线调试自授权四项，缺项在界面标红并给跳转，启用通道前缺项弹窗说明。
- 重启自举真机实测：解锁后约 30 秒无线调试自开、守护进程自起、通道入网可读树。锁屏 10 分钟探活 21 次全通。
- 光圈改会话制（只在操控时亮），岛前台服务超时崩溃修复，设置页卡片间距修复。

阶段四判定为有条件过关，细节在仓库 `docs/stage4-report.md`。

## 请重点审什么

按重要程度排，前四项是安全面，请逐项给出结论（通过 / 有问题，问题请带文件与行号）：

1. **通道鉴权与令牌分级。** 入口在 `channel-tsnet/auth.go` 和 `config.go`，App 侧在 `ChannelAuth.kt`。重点看：无令牌和错令牌的拒绝路径、只读令牌能跑的命令集合是否真的只读（open/close 的放行边界）、配对码的哈希存储与锁定计数、吊销全部后配对窗口是否还会自动打开、暂停状态下配置端点的放行范围有没有开过头。
2. **敏感名单。** `SensitiveApps.kt` 与 Go 侧判定。名单口径是只禁银行与支付金融类。重点看：前台包名未知时的拒绝是否覆盖 tree、tap、shot、file 全部端点；厂商别名包（小米、ColorOS、华为的设置与安全中心）补得全不全；名单增删的记账有没有覆盖配对状态的竞态。
3. **tsnet 子进程与状态恢复。** `channel-tsnet/main.go`、`TsnetService.kt`、`BootstrapService.kt`。重点看：NoState 加 authkey 时的自动清状态重注册会不会误删正常状态；控制面切换时 pendingStateClear 的时序；子进程监督退避与看门狗拉回的触发条件，会不会在用户关通道后误拉；auth.json 两侧（Go 与 Kotlin）并发写的原子性。
4. **更新自恢复四层。** `ChannelRecoverReceiver.kt`、`ChannelRecoverJobService.kt`、`BootReceiver.kt`、`MikaCtl.kt` 的 watchdogTick。重点看：四层触发条件有没有互相打架或重复拉起；apk_mtime 自升级判据的定格时机；广播接收器的导出与权限门（ChannelRecoverReceiver exported=true 加自定义 action，有没有被第三方 App 滥用的面）。
5. **权限自检与界面壳。** `ChannelStatus.kt`、`ShellActivity.kt`。自检四项的判定口径对不对；启用前弹窗的「仍要开启」路径会不会让通道在缺权限时半死不活。
6. **Go 与 Kotlin 的边界。** 两侧共写 auth.json 与通道配置的契约：谁写什么、失败时谁兜底、日志有没有把令牌或配对码打出来。另外 `ChannelTestActivity` 在正式包里 exported=true，请判断该不该在发布前关掉或加权限门。

顺带看一眼构建侧：`app/build.gradle.kts` 的依赖与 abi 切换，`channel-tsnet/README.md` 的构建说明能不能照着编出来。

## 已知未验项

这三项没验，评审时不用当缺陷报，但可以评估风险：

- 官方扫码登录只验到登录链接生成，没走完真实账号登录入网。
- 凭据加密存储在解锁前通道是否可用，未隔离验证（重启自举实测的是解锁后恢复）。
- 锁屏不断连验了 10 分钟窗口，8 小时长跑没测。

另有两处与 s4fix9 构建树的差异，先说明免得对不上：

- 公开仓构建配置是合并版。s4fix9 在 AGP 9.4.1 构建树上编的，公开仓沿用 AGP 8.7.3，只并入了阶段四的依赖与 abi 切换，源码逻辑一致，构建脚本不是逐字相同。
- `FloatWindowService.kt` 带 12 月 12 日的浮窗样式改动，比 s4fix9 构建树里的版本新，未随 s4fix9 上真机。评审时按代码本身看即可。
- 托管端点已脱敏：`ChannelConfig.kt` 与 `provision.go` 里的托管域名是占位 `example.com`，正式托管构建注入真实地址。托管领钥匙的协议逻辑是完整的，请连同「公开协议后领钥匙接口的滥用面」一起评估。

## 关键文件地图

| 位置 | 内容 |
|---|---|
| `app/src/main/java/com/wangzan101/mika/channel/` | 通道全部 Kotlin：壳、配对、配置、状态、自恢复、自举 |
| `channel-tsnet/` | Go 子进程：`main.go` 入口、`auth.go` 鉴权、`config.go` 配置 API、`provision.go` 托管领钥匙 |
| `channel-tsnet/stage4test.go` | 验收矩阵拨号器，46 项断言都在这里 |
| `app/src/main/java/com/wangzan101/mika/cap/phone/shell/MikaCtl.kt` | 守护进程与看门狗 |
| `app/src/main/java/com/wangzan101/mika/ui/IslandService.java` | 岛与光圈（含前台服务超时修复） |
| `docs/stage4-report.md` | 阶段四报告公开版：验收数据、判定与未验项 |
| `docs/INTERFACE.md` | 守护进程命令接口说明 |
| `skill/tartop-phone-control/SKILL.md` | 随附技能包，判断层规矩 |

## 产出格式

请按严重程度列问题：每条给文件与行号、问题是什么、什么条件下触发、建议怎么修。没问题的重点项也请明确说一句通过，方便这边逐项对账。审完把结论发回主号这边，修完再请你复核一轮。
