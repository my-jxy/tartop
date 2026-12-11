# 挞控配方系统 v2（RECIPES）

把一次手动操作录下来、转成可回放的配方文件，之后一条命令重跑整条流程。
回放时等应用一律走守护进程的 `waitfor`（设备侧就绪轮询），不用固定死 sleep；
某步失败立即停下截图存证；验证码这类需要人眼的步骤用 `gate` 人工步暂停，
人工处理后断点续跑。

三件套：

| 组件 | 位置 |
|---|---|
| `waitfor` / `record` / `recipe` 命令 | 守护进程 MikaCtl（见 INTERFACE.md 与本文） |
| 回放器 | `recipes/run.sh`（本体 run.py；默认设备侧回放，`--local` 退回 v1 电脑侧逐步驱动） |
| 配方文件 | `recipes/<name>.json`（回放时同步到手机 `/data/local/tmp/mikaop/recipes/`） |

运行前提：`phone.sh up` 已开场（adbd + 转发 + 守护进程在跑）。配方只面向
**虚拟屏**（守护进程的 open/launch/tap/… 都只作用于虚拟屏；主屏不进配方）。

**v2（2026-12-10 晚）回放下沉设备侧**：整条配方由守护进程内引擎闭环执行，
电脑侧只同步配方、触发一次、收日志/结果/存证截图。步骤语义、退出码、gate
续跑与 v1 完全对齐（本文第 3–5 节照旧适用）；签到配方设备侧实测约 2.9s、
端到端约 6.4s（v1 约 20.3s），链路分解见第 6 节。

## 1. waitfor：就绪轮询原语（守护进程命令）

```sh
mikaop waitfor <displayId> <目标JSON数组的base64> <timeoutMs>
# -> {"ok":true,"displayId":50,"matched":"我的","waitedMs":297,"rounds":1}
# 超时 -> {"ok":false,"error":"waitfor timeout after ...ms (rounds=N): 目标1/目标2"}，退出码 1
```

- 在**设备侧闭环**轮询控件树（复用树桥 fetchTreeJson），任一目标文字在任一
  节点的 text/description 里**子串命中**即返回。子串而非全等：终点文案常带
  变量（如「已连续签到 230 天」），目标给稳定片段即可。
- 参数：目标数组先在电脑侧拼成 JSON 数组再 base64（UTF-8）；
  `printf '%s' '["我的","论坛"]' | base64 -w0`。
- 轮询节奏（守护进程常量）：单轮树桥预算 = min(剩余时间, 3000ms)，
  轮间歇 250ms（WAITFOR_POLL_MS）。displayId=0 与 tree 一样可读主屏。
- 客户端超时自动按 timeoutMs + 15s 放行，不会先被客户端掐断。

## 2. 录制（守护进程命令）

```sh
mikaop record start        # 开始记账
# ……正常经守护进程把流程做一遍（open/launch/tap/swipe/type/key/close）……
mikaop record stop         # 落盘 /data/local/tmp/mikaop/record-draft.json
mikaop record status       # {"ok":true,"recording":true,"events":4}
```

- 只记**经过守护进程的动作**：open（带新 displayId 与尺寸）、launch（包名 +
  应用名）、tap（坐标 + 注入前查树得到的**目标文字**）、swipe（起止 + 时长）、
  type（原文 + base64）、key、close。每条带 seq 与相对录制开始的 offsetMs。
- tree/shot/waitfor/island 等查询命令不入账；主屏走 adbd 的动作不经过守护
  进程，天然不入账。
- 草稿是「原料」不是配方：转正式配方时要人工补等待条件、gate、verify，
  并把不稳定的锚点换掉（典型：签到草稿里 tap 的目标文字是天数「230」，
  每天都变——正式配方改用其下方稳定标签「连续签到」作锚点、录制坐标兜底）。

## 3. 配方格式

JSON，顶层字段：

```json
{
  "name": "xiaomi-community-checkin",
  "title": "小米社区签到",
  "version": 1,
  "description": "可选,说明",
  "steps": [ {…}, {…} ]
}
```

单屏流程：`open` 步建立会话屏，后续步骤默认都作用于它（配方里不写
displayId）。步骤通用字段：

| 字段 | 含义 |
|---|---|
| `type` | 步骤类型（见下表），必填 |
| `waitBefore` | `{"texts":[…], "timeoutMs":毫秒}`：动作前先 waitfor 等这些文字任一出现（等上一步结果落定用） |
| `waitAfter` | 同上，动作后等结果状态出现。**约定：等某步的结果就写在那一步的 waitAfter** |
| `postMs` | 动作后的系统级短延时（毫秒）。**不许拿它等应用加载**——等应用一律 waitfor |

步骤类型：

| type | 字段 | 行为 |
|---|---|---|
| `open` | 可选 `width/height/dpi`（可只给其中几个，缺的用主屏默认） | 开虚拟屏，记为会话屏 |
| `launch` | `package`，可选 `freshStart`（true=先强停再冷启动，防停在半路页面） | 在会话屏启动应用；code 0/4 算成功，其余（如 1=主屏在用、7=另一块虚拟屏在用）算失败并报原因 |
| `waitfor` | `texts`, `timeoutMs` | 等任一文字出现，超时即失败 |
| `verify` | `texts`, `timeoutMs` | 终点断言，与 waitfor 同实现；语义上是「到达这里必须成立」 |
| `tap` | `text`（锚点）, `x/y`（坐标兜底）, 或只有 `x/y` | 有锚点先现查树定位（精确匹配优先，其次最深、其次面积最小，用命中节点中心点）；锚点找不到且有坐标则退回坐标（日志会注明），都没有 → 失败停步 |
| `swipe` | `x1,y1,x2,y2`, 可选 `durationMs` | 滑动 |
| `type` | `text` | 输入文字（回放器负责 base64；日志里 text 脱敏只记字数，但配方文件本身是明文，别把密码写进配方） |
| `key` | `key` | 按键名（back/home/enter/…，同 mikaop key） |
| `gate` | `okTexts`, `captchaTexts`, `timeoutMs` | 人工步，见第 4 节 |
| `close` | — | 关会话屏 |

## 4. gate（人工步）语义

```json
{"type":"gate","okTexts":["已签到"],
 "captchaTexts":["请完成验证","按顺序点击","拖动滑块","安全验证"],
 "timeoutMs":20000}
```

- 回放器把 okTexts+captchaTexts 一起 waitfor，先命中谁算谁：
  - 命中 **okTexts**（正常标记）→ 人工步跳过，继续往下；
  - 命中 **captchaTexts**（验证码标记）→ **暂停**：截现场图，写
    `recipes/state/gate-state.json`（配方名、步号、displayId、命中的验证码
    文字、截图路径、`resumeFromStep`），回放器以**退出码 42**退出；
  - 超时（两类都没出现）→ 按普通失败处理（退出码 1 + 存证截图）。
- 人工处理完（主聊天看图过验证码等），用
  `run.sh <配方> --from-step <gate步号+1>` 续跑：回放器从 gate-state.json
  接管原虚拟屏（屏与应用现场都还在），从下一步继续。
- captchaTexts 是**配方内可改字段**：以目标应用实际验证码界面文案为准。
  签到配方的现值是按小米社区常见点选/滑块验证的通用文案先行配置的——
  2026-12-10 录制时当天已签到、未见真验证码；首次真遇时按现场树文案校准。

## 5. 回放器用法

```sh
recipes/run.sh <配方名|配方路径> [--from-step N] [--local]
```

默认设备侧回放（v2）：run.py 把配方同步到手机、调守护进程 `recipe run`、
拉回逐步日志（原样打印）与存证截图，状态文件照旧写 `recipes/state/`。
`--local` 是 v1 电脑侧逐步驱动的回退开关，语义与退出码不变；它读树要经
`phone.sh`，`run.sh` 会自动把 `TARTOP_PHONE_SH` 指到同仓库的 `tools/phone.sh`，
自备脚本时自己设这个变量覆盖。
多台设备时用 `TARTOP_SERIAL` 或 `ANDROID_SERIAL` 指定序列号（run.py 与
phone.sh 都认这两个，`TARTOP_SERIAL` 优先）。配方 `name` 只许字母/数字/`._-`
且以字母或数字开头（会拼进同步命令与日志文件名，不合法直接报用法错误）。

- 退出码：`0` 成功；`1` 某步失败；`42` gate 暂停；`2` 用法/配方错误
  （含续跑时找不到可接管的屏）；`3` 通道或守护进程错误。
- 每步打时间戳日志（步号、类型、锚点命中点、waitfor 的设备侧实际等待、
  本步耗时），结尾给**链路分解**（总时 / 动作调用 / waitfor 调用 / 取树 /
  其余 / 调用次数与固定地板占比）。日志同时落 `recipes/logs/`。
- 失败行为：第 N 步失败 → 立即停（不继续瞎点）、截一张图存
  `recipes/failures/<配方>-step<N>-<时间>.jpg`、日志报步号与原因、退出码 1。
  失败时虚拟屏**保留现场**不关，方便人工看。
- 续跑 `--from-step N`：从状态文件（gate-state 优先，其次 run-state）接管
  原 displayId，跳过前面的步。状态文件在 `recipes/state/`。
- 回放全程的岛联动照旧：每步动作自动上小岛短标（点击X/打开X/读树中…），
  语义步骤可用 `phone.sh step` 另行设定。

## 6. 样板：小米社区签到

`recipes/xiaomi-community-checkin.json`：open → launch 小米社区（等「我的」
出现）→ tap「我的」（等「连续签到」）→ tap「连续签到」→ gate（已签到 /
 验证码标记）→ verify「已连续签到」→ close。

2026-12-10 从零回放实测：7 步全过，总 20.3s（含回放器启动与地板校准
约 3.8s）；waitfor 设备侧真实等待合计仅 0.83s（就绪轮询基本不等死时间），
总时的大头是电脑侧每次 mika 调用的固定地板（经中继约 1.0–1.4s/次 × 14 次）。
结论（v1 时）：总时大头是电脑侧调用地板，下沉设备侧能砍掉大部分。

**v2 实测（2026-12-10 晚，同配方从零回放）**：设备侧回放总 2.88s
（动作 0.28s / waitfor 等待 2.15s / 取树 0.40s / 其余 0.05s），端到端
6.39s（含配方同步 0.55s、触发往返与日志回传）；对比 v1 约 20.3s，
设备侧快约 7 倍、端到端快约 3.2 倍。剩余大头是应用自身加载的真实等待
（launch 后等「我的」约 1.1s、gate 等「已签到」约 0.68s），地板已基本砍净。
失败路径（改坏锚点去兜底：退出码 1、第 4 步停步、截图存证）与 gate 路径
（构造命中验证码标记：退出码 42 暂停、`--from-step 6` 续跑成功）均已实测。

## 7. 写新配方的方法

判断层（形态选择、锚点稳定化、验证标准）的正本在挞控技能
（`skill/tartop-phone-control/SKILL.md` 的「配方系统」
与「锚点稳定化」两节），骨架模板在技能 `templates/` 目录。本节只记
录制落点：`mikaop record start` 后在虚拟屏把流程做一遍（步骤间用
waitfor 等界面到位，别靠手速），`record stop` 草稿落
`/data/local/tmp/mikaop/record-draft.json`，拉回后按技能的锚点稳定化
规则转正式 JSON。
