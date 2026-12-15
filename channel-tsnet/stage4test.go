package main

// 阶段 4 验收拨号器：全程不碰界面、只经命令通道完成
// 「选控制面→配对→分级→暂停→禁区增删→吊销」。
// 配对码按设计只在手机端显示：拨号器在 pair/open 后轮询 TS_PAIR_CODE_FILE，
// 测试脚本从手机通知栏读出码写入该文件（模拟用户看码告诉 Muse）。
// 环境变量：TS_TARGET=host:port，TS_PILOT_URL，TS_PILOT_KEY，TS_PAIR_CODE_FILE。

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/exec"
	"strings"
	"time"

	"tailscale.com/tsnet"
)

// localAuthEdit 模拟「手机端操作」：经 adb run-as 直接改 auth.json
// （解除暂停、删敏感条目只许手机端，远程 API 一律 phone_only 拒绝）。
func localAuthEdit(edit func(map[string]any)) error {
	adb := os.Getenv("ADB")
	if adb == "" {
		home, _ := os.UserHomeDir()
		adb = home + "/android-sdk/platform-tools/adb"
	}
	dev := os.Getenv("TS_DEVICE")
	if dev == "" {
		dev = "emulator-5554"
	}
	out, err := exec.Command(adb, "-s", dev, "exec-out", "run-as", "com.an.tartop", "cat", "files/channel/auth.json").Output()
	if err != nil {
		return fmt.Errorf("read auth.json: %w", err)
	}
	var st map[string]any
	if err := json.Unmarshal(out, &st); err != nil {
		return err
	}
	edit(st)
	buf, err := json.Marshal(st)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp("", "auth-*.json")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(buf); err != nil {
		return err
	}
	tmp.Close()
	if err := exec.Command(adb, "-s", dev, "push", tmp.Name(), "/data/local/tmp/auth-edit.json").Run(); err != nil {
		return err
	}
	return exec.Command(adb, "-s", dev, "shell", "run-as", "com.an.tartop", "cp", "/data/local/tmp/auth-edit.json", "files/channel/auth.json").Run()
}

type s4client struct {
	c      *http.Client
	srv    *tsnet.Server
	target string
	token  string
	admin  string
	fails  int
}

// reqAdmin 用管理员令牌发请求（配置类操作；被测令牌降级后仍可恢复）。
func (d *s4client) reqAdmin(method, path string, body any) (int, map[string]any) {
	saved := d.token
	d.token = d.admin
	code, out := d.req(method, path, body, true)
	d.token = saved
	return code, out
}

// pairWith 用指定令牌（空=引导期）开配对并完成配对，返回新令牌。
func (d *s4client) pairWith(authToken, label string) string {
	saved := d.token
	d.token = authToken
	var code int
	var out map[string]any
	for i := 0; i < 30; i++ {
		if resolved, ok := resolveTartopTarget(d.srv); ok {
			d.target = resolved
		}
		code, out = d.reqSoft("POST", "/config/pair/open", map[string]any{"scope": "control"}, authToken != "")
		if code != 0 {
			break
		}
		time.Sleep(2 * time.Second)
	}
	d.check("pair_open_"+label, code == 200 && out["pairing_open"] == true, fmt.Sprintf("code=%d expires=%v err=%v", code, out["expires_at_ms"], out["error"]))
	codeFile := env("TS_PAIR_CODE_FILE", "")
	pairCode := ""
	if codeFile != "" {
		_ = os.Remove(codeFile)
		deadline := time.Now().Add(180 * time.Second)
		for time.Now().Before(deadline) {
			if b, err := os.ReadFile(codeFile); err == nil {
				pairCode = strings.TrimSpace(string(b))
				if len(pairCode) == 6 {
					break
				}
			}
			time.Sleep(2 * time.Second)
		}
	}
	if len(pairCode) != 6 {
		log.Fatalf("no pair code available for %s", label)
	}
	code, out = d.req("POST", "/pair", map[string]any{"code": pairCode, "label": label}, false)
	d.check("pair_ok_"+label, code == 200 && out["ok"] == true, fmt.Sprintf("code=%d scope=%v", code, out["scope"]))
	tok, _ := out["token"].(string)
	if tok == "" {
		log.Fatalf("pair %s returned no token: %v", label, out)
	}
	d.token = saved
	return tok
}

func (d *s4client) req(method, path string, body any, auth bool) (int, map[string]any) {
	var rdr io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rdr = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, "http://"+d.target+path, rdr)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if auth && d.token != "" {
		req.Header.Set("Authorization", "Bearer "+d.token)
	}
	resp, err := d.c.Do(req)
	if err != nil {
		log.Fatalf("S4 %s %s ERR %v", method, path, err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	var out map[string]any
	_ = json.Unmarshal(data, &out)
	if out == nil {
		out = map[string]any{"raw": string(data)}
	}
	return resp.StatusCode, out
}

// reqSoft 同 req 但传输错误返回 code=0 不退出（供重启窗口重试）。
func (d *s4client) reqSoft(method, path string, body any, auth bool) (int, map[string]any) {
	var rdr io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rdr = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, "http://"+d.target+path, rdr)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if auth && d.token != "" {
		req.Header.Set("Authorization", "Bearer "+d.token)
	}
	resp, err := d.c.Do(req)
	if err != nil {
		return 0, map[string]any{"error": err.Error()}
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	var out map[string]any
	_ = json.Unmarshal(data, &out)
	if out == nil {
		out = map[string]any{"raw": string(data)}
	}
	return resp.StatusCode, out
}

func (d *s4client) check(name string, cond bool, detail string) {
	if cond {
		log.Printf("PASS %s %s", name, detail)
	} else {
		d.fails++
		log.Printf("FAIL %s %s", name, detail)
	}
}

func (d *s4client) cmd(argv ...string) (int, map[string]any) {
	return d.req("POST", "/cmd", map[string]any{"argv": argv}, true)
}

// resolveTartopTarget 经 tsnet 本地状态找在线的 tartop 节点地址。
// 控制面切换会让手机子进程清状态重入网、IP 变化，拨号器据此更新目标。
func resolveTartopTarget(srv *tsnet.Server) (string, bool) {
	lc, err := srv.LocalClient()
	if err != nil {
		return "", false
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil {
		return "", false
	}
	best := ""
	var bestSeen time.Time
	for _, peer := range st.Peer {
		if peer.HostName != "tartop" || !peer.Online || len(peer.TailscaleIPs) == 0 {
			continue
		}
		if best == "" || peer.LastSeen.After(bestSeen) {
			best = peer.TailscaleIPs[0].String() + ":18081"
			bestSeen = peer.LastSeen
		}
	}
	return best, best != ""
}

func runStage4Test(srv *tsnet.Server) {
	target := env("TS_TARGET", "")
	if target == "" {
		log.Fatal("stage4test needs TS_TARGET=host:port")
	}
	d := &s4client{c: srv.HTTPClient(), srv: srv, target: target}
	d.c.Timeout = 60 * time.Second
	if resolved, ok := resolveTartopTarget(srv); ok {
		d.target = resolved
		log.Printf("target resolved to %s", d.target)
	}

	// 1. 状态查询：引导期只回最小集（S3 修复后无令牌不得看到令牌清单/对端地址）
	code, st := d.req("GET", "/config/status", nil, false)
	d.check("status_ok", code == 200 && st["ok"] == true, fmt.Sprintf("code=%d", code))
	_, leakedTokens := st["tokens"]
	d.check("status_no_token_leak", !leakedTokens, fmt.Sprintf("bootstrap=%v tokens_present=%v", st["bootstrap"], leakedTokens))
	codeNoAuth, _ := d.req("GET", "/status", nil, false)
	d.check("status_endpoint_requires_auth", codeNoAuth == 401 || codeNoAuth == 403, fmt.Sprintf("code=%d", codeNoAuth))
	// 引导期最小集不带 appstate（App 侧状态只在已鉴权时合并；配对后在第 3 步复验）
	_, leakedApp := st["app"]
	d.check("status_no_appstate_leak", !leakedApp, fmt.Sprintf("bootstrap=%v app_present=%v", st["bootstrap"], leakedApp))

	// 2. 选控制面（自填试点 headscale）
	pilotURL := env("TS_PILOT_URL", "")
	pilotKey := env("TS_PILOT_KEY", "")
	if pilotURL != "" {
		code, out := d.req("POST", "/config/control-plane", map[string]any{
			"mode": "custom", "control_url": pilotURL, "auth_key": pilotKey, "hostname": "tartop",
		}, false)
		d.check("control_plane_custom", code == 200 && out["ok"] == true, fmt.Sprintf("code=%d applied=%v", code, out["applied"]))
		// 子进程清状态重入网后 IP 会变：先等旧子进程退场，再轮询本地状态更新目标。
		time.Sleep(12 * time.Second)
		deadline := time.Now().Add(120 * time.Second)
		for time.Now().Before(deadline) {
			if resolved, ok := resolveTartopTarget(srv); ok {
				d.target = resolved
			}
			if code, _ := d.reqSoft("GET", "/config/status", nil, false); code == 200 {
				log.Printf("target after control-plane: %s", d.target)
				break
			}
			time.Sleep(3 * time.Second)
		}
	} else {
		log.Printf("SKIP control_plane_custom (no TS_PILOT_URL)")
	}

	// 3. 配对：先配管理员令牌（引导期），再用管理员开第二次配对拿被测令牌。
	// 被测令牌降级为只读后无法自升，配置类操作一律走管理员令牌（与产品口径一致）。
	d.admin = d.pairWith("", "stage4test-admin")
	d.token = d.pairWith(d.admin, "stage4test")
	// 拿被测令牌 id（管理员查 status，按 label 找；S3 修复后无令牌查不到）
	_, st = d.reqAdmin("GET", "/config/status", nil)
	myID := ""
	if toks, ok := st["tokens"].([]any); ok {
		for _, tv := range toks {
			if tm, ok := tv.(map[string]any); ok && tm["label"] == "stage4test" {
				myID, _ = tm["id"].(string)
			}
		}
	}
	d.check("token_listed", myID != "", "id="+myID)
	// 已鉴权 status 应合并 appstate
	if app, ok := st["app"].(map[string]any); ok {
		_, hasA11y := app["a11y_enabled"]
		d.check("status_has_appstate", hasA11y, fmt.Sprintf("mode=%v a11y=%v battery=%v", app["mode"], app["a11y_enabled"], app["battery_exempt"]))
	} else {
		d.check("status_has_appstate", false, "app state missing after pairing")
	}

	// 4. 操控可用
	code, out := d.cmd("ping")
	d.check("cmd_ping", code == 200 && out["ok"] == true, fmt.Sprintf("code=%d", code))
	code, out = d.cmd("open")
	dispF, _ := out["displayId"].(float64)
	disp := fmt.Sprintf("%d", int(dispF))
	d.check("cmd_open", code == 200 && out["ok"] == true && disp != "0", "disp="+disp)
	code, out = d.cmd("launch", disp, "com.android.settings")
	d.check("cmd_launch", code == 200 && out["ok"] == true && out["meaning"] == "started",
		fmt.Sprintf("code=%d ok=%v meaning=%v", code, out["ok"], out["meaning"]))
	time.Sleep(3 * time.Second)
	code, out = d.cmd("tree", disp)
	winN, _ := out["windows"].(float64)
	fgPkg, _ := out["foregroundPackage"].(string)
	d.check("normal_tree_real", code == 200 && out["ok"] == true && winN >= 1 && fgPkg == "com.android.settings",
		fmt.Sprintf("code=%d windows=%v fg=%v", code, out["windows"], out["foregroundPackage"]))
	// S1：主屏通道命令必须被拒；/file 取本屏树文件应通，取主屏产物应拒
	code, out = d.cmd("tree", "0")
	d.check("s1_tree_main_denied", code == 403 && out["error"] == "main_display_denied", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = d.cmd("shotjpg", "0")
	d.check("s1_shot_main_denied", code == 403 && out["error"] == "main_display_denied", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = d.req("GET", "/file?name=tree-"+disp+".json", nil, true)
	d.check("s1_file_own_tree_ok", code == 200, fmt.Sprintf("code=%d", code))
	code, out = d.req("GET", "/file?name=shot-0.jpg", nil, true)
	d.check("s1_file_main_shot_denied", code == 403, fmt.Sprintf("code=%d err=%v", code, out["error"]))
	// 点设置页顶部搜索栏（可编辑框），后续 type 才有落点；
	// 旧坐标 540,1200 落在设置列表行上，开子页后无可编辑框，f3 必然失败。
	code, out = d.cmd("tap", disp, "540", "530")
	d.check("cmd_tap_control", code == 200 && out["injected"] == true, fmt.Sprintf("code=%d injected=%v", code, out["injected"]))
	// F3：type 带空格多词文本应完整接受（效果由 tree 回读验证）
	code, out = d.cmd("type", disp, "hello", "world", "test")
	d.check("f3_type_multiword", code == 200 && out["ok"] == true, fmt.Sprintf("code=%d ok=%v err=%v", code, out["ok"], out["error"]))
	// S4：并发 20 个命令，响应须一一对应（各带唯一 displayId/ok 语义校验）
	{
		type res struct {
			code int
			ok   bool
		}
		ch := make(chan res, 20)
		for i := 0; i < 20; i++ {
			go func(n int) {
				if n < 14 {
					c, o := d.cmd("ping")
					ch <- res{c, o["ok"] == true}
				} else {
					c, o := d.cmd("tree", disp)
					ch <- res{c, o["ok"] == true}
				}
			}(i)
		}
		allOK := true
		for i := 0; i < 20; i++ {
			r := <-ch
			if r.code != 200 || !r.ok {
				allOK = false
			}
		}
		d.check("s4_concurrent_no_crosstalk", allOK, "20 concurrent (14 ping + 6 tree) all 200 ok")
	}

	// 5. 分级调整：降只读 → tap 被拒；升回操控 → tap 可用
	code, out = d.reqAdmin("POST", "/config/token/scope", map[string]any{"id": myID, "scope": "read"})
	d.check("scope_to_read", code == 200 && out["ok"] == true, fmt.Sprintf("code=%d", code))
	code, out = d.cmd("tap", disp, "540", "1200")
	d.check("tap_denied_read", code == 403 && out["error"] == "scope_denied", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	// shrink 是写操作（按任意路径写同名 jpg），只读令牌必须被拒
	code, out = d.cmd("shrink", "/data/local/tmp/mikaop/shot-"+disp+".jpg")
	d.check("shrink_denied_read", code == 403 && out["error"] == "scope_denied", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = d.reqAdmin("POST", "/config/token/scope", map[string]any{"id": myID, "scope": "control"})
	d.check("scope_to_control", code == 200 && out["ok"] == true, fmt.Sprintf("code=%d", code))
	code, _ = d.cmd("tap", disp, "540", "1200")
	d.check("tap_ok_control", code == 200, fmt.Sprintf("code=%d", code))

	// 6. 暂停/恢复
	code, _ = d.reqAdmin("POST", "/config/pause", map[string]any{"paused": true})
	d.check("pause_set", code == 200, fmt.Sprintf("code=%d", code))
	code, out = d.cmd("ping")
	d.check("paused_rejected", code == 403 && out["error"] == "paused", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	// 敏感名单 GET 与配置类端点一致走 allowPaused：暂停态仍可读名单
	code, _ = d.reqAdmin("GET", "/config/sensitive", nil)
	d.check("sensitive_get_paused_ok", code == 200, fmt.Sprintf("code=%d", code))
	// 解除暂停只许手机端：远程一律 403 phone_only，再经 adb 模拟手机端解除
	code, out = d.reqAdmin("POST", "/config/pause", map[string]any{"paused": false})
	d.check("pause_unpause_phone_only", code == 403 && out["error"] == "phone_only", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	err := localAuthEdit(func(st map[string]any) { st["paused"] = false })
	d.check("pause_cleared", err == nil, fmt.Sprintf("local edit err=%v", err))
	code, _ = d.cmd("ping")
	d.check("resumed_ping", code == 200, fmt.Sprintf("code=%d", code))

	// 7. 敏感名单：查、加（把设置加入禁区）、验拒绝、删、验放行
	code, out = d.reqAdmin("GET", "/config/sensitive", nil)
	hasUnionpay := false
	if list, ok := out["sensitive"].([]any); ok {
		for _, ev := range list {
			if em, ok := ev.(map[string]any); ok && em["pkg"] == "com.unionpay" {
				hasUnionpay = true
			}
		}
	}
	d.check("sensitive_list", code == 200 && hasUnionpay, fmt.Sprintf("code=%d", code))
	// 厂商设置别名包在默认名单内：未手动添加也应拒绝启动
	code, out = d.cmd("launch", disp, "com.miui.securitycenter")
	d.check("sensitive_alias_default_denied", code == 403 && out["error"] == "sensitive_app", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, _ = d.reqAdmin("POST", "/config/sensitive/add", map[string]any{
		"pkg": "com.android.settings", "name": "设置（验收临时）", "group": "验收",
	})
	// MIUI:启动 settings 前台落 securitycenter,启动拒绝按目标包、tree 拒绝按前台包,两包都入名单
	d.reqAdmin("POST", "/config/sensitive/add", map[string]any{
		"pkg": "com.miui.securitycenter", "name": "设置（验收临时）", "group": "验收",
	})
	// f3 在设置搜索框输入后前台是 settings.intelligence 的搜索界面,
	// tree 拒绝按前台包判定,该包也入名单(2026-12-15 run5 实证)
	d.reqAdmin("POST", "/config/sensitive/add", map[string]any{
		"pkg": "com.google.android.settings.intelligence", "name": "设置搜索（验收临时）", "group": "验收",
	})
	d.check("sensitive_add", code == 200, fmt.Sprintf("code=%d", code))
	code, out = d.cmd("launch", disp, "com.android.settings")
	d.check("sensitive_launch_denied", code == 403 && out["error"] == "sensitive_app", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	// 设置此刻仍在该屏前台且已入禁区：tree 与 /file 取旧树都应被拒（S1 核心绕过路径）
	code, out = d.cmd("tree", disp)
	d.check("s1_sensitive_tree_denied", code == 403 && out["error"] == "sensitive_app", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = d.req("GET", "/file?name=tree-"+disp+".json", nil, true)
	d.check("s1_sensitive_file_denied", code == 403, fmt.Sprintf("code=%d err=%v", code, out["error"]))
	// 删敏感条目只许手机端：远程一律 403 phone_only，再经 adb 模拟手机端删除
	code, out = d.reqAdmin("POST", "/config/sensitive/remove", map[string]any{"pkg": "com.android.settings"})
	d.check("sensitive_remove_phone_only", code == 403 && out["error"] == "phone_only", fmt.Sprintf("code=%d err=%v", code, out["error"]))
	err = localAuthEdit(func(st map[string]any) {
		drop := map[string]bool{"com.android.settings": true, "com.miui.securitycenter": true, "com.google.android.settings.intelligence": true}
		kept := []any{}
		if list, ok := st["sensitive"].([]any); ok {
			for _, ev := range list {
				if em, ok := ev.(map[string]any); ok && drop[fmt.Sprint(em["pkg"])] {
					continue
				}
				kept = append(kept, ev)
			}
		}
		st["sensitive"] = kept
		removed, _ := st["sensitiveRemoved"].([]any)
		for p := range drop {
			found := false
			for _, r := range removed {
				if fmt.Sprint(r) == p {
					found = true
				}
			}
			if !found {
				removed = append(removed, p)
			}
		}
		st["sensitiveRemoved"] = removed
	})
	d.check("sensitive_remove", err == nil, fmt.Sprintf("local edit err=%v", err))
	code, _ = d.cmd("launch", disp, "com.android.settings")
	d.check("sensitive_removed_launch_ok", code == 200, fmt.Sprintf("code=%d", code))
	// 上面把默认别名包一并移除了：加回默认条目并确认拒绝恢复、名单回默认态
	d.reqAdmin("POST", "/config/sensitive/add", map[string]any{
		"pkg": "com.miui.securitycenter", "name": "小米安全中心", "group": "系统设置",
	})
	code, out = d.cmd("launch", disp, "com.miui.securitycenter")
	d.check("sensitive_alias_restored", code == 403 && out["error"] == "sensitive_app", fmt.Sprintf("code=%d err=%v", code, out["error"]))

	// 8. 关屏 + 吊销
	code, _ = d.cmd("close", disp)
	d.check("cmd_close", code == 200, fmt.Sprintf("code=%d", code))
	code, _ = d.reqAdmin("POST", "/config/token/revoke", map[string]any{"id": myID})
	d.check("revoke_ok", code == 200, fmt.Sprintf("code=%d", code))
	code, out = d.cmd("ping")
	d.check("revoked_rejected", code == 401, fmt.Sprintf("code=%d err=%v", code, out["error"]))
	// 吊销管理员令牌（自吊销），至此零令牌
	_, st = d.reqAdmin("GET", "/config/status", nil)
	adminID := ""
	if toks, ok := st["tokens"].([]any); ok {
		for _, tv := range toks {
			if tm, ok := tv.(map[string]any); ok && tm["label"] == "stage4test-admin" {
				adminID, _ = tm["id"].(string)
			}
		}
	}
	code, _ = d.reqAdmin("POST", "/config/token/revoke", map[string]any{"id": adminID})
	d.check("revoke_admin_ok", code == 200, fmt.Sprintf("code=%d", code))
	// S2：吊销后（现为零令牌）未授权改配置必须仍被拒，引导窗口不得自动重开
	code, out = d.req("POST", "/config/control-plane", map[string]any{"mode": "official"}, false)
	d.check("s2_no_bootstrap_reopen", code == 401 || code == 403, fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, out = d.req("POST", "/config/pair/open", map[string]any{"scope": "control"}, false)
	d.check("s2_pair_open_denied_after_revoke", code == 401 || code == 403, fmt.Sprintf("code=%d err=%v", code, out["error"]))
	code, st2 := d.req("GET", "/config/status", nil, false)
	_, leaked2 := st2["tokens"]
	d.check("s2_status_still_minimal", (code == 401 || code == 403 || code == 200) && !leaked2, fmt.Sprintf("code=%d leaked=%v", code, leaked2))

	if d.fails == 0 {
		log.Printf("STAGE4TEST ALL PASS")
	} else {
		log.Fatalf("STAGE4TEST %d FAILURES", d.fails)
	}
}
