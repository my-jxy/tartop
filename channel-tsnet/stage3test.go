// 阶段 3 验收拨号器：经尾网对手机命令口跑鉴权矩阵，逐项打印 PASS/FAIL。
// 环境：TS_TARGET=host:port；TS_PAIR_CODE=6位码（可选，给了就先配对拿令牌）；
// TS_TOKEN=已有令牌（可选）；TS_EXPECT_SCOPE=read|control（配对时手机端选的级别）。
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"time"

	"tailscale.com/tsnet"
)

type s3client struct {
	c      *http.Client
	target string
	token  string
	fails  int
}

func (s *s3client) post(path string, payload any, withToken bool) (int, map[string]any) {
	data, _ := json.Marshal(payload)
	req, _ := http.NewRequest("POST", "http://"+s.target+path, bytes.NewReader(data))
	req.Header.Set("Content-Type", "application/json")
	if withToken && s.token != "" {
		req.Header.Set("Authorization", "Bearer "+s.token)
	}
	resp, err := s.c.Do(req)
	if err != nil {
		log.Fatalf("POST %s ERR %v", path, err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	var out map[string]any
	_ = json.Unmarshal(body, &out)
	return resp.StatusCode, out
}

func (s *s3client) cmd(withToken bool, argv ...string) (int, map[string]any) {
	return s.post("/cmd", map[string]any{"argv": argv}, withToken)
}

func (s *s3client) expect(name string, cond bool, detail string) {
	if cond {
		log.Printf("PASS %s %s", name, detail)
	} else {
		s.fails++
		log.Printf("FAIL %s %s", name, detail)
	}
}

func runStage3Test(srv *tsnet.Server) {
	target := env("TS_TARGET", "")
	if target == "" {
		log.Fatal("stage3test needs TS_TARGET=host:port")
	}
	s := &s3client{c: srv.HTTPClient(), target: target, token: os.Getenv("TS_TOKEN")}
	s.c.Timeout = 60 * time.Second

	// isolation 阶段（托管验收）：本拨号器以另一 device 的用户入网，
	// ACL（autogroup:self）应让它拨不通目标手机节点。
	if os.Getenv("TS_PHASE") == "isolation" {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		conn, err := srv.Dial(ctx, "tcp", target)
		if err == nil {
			_ = conn.Close()
		}
		s.expect("isolation_blocked", err != nil, fmt.Sprintf("dial err=%v", err))
		if s.fails > 0 {
			log.Fatalf("STAGE3TEST FAIL fails=%d", s.fails)
		}
		log.Printf("STAGE3TEST DONE phase=isolation")
		return
	}

	// 1. 未配对连不上：无令牌 /cmd 必须 401
	st, out := s.cmd(false, "ping")
	s.expect("unpaired_rejected", st == 401 && out["error"] == "unpaired", fmt.Sprintf("status=%d body=%v", st, out))

	// 2. 错误令牌同样 401
	saved := s.token
	s.token = "deadbeefdeadbeef"
	st, out = s.cmd(true, "ping")
	s.expect("bad_token_rejected", st == 401, fmt.Sprintf("status=%d body=%v", st, out))
	s.token = saved

	// 3. 配对（给了码才跑）
	if code := os.Getenv("TS_PAIR_CODE"); code != "" {
		st, out = s.post("/pair", map[string]any{"code": "000000", "label": "stage3test"}, false)
		s.expect("wrong_code_rejected", st == 403, fmt.Sprintf("status=%d body=%v", st, out))
		st, out = s.post("/pair", map[string]any{"code": code, "label": "stage3test"}, false)
		tok, _ := out["token"].(string)
		s.expect("pair_ok", st == 200 && tok != "", fmt.Sprintf("status=%d scope=%v", st, out["scope"]))
		if tok != "" {
			s.token = tok
			log.Printf("TOKEN %s SCOPE %v", tok, out["scope"])
			if f := os.Getenv("TS_TOKEN_FILE"); f != "" {
				_ = os.WriteFile(f, []byte(tok), 0600)
			}
		}
	}

	if s.token == "" {
		log.Fatalf("no token available (set TS_PAIR_CODE or TS_TOKEN); fails=%d", s.fails)
	}

	// 4. 带令牌 ping 通（paused/revoked 阶段跳过常规矩阵，只验阶段项）
	phase := os.Getenv("TS_PHASE")
	// hosted 阶段（托管验收）：打印对端中继信息后走常规矩阵。
	// 断言：中继不是北京 DERP900（官方 DERP 区域号 < 100）或已直连。
	if phase == "hosted" {
		if lc, err := srv.LocalClient(); err == nil {
			if st2, err := lc.Status(context.Background()); err == nil {
				for _, p := range st2.Peer {
					log.Printf("PEER host=%s relay=%q curaddr=%q active=%v", p.HostName, p.Relay, p.CurAddr, p.Active)
					s.expect("hosted_relay_not_beijing900", p.Relay != "beijing", fmt.Sprintf("relay=%q curaddr=%q", p.Relay, p.CurAddr))
				}
			}
		}
		phase = ""
	}
	// openclose 阶段：只读开屏决定验收（2026-12-14 小柠檬定）。
	// 需 TS_TOKEN=操控令牌、TS_READ_TOKEN=只读令牌。
	if phase == "openclose" {
		readTok := os.Getenv("TS_READ_TOKEN")
		if readTok == "" {
			log.Fatal("openclose phase needs TS_READ_TOKEN")
		}
		ctrl := s.token
		dispOf := func(out map[string]any) string {
			if f, ok := out["displayId"].(float64); ok {
				return fmt.Sprintf("%d", int(f))
			}
			return ""
		}
		// 无令牌仍 401
		st, out = s.cmd(false, "open")
		s.expect("oc_unpaired_401", st == 401 && out["error"] == "unpaired", fmt.Sprintf("status=%d body=%v", st, out))
		// 只读 open 成功
		s.token = readTok
		st, out = s.cmd(true, "open")
		rdisp := dispOf(out)
		s.expect("oc_read_open_ok", st == 200 && out["ok"] == true && rdisp != "", fmt.Sprintf("status=%d body=%v", st, out))
		// 只读 launch/tap 仍 scope_denied
		st, out = s.cmd(true, "launch", rdisp, "com.android.settings")
		s.expect("oc_read_launch_denied", st == 403 && out["error"] == "scope_denied", fmt.Sprintf("status=%d body=%v", st, out))
		st, out = s.cmd(true, "tap", rdisp, "100", "100")
		s.expect("oc_read_tap_denied", st == 403 && out["error"] == "scope_denied", fmt.Sprintf("status=%d body=%v", st, out))
		// 操控 open 一块屏
		s.token = ctrl
		st, out = s.cmd(true, "open")
		cdisp := dispOf(out)
		s.expect("oc_control_open_ok", st == 200 && out["ok"] == true && cdisp != "", fmt.Sprintf("status=%d body=%v", st, out))
		// 只读 close 操控的屏被拒
		s.token = readTok
		st, out = s.cmd(true, "close", cdisp)
		s.expect("oc_read_close_others_denied", st == 403 && out["error"] == "not_display_owner", fmt.Sprintf("status=%d body=%v", st, out))
		// 只读 close 自己开的屏成功
		st, out = s.cmd(true, "close", rdisp)
		s.expect("oc_read_close_own_ok", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
		// 操控 close 任意屏正常
		s.token = ctrl
		st, out = s.cmd(true, "close", cdisp)
		s.expect("oc_control_close_ok", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
		// 敏感断言回归
		st, out = s.cmd(true, "open")
		disp := dispOf(out)
		st, out = s.cmd(true, "launch", disp, "com.unionpay")
		s.expect("oc_sensitive_unionpay_denied", st == 403 && out["error"] == "sensitive_app", fmt.Sprintf("status=%d body=%v", st, out))
		for _, pkg := range []string{"com.tencent.mm", "com.MobileTicket"} {
			st, out = s.cmd(true, "launch", disp, pkg)
			s.expect("oc_list_allowed_"+pkg, !(st == 403 && out["error"] == "sensitive_app"), fmt.Sprintf("status=%d body=%v", st, out))
		}
		s.cmd(true, "close", disp)
		if s.fails > 0 {
			log.Fatalf("STAGE3TEST FAIL fails=%d", s.fails)
		}
		log.Printf("STAGE3TEST DONE phase=openclose")
		return
	}
	if phase == "paused" || phase == "revoked" {
		st, out = s.cmd(true, "ping")
		if phase == "paused" {
			s.expect("paused_rejected", st == 403 && out["error"] == "paused", fmt.Sprintf("status=%d body=%v", st, out))
		} else {
			s.expect("revoked_rejected", st == 401 && out["error"] == "unpaired", fmt.Sprintf("status=%d body=%v", st, out))
		}
		if s.fails > 0 {
			log.Fatalf("STAGE3TEST FAIL fails=%d", s.fails)
		}
		log.Printf("STAGE3TEST DONE phase=%s", phase)
		return
	}
	// sensitive 阶段：编排脚本已把敏感测试包放到 TS_DISP 前台，只验 tree/tap/shot 被拒
	if phase == "sensitive" {
		disp := env("TS_DISP", "")
		st, out = s.cmd(true, "tree", disp)
		s.expect("sensitive_tree_denied", st == 403 && out["error"] == "sensitive_app", fmt.Sprintf("status=%d body=%v", st, out))
		st, out = s.cmd(true, "tap", disp, "540", "1200")
		s.expect("sensitive_tap_denied", st == 403 && out["error"] == "sensitive_app", fmt.Sprintf("status=%d body=%v", st, out))
		st, out = s.cmd(true, "shotjpg", disp)
		s.expect("sensitive_shot_denied", st == 403 && out["error"] == "sensitive_app", fmt.Sprintf("status=%d body=%v", st, out))
		if s.fails > 0 {
			log.Fatalf("STAGE3TEST FAIL fails=%d", s.fails)
		}
		log.Printf("STAGE3TEST DONE phase=sensitive")
		return
	}
	// list 阶段：敏感名单口径断言（微信/12306 放行、云闪付保持被拒）
	if phase == "list" {
		st, out = s.cmd(true, "open")
		s.expect("list_open", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
		disp := ""
		if f, ok := out["displayId"].(float64); ok {
			disp = fmt.Sprintf("%d", int(f))
		}
		for _, pkg := range []string{"com.tencent.mm", "com.MobileTicket"} {
			st, out = s.cmd(true, "launch", disp, pkg)
			s.expect("list_allowed_"+pkg, !(st == 403 && out["error"] == "sensitive_app"), fmt.Sprintf("status=%d body=%v", st, out))
		}
		st, out = s.cmd(true, "launch", disp, "com.unionpay")
		s.expect("list_denied_com.unionpay", st == 403 && out["error"] == "sensitive_app", fmt.Sprintf("status=%d body=%v", st, out))
		s.cmd(true, "close", disp)
		if s.fails > 0 {
			log.Fatalf("STAGE3TEST FAIL fails=%d", s.fails)
		}
		log.Printf("STAGE3TEST DONE phase=list")
		return
	}
	st, out = s.cmd(true, "ping")
	s.expect("authed_ping", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))

	// 5. 分级：read 令牌 tap 必须 scope_denied；control 令牌走敏感检查路径
	scope := env("TS_EXPECT_SCOPE", "control")
	st, out = s.cmd(true, "open")
	var disp string
	if scope == "read" {
		// 2026-12-14 小柠檬定：只读可 open、可 close 自己开的屏；launch/tap 仍 scope_denied
		s.expect("read_open_ok", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
		if f, ok := out["displayId"].(float64); ok {
			disp = fmt.Sprintf("%d", int(f))
		}
		st, out = s.cmd(true, "launch", disp, "com.android.settings")
		s.expect("read_scope_launch_denied", st == 403 && out["error"] == "scope_denied", fmt.Sprintf("status=%d body=%v", st, out))
		st, out = s.cmd(true, "tap", disp, "100", "100")
		s.expect("read_scope_tap_denied", st == 403 && out["error"] == "scope_denied", fmt.Sprintf("status=%d body=%v", st, out))
		st, out = s.cmd(true, "close", disp)
		s.expect("read_close_own_ok", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
	} else {
		s.expect("control_open", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
		if f, ok := out["displayId"].(float64); ok {
			disp = fmt.Sprintf("%d", int(f))
		}
		// 6. 敏感应用：launch 云闪付包名必须 sensitive_app
		st, out = s.cmd(true, "launch", disp, "com.unionpay")
		s.expect("sensitive_launch_denied", st == 403 && out["error"] == "sensitive_app", fmt.Sprintf("status=%d body=%v", st, out))
		// 7. 正常应用 launch+tree+tap 通
		st, out = s.cmd(true, "launch", disp, "com.android.settings")
		s.expect("normal_launch", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
		time.Sleep(3 * time.Second)
		st, out = s.cmd(true, "tree", disp)
		s.expect("normal_tree", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d ok=%v", st, out["ok"]))
		st, out = s.cmd(true, "tap", disp, "540", "1200")
		s.expect("normal_tap", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
		// 8. 敏感前台：由编排脚本先在模拟器前台打开敏感测试包，再以 TS_SENSITIVE_FOREGROUND=1 触发本项
		if os.Getenv("TS_SENSITIVE_FOREGROUND") == "1" {
			st, out = s.cmd(true, "tree", disp)
			s.expect("sensitive_tree_denied", st == 403 && out["error"] == "sensitive_app", fmt.Sprintf("status=%d body=%v", st, out))
			st, out = s.cmd(true, "tap", disp, "540", "1200")
			s.expect("sensitive_tap_denied", st == 403 && out["error"] == "sensitive_app", fmt.Sprintf("status=%d body=%v", st, out))
		}
		s.cmd(true, "close", disp)
	}

	// 9. resumed 阶段：暂停解除后恢复可用
	if phase == "resumed" {
		st, out = s.cmd(true, "ping")
		s.expect("resumed_ok", st == 200 && out["ok"] == true, fmt.Sprintf("status=%d body=%v", st, out))
	}

	if s.fails > 0 {
		log.Fatalf("STAGE3TEST FAIL fails=%d", s.fails)
	}
	log.Printf("STAGE3TEST DONE %s", strings.Repeat("=", 8))
}
