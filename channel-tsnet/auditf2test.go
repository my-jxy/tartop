package main

// 审计修复 F2/S1/F3 补充区分性验证拨号器（TS_MODE=auditf2）。
// 阶段 A：配对两令牌、未知前台 tree、F3 中文多词、敏感 tap/shot、并发写、配对锁定。
// 阶段 B：auth.json 被外部写坏后，Go 接口应 503 且不改文件（文件完整性由外部脚本核对）。
// 阶段 C：auth.json 恢复后令牌仍在。
// 阶段 D：Go 子进程重启后配对锁定计数仍在（尝试计数持久化）。
// 令牌经 TS_F2_TOKENS 文件在阶段间传递（仅测试环境）。

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

type f2tokens struct {
	Admin   string `json:"admin"`
	User    string `json:"user"`
	AdminID string `json:"admin_id"`
	UserID  string `json:"user_id"`
	Target  string `json:"target"`
}

func f2tokensPath() string { return env("TS_F2_TOKENS", "/tmp/auditf2-tokens.json") }

func f2save(tk f2tokens) {
	b, _ := json.Marshal(tk)
	_ = os.WriteFile(f2tokensPath(), b, 0o600)
}

func f2load() f2tokens {
	b, err := os.ReadFile(f2tokensPath())
	if err != nil {
		log.Fatalf("f2 tokens: %v", err)
	}
	var tk f2tokens
	if err := json.Unmarshal(b, &tk); err != nil {
		log.Fatalf("f2 tokens parse: %v", err)
	}
	return tk
}

// reqTok 用指定令牌发请求（并发安全，不经 s4client 的共享 token 字段）。
func reqTok(c *http.Client, target, tok, method, path string, body any) (int, map[string]any) {
	var rdr io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rdr = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, "http://"+target+path, rdr)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if tok != "" {
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	resp, err := c.Do(req)
	if err != nil {
		return 0, map[string]any{"error": err.Error()}
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	var out map[string]any
	_ = json.Unmarshal(data, &out)
	if out == nil {
		out = map[string]any{"raw": string(data)}
	}
	return resp.StatusCode, out
}

// walkNodes 递归收集树 JSON 中带 bounds 的节点。
func walkNodes(v any, out *[]map[string]any) {
	switch t := v.(type) {
	case map[string]any:
		if _, ok := t["bounds"]; ok {
			*out = append(*out, t)
		}
		for _, ch := range t {
			walkNodes(ch, out)
		}
	case []any:
		for _, ch := range t {
			walkNodes(ch, out)
		}
	}
}

func nodeCenter(n map[string]any) (int, int, bool) {
	b, ok := n["bounds"].([]any)
	if !ok || len(b) != 4 {
		return 0, 0, false
	}
	l, _ := b[0].(float64)
	tp, _ := b[1].(float64)
	r, _ := b[2].(float64)
	bt, _ := b[3].(float64)
	if r <= l || bt <= tp {
		return 0, 0, false
	}
	return int((l + r) / 2), int((tp + bt) / 2), true
}

func runAuditF2Test(srv *tsnet.Server) {
	phase := env("TS_F2_PHASE", "A")
	target := env("TS_TARGET", "")
	if target == "" {
		log.Fatal("auditf2 needs TS_TARGET")
	}
	c := srv.HTTPClient()
	c.Timeout = 60 * time.Second
	if resolved, ok := resolveTartopTarget(srv); ok {
		target = resolved
	}
	d := &s4client{c: c, srv: srv, target: target}
	log.Printf("auditf2 phase=%s target=%s", phase, target)

	switch phase {
	case "A":
		f2PhaseA(d, c)
	case "B":
		tk := f2load()
		code, out := reqTok(c, target, tk.Admin, "POST", "/config/pause", map[string]any{"paused": true})
		d.check("f2_corrupt_pause_503", code == 503 && out["error"] == "auth_state_unavailable", fmt.Sprintf("code=%d err=%v", code, out["error"]))
		code, out = reqTok(c, target, tk.Admin, "GET", "/config/status", nil)
		d.check("f2_corrupt_status_503", code == 503 && out["error"] == "auth_state_unavailable", fmt.Sprintf("code=%d err=%v", code, out["error"]))
		code, out = reqTok(c, target, "", "POST", "/pair", map[string]any{"code": "000000", "label": "f2corrupt"})
		d.check("f2_corrupt_pair_503", code == 503 && out["error"] == "auth_state_unavailable", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	case "C":
		tk := f2load()
		code, out := reqTok(c, target, tk.Admin, "GET", "/config/status", nil)
		n := 0
		if toks, ok := out["tokens"].([]any); ok {
			n = len(toks)
		}
		d.check("f2_restored_tokens_intact", code == 200 && n == 2, fmt.Sprintf("code=%d tokens=%d", code, n))
		code, out = reqTok(c, target, tk.User, "POST", "/cmd", map[string]any{"argv": []string{"ping"}})
		d.check("f2_restored_user_ping", code == 200 && out["ok"] == true, fmt.Sprintf("code=%d", code))
	case "D":
		code, out := reqTok(c, target, "", "POST", "/pair", map[string]any{"code": "000000", "label": "f2lock"})
		d.check("f2_lock_persists_after_restart", code == 429 && out["error"] == "pairing_locked", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	default:
		log.Fatalf("unknown TS_F2_PHASE %q", phase)
	}
	if d.fails == 0 {
		log.Printf("AUDITF2 PHASE %s ALL PASS", phase)
	} else {
		log.Printf("AUDITF2 PHASE %s %d FAILURES", phase, d.fails)
	}
}

func f2PhaseA(d *s4client, c *http.Client) {
	target := d.target
	admin := d.pairWith("", "f2admin")
	user := d.pairWith(admin, "f2user")
	d.admin = admin
	d.token = user
	_, st := d.reqAdmin("GET", "/config/status", nil)
	tk := f2tokens{Admin: admin, User: user, Target: target}
	if toks, ok := st["tokens"].([]any); ok {
		for _, tv := range toks {
			if tm, ok := tv.(map[string]any); ok {
				switch tm["label"] {
				case "f2admin":
					tk.AdminID, _ = tm["id"].(string)
				case "f2user":
					tk.UserID, _ = tm["id"].(string)
				}
			}
		}
	}
	d.check("f2_tokens_listed", tk.AdminID != "" && tk.UserID != "", fmt.Sprintf("admin=%s user=%s", tk.AdminID, tk.UserID))
	f2save(tk)

	// S1：空虚拟屏（前台未知）tree/tap/shot 应被拒。
	code, out := d.cmd("open")
	dispF, _ := out["displayId"].(float64)
	disp := fmt.Sprintf("%d", int(dispF))
	d.check("f2_open", code == 200 && disp != "0", "disp="+disp)
	code, out = d.cmd("tree", disp)
	d.check("s1_unknown_fg_tree_denied", code == 403, fmt.Sprintf("code=%d err=%v fg=%v", code, out["error"], out["foregroundPackage"]))
	code, out = d.cmd("tap", disp, "540", "1200")
	d.check("s1_unknown_fg_tap_denied", code == 403, fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = d.cmd("shotjpg", disp)
	d.check("s1_unknown_fg_shot_denied", code == 403, fmt.Sprintf("code=%d err=%v", code, out["error"]))

	// 正常流程：启动设置，tree 应通。
	code, out = d.cmd("launch", disp, "com.android.settings")
	d.check("f2_launch_settings", code == 200 && out["ok"] == true, fmt.Sprintf("code=%d", code))
	time.Sleep(3 * time.Second)
	code, out = d.cmd("tree", disp)
	d.check("f2_tree_settings", code == 200 && out["foregroundPackage"] == "com.android.settings", fmt.Sprintf("code=%d fg=%v", code, out["foregroundPackage"]))

	// F3：中文多词输入完整落地（点搜索框 → 输入 → tree 回读）。
	typed := false
	for attempt := 0; attempt < 3 && !typed; attempt++ {
		if attempt > 0 {
			d.cmd("tree", disp)
			time.Sleep(2 * time.Second)
		}
		code, treeOut := reqTok(c, target, user, "GET", "/file?name=tree-"+disp+".json", nil)
		if code != 200 {
			continue
		}
		{
		raw, _ := treeOut["raw"].(string)
		var root any
		if raw != "" {
			_ = json.Unmarshal([]byte(raw), &root)
		} else {
			root = treeOut
		}
		if root != nil {
			var nodes []map[string]any
			walkNodes(root, &nodes)
			for _, n := range nodes {
				txt, _ := n["text"].(string)
				desc, _ := n["description"].(string)
				cls, _ := n["class"].(string)
				if cls == "" {
					cls, _ = n["className"].(string)
				}
				if strings.Contains(txt, "Search") || strings.Contains(txt, "搜索") || strings.Contains(desc, "Search") || strings.Contains(cls, "EditText") {
					if x, y, ok := nodeCenter(n); ok {
						d.cmd("tap", disp, fmt.Sprintf("%d", x), fmt.Sprintf("%d", y))
						time.Sleep(1500 * time.Millisecond)
						code2, out2 := d.cmd("type", disp, "你好", "世界", "测试")
						d.check("f3_type_chinese_cmd", code2 == 200 && out2["ok"] == true, fmt.Sprintf("code=%d err=%v", code2, out2["error"]))
						time.Sleep(1 * time.Second)
						d.cmd("tree", disp)
						_, tree2 := reqTok(c, target, user, "GET", "/file?name=tree-"+disp+".json", nil)
						raw2, _ := tree2["raw"].(string)
						if raw2 == "" {
							b2, _ := json.Marshal(tree2)
							raw2 = string(b2)
						}
						typed = strings.Contains(raw2, "你好 世界 测试") || (strings.Contains(raw2, "你好") && strings.Contains(raw2, "世界") && strings.Contains(raw2, "测试"))
						break
					}
				}
			}
		}
	}
	}
	d.check("f3_type_chinese_landed", typed, "tree contains typed Chinese multiword text")

	// S1：敏感前台时 tap/shot/tree/file 全拒。
	// F3 搜索页前台包是 settings.intelligence，两个包都进禁区再测。
	code, _ = d.reqAdmin("POST", "/config/sensitive/add", map[string]any{"pkg": "com.google.android.settings.intelligence"})
	d.check("f2_sensitive_add_intel", code == 200, fmt.Sprintf("code=%d", code))
	code, _ = d.reqAdmin("POST", "/config/sensitive/add", map[string]any{"pkg": "com.android.settings"})
	d.check("f2_sensitive_add", code == 200, fmt.Sprintf("code=%d", code))
	code, out = d.cmd("tap", disp, "540", "1200")
	d.check("s1_sensitive_tap_denied", code == 403 && out["error"] == "sensitive_app", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = d.cmd("shotjpg", disp)
	d.check("s1_sensitive_shot_denied", code == 403 && out["error"] == "sensitive_app", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = d.cmd("tree", disp)
	d.check("s1_sensitive_tree_denied2", code == 403 && out["error"] == "sensitive_app", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = reqTok(c, target, user, "GET", "/file?name=tree-"+disp+".json", nil)
	d.check("s1_sensitive_file_denied2", code == 403, fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, _ = d.reqAdmin("POST", "/config/sensitive/remove", map[string]any{"pkg": "com.android.settings"})
	d.check("f2_sensitive_remove", code == 200, fmt.Sprintf("code=%d", code))
	code, _ = d.reqAdmin("POST", "/config/sensitive/remove", map[string]any{"pkg": "com.google.android.settings.intelligence"})
	d.check("f2_sensitive_remove_intel", code == 200, fmt.Sprintf("code=%d", code))
	code, out = d.cmd("tree", disp)
	d.check("f2_tree_after_remove", code == 200 && out["ok"] == true, fmt.Sprintf("code=%d", code))

	// F2：并发写 auth.json 不丢令牌（scope 切换 + 禁区增删并行）。
	var wg sync.WaitGroup
	errs := make(chan string, 64)
	for i := 0; i < 12; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			scope := "read"
			if i%2 == 0 {
				scope = "control"
			}
			code, out := reqTok(c, target, admin, "POST", "/config/token/scope", map[string]any{"id": tk.UserID, "scope": scope})
			if code != 200 {
				errs <- fmt.Sprintf("scope i=%d code=%d err=%v", i, code, out["error"])
			}
			act := "add"
			if i%2 == 0 {
				act = "remove"
			}
			code, out = reqTok(c, target, admin, "POST", "/config/sensitive/"+act, map[string]any{"pkg": "com.example.f2probe"})
			if code != 200 && !(act == "remove" && code == 404) {
				errs <- fmt.Sprintf("sensitive i=%d code=%d err=%v", i, code, out["error"])
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	var errList []string
	for e := range errs {
		errList = append(errList, e)
	}
	code, _ = d.reqAdmin("POST", "/config/token/scope", map[string]any{"id": tk.UserID, "scope": "control"})
	_, st = d.reqAdmin("GET", "/config/status", nil)
	n := 0
	if toks, ok := st["tokens"].([]any); ok {
		n = len(toks)
	}
	codePing, outPing := reqTok(c, target, user, "POST", "/cmd", map[string]any{"argv": []string{"ping"}})
	d.check("f2_concurrent_writes_tokens_intact", len(errList) == 0 && n == 2 && codePing == 200 && outPing["ok"] == true,
		fmt.Sprintf("errs=%v tokens=%d ping=%d", errList, n, codePing))

	// 配对尝试锁定：6 次错码后锁定（计数持久化由阶段 D 验证）。
	code, out = d.reqAdmin("POST", "/config/pair/open", map[string]any{"scope": "control"})
	d.check("f2_pair_open_for_lock", code == 200 && out["pairing_open"] == true, fmt.Sprintf("code=%d", code))
	lastCode, lastErr := 0, ""
	for i := 0; i < 6; i++ {
		code, out = reqTok(c, target, "", "POST", "/pair", map[string]any{"code": "000000", "label": "f2lock"})
		lastCode = code
		lastErr, _ = out["error"].(string)
	}
	d.check("f2_pair_locked_after_6", lastCode == 429 && lastErr == "pairing_locked", fmt.Sprintf("code=%d err=%v", lastCode, lastErr))

	d.cmd("close", disp)
}
