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
	"net/http"
	"strconv"
	"strings"
)

const mcpServerName = "tartop"
const mcpServerVersion = "0.1.58"

var mcpSupportedVersions = map[string]bool{
	"2025-06-18": true,
	"2025-03-26": true,
	"2024-11-05": true,
}

const mcpLatestVersion = "2025-03-26"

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
	after func(tok *authToken, args map[string]any, argv []string, body []byte) []map[string]any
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
	return int(f), true, nil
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
			Description: "开一块虚拟屏（默认与主屏同分辨率）。返回 displayId。只读令牌也可开（每令牌至多 4 块）。",
			Schema: objSchema(map[string]any{
				"width": intProp("宽（像素），可选"), "height": intProp("高（像素），可选"), "dpi": intProp("dpi，可选"),
			}),
			build: func(args map[string]any) ([]string, error) {
				argv := []string{"open"}
				for _, k := range []string{"width", "height", "dpi"} {
					v, has, err := argInt(args, k, false)
					if err != nil {
						return nil, err
					}
					if has {
						argv = append(argv, strconv.Itoa(v))
					}
				}
				return argv, nil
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
			Description: "关全部虚拟屏。操控级。",
			Schema:      objSchema(map[string]any{}),
			build:       func(args map[string]any) ([]string, error) { return []string{"closeall"}, nil },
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
			Description: "查虚拟屏最上面的 Activity 与包名。只读。",
			Schema:      objSchema(map[string]any{"display_id": dispProp()}, "display_id"),
			build:       func(args map[string]any) ([]string, error) { return dispArgv("top", args) },
		},
		{
			Name:        "tartop_tree",
			Description: "读控件树（定位优先用它）。format=compact（默认）给带中心坐标的紧凑文本，与 phone.sh tree 同口径；text 给缩进全文；json 给结构化 JSON。密码框不输出文字。只读。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(),
				"format":     map[string]any{"type": "string", "enum": []string{"compact", "text", "json"}, "description": "输出格式，默认 compact"},
			}, "display_id"),
			build: func(args map[string]any) ([]string, error) { return dispArgv("tree", args) },
			after: func(tok *authToken, args map[string]any, argv []string, body []byte) []map[string]any {
				disp := argv[1]
				format, _, _ := argStr(args, "format", false)
				if format == "" {
					format = "compact"
				}
				name := "tree-" + disp + ".json"
				if format == "text" {
					name = "tree-" + disp + ".txt"
				}
				data, _, status, errB := readChannelFile(tok, name)
				if status != http.StatusOK {
					return []map[string]any{{"type": "text", "text": "tree file unavailable: " + string(errB)}}
				}
				if format == "compact" {
					return []map[string]any{{"type": "text", "text": compactTree(data)}}
				}
				return []map[string]any{{"type": "text", "text": string(data)}}
			},
		},
		{
			Name:        "tartop_screenshot",
			Description: "截虚拟屏画面，返回图片。默认瘦身 JPG（宽 720）；full=true 给全图 PNG（只许取证）。返回的 width/height 是小图尺寸，点按坐标须按 origWidth/width 换算。只读。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(),
				"full":       boolProp("true=全图 PNG；默认瘦身 JPG"),
				"max_width":  intProp("瘦身图最大宽度，默认 720"),
				"quality":    intProp("JPEG 质量，默认 60"),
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
				if !full {
					if v, has, err := argInt(args, "max_width", false); err != nil {
						return nil, err
					} else if has {
						argv = append(argv, strconv.Itoa(v))
						if q, hasQ, err := argInt(args, "quality", false); err != nil {
							return nil, err
						} else if hasQ {
							argv = append(argv, strconv.Itoa(q))
						}
					}
				}
				return argv, nil
			},
			after: func(tok *authToken, args map[string]any, argv []string, body []byte) []map[string]any {
				full, _, _ := argBool(args, "full")
				ext, mime := ".jpg", "image/jpeg"
				if full {
					ext, mime = ".png", "image/png"
				}
				data, _, status, errB := readChannelFile(tok, "shot-"+argv[1]+ext)
				if status != http.StatusOK {
					return []map[string]any{{"type": "text", "text": "screenshot file unavailable: " + string(errB)}}
				}
				return []map[string]any{{
					"type": "image", "data": base64.StdEncoding.EncodeToString(data), "mimeType": mime,
				}}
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
					v, _, err := argInt(args, k, true)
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
				"duration_ms": intProp("时长毫秒，默认 300"),
			}, "display_id", "x1", "y1", "x2", "y2"),
			build: func(args map[string]any) ([]string, error) {
				argv, err := dispArgv("swipe", args)
				if err != nil {
					return nil, err
				}
				for _, k := range []string{"x1", "y1", "x2", "y2"} {
					v, _, err := argInt(args, k, true)
					if err != nil {
						return nil, err
					}
					argv = append(argv, strconv.Itoa(v))
				}
				if v, has, err := argInt(args, "duration_ms", false); err != nil {
					return nil, err
				} else if has {
					argv = append(argv, strconv.Itoa(v))
				}
				return argv, nil
			},
		},
		{
			Name:        "tartop_type",
			Description: "向虚拟屏当前焦点输入框输入文字（中文走剪贴板粘贴并自动还原原剪贴板）。无焦点时守护进程会先给可编辑节点上焦点。操控级。",
			Schema: objSchema(map[string]any{
				"display_id": dispProp(), "text": strProp("要输入的文字（原文，不要自己做 Base64）"),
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
				"timeout_ms": intProp("超时毫秒，默认 15000，上限 300000"),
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
					timeout = v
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
				"max_width": intProp("最大宽度，默认 720"),
				"quality":   intProp("JPEG 质量，默认 60"),
			}, "path"),
			build: func(args map[string]any) ([]string, error) {
				p, _, err := argStr(args, "path", true)
				if err != nil {
					return nil, err
				}
				argv := []string{"shrink", p}
				if v, has, err := argInt(args, "max_width", false); err != nil {
					return nil, err
				} else if has {
					argv = append(argv, strconv.Itoa(v))
					if q, hasQ, err := argInt(args, "quality", false); err != nil {
						return nil, err
					} else if hasQ {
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
	argv, err := tool.build(args)
	if err != nil {
		rpcErr(w, http.StatusOK, req.ID, -32602, "invalid params: "+err.Error(), nil)
		return
	}
	body, status := runCmd(tok, argv)
	var parsed any
	_ = json.Unmarshal(body, &parsed)
	ok := false
	if m, isMap := parsed.(map[string]any); isMap {
		ok, _ = m["ok"].(bool)
	}
	content := []map[string]any{{"type": "text", "text": strings.TrimSpace(string(body))}}
	result := map[string]any{"content": content}
	if parsed != nil {
		result["structuredContent"] = parsed
	}
	if status != http.StatusOK || !ok {
		result["isError"] = true
		rpcResult(w, req.ID, result)
		return
	}
	if tool.after != nil {
		content = append(content, tool.after(tok, args, argv, body)...)
		result["content"] = content
	}
	rpcResult(w, req.ID, result)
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
