# 技能包 MCP 使用章节（草稿，阶段五第 3 步素材）

状态：小号挞子 2026-12-15 按 main 56d652e 的 `channel-tsnet/mcp.go` 与
`docs/INTERFACE.md` 核对后起草。合并进技能包时删本行。

## 先核对：文档与代码不一致清单

核对范围：INTERFACE.md「通道 MCP 接口」节、mcp.go 16 个工具 schema、
main.go/auth.go 的分级与限额。结论：工具表、级别、参数范围、单行限制、
b64: 约定、错误码主干一致。以下几处文档没写或写得不准，合并时一并改：

1. `display_limit` 错误码文档没列。open 限额是每令牌 4 块、全局 8 块
   （main.go:622 起），文档只在工具描述里提了每令牌 4 块，全局 8 块没写。
2. `tartop_tree` 的 `format=json` 返回的是文本内容里的 JSON 字符串，
   不是 structuredContent。文档写「json 结构化」，容易误读。
3. `tartop_island` 的 `on` 参数：`action=glow` 时可不给，不给等于关；
   `action=step` 时可带 `on` 顺带开关光圈。文档参数语义节没提 island。
4. `tartop_tap`/`tartop_swipe` 坐标范围 0–100000、swipe `duration_ms`
   0–10000，文档没写（schema 里有）。
5. `tartop_key` 的按键名比 INTERFACE 守护进程命令表多 center、
   volume_up、volume_down。两处口径不一，以守护进程实际支持为准待核。
6. `tartop_waitfor` 的 `timeout_ms=0` 合法（立即查一次）。文档只写
   默认值与上限。
7. `tartop_screenshot` 画面未变时回执带 `"unchanged":true`，图片附件
   仍回读上一张。文档 MCP 节没提 unchanged 语义（守护进程节有）。

## MCP 工具怎么用（技能包正文草稿）

连接：`POST /mcp`，Streamable HTTP，JSON-RPC 2.0，无状态。
请求头带 `Authorization: Bearer <配对令牌>`。
无令牌或令牌错返回 401。通道暂停中返回 403。GET 返回 405。

令牌分两级。只读令牌能查状态、开屏、读树、截图、等待文字出现，
只能关自己开的屏。操控令牌才能启动应用、点按、滑动、输入、按键、
控制岛、关全部屏。只读令牌调操控工具，返回 `isError=true`，
错误码 `scope_denied`。

敏感应用（银行、支付等名单内应用）在禁区内。它的前台画面读不到，
也不能往它所在的屏发输入，launch 它的包名同样被拒。
错误码 `sensitive_app`。遇到这个错误就停，不要换工具绕。

结果形态：命令回执 JSON 在 `structuredContent` 里，文本内容是同一份
JSON。`tartop_tree` 另附控件树文本。`tartop_screenshot` 另附图片。
命令被拒或守护进程报错时 `isError=true`，先读错误码再决定下一步。
参数写错（未知参数、类型不对、数值越界）走 JSON-RPC 错误 `-32602`，
改参数重试，不要原样重发。

### 16 个工具

只读级：

- `tartop_ping`：无参数。返回守护进程存活与当前虚拟屏列表。
  开工先调它，确认通道通、看已有几块屏。
- `tartop_open_display`：可选 `width`/`height`（240–4096）、
  `dpi`（120–640），各自独立，缺省用主屏尺寸。返回 `displayId`，
  后续工具都带它。每令牌至多 4 块、全局至多 8 块，超了报
  `display_limit`。主屏 0 经通道一律拒绝。
- `tartop_close_display`：`display_id` 必填。关屏，屏上应用随之结束。
  只读令牌只能关自己开的，别人的屏报 `not_display_owner`。
- `tartop_top`：`display_id` 必填。返回该屏最上面的 Activity 与包名。
  launch 后用它确认应用真的起来了。
- `tartop_tree`：`display_id` 必填，`format` 可选
  `compact`（默认）/`text`/`json`。compact 是带中心坐标的紧凑文本，
  定位优先读它。密码框不输出文字。同一屏的 tree 调用串行执行。
- `tartop_screenshot`：`display_id` 必填。可选 `max_width`
  （100–4000，默认 720）、`quality`（10–95，默认 60），
  `quality` 可单独给。`full=true` 给全图 PNG，此时不能带
  `max_width`/`quality`，带了报错。回执的 `width`/`height` 是小图
  尺寸，在小图上量的坐标按 `origWidth/width` 换算回原始坐标再点。
  画面没变时回执带 `"unchanged":true`。
- `tartop_waitfor`：`display_id`、`targets`（字符串数组）必填，
  `timeout_ms` 可选，默认 15000，超过 300000 按 300000 算，
  0 表示立即查一次。任一目标文字子串命中即返回。等页面加载用它，
  不要死等固定秒数。目标给稳定片段，带变量的文案不要整句给。

操控级：

- `tartop_close_all_displays`：无参数。关全部虚拟屏。收尾用，
  会关掉别人开的屏，确认没人在用再调。
- `tartop_launch`：`display_id`、`package` 必填。回执 `code`：
  0 已启动；1 用户正在主屏用该应用，不启动，这是保护不是故障，
  停下来告诉用户；2 没有可启动入口；4 改为普通启动；
  7 应用开在另一块虚拟屏上；其余为出错。敏感包名直接被拒。
- `tartop_tap`：`display_id`、`x`、`y` 必填，坐标是原始像素，
  范围 0–100000。坐标从 tree 的中心坐标来，或截图坐标换算后。
- `tartop_swipe`：`display_id`、`x1`、`y1`、`x2`、`y2` 必填，
  `duration_ms` 可选，默认 300，范围 0–10000。
- `tartop_type`：`display_id`、`text` 必填。只收单行文字，
  含换行报 `-32602`。多行分多次调用，行间 `tartop_key enter`。
  文字原文直传，不要自己做 Base64。以 `b64:` 开头的文字按字面输入。
  中文走剪贴板粘贴，粘完自动还原用户原剪贴板。
  先点输入框拿到焦点再输入。
- `tartop_key`：`display_id`、`key` 必填。按键名 back/home/enter/
  del/tab/esc/up/down/left/right/center/menu/search/space/
  volume_up/volume_down/power/recent，或数字 keycode。
- `tartop_island`：`action` 必填，取值 step/status/show/hide/glow。
  step/status 带 `text`，step 可带 `on` 顺带开关光圈。
  glow 带 `on`，不给等于关。step 文字是粘性的，设定后保持，
  建议 9 字以内，只写人话短句。
- `tartop_pulse`：`action` 必填，可选 `target`、`end`。
  主屏手势不经守护进程时用：动作前发一次，动作后带 `end=true`
  再发。`target` 只对 tap/launch 生效。
- `tartop_shrink`：`path` 必填，可选 `max_width`/`quality`，
  规则同 screenshot。把手机上已有图片瘦身为同名 `.jpg`。写文件，
  所以是操控级。

### 典型调用序列

1. `tartop_ping` 确认通道通。
2. `tartop_open_display` 开屏，记下 `displayId`。
3. `tartop_launch` 启动应用。code=1 就停，告诉用户。
4. `tartop_waitfor` 等目标文字出现，不死等。
5. `tartop_tree` 读控件树，拿目标中心坐标。
6. `tartop_tap` 点按。输入文字先点输入框，再 `tartop_type`。
7. 树读不到或要看画面时 `tartop_screenshot`。
8. 每步动作后用 `tartop_tree` 或 `tartop_waitfor` 确认结果，
   不凭回执 ok 就断定页面到了预期状态。
9. 干完 `tartop_close_display` 关自己的屏。

错误处理顺序：先看 `isError`，再看错误码。`-32602` 改参数。
`scope_denied` 说明令牌级别不够，停下来告诉用户，不要重试。
`sensitive_app` 停。`not_display_owner` 说明屏不是你开的，
不要关。`display_limit` 先关掉自己不用的屏。
守护进程报错（如 `no such display`）多半是屏已关或守护进程重启过，
重新 open 再走流程。
