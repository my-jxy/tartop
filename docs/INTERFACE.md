# 挞控接口文档

这份文档写给要接挞控、改挞控的 Muse（或其他智能体）。挞控还是半成品，
只在一台小米 17 / HyperOS 4（Android 17）上实测过，接口会变。文档里标了
哪些相对稳定、哪些随时可能改，照着这个预期接。

操控流程和规矩（什么时候该点、怎么收尾、主动学习怎么判断）在技能包
`skill/tartop-phone-control/SKILL.md`，本文只写协议和入口。两边冲突时以技能为准。

## 稳定程度

相对稳定，改动会尽量兼容：

- 守护进程入口类名 `com.wangzan101.mika.shell.MikaCtlMain`（写死在调用命令里）
- 守护进程命令名与参数顺序（见下表）
- 返回的单行 JSON 形态：成功带 `"ok":true`，失败带 `"ok":false,"error":"..."`
- 配方文件格式（顶层 `version: 1`，步骤语义见「配方」节）
- `tools/phone.sh` 的命令面

可能变，不要写死依赖：

- 文件通道的目录布局（`/data/local/tmp/mikaop/` 下的具体文件名）
- 岛的短标文案、时长参数、布局细节（HyperOS 专属，其他品牌没有）
- 实时预览的镜像路径和心跳间隔
- 读树节点数上限、截图默认尺寸/质量等调优参数
- 内部类包名 `com.wangzan101.mika.*` 下除入口类以外的任何类

## 形态

- 手机上跑一个 shell 身份（uid 2000）的守护进程，电脑侧用一次性客户端发命令。
  两者都是 `app_process` 跑同一个入口类：参数 `daemon` 是守护进程，
  其余参数是客户端命令。配了通道时电脑侧也可经常驻长连接转发
  （`tools/resident.py`，见 phone.sh 节「常驻长连接」），消一次性
  客户端冷启动，守护进程命令语义不变。
- 守护进程在自己进程内持有操控层，不依赖 App 界面进程，App 没打开也能用。
- 命令通道是文件：客户端把命令写进 `/data/local/tmp/mikaop/req/`，
  守护进程轮询执行（约 100ms），结果以单行 JSON 写回 `resp/`，
  客户端打印到 stdout，退出码 0=成功、1=失败（配方命令另有退出码，见「配方」）。
- 截图、控件树、日志等产物都落在 `/data/local/tmp/mikaop/` 下。
- 无电脑通道形态：App 侧拉起 tsnet 子进程（Go，`channel-tsnet/`），
  手机作为尾网节点对外提供 HTTP 服务（`/cmd`、`/bin`、`/mcp`、`/file`、
  `/pair`、`/config/*`）。HTTP 层把命令转给同一个守护进程执行，
  鉴权（令牌分级、敏感禁区、暂停、限额）在 HTTP 层完成，
  守护进程命令语义不变。App 进程负责入网、配对码显示与配置应用。

直接调守护进程（一般不用，`tools/phone.sh` 已经包好）：

```sh
APK=$(pm path com.an.tartop | sed 's/^package://')
CTL="com.wangzan101.mika.shell.MikaCtlMain"
mikaop() { CLASSPATH=$APK app_process /system/bin $CTL "$@"; }

# 启动守护进程（已在跑时以退出码 3 拒绝重复启动）
setsid sh -c "CLASSPATH=$APK app_process /system/bin $CTL daemon" \
  >/data/local/tmp/mikaop/daemon.out 2>&1 &
mikaop ping    # {"ok":true,"pid":12345,"displays":[]}
```

两个坑：

- 守护进程和客户端必须走 adbd 的 shell 上下文。用 root 的 `su 2000`
  拉不活守护进程（实测进程不存活且无报错）。
- 守护进程没跑时，客户端是**空输出 + 退出码 0**。判活只能看输出里
  有没有 `"ok":true`，不能看退出码。

## 守护进程命令

坐标都是虚拟屏的逻辑坐标。`displayId` 由 `open` 返回，主屏固定是 0。

| 命令 | 参数 | 说明 |
|---|---|---|
| `ping` | — | 存活与当前虚拟屏列表 |
| `stop` | — | 关全部虚拟屏、收岛、退出守护进程 |
| `open` | `[宽 高 dpi]` | 开虚拟屏，默认用主屏分辨率与 dpi。返回 `displayId/width/height/dpi` |
| `close` | `<displayId>` | 关一块屏，屏上的应用随之结束 |
| `closeall` | — | 关全部虚拟屏 |
| `launch` | `<displayId> <包名>` | 在虚拟屏启动应用，返回 `code`（见下） |
| `top` | `<displayId>` | 这块屏最上面的 Activity 与 taskId |
| `tree` | `<displayId>` | 读无障碍控件树，落盘 JSON（紧凑排版）+ 文本版 + 紧凑版，返回路径与分段耗时 |
| `shot` / `shotjpg` | `<displayId> [宽] [质量]` | 瘦身截图（缩放+JPEG），默认宽 720、质量 60 |
| `shotfull` | `<displayId>` | 全图 PNG，只在取证时用 |
| `shrink` | `<图片路径> [宽] [质量]` | 把已有图片瘦身成同名 `.jpg` |
| `tap` | `<displayId> <x> <y>` | 点按 |
| `swipe` | `<displayId> <x1> <y1> <x2> <y2> [时长ms]` | 滑动，默认 300ms |
| `key` | `<displayId> <键名或keycode>` | back/home/enter/del/tab/esc/up/down/left/right/center/menu/search/space/volume_up/volume_down/power/recent（另有别名 delete/escape/app_switch，大小写不敏感） |
| `type` | `<displayId> <文字的UTF-8 Base64>` | 输入文字，结果 `method` 标明直输还是粘贴 |
| `waitfor` | `<displayId> <目标JSON数组的Base64> <timeoutMs>` | 设备侧轮询控件树，任一目标文字子串命中即返回 |
| `record` | `start\|stop\|status` | 录制经过守护进程的动作，草稿落 `record-draft.json` |
| `recipe` | `run <配方文件名> [起始步] \| status` | 设备侧回放配方，见「配方」 |
| `island` | `step <Base64文字> [glow on\|off] \| status \| glow \| show \| hide` | 岛的语义步骤与显隐，见「超级岛」 |
| `pulse` | `<动作> [目标] [end]` | 主屏动作的岛短标脉冲，见「超级岛」 |

任意命令可带 `--step <Base64文字>`，顺带设定岛的语义标题（粘性，
直到下一条带 `--step` 的命令替换）。

任意命令也可带多会话参数 `--session <名>` 与 `--priority <n>`
（名限字母/数字/下划线/连字符 1–64 字，优先级 -100–100），
见下节「多会话并行」。不带时是空名共享会话，行为与旧版一致。

## 多会话并行

多个任务可以同时操控手机：每任务一个会话名、各自开虚拟屏、
各自收尾，互不抢屏、不误关对方的屏。

先说清：**会话是协作隔离，不是安全隔离**。会话名只是任务之间
互相避让、各自收尾的约定，不是权限边界——任何会话都能按
display id 关掉别人的屏、不带 `--session` 的 `closeall` 关全部。
不要把会话名当访问控制用；真正的访问控制在通道鉴权与敏感
禁区那一层。守护进程侧的隔离：

- **屏归属**：`open` 登记 owner 会话（回执带 `session` 字段）；
  `closeall --session <名>` 只关该会话的屏，不带 `--session`
  仍关全部（旧行为）。`close <id>` 按 id 关，不看会话。
- **岛仲裁**：岛只有一个，按会话优先级渲染（高者胜，同级最近
  活跃者胜）：岛上显示胜者会话的 step/status，短标脉冲只发
  胜者会话的动作；光圈任一会话开着即亮。`island mode
  virtual|real` 是会话级模式，只影响本会话的岛文案。
  优先级经 `--priority` 设定（粘性，之后同会话命令可省略）。
- **静音引用计数**：`launch` 到虚拟屏时守护进程按包静音
  （AppOps PLAY_AUDIO=ignore），关屏时按屏释放引用，计数归零
  才恢复 allow；多会话同包互不误恢复。`stop` 恢复全部。
  旧版守护进程无此能力时 `phone.sh` 侧记账兜底（见下）。
- **命令并发**：截图类（shot/shotjpg/shotfull/shrink/ping/top）
  走独立快速通道，不被长 tree/type/waitfor 堵住；其余命令在
  轮询线程按到达顺序串行执行（命令级串行保安全，任务级并行
  靠多屏隔离）。配方回放走专用线程，同一时刻只跑一条配方
  （配方状态文件与录制账是单例），并发第二条直接拒绝。
  无障碍桥只有一个请求槽，树读取与桥输入动作在守护进程内
  串行化，不会串话。
- **能力位**：`ping` 回执带 `parallel:true`、`mute_refcount:true`
  与 `sessions`（displayId → owner 会话名映射），调用方据此
  判断守护进程是否支持多会话。

并行边界（产品口径）：

- 同一应用不能在两块虚拟屏同时各开一份：第二会话 `launch`
  同包得 code=7（应用在另一屏被别的任务用），这类任务要么
  串行，要么共用一块屏。不同应用异屏并行无冲突。
- 动全局状态的任务（改系统设置、切定位/作用域、主屏操作、
  配方回放）不适合并行：电脑侧用 exclusive 会话类排空独占
  （见 phone.sh 节），守护进程侧配方已单例守卫。
- 轻读（只读接口、不开屏）不占会话，天然可并行。

几个命令的细节：

- `launch` 的 `code`：0=已启动；1=用户正在主屏用这个应用，不启动、
  不打扰主屏（这是保护，不是故障）；2=没有可启动的入口；3=启动出错；
  4=本想冷启动但它在别的屏有任务，改为普通启动；
  7=应用还开在另一块虚拟屏上给别的任务用；8=该用户副本不允许；
  其余=出错。配方 launch 步只认 0/4 为成功。
- `tree` 的 JSON 顶层是 `windows[]`，每窗带
  `display_id/id/type/title/bounds/active/focused`，`root` 是控件树，
  节点含 `package/class/resource_id/text/description/password/bounds/
  clickable/editable/enabled/visible/children`。密码框及其子树不输出文字。
  节点数上限 2500、深度 60。主屏（0）也能读。读树依赖无障碍服务已启用，
  没启用时报 `accessibility service not enabled`。回执另带分段打点
  `fetchMs`（写请求到结果落盘）/`captureMs`（桥内纯走查）/`syncMs`
  （同步副本）与 `jsonBytes`/`compactBytes`；紧凑文本设备侧直出
  `tree-<id>.compact.txt`（与 `tools/tree-compact.py` 同口径），通道
  `tartop_tree format=compact` 直接读它，旧版无此文件时回退整树解析。
- `shot` 返回小图尺寸和原始尺寸（`width/height`、`origWidth/origHeight`），
  在小图上量的坐标按比例换算回原始坐标再点。虚拟屏画面和参数都没变时
  返回 `"unchanged":true`，可以跳过拉图。回执带分段打点
  `frameWaitMs`/`encodeMs`/`totalMs`（主屏为 `captureMs`/`encodeMs`/`totalMs`）。
  刚开屏还没帧时自动等约 3 秒，
  仍无帧返回 `{"ok":false,"error":"no frame yet..."}`。
- 输入命令（tap/swipe/key/type）只认虚拟屏，`tap 0` 报
  `no such display: 0`。主屏手势走 adbd 的 `input` 命令，
  并用 `pulse` 给岛补短标。`tree` 和 `shot` 支持 0。
- `type` 纯 ASCII 走按键事件直输，含中文等字符走剪贴板粘贴，
  粘完延后约 300ms 自动还原用户原剪贴板。
- `waitfor` 是子串匹配：终点文案带变量时（如「已连续签到 230 天」）
  给稳定片段即可。超时返回 `ok:false`、退出码 1。

常见错误：

| 现象 | 原因 |
|---|---|
| 客户端空输出、退出码 0 | 守护进程没在跑 |
| `timeout waiting for daemon` | 守护进程没跑，或重装后 APK 路径变了（重新 `pm path` 取） |
| `no such display` | 屏已关，或守护进程重启过（重启后屏全没了，重新 `open`） |
| `accessibility service not enabled` | 无障碍组件不在启用列表，见「无障碍自愈」 |
| `launch` code=1 | 应用正在主屏被使用，预期保护 |

状态与日志：`status.json`（pid + 屏列表）、`daemon.log`、`daemon.out`，
都在 `/data/local/tmp/mikaop/`。

模式标记 `mode.txt`（内容 `virtual`/`real`，缺省 virtual）在挞控应用
私有目录 `/data/data/com.an.tartop/files/`，由岛上的模式切换按钮读写，
只影响岛的显示文案（后台模式/真屏接管中），不改变守护进程行为。
应用私有目录 adbd shell 一般读不了也写不进（SELinux），有 root 的
环境（adb root 或 su）才能直接读写。通用版 `phone.sh` 不读它；down
会尝试把它写回 virtual，root 写得进就生效，普通 shell 写不进则忽略，
不靠它把关。
默认虚拟屏靠的是流程约定（开虚拟屏干活、主屏只在用户明确要求时动），
不是这个文件在把关。

## phone.sh 通用版接口

`tools/phone.sh` 是给新用户的电脑侧入口，在通道末端能碰到手机的
那台机器上跑（Muse 在云端，够不着用户局域网，通道怎么通见
技能包「带着用户启用」第 2 步；本脚本不负责通道本身）。
USB 插线自动识别唯一设备；无线调试先 `pair` 再 `connect`
（配对地址和连接地址端口不同，别混）。环境变量 `ADB_BIN` 指定 adb 路径，
`TARTOP_SERIAL` 或 `ANDROID_SERIAL` 指定设备（前者优先，run.py 同样认这两个）。

| 命令 | 说明 |
|---|---|
| `pair <地址:端口> <配对码>` / `connect <地址:端口>` | 无线调试配对与连接，connect 会记住地址 |
| `status` | 连接、挞控安装、无障碍组件、守护进程状态 |
| `up '岛文字'` | 开场：连 adb → 无障碍自愈 → 拉守护进程 → 上岛开光圈 |
| `open` / `close <id>` | 开/关虚拟屏（透传守护进程） |
| `launch <id> <包名>` | 虚拟屏启动应用（透传） |
| `tree <id> [--step '步骤']` | 读树，打印紧凑文本（只留文字/可点节点+中心坐标），全量 JSON 落本地 `/tmp/phone-tree-<id>.json` |
| `shot <id> [宽] [质量] [--step '步骤']` | 瘦身截图拉回本地 `/tmp/phone-shot-<id>.jpg`，0=主屏 |
| `tap/swipe/key ...` | 透传守护进程，参数同上表 |
| `type <id> <文字...>` | 输入文字，脚本自动转 Base64（直调守护进程才需自己转） |
| `waitfor <id> <超时ms> <目标文字...>` | 等任一文字出现，脚本自动组 JSON 数组转 Base64；旧式 `waitfor <id> <Base64> <超时ms>` 也认 |
| `recipe run <配方文件> [起始步]` / `recipe status` | 设备侧回放（配方须已同步到手机，同步走 `recipes/run.py`） |
| `record start\|stop\|status` | 录制动作草稿 |
| `step '步骤文字'` | 换岛语义步骤，建议 ≤9 字 |
| `pulse <动作> [目标] [end]` | 主屏动作脉冲 |
| `down [--disconnect]` | 收尾：关虚拟屏 → 停守护进程（自动收岛）。默认不断 adb（下次 up 更快），`--disconnect` 才断开并忘掉记住的地址 |
| `lock status\|acquire\|release` | 会话注册表查看/占位/释放（一般由 up/down 自动做，排查并行冲突时用） |
| `resident start\|stop\|status` | 电脑侧常驻长连接进程启停/状态（见下节；一般自动拉起，不用手动） |

多会话（电脑侧）：环境变量 `TARTOP_SESSION` 给任务起名
（缺省 `adhoc`），`TARTOP_CLASS=parallel|exclusive`（缺省
parallel），`TARTOP_PRIORITY` 岛优先级，`TARTOP_LOCK_WAIT`
占位等待秒数（0=忙就放弃，up 以退出码 3 报 `session-busy`）。
`up` 先占会话位：parallel 与 parallel 可并存，exclusive 等
其他会话全部排空才占位，exclusive 在跑时 parallel 不启动。
`down` 只关本会话的屏并释放会话；还有别的会话在跑时只释放
不停守护进程。会话注册表在状态目录 `sessions/`，带心跳：
心跳超 600 秒、或属主进程已死且心跳超 120 秒的会话判僵尸
可抢占（抢占记 `channel-lock.log`）。`up` 会把守护进程
`ping` 能力位存到状态目录 `daemon-caps.json`：守护进程带
`mute_refcount` 时静音归守护进程引用计数，脚本不再记账。

`tree` 的紧凑文本由同目录 `tools/tree-compact.py` 生成；
要原始 JSON 直接读 `/tmp/phone-tree-<id>.json`，别改脚本输出口径。

### 常驻长连接（电脑侧，可选）

旧路径每条命令都新起 `adb shell` + 远端 `pm path` + `app_process`
一次性客户端，冷启动约 330ms 占端到端大头（2026-12-24 真机分段
实测：设备桥本身约 52ms）。配了通道地址与令牌后，`phone.sh` 的
白名单命令改经常驻进程 `tools/resident.py` 转发：常驻进程持有到
手机通道 `/cmd` 的 HTTP keep-alive 长连接，`phone.sh` 经本地 Unix
socket（状态目录 `resident.sock`，0600）把命令交给它，`tree`/`shot`
产物经通道 `/file` 拉回本地。鉴权、令牌分级、敏感禁区、暂停、
限额仍全部由通道 HTTP 层执行，常驻层只转发（控件树增量合并基准
只留内存、不落盘，见下节）；会话
touch/acquire 由常驻侧按同一注册表格式做，`--session/--priority`
透传守护进程。心跳默认 60s（拉长省电，只保活探活），空闲默认
600s 自动退出。

配置（二选一）：环境变量 `TARTOP_CHANNEL_URL`（如
`http://100.x.y.z:端口`）+ `TARTOP_TOKEN_FILE`，或状态目录下
`channel-url` / `channel-token` 文件。令牌文件权限必须 0600，
过宽拒绝启动；令牌不进日志与进程参数。`TARTOP_RESIDENT=0`
禁用（全走旧 adb 路径），`TARTOP_RESIDENT_AUTOSTART=0` 不自动
拉起，`TARTOP_RESIDENT_HEARTBEAT` / `TARTOP_RESIDENT_IDLE`
调心跳/空闲退出秒数。常驻不在时首条命令自动拉起；
`phone.sh resident start|stop|status` 手动管理，`status` 也会
带一行常驻状态。

回退口径（防重复执行与防绕过）：

- 命令还没发出去就失败（未配置、常驻拉不起、连不上通道）：
  自动回退旧 adb 路径，命令面不变。
- 命令已发出但没拿到响应（超时/连接中断）：**不回退**，报
  `ok:false`——命令可能已在手机上执行，回退重发会让 tap/type
  执行两次；先 `ping`/`tree` 确认状态再决定是否重发。
- 通道明确拒绝（401 令牌、403 敏感/暂停/只读越权、`/file`
  归属/敏感复核拒绝）：原样透传拒绝，**不回退 adb**，避免
  绕过通道的敏感与暂停守卫。
- 不经通道的命令仍走 adb：`stop`（在 `down` 里）、`record`、
  `recipe`、`up`/`down`/`status`/`pair`/`connect`（生命周期命令，
  避免常驻侧会话 touch 在 `down` 释放后重建会话），以及
  `tree`/`shot` 主屏（id=0，`/file` 不开放主屏产物）。

纯电脑侧改动，不涉及装机界面与手机侧代码；设备侧文件桥轮询
（约 100ms）仍在，端到端收益以真机分段对比为准。

### 二进制帧（截图/注入，通道 `/bin`）

截图与注入命令（`shot/shotjpg/shotfull/tap/swipe/type/key`，另
`ping`）优先走通道 `POST /bin` 长度前缀二进制帧，与常驻长连接
同一条 keep-alive 连接：截图字节随响应直传、常驻进程直接落本地
文件，免 `shot` 后再 `/file` 二次往返、免 base64 膨胀。帧头
14 字节大端：`magic"TB" ver=1 type flags reserved seq(4) len(4)`；
type 1=CMD（payload JSON `{"argv":[...]}`）、2=META（JSON
`{status,body,contentType,bytes,unchanged}`）、3=DATA（截图分片，
单帧 ≤64KiB）、4=END（JSON `{bytes}` 对账）。上限：CMD ≤64KiB、
单帧 ≤1MiB、DATA 总长 ≤64MiB，畸形帧执行前拒绝。

安全口径不变：鉴权与 `/cmd` 相同（Bearer 令牌分级、暂停 403），
执行复用同一管线（敏感禁区、执行后复核），截图产物再经 `/file`
同套复核（归属登记、前台敏感）才发 DATA 帧；任一拒绝只回 META、
不带数据，本地不产生新产物。画面未变（`unchanged`）不重发字节，
本地没图时再经 `/file` 补拉。`TARTOP_BINARY=0` 关二进制回
`/cmd` + `/file`；旧通道无 `/bin`（404，命令未执行）时常驻内部
自动回退 `/cmd` + `/file`，不回退 adb 绕过守卫。设备侧文件桥
仍在：守护进程 req 轮询活跃期 5ms/空闲 20ms，通道 resp 轮询
前段 2–5ms 自适应退避，量化延迟较旧固定轮询（20ms+50ms）收窄；
截图编码（缩放+JPEG，默认宽 720/质量 60）与注入本身不变，
端到端收益以真机分段对比为准。

### 控件树增量回传（通道 `/file`，常驻客户端）

`phone.sh tree` 经通道拉 `tree-<id>.json` 时默认走增量：常驻进程
带上次内容哈希请求 `GET /file?name=tree-<id>.json&delta=1&base=<hash>
&session=<会话名>`，通道侧保留上一棵树快照（按令牌+会话+文件名
隔离，内存上限 32 条/16MiB、单快照 4MiB、10 分钟失效），只回
变化节点（`set` 增/改、`del` 删）+窗口与顶层元数据+新版本号与
内容哈希；常驻进程本地合并还原全量 JSON、校验哈希后直写
`/tmp/phone-tree-<id>.json`，`tree` 命令面与输出（compact 文本）
不变。节点标识是窗口序号+子下标路径（无障碍树无稳定节点 id）；
插入/重排会让 diff 变大，增量不比全量小 10% 以上时通道自动回
全量信封。内容哈希排除挥发字段（`request_id`/`captured_at*`/
`capture_ms`），界面没变回 `unchanged`（只带新挥发元数据）。
首次、基准对不上、快照失效、合并校验失败都回/拉全量；旧通道
不认 `delta` 参数原样回全量 JSON，常驻照收。`TARTOP_TREE_DELTA=0`
关增量回全量拉取。归属/敏感复核在增量计算前全部做完：敏感前台
拒绝不回增量、不更新快照，并清掉该树文件两端快照。MCP
`tartop_tree` 仍回全量 compact（调用方无合并状态），不受影响。

## 通道 MCP 接口（无电脑通道）

通道启用后，尾网 HTTP 服务在 `/cmd` 之外另有 `POST /mcp`：
MCP（Model Context Protocol）Streamable HTTP 端点，JSON-RPC 2.0，
无状态（只回 JSON，不开 SSE；GET 返回 405）。支持协议版本
2025-06-18 / 2025-03-26 / 2024-11-05（协商回显客户端版本）。
鉴权与 `/cmd` 相同：`Authorization: Bearer <配对令牌>`，
无/错令牌 401、暂停中 403。

工具与通道命令一一对应，执行走与 `/cmd` 同一条管线
（令牌分级、只读 close 归属、敏感应用禁区、open 限额、
执行后复核全部复用，不另开权限口）：

| MCP 工具 | 通道命令 | 级别 |
|---|---|---|
| `tartop_ping` | `ping` | 只读 |
| `tartop_open_display` | `open [宽 高 dpi]` | 只读（限额内） |
| `tartop_close_display` | `close <id>` | 只读仅限自己开的屏 |
| `tartop_close_all_displays` | `closeall` | 操控 |
| `tartop_launch` | `launch <id> <包名>` | 操控 |
| `tartop_top` | `top <id>` | 只读 |
| `tartop_tree` | `tree <id>` | 只读 |
| `tartop_screenshot` | `shot/shotfull <id>` | 只读 |
| `tartop_tap` | `tap <id> <x> <y>` | 操控 |
| `tartop_swipe` | `swipe <id> ...` | 操控 |
| `tartop_type` | `type <id> <文字>` | 操控 |
| `tartop_key` | `key <id> <按键>` | 操控 |
| `tartop_waitfor` | `waitfor <id> <目标> <超时>` | 只读 |
| `tartop_island` | `island ...` | 操控 |
| `tartop_pulse` | `pulse ...` | 操控 |
| `tartop_shrink` | `shrink <路径> ...` | 操控 |

结果语义：命令回执 JSON 原样进 `structuredContent`，文本内容
给同一份 JSON；`tartop_tree` 另附控件树文本（`format=compact`
默认，与 `phone.sh tree` 同口径的紧凑文本；`text` 全文、`json`
为文本内容里的 JSON 字符串，不是 structuredContent）；
`tartop_screenshot` 另附图片内容（base64），画面未变时回执带
`"unchanged":true`、图片附件仍回读上一张。开屏限额：每令牌
至多 4 块、全局至多 8 块，超限报 `display_limit`。
命令被拒（分级/禁区/守护进程报错）时 `isError=true`，错误码与
`/cmd` 一致（`scope_denied` / `sensitive_app` /
`not_display_owner` / `display_limit` / `main_display_denied` /
`foreground_unknown` 等）；附件回读失败
（如回读时前台已切敏感应用、产物被删）同样 `isError=true`，
不会拿 unavailable 文本冒充成功。参数错误与未知工具走
JSON-RPC 错误 `-32602`。只读令牌调操控工具被拒，
敏感名单命中（前台应用或 launch 目标）被拒，与 `/cmd` 同路。

参数语义（与 `tools/list` 的 schema 一致，schema 是准绳）：

- 未知参数、非整数数值、越界数值一律 `-32602` 报错，
  不静默忽略、不静默钳制成另一个值。
- `tartop_open_display` 的 `width`/`height`/`dpi` 各自可选、
  互不依赖（只给 `dpi` 也成立），缺省项用主屏同尺寸；
  范围 width/height 240–4096、dpi 120–640。
- 并行多任务：`tartop_open_display` 可带 `session`（会话名）
  与 `priority`（-100–100），屏归属与岛显示按会话隔离（见
  「多会话并行」）；`tartop_close_all_displays` 带 `session`
  只关该会话的屏，不带关全部。每任务一个 session 名、只关
  自己会话的屏，收尾互不干扰。
- `tartop_screenshot`/`tartop_shrink` 的 `quality` 可单独给
  （不给 `max_width` 时按默认 720）；范围 max_width 100–4000、
  quality 10–95；`full=true` 时给 `max_width`/`quality` 报错。
- `tartop_type` 只收单行文字：含换行直接 `-32602`，
  多行请分多次调用、行间 `tartop_key enter`；文字原文直传，
  不要自己做 Base64，以 `b64:` 开头的文字也按字面输入。
- `tartop_waitfor` 的 `targets` 是非空字符串数组（任一子串命中
  即返回，空数组或空字符串报错）；`timeout_ms` 默认 15000，
  超过 300000 按 300000 钳制，负数 `-32602`，0 合法
  （只查一轮、查不到立即超时）。超时回 `isError=true`，
  先读树看现状再决定，不要原样重试。
- `tartop_tap`/`tartop_swipe` 坐标为原始像素，范围 0–100000
  （越界 `-32602`；该范围只是参数校验、不是屏尺寸，
  点按坐标取 `tartop_tree` 的中心坐标）；
  swipe `duration_ms` 默认 300，范围 0–10000。
- `tartop_island` 的 `action` 只认 `step`/`status`/`show`/`hide`/
  `glow`。`step`/`status` 必须带 `text`（原文直传，不要自己做
  Base64）；`step` 可带 `on` 顺带开关光圈；`glow` 的 `on`
  不给等于关；`on` 只对 `step`/`glow` 有意义，给
  `status`/`show`/`hide` 会被忽略。`step` 文字是粘性的，
  建议 ≤8 字。
- `tartop_tree` 的 `format` 只认 `compact`/`text`/`json`。
  定位用 compact 的中心坐标；要全字段时用 json 并解析
  文本内容里的 JSON。
- 带 `display_id` 的工具只认虚拟屏：传 0 时，读树/截图/点按/
  滑动/输入/按键/启动/等待回 `main_display_denied`，
  `top`/`close` 回守护进程的 `no such display: 0`。
  主屏操作不经通道。`display_id` 缺失、非整数或为负数
  一律 `-32602`。
- `tartop_launch` 无论 `code` 为何都回 `isError=false`，
  成败看 `structuredContent.code`（0=已启动，1=用户正在主屏用
  该应用、未启动，2=无入口，3=出错，7=在另一虚拟屏被别的
  任务用；MCP 路径拿不到 4/5/6/8）。
  `tartop_tap`/`tartop_swipe`/`tartop_key` 同理看 `injected`
  字段，并用读树或截图复核动作真的生效。
- `tartop_key` 的 `key` 认键名（与守护进程命令节同一清单）
  或数字 keycode。未知键名由守护进程报错（`isError=true`，
  文案 `unknown key`），不是 `-32602`；数字 keycode 无效时
  回执 `injected=false`，须读字段复核。
- `tartop_screenshot` 的 `full=true` 回执没有 `width`/
  `origWidth` 字段，全图坐标 1:1 使用；瘦身图坐标按
  `origWidth/width` 换算回原始像素。刚开屏无帧时守护进程
  等约 3 秒仍无帧回 `no frame yet`，稍等重试截图、
  不要重开屏。
- `tartop_shrink` 与 screenshot 的宽高/质量规则相同，但没有
  `full`、没有 `unchanged`、不附图片，输出为同名换扩展名
  `.jpg`（源本身是 .jpg 时原地覆盖）；`path` 不要带空格。
- 同一虚拟屏的 tree/screenshot 调用在通道内串行执行，
  并发调用不会读到对方的树/图。

## 配置 API（无电脑通道）

界面壳有的每个设置，通道都有等价 API，Muse 问过用户后可直接改；
壳与 API 改的是同一份配置（auth.json + ChannelConfig 偏好），互相同步。

鉴权规则：

- 读状态（`GET /config/status`、`GET /config/sensitive`）：任意有效令牌
  可读，暂停时仍可读（供诊断）；首次配对前的引导期只回最小集
  （无令牌 id/标签、无对端地址）。
- 改配置需操控级令牌。引导期（从未配对成功且零令牌）只放行配对流程
  必需的 control-plane 与 pair/open、pair/close；配对过一次后引导
  窗口永久关闭，吊销全部令牌也不重开。
- 暂停（`POST /config/pause`）验令牌但不查暂停态；暂停方向（关门）
  远程可做，解除方向只许手机端（防操控令牌泄露后自开门），远程
  解除一律拒绝。
- 删敏感条目（`POST /config/sensitive/remove`）只许手机端，远程
  一律拒绝；添加条目远程可做。
- 配对码永远不经 API 返回：`/config/pair/open` 只让手机端生成并
  显示码（通知 + 界面壳），Muse 引导用户看码后经 `POST /pair` 提交。

| 接口 | 说明 |
|---|---|
| `GET /config/status` | 通道状态：入网、控制面、暂停态、令牌列表、App 侧状态（无障碍/电池等） |
| `POST /config/control-plane` | 切控制面：官方扫码 / 自填 ControlURL（https，局域网/回环可 http）/ 厂商托管 |
| `POST /config/pair/open` | 生成配对码（`scope` 为 control 或 read），码只在手机端显示 |
| `POST /config/pair/close` | 关闭当前配对码 |
| `POST /pair` | 提交配对码换令牌（暂停中仍可用，暂停不挡重新配对） |
| `POST /config/pause` | 暂停通道；解除只许手机端 |
| `POST /config/token/scope` | 改令牌级别 |
| `POST /config/token/revoke` / `revoke-all` | 吊销令牌 |
| `GET /config/sensitive` | 读敏感名单 |
| `POST /config/sensitive/add` | 加敏感条目（删条目只许手机端） |

控制面切换经 config-request.json 交给 App 侧执行（写偏好、重启
子进程、托管模式领钥匙），App 应用后写 config-ack.json 回带请求
序号才算应用成功；改完读 `/config/status` 确认，不要凭请求已发
就断定生效。

## 配方

配方是 JSON 文件，一条流程一个文件。回放整条在守护进程内闭环执行
（v2 设备侧回放），电脑侧只同步文件、触发一次、收日志。
格式规范的完整版在 `docs/RECIPES.md`，示例在 `recipes/`。

顶层字段：`name`、`title`、`version`（现为 1）、`description`、`steps[]`。
单屏流程：`open` 步建会话屏，后续步骤默认作用于它，配方里不写 displayId。

步骤通用字段：`type`（必填）、`waitBefore`/`waitAfter`
（`{"texts":[...],"timeoutMs":毫秒}`，动作前/后等任一文字出现；
等某步结果写在那一步的 `waitAfter`）、`postMs`（系统级短延时，
不许拿它等应用加载，等应用一律 waitfor）。

| type | 字段 | 行为 |
|---|---|---|
| `open` | 可选 `width/height/dpi`（可只给其中几个，缺的用主屏默认） | 开虚拟屏 |
| `launch` | `package`，可选 `freshStart`（true=先强停再冷启动） | 启动应用，code 0/4 算成功 |
| `waitfor` | `texts`, `timeoutMs` | 等任一文字出现，超时失败 |
| `verify` | `texts`, `timeoutMs` | 终点断言，同 waitfor 实现 |
| `tap` | `text`（锚点）和/或 `x/y`（坐标兜底） | 先查树定位锚点（精确优先，其次最深、其次面积最小），找不到退回坐标 |
| `swipe` | `x1,y1,x2,y2`, 可选 `durationMs` | 滑动 |
| `type` | `text` | 输入文字（日志里 text 脱敏只记字数；配方文件本身明文，别把密码写进配方） |
| `key` | `key` | 按键 |
| `gate` | `okTexts`, `captchaTexts`, `timeoutMs` | 人工步：命中 okTexts 跳过，命中 captchaTexts 暂停 |
| `close` | — | 关会话屏 |

回放：

```sh
# 配方先同步到手机 /data/local/tmp/mikaop/recipes/（recipes/run.py 自动做）
mikaop recipe run <配方文件名>.json          # 从第 1 步
mikaop recipe run <配方文件名>.json 6        # gate 暂停后从第 6 步续跑
mikaop recipe status
```

退出码：0 成功；1 某步失败（停步、截图存证、虚拟屏保留现场）；
42 gate 暂停（处理完用起始步续跑，接管原虚拟屏）；
2 配方或续跑状态错误；3 通道或守护进程错误（电脑侧回放器）。
逐步日志、失败截图、续跑状态都在 `/data/local/tmp/mikaop/` 下
（`recipe-logs/`、`recipe-failures/`、`recipe-state.json`）。

录制：`record start` 后在虚拟屏把流程做一遍，`record stop` 草稿落
`record-draft.json`。只记经过守护进程的动作，主屏 adbd 动作不入账。
草稿转正式配方要补等待条件、gate、verify，并把不稳定锚点换成稳定标签——
这步由 Muse 按技能包做，不用用户手动改。

## 超级岛上报

岛大卡走系统标准通知模板（玻璃卡+挞子图标，2026-12-11 定版），小岛芯片走 promoted ongoing；语义/状态/短标只收人话短句，JSON 形态或超长会被岛侧拒绝并保留上次。其他品牌形态不同，操控功能不受影响。
守护进程和岛在应用侧固定联动，调用方一般不用管：

- 守护进程启动自动上岛，`stop` 自动收岛。光圈默认不开，
  `phone.sh up` 会显式开（`island step ... glow on`）。
- 语义步骤是粘性的：`--step` 或 `island step` 设定后保持不变，
  显示在小岛摄像头挖孔右侧和大岛标题。
- 每个动作命令执行前自动上报动作状态（正在点击/滑动/输入/截图等，
  带应用名后缀），小岛文字位临时顶替为短标：最长 8 字自截断、
  至少显示 1.2 秒、动作结束后 2.5 秒安静期切回语义。
  tap 短标带所点控件文字，launch 短标带应用名。
- 主屏动作不经守护进程，岛感知不到。主屏操作时手动包脉冲：
  动作前 `pulse tap 签到`、动作后 `pulse tap 签到 end`，
  短标拼成「点击签到」。目标只对 tap/launch 生效。

岛的布局、文案和时长参数都可能变，别依赖具体文字做判断。

## 无障碍自愈

读树依赖无障碍组件
`com.an.tartop/com.wangzan101.mika.a11y.MikaAccessibilityService`
在 user 0 的 `enabled_accessibility_services` 里。覆盖安装 APK
偶尔会把它清掉，所以开场先自愈：`phone.sh up` 已内置，
自己接的话照这个逻辑——读现有值，缺挞控组件才追加写回，
不覆盖别人已启用的服务；`accessibility_enabled` 不是 1 才置 1。
`settings` 命令必须带 `--user 0`，不带会写到别的用户上下文。

```sh
C="com.an.tartop/com.wangzan101.mika.a11y.MikaAccessibilityService"
V=$(settings get --user 0 secure enabled_accessibility_services)
case ":$V:" in *":$C:"*) ;; *)
  if [ -z "$V" ] || [ "$V" = "null" ]; then
    settings put --user 0 secure enabled_accessibility_services "$C"
  else
    settings put --user 0 secure enabled_accessibility_services "$V:$C"
  fi ;;
esac
settings put --user 0 secure accessibility_enabled 1
```

## 改代码入口

工程是标准 Android 工程，构建需要 Android SDK 和 JDK 17：

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

装完（尤其覆盖安装后）先跑无障碍自愈或 `phone.sh up` 复查组件，
再验 `ping` 返回 `"ok":true`。

主要代码位置（包名 `com.wangzan101.mika`，应用包名 `com.an.tartop`）：

| 位置 | 内容 |
|---|---|
| `app/src/main/java/com/wangzan101/mika/cap/phone/shell/MikaCtl.kt` | 守护进程命令协议实现，改命令从这里进 |
| `app/src/main/java/com/wangzan101/mika/cap/phone/display/` | 虚拟屏（AgentDisplay 等） |
| `app/src/main/java/com/wangzan101/mika/cap/phone/a11y/` | 读树、注入、输入 |
| `app/src/main/java/com/wangzan101/mika/a11y/` | 无障碍服务本体 |
| `app/src/main/java/com/wangzan101/mika/capsule/` | 超级岛 |
| `tools/phone.sh`、`tools/tree-compact.py` | 电脑侧入口 |
| `channel-tsnet/` | 无电脑通道尾网 HTTP 服务（Go）：`main.go` 命令管线、`mcp.go` MCP 端点、`auth.go` 令牌分级、`config.go` 配置 API |
| `app/src/main/java/com/wangzan101/mika/channel/` | 通道 App 侧：入网、配对、配置应用、敏感名单、壳界面 |
| `recipes/run.py` | 电脑侧回放器（同步配方、触发、收日志） |
| `skill/tartop-phone-control/` | 给 Muse 的技能包，改流程规矩改这里 |

加新命令的路子：在 `MikaCtl.kt` 加命令处理，返回单行 JSON；
需要电脑侧入口就在 `tools/phone.sh` 加透传；流程层面的规矩写进技能包，
不要只写在代码注释里。

## 已知限制与未验证项

- 只在小米 17 / HyperOS 4（Android 17）实测。其他机型、其他系统版本未验证。
- 岛是 HyperOS 专属；其他品牌无岛，降级表现未验证。
- 无线调试配对全流程、USB 直连、悬浮窗首次授权路径，
  脚本按 adb 标准命令写的，未完整实测。
- 配方录制只覆盖虚拟屏动作；主屏动作不入账，也不能进配方。
- 输入注入只支持虚拟屏；主屏靠 adbd `input` + `pulse`。
- 守护进程回放配方期间是同步闭环，其他命令排队等它跑完。
- 无电脑通道已建成并实测（阶段四有条件过关、阶段五第 1 步 MCP
  全过）：官方扫码真实登录、解锁前凭据可用性、锁屏 8 小时长跑
  三项留灰度试用补验，补验前不要向用户承诺这三项。托管端点
  在线拨号验证同属灰度试用。adb 路线仍可用（root 同款已实测；
  常开电脑中继的 phone.sh 已真机验证，无线调试配对与 USB 直连
  未完整实测）。读树要无障碍权限，小窗预览要悬浮窗权限。
- App 没有行为日志，也没有重复序列自动提示。主动学配方的判断在 Muse 一侧，靠技能包。
