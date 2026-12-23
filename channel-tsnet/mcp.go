// 阶段五第 1 步：MCP 接口（Streamable HTTP，JSON-RPC 2.0，无状态）。
//
// 挞控原语映射为 MCP 工具，执行全部走 runCmd——与 /cmd 同一条管线：
// 令牌分级（只读/操控）、只读 close 归属、敏感应用禁区、open 限额、
// 执行后复核一律复用，不另开权限口。鉴权与 /cmd 相同：
// Authorization: Bearer <配对令牌>；无/错令牌 401，暂停中 403。
//
// 工具结果：命令回执 JSON 原样进 structuredContent，文本内容给同一份
// JSON 文本；tree 另附控件树文本（默认紧凑版，与 phone.sh tree 同口径），
// screenshot 另附图片内容。命令被拒（分级/禁区/守护进程报错）时
// isError=true，错误码与 /cmd 一致（scope_denied / sensitive_app 等）。
package main

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
)

const mcpServerName = "tartop"

// mcpServerVersion 与 app/build.gradle.kts 的 versionName 同步，
// 发版时两处一并改（versionCode 同步递增）。
const mcpServerVersion = "0.1.62"

var mcpSupportedVersions = map[string]bool{
	"2025-06-18": true,
	"2025-03-26": true,
	"2024-11-05": true,
}

// structuredContent 是 2025-06-18 的字段，latest 跟它走。
const mcpLatestVersion = "2025-06-18"

type rpcRequest struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params"`
}

type rpcError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
	Data    any    `json:"data,omitempty"`
}

func rpcResult(w http.ResponseWriter, id json.RawMessage, result any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"jsonrpc": "2.0", "id": id, "result": result,
	})
}

func rpcErr(w http.ResponseWriter, status int, id json.RawMessage, code int, msg string, data any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"jsonrpc": "2.0", "id": id,
		"error": rpcError{Code: code, Message: msg, Data: data},
	})
}

func handleMCP(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		rpcErr(w, http.StatusMethodNotAllowed, nil, -32600, "POST only (stateless MCP endpoint)", nil)
		return
	}
	tok := authenticate(w, r)
	if tok == nil {
		recordActivity("mcp", "未配对请求被拒", nil, http.StatusUnauthorized)
		return
	}
	var req rpcRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req); err != nil {
		rpcErr(w, http.StatusBadRequest, nil, -32700, "parse error", nil)
		return
	}
	// 通知（无 id）：受理不回结果。
	if len(req.ID) == 0 || string(req.ID) == "null" {
		w.WriteHeader(http.StatusAccepted)
		return
	}
	switch req.Method {
	case "initialize":
		var p struct {
			ProtocolVersion string `json:"protocolVersion"`
		}
		_ = json.Unmarshal(req.Params, &p)
		ver := mcpLatestVersion
		if mcpSupportedVersions[p.ProtocolVersion] {
			ver = p.ProtocolVersion
		}
		rpcResult(w, req.ID, map[string]any{
			"protocolVersion": ver,
			"capabilities":    map[string]any{"tools": map[string]any{}},
			"serverInfo":      map[string]any{"name": mcpServerName, "version": mcpServerVersion},
			"instructions":    "挞控：经虚拟屏操控安卓手机。先 tartop_open_display 开屏，再 tartop_launch 启动应用；定位优先 tartop_tree 读控件树（紧凑文本带中心坐标），树读不到再 tartop_screenshot 看图。只读令牌只能用读类工具；敏感应用（银行/支付）禁区内一切读写都会被拒。",
		})
	case "ping":
		rpcResult(w, req.ID, map[string]any{})
	case "tools/list":
		rpcResult(w, req.ID, map[string]any{"tools": mcpToolsList()})
	case "tools/call":
		mcpToolsCall(w, tok, req)
	default:
		rpcErr(w, http.StatusOK, req.ID, -32601, "method not found: "+req.Method, nil)
	}
}

// ---- 工具定义 ----

type mcpTool struct {
	Name        string
	Description string
	Schema      map[string]any
	// build 把工具参数翻成通道 argv；返回 error 时按 -32602 报参数错误。
	build func(args map[string]any) ([]string, error)
	// after 在命令成功后追加内容（如 tree 文本、截图图片）；可空。
	// 第二个返回值 true 表示附件取不到（回读被禁区删文件/归属不符等），
	// 此时结果必须置 isError=true，不许拿 unavailable 文本冒充成功。
	after func(tok *authToken, args map[string]any, argv []string, body []byte) ([]map[string]any, bool)
}

// mcpAttachLocks 按 displayId 串行化「命令执行 + 附件回读」：
// tree/shot 产物是固定文件名（tree-<id>.json / shot-<id>.jpg），
// 并发同屏调用不加锁会读到对方的树/图，或被对方的归属登记顶掉。
var mcpAttachLocks sync.Map // string -> *sync.Mutex

func mcpDisplayLock(disp string) *sync.Mutex {
	mu, _ := mcpAttachLocks.LoadOrStore(disp, &sync.Mutex{})
	return mu.(*sync.Mutex)
}

func objSchema(props map[string]any, required ...string) map[string]any {
	s := map[string]any{"type": "object", "properties": props}
	if len(required) > 0 {
		s["required"] = required
	}
	return s
}

func intProp(desc string) map[string]any {
	return map[string]any{"type": "integer", "description": desc}
}

func strProp(desc string) map[string]any {
	return map[string]any{"type": "string", "description": desc}
}

func boolProp(desc string) map[string]any {
	return map[string]any{"type": "boolean", "description": desc}
}

func dispProp() map[string]any {
	return intProp("虚拟屏 displayId（tartop_open_display 返回）；主屏 0 经通道一律拒绝")
}

// sessionProp:多会话并行标识(2026-12-16)。同一 Muse 派多个并行任务时,
// 每任务用不同 session 名开屏,岛按优先级仲裁、closeall 按会话收尾互不干扰。
func sessionProp() map[string]any {
	return strProp("会话名（字母/数字/下划线/连字符，1–64 字），可选。并行多任务时每任务一个名字")
}

var sessionNameRe = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)

// sessionArgv 把可选 session/priority 参数翻成守护进程的 --session/--priority。
func sessionArgv(args map[string]any) ([]string, error) {
	var out []string
	s, has, err := argStr(args, "session", false)
	if err != nil {
		return nil, err
	}
	if has && s != "" {
		if !sessionNameRe.MatchString(s) {
			return nil, fmt.Errorf("parameter session must match [A-Za-z0-9_-]{1,64}")
		}
		out = append(out, "--session", s)
	}
	p, hasP, err := argIntRange(args, "priority", false, -100, 100)
	if err != nil {
		return nil, err
	}
	if hasP {
		out = append(out, "--priority", strconv.Itoa(p))
	}
	return out, nil
}

func argInt(args map[string]any, key string, required bool) (int, bool, error) {
	v, ok := args[key]
	if !ok || v == nil {
		if required {
			return 0, false, fmt.Errorf("missing required parameter: %s", key)
		}
		return 0, false, nil
	}
	f, ok := v.(float64)
	if !ok {
		return 0, false, fmt.Errorf("parameter %s must be an integer", key)
	}
	if f != math.Trunc(f) || f < -1e9 || f > 1e9 {
		return 0, false, fmt.Errorf("parameter %s must be an integer", key)
	}
	return int(f), true, nil
}

// argIntRange 在 argInt 之上加范围校验：越界直接报参数错误，
// 不让管线钳制把调用方的笔误静默改成另一个值。
func argIntRange(args map[string]any, key string, required bool, lo, hi int) (int, bool, error) {
	v, has, err := argInt(args, key, required)
	if err != nil || !has {
		return v, has, err
	}
	if v < lo || v > hi {
		return 0, false, fmt.Errorf("parameter %s must be between %d and %d", key, lo, hi)
	}
	return v, true, nil
}

func argStr(args map[string]any, key string, required bool) (string, bool, error) {
	v, ok := args[key]
	if !ok || v == nil {
		if required {
			return "", false, fmt.Errorf("missing required parameter: %s", key)
		}
		return "", false, nil
	}
	s, ok := v.(string)
	if !ok {
		return "", false, fmt.Errorf("parameter %s must be a string", key)
	}
	if required && s == "" {
		return "", false, fmt.Errorf("parameter %s must not be empty", key)
	}
	return s, true, nil
}

func argBool(args map[string]any, key string) (bool, bool, error) {
	v, ok := args[key]
	if !ok || v == nil {
		return false, false, nil
	}
	b, ok := v.(bool)
	if !ok {
		return false, false, fmt.Errorf("parameter %s must be a boolean", key)
	}
	return b, true, nil
}

func dispArgv(cmd string, args map[string]any) ([]string, error) {
	d, _, err := argInt(args, "display_id", true)
	if err != nil {
		return nil, err
	}
	if d < 0 {
		return nil, fmt.Errorf("display_id must be >= 0")
	}
	return []string{cmd, strconv.Itoa(d)}, nil
}

var mcpTools []mcpTool

func init() {
	mcpTools = []mcpTool{
		{
			Name:        "tartop_ping",
			Description: "查守护进程存活与当前虚拟屏列表。只读。",
			Schema:      objSchema(map[string]any{}),
			build:       func(args map[string]any) ([]string, error) { return []string{"ping"}, nil },
		},
		{
			Name:        "tartop_open_display",
			Description: "开一块虚拟屏（默认与主屏同分辨率）。width/height/dpi 各自可选、互不依赖，缺省项用主屏同尺寸。返回 displayId。只读令牌也可开（每令牌至多 4 块）。并行多任务时给每任务传不同 session 名，屏归属与岛显示按会话隔离。",
			Schema: objSchema(map[string]any{
				"width": intProp("宽（像素，240–4096），可选"), "height": intProp("高（像素，240–4096），可选"), "dpi": intProp("dpi（120–640），可选"),
				"session": sessionProp(), "priority": intProp("会话优先级（-100–100，岛仲裁用），可选"),
			}),
			build: func(args map[string]any) ([]string, error) {
				// 通道 open 是位置参数 [宽 高 dpi]：只给后面的项时，
				// 前面的缺省项填占位 "-"（守护进程非数字回退主屏同尺寸），
				// 不许把 dpi 的值错位当 width。
				vals := map[string]int{}
				has := map[string]bool{}
				ranges := map[string][2]int{"width": {240, 4096}, "height": {240, 4096}, "dpi": {120, 640}}
				for _, k := range []string{"width", "height", "dpi"} {
					v, h, err := argIntRange(args, k, false, ranges[k][0], ranges[k][1])
					if err != nil {
						return nil, err
					}
					vals[k], has[k] = v, h
				}
				argv := []string{"open"}
				for _, k := range []string{"width", "height", "dpi"} {
					if has[k] {
						argv = append(argv, strconv.Itoa(vals[k]))
					} else if k == "width" && (has["height"] || has["dpi"]) || k == "height" && has["dpi"] {
						argv = append(argv, "-")
					}
				}
				sa, err := sessionArgv(args)
				if err != nil {
					return nil, err
				}
				return append(argv, sa...), nil
			},
		},
		{
			Name:        "tartop_close_display",
			Description: "关一块虚拟屏（屏上应用随之结束）。只读令牌只能关自己开的屏。",
			Schema:      objSchema(map[string]any{"display_id": dispProp()}, "display_id"),
			build:       func(args map[string]any) ([]string, error) { return dispArgv("close", args) },
		},
		{
			Name:        "tartop_close_all_displays",
			Description: "关虚拟屏。传 session 只关该会话的屏（并行收尾互不干扰）；不传关全部。操控级。",
			Schema: objSchema(map[string]any{
				"session": sessionProp(),
			}),
			build: func(args map[string]any) ([]string, error) {
				sa, err := sessionArgv(args)
				if err != nil {
					return nil, err
				}
				return append([]string{"closeall"}, sa...), nil
			},
		},
		{
			Name:        "tartop_launch",
			Description: "把应用启动到虚拟屏。code=1 表示用户正在主屏用该应用（保护，不打扰）；敏感应用包名被拒。操控级。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(), "package": strProp("应用包名，如 com.android.settings"),
			}, "display_id", "package"),
			build: func(args map[string]any) ([]string, error) {
				argv, err := dispArgv("launch", args)
				if err != nil {
					return nil, err
				}
				pkg, _, err := argStr(args, "package", true)
				if err != nil {
					return nil, err
				}
				return append(argv, pkg), nil
			},
		},
		{
			Name:        "tartop_top",
			Description: "查虚拟屏最上面的 Activity 类全名与 taskId。只读。",
			Schema:      objSchema(map[string]any{"display_id": dispProp()}, "display_id"),
			build:       func(args map[string]any) ([]string, error) { return dispArgv("top", args) },
		},
		{
			Name:        "tartop_tree",
			Description: "读控件树（定位优先用它）。format=compact（默认）给带中心坐标的紧凑文本，与 phone.sh tree 同口径；text 给缩进全文；json 给控件树 JSON 原文（文本内容内，需自行解析；structuredContent 始终是守护进程回执）。密码框不输出文字。只读。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(),
				"format":     map[string]any{"type": "string", "enum": []string{"compact", "text", "json"}, "description": "输出格式，默认 compact"},
			}, "display_id"),
			build: func(args map[string]any) ([]string, error) {
				format, _, err := argStr(args, "format", false)
				if err != nil {
					return nil, err
				}
				switch format {
				case "", "compact", "text", "json":
				default:
					return nil, fmt.Errorf("parameter format must be one of compact/text/json")
				}
				return dispArgv("tree", args)
			},
			after: func(tok *authToken, args map[string]any, argv []string, body []byte) ([]map[string]any, bool) {
				disp := argv[1]
				format, _, _ := argStr(args, "format", false)
				if format == "" {
					format = "compact"
				}
				// compact 优先读设备侧直出的紧凑文本（TreeBridge.renderCompact，
				// 与 compactTree 同口径），省整树 JSON 解析；旧版 App/守护进程
				// 没有这份文件时回退读 JSON 现压，不冒充、不报错。
				if format == "compact" {
					if data, _, status, _ := readChannelFile(tok, "tree-"+disp+".compact.txt"); status == http.StatusOK && len(data) > 0 {
						return []map[string]any{{"type": "text", "text": string(data)}}, false
					}
				}
				name := "tree-" + disp + ".json"
				if format == "text" {
					name = "tree-" + disp + ".txt"
				}
				data, _, status, errB := readChannelFile(tok, name)
				if status != http.StatusOK {
					return []map[string]any{{"type": "text", "text": "tree file unavailable: " + string(errB)}}, true
				}
				if format == "compact" {
					text := compactTree(data)
					if strings.HasPrefix(text, "compact tree failed:") {
						return []map[string]any{{"type": "text", "text": text}}, true
					}
					return []map[string]any{{"type": "text", "text": text}}, false
				}
				return []map[string]any{{"type": "text", "text": string(data)}}, false
			},
		},
		{
			Name:        "tartop_screenshot",
			Description: "截虚拟屏画面，返回图片。默认瘦身 JPG（宽 720）；full=true 给全图 PNG（只许取证）。返回的 width/height 是小图尺寸，点按坐标须按 origWidth/width 换算。只读。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(),
				"full":       boolProp("true=全图 PNG（此时 max_width/quality 不可用，给了报错）；默认瘦身 JPG"),
				"max_width":  intProp("瘦身图最大宽度（100–4000），默认 720"),
				"quality":    intProp("JPEG 质量（10–95），默认 60；可单独给，不给 max_width 时按 720"),
			}, "display_id"),
			build: func(args map[string]any) ([]string, error) {
				full, _, err := argBool(args, "full")
				if err != nil {
					return nil, err
				}
				cmd := "shot"
				if full {
					cmd = "shotfull"
				}
				argv, err := dispArgv(cmd, args)
				if err != nil {
					return nil, err
				}
				mw, hasMW, err := argIntRange(args, "max_width", false, 100, 4000)
				if err != nil {
					return nil, err
				}
				q, hasQ, err := argIntRange(args, "quality", false, 10, 95)
				if err != nil {
					return nil, err
				}
				if full {
					if hasMW || hasQ {
						return nil, fmt.Errorf("max_width/quality cannot be used with full=true")
					}
					return argv, nil
				}
				// 通道 shot 是位置参数 [maxWidth quality]：只给 quality 时
				// 填默认 max_width 720，不许静默丢弃 quality。
				if hasMW || hasQ {
					if !hasMW {
						mw = 720
					}
					argv = append(argv, strconv.Itoa(mw))
					if hasQ {
						argv = append(argv, strconv.Itoa(q))
					}
				}
				return argv, nil
			},
			after: func(tok *authToken, args map[string]any, argv []string, body []byte) ([]map[string]any, bool) {
				full, _, _ := argBool(args, "full")
				ext, mime := ".jpg", "image/jpeg"
				if full {
					ext, mime = ".png", "image/png"
				}
				data, _, status, errB := readChannelFile(tok, "shot-"+argv[1]+ext)
				if status != http.StatusOK {
					return []map[string]any{{"type": "text", "text": "screenshot file unavailable: " + string(errB)}}, true
				}
				return []map[string]any{{
					"type": "image", "data": base64.StdEncoding.EncodeToString(data), "mimeType": mime,
				}}, false
			},
		},
		{
			Name:        "tartop_tap",
			Description: "在虚拟屏点按原始像素坐标。操控级；敏感应用前台被拒。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(), "x": intProp("横坐标（原始像素）"), "y": intProp("纵坐标（原始像素）"),
			}, "display_id", "x", "y"),
			build: func(args map[string]any) ([]string, error) {
				argv, err := dispArgv("tap", args)
				if err != nil {
					return nil, err
				}
				for _, k := range []string{"x", "y"} {
					v, _, err := argIntRange(args, k, true, 0, 100000)
					if err != nil {
						return nil, err
					}
					argv = append(argv, strconv.Itoa(v))
				}
				return argv, nil
			},
		},
		{
			Name:        "tartop_swipe",
			Description: "在虚拟屏滑动。操控级。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(),
				"x1":         intProp("起点横坐标"), "y1": intProp("起点纵坐标"),
				"x2": intProp("终点横坐标"), "y2": intProp("终点纵坐标"),
				"duration_ms": intProp("时长毫秒（0–10000），默认 300"),
			}, "display_id", "x1", "y1", "x2", "y2"),
			build: func(args map[string]any) ([]string, error) {
				argv, err := dispArgv("swipe", args)
				if err != nil {
					return nil, err
				}
				for _, k := range []string{"x1", "y1", "x2", "y2"} {
					v, _, err := argIntRange(args, k, true, 0, 100000)
					if err != nil {
						return nil, err
					}
					argv = append(argv, strconv.Itoa(v))
				}
				if v, has, err := argIntRange(args, "duration_ms", false, 0, 10000); err != nil {
					return nil, err
				} else if has {
					argv = append(argv, strconv.Itoa(v))
				}
				return argv, nil
			},
		},
		{
			Name:        "tartop_type",
			Description: "向虚拟屏当前焦点输入框输入单行文字（中文走剪贴板粘贴并自动还原原剪贴板）。多行文字请分多次调用、行间用 tartop_key enter。无焦点时守护进程会先给可编辑节点上焦点。操控级。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(), "text": strProp("要输入的单行文字（不含换行；原文直传，不要自己做 Base64，以 b64: 开头的文字也按字面输入）"),
			}, "display_id", "text"),
			build: func(args map[string]any) ([]string, error) {
				argv, err := dispArgv("type", args)
				if err != nil {
					return nil, err
				}
				text, _, err := argStr(args, "text", true)
				if err != nil {
					return nil, err
				}
				if strings.ContainsAny(text, "\n\r") {
					return nil, fmt.Errorf("parameter text must be single-line (no newline); split into multiple tartop_type calls with tartop_key enter between lines")
				}
				// 管线把 "b64:" 前缀当已编码直通（F3 兼容旧客户端）：
				// 字面以 b64: 开头的文字在这里转义成 b64:<base64(原文)>，
				// 守护进程解码后正好是原文，不会被误当编码吞掉前缀。
				if strings.HasPrefix(text, "b64:") {
					text = "b64:" + base64.StdEncoding.EncodeToString([]byte(text))
				}
				return append(argv, text), nil
			},
		},
		{
			Name:        "tartop_key",
			Description: "向虚拟屏发按键：back/home/enter/del/tab/esc/up/down/left/right/center/menu/search/space/volume_up/volume_down/power/recent，或数字 keycode。操控级。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(), "key": strProp("按键名或数字 keycode"),
			}, "display_id", "key"),
			build: func(args map[string]any) ([]string, error) {
				argv, err := dispArgv("key", args)
				if err != nil {
					return nil, err
				}
				k, _, err := argStr(args, "key", true)
				if err != nil {
					return nil, err
				}
				return append(argv, k), nil
			},
		},
		{
			Name:        "tartop_waitfor",
			Description: "等控件树里出现任一目标文字（子串命中），超时报错。替代死等。只读。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(),
				"targets":    map[string]any{"type": "array", "items": map[string]any{"type": "string"}, "description": "目标文字数组，任一命中即返回"},
				"timeout_ms": intProp("超时毫秒，默认 15000，超过 300000 按 300000 钳制"),
			}, "display_id", "targets"),
			build: func(args map[string]any) ([]string, error) {
				argv, err := dispArgv("waitfor", args)
				if err != nil {
					return nil, err
				}
				raw, ok := args["targets"].([]any)
				if !ok || len(raw) == 0 {
					return nil, fmt.Errorf("targets must be a non-empty string array")
				}
				targets := []string{}
				for _, t := range raw {
					s, ok := t.(string)
					if !ok || s == "" {
						return nil, fmt.Errorf("targets must be non-empty strings")
					}
					targets = append(targets, s)
				}
				enc, _ := json.Marshal(targets)
				argv = append(argv, base64.StdEncoding.EncodeToString(enc))
				timeout := 15000
				if v, has, err := argInt(args, "timeout_ms", false); err != nil {
					return nil, err
				} else if has {
					if v < 0 {
						return nil, fmt.Errorf("parameter timeout_ms must be >= 0")
					}
					timeout = v
					if timeout > 300000 {
						timeout = 300000
					}
				}
				return append(argv, strconv.Itoa(timeout)), nil
			},
		},
		{
			Name:        "tartop_island",
			Description: "控制主屏「岛」信号：step 设语义步骤文字（粘性）、status 设状态文字、show/hide 显示或收起、glow 开关光圈。操控级。",
			Schema: objSchema(map[string]any{
				"action": map[string]any{"type": "string", "enum": []string{"step", "status", "show", "hide", "glow"}, "description": "动作"},
				"text":   strProp("step/status 的文字（原文）"),
				"on":     boolProp("glow 的开关"),
			}, "action"),
			build: func(args map[string]any) ([]string, error) {
				action, _, err := argStr(args, "action", true)
				if err != nil {
					return nil, err
				}
				switch action {
				case "step", "status":
					text, _, err := argStr(args, "text", true)
					if err != nil {
						return nil, err
					}
					argv := []string{"island", action, base64.StdEncoding.EncodeToString([]byte(text))}
					if action == "step" {
						if on, has, err := argBool(args, "on"); err != nil {
							return nil, err
						} else if has {
							g := "off"
							if on {
								g = "on"
							}
							argv = append(argv, "glow", g)
						}
					}
					return argv, nil
				case "show", "hide":
					return []string{"island", action}, nil
				case "glow":
					on, _, err := argBool(args, "on")
					if err != nil {
						return nil, err
					}
					g := "off"
					if on {
						g = "on"
					}
					return []string{"island", "glow", g}, nil
				}
				return nil, fmt.Errorf("unknown island action: %s", action)
			},
		},
		{
			Name:        "tartop_pulse",
			Description: "主屏动作的岛短标脉冲（主屏手势不经守护进程时用）：动作前发一次、动作后带 end=true 再发。操控级。",
			Schema: objSchema(map[string]any{
				"action": strProp("动作名（tap/swipe/shot/tree/type/key/launch 等）或中文短标"),
				"target": strProp("目标（仅 tap/launch 生效，如控件文字或应用名）"),
				"end":    boolProp("true=结束脉冲"),
			}, "action"),
			build: func(args map[string]any) ([]string, error) {
				action, _, err := argStr(args, "action", true)
				if err != nil {
					return nil, err
				}
				argv := []string{"pulse", action}
				if t, has, err := argStr(args, "target", false); err != nil {
					return nil, err
				} else if has && t != "" {
					argv = append(argv, t)
				}
				if end, _, err := argBool(args, "end"); err != nil {
					return nil, err
				} else if end {
					argv = append(argv, "end")
				}
				return argv, nil
			},
		},
		{
			Name:        "tartop_shrink",
			Description: "把手机上已有图片文件瘦身为 JPG（输出同名 .jpg）。操控级（写文件）。",
			Schema: objSchema(map[string]any{
				"path":      strProp("手机上的图片路径"),
				"max_width": intProp("最大宽度（100–4000），默认 720"),
				"quality":   intProp("JPEG 质量（10–95），默认 60；可单独给，不给 max_width 时按 720"),
			}, "path"),
			build: func(args map[string]any) ([]string, error) {
				p, _, err := argStr(args, "path", true)
				if err != nil {
					return nil, err
				}
				argv := []string{"shrink", p}
				mw, hasMW, err := argIntRange(args, "max_width", false, 100, 4000)
				if err != nil {
					return nil, err
				}
				q, hasQ, err := argIntRange(args, "quality", false, 10, 95)
				if err != nil {
					return nil, err
				}
				// 同 screenshot：只给 quality 时填默认 max_width，不静默丢弃。
				if hasMW || hasQ {
					if !hasMW {
						mw = 720
					}
					argv = append(argv, strconv.Itoa(mw))
					if hasQ {
						argv = append(argv, strconv.Itoa(q))
					}
				}
				return argv, nil
			},
		},
	}
}

func mcpToolsList() []map[string]any {
	out := []map[string]any{}
	for _, t := range mcpTools {
		out = append(out, map[string]any{
			"name": t.Name, "description": t.Description, "inputSchema": t.Schema,
		})
	}
	return out
}

func findMCPTool(name string) *mcpTool {
	for i := range mcpTools {
		if mcpTools[i].Name == name {
			return &mcpTools[i]
		}
	}
	return nil
}

func mcpToolsCall(w http.ResponseWriter, tok *authToken, req rpcRequest) {
	var p struct {
		Name      string         `json:"name"`
		Arguments map[string]any `json:"arguments"`
	}
	if err := json.Unmarshal(req.Params, &p); err != nil || p.Name == "" {
		rpcErr(w, http.StatusOK, req.ID, -32602, "invalid params: name required", nil)
		return
	}
	tool := findMCPTool(p.Name)
	if tool == nil {
		rpcErr(w, http.StatusOK, req.ID, -32602, "unknown tool: "+p.Name, nil)
		return
	}
	args := p.Arguments
	if args == nil {
		args = map[string]any{}
	}
	// 未知参数直接报错：拼错的参数名被静默忽略等于静默丢弃调用方意图。
	if props, ok := tool.Schema["properties"].(map[string]any); ok {
		for k := range args {
			if _, known := props[k]; !known {
				rpcErr(w, http.StatusOK, req.ID, -32602, "invalid params: unknown parameter: "+k, nil)
				return
			}
		}
	}
	argv, err := tool.build(args)
	if err != nil {
		rpcErr(w, http.StatusOK, req.ID, -32602, "invalid params: "+err.Error(), nil)
		return
	}
	// 管线对 argv 换行一律 400；MCP 侧先按参数错误报，错误归属更准
	// （base64 编码过的参数不含换行，不受影响）。
	for _, a := range argv {
		if strings.ContainsAny(a, "\n\r") {
			rpcErr(w, http.StatusOK, req.ID, -32602, "invalid params: parameter contains newline", nil)
			return
		}
	}
	// 带附件的工具（tree/screenshot）：命令执行与附件回读必须在同一把
	// per-display 锁内完成，否则并发同屏会读到对方的产物。
	if tool.after != nil && len(argv) >= 2 {
		mu := mcpDisplayLock(argv[1])
		mu.Lock()
		defer mu.Unlock()
	}
	body, status := runCmd(tok, argv)
	var extra []map[string]any
	attachFailed := false
	var parsed any
	_ = json.Unmarshal(body, &parsed)
	ok := false
	if m, isMap := parsed.(map[string]any); isMap {
		ok, _ = m["ok"].(bool)
	}
	if status == http.StatusOK && ok && tool.after != nil {
		extra, attachFailed = tool.after(tok, args, argv, body)
	}
	rpcResult(w, req.ID, mcpCallResult(body, status, parsed, extra, attachFailed))
}

// mcpCallResult 组装 tools/call 结果：命令被拒、回执 ok=false、
// 或附件回读失败，一律 isError=true。
func mcpCallResult(body []byte, status int, parsed any, extra []map[string]any, attachFailed bool) map[string]any {
	ok := false
	if m, isMap := parsed.(map[string]any); isMap {
		ok, _ = m["ok"].(bool)
	}
	content := []map[string]any{{"type": "text", "text": strings.TrimSpace(string(body))}}
	content = append(content, extra...)
	result := map[string]any{"content": content}
	if parsed != nil {
		result["structuredContent"] = parsed
	}
	if status != http.StatusOK || !ok || attachFailed {
		result["isError"] = true
	}
	return result
}

// compactTree 与 tools/tree-compact.py 同口径：只留有文字/描述或
// 可点/可编辑/可滚动的可见节点，每行带序号、类名简写、中心坐标与 bounds。
func compactTree(data []byte) string {
	var doc struct {
		Windows []struct {
			ID      any            `json:"id"`
			Type    any            `json:"type"`
			Title   string         `json:"title"`
			Active  bool           `json:"active"`
			Focused bool           `json:"focused"`
			Root    map[string]any `json:"root"`
		} `json:"windows"`
	}
	if err := json.Unmarshal(data, &doc); err != nil {
		return "compact tree failed: " + err.Error()
	}
	lines := []string{}
	idx := 0
	var walk func(n map[string]any)
	walk = func(n map[string]any) {
		text, _ := n["text"].(string)
		text = strings.TrimSpace(text)
		desc, _ := n["description"].(string)
		desc = strings.TrimSpace(desc)
		clickable, _ := n["clickable"].(bool)
		editable, _ := n["editable"].(bool)
		scrollable, _ := n["scrollable"].(bool)
		visible := true
		if v, ok := n["visible"].(bool); ok {
			visible = v
		}
		bounds, _ := n["bounds"].([]any)
		keep := text != "" || desc != "" || clickable || editable || scrollable
		if keep && visible && len(bounds) == 4 {
			num := func(i int) int {
				f, _ := bounds[i].(float64)
				return int(f)
			}
			l, t, r, b := num(0), num(1), num(2), num(3)
			cls, _ := n["class"].(string)
			if i := strings.LastIndex(cls, "."); i >= 0 {
				cls = cls[i+1:]
			}
			if cls == "" {
				cls = "?"
			}
			line := fmt.Sprintf("[%d] %s", idx, cls)
			label := text
			if label == "" {
				label = desc
			}
			if label != "" {
				line += fmt.Sprintf(" %q", label)
			}
			if desc != "" && text != "" {
				line += fmt.Sprintf(" desc=%q", desc)
			}
			line += fmt.Sprintf(" @%d,%d", (l+r)/2, (t+b)/2)
			flags := []string{}
			if clickable {
				flags = append(flags, "clickable")
			}
			if editable {
				flags = append(flags, "editable")
			}
			if scrollable {
				flags = append(flags, "scrollable")
			}
			if pw, _ := n["password"].(bool); pw {
				flags = append(flags, "password")
			}
			if en, ok := n["enabled"].(bool); ok && !en {
				flags = append(flags, "disabled")
			}
			if len(flags) > 0 {
				line += " " + strings.Join(flags, " ")
			}
			line += fmt.Sprintf(" bounds=%d,%d,%d,%d", l, t, r, b)
			lines = append(lines, line)
			idx++
		}
		if children, ok := n["children"].([]any); ok {
			for _, c := range children {
				if cm, ok := c.(map[string]any); ok {
					walk(cm)
				}
			}
		}
	}
	for _, win := range doc.Windows {
		lines = append(lines, fmt.Sprintf("== window id=%v type=%v title=%q active=%v focused=%v",
			win.ID, win.Type, win.Title, win.Active, win.Focused))
		if win.Root != nil {
			walk(win.Root)
		}
	}
	return strings.Join(lines, "\n")
}
