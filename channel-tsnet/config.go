package main

// 阶段 4 配置 API：界面壳有的每个设置，命令通道都有等价 API，Muse 问过用户后
// 可直接改；壳与 API 改的是同一份配置（auth.json + ChannelConfig 偏好），互相同步。
//
// 鉴权规则：
//   - 读状态（/config/status、/config/sensitive GET）：需任意有效令牌（暂停时仍可读，
//     供诊断）；首次配对前的引导期只回最小集（无令牌 id/标签、无对端地址）。
//   - 改配置：需操控级令牌。引导期（从未配对成功且零令牌）只放行配对流程必需的
//     control-plane 与 pair/open、pair/close；配对过一次后引导窗口永久关闭，
//     吊销全部令牌也不重开（S2 修复，见 authState.PairedOnce）。
//   - 暂停解除（/config/pause）验令牌但不查暂停态，否则暂停后无法经 API 解除（F1）。
//   - 配对码永远不经 API 返回：/config/pair/open 只让手机端生成并显示码
//     （通知 + 界面壳），Muse 引导用户看码后经 /pair 提交。
//
// 控制面切换经 config-request.json 交给 App 侧执行（写偏好、重启子进程、
// 托管模式领钥匙），App 应用后写 config-ack.json 并周期写 appstate.json
// （无障碍/电池/无线调试等 App 侧状态），/config/status 合并三处现读。

import (
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"time"
)

func channelDir() string { return filepath.Dir(authFilePath()) }

func configRequestPath() string { return filepath.Join(channelDir(), "config-request.json") }
func configAckPath() string     { return filepath.Join(channelDir(), "config-ack.json") }
func appStatePath() string      { return filepath.Join(channelDir(), "appstate.json") }

// configAuthz 校验改配置权限：操控令牌，或引导期内的配对流程动作。
// bootstrapOK=true 的动作（control-plane、pair/open、pair/close）在引导期放行；
// 其余改配置动作引导期也不放行（零令牌时没有可改的对象，防窗口被滥用）。
// allowPaused=true 时验令牌但不查暂停态（暂停解除用）。
// 返回令牌（引导期为 nil）与是否放行；不放行时已写响应。
func configAuthz(w http.ResponseWriter, r *http.Request, bootstrapOK, allowPaused bool) (*authToken, bool) {
	if bootstrapOK && bootstrapAllowed() {
		return nil, true // 引导期：还没配对过，允许 Muse 带用户完成首次配置
	}
	tok := authenticateOpts(w, r, allowPaused)
	if tok == nil {
		return nil, false
	}
	if tok.Scope != "control" {
		writeJSONErr(w, http.StatusForbidden, "scope_denied", map[string]any{
			"detail": "config changes require a control token",
		})
		return nil, false
	}
	return tok, true
}

var configSeqCounter uint64

// writeConfigRequest 写配置请求并返回序号；ack 必须回带同一序号才算应用成功
// （防并发配置请求后写覆盖先写、ack 串话误报 applied）。
func writeConfigRequest(req map[string]any) (uint64, error) {
	// seq 必须能被 JSON float64 精确表示（<2^53）：毫秒*1000+计数尾数，
	// 用毫秒左移 16 位会溢出 float64 精度导致 ack 序号永远对不上。
	seq := uint64(time.Now().UnixMilli())*1000 + atomic.AddUint64(&configSeqCounter, 1)%1000
	req["seq"] = seq
	req["requested_at_ms"] = time.Now().UnixMilli()
	data, err := json.Marshal(req)
	if err != nil {
		return 0, err
	}
	p := configRequestPath()
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		return 0, err
	}
	tmp := p + ".tmp"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		return 0, err
	}
	return seq, os.Rename(tmp, p)
}

// waitAck 等 App 应用配置请求（轮询 ack 文件，序号匹配才算数；超时返回 nil）。
func waitAck(seq uint64, timeout time.Duration) map[string]any {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		data, err := os.ReadFile(configAckPath())
		if err == nil {
			var ack map[string]any
			if json.Unmarshal(data, &ack) == nil {
				if s, ok := ack["seq"].(float64); ok && uint64(s) == seq {
					return ack
				}
			}
		}
		time.Sleep(300 * time.Millisecond)
	}
	return nil
}

func readJSONFile(path string) map[string]any {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil
	}
	var m map[string]any
	if json.Unmarshal(data, &m) != nil {
		return nil
	}
	return m
}

// GET /config/status：合并尾网状态 + auth.json + App 侧状态，现读现回。
// 鉴权（S3）：需任意有效令牌（暂停时仍可读）；引导期只回最小集
// （ok/暂停/配对开关/节点在线），不回令牌清单、对端地址，也不合并 App 侧
// 状态 appstate（无障碍/电池/无线调试等属已鉴权信息，小号评审 b0e32e5 修复）。
// 只读令牌只看到自己的令牌条目与总数，操控令牌看全部。
func handleConfigStatus(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	out := map[string]any{"ok": true, "time_ms": time.Now().UnixMilli()}
	var tok *authToken
	if bootstrapAllowed() {
		out["bootstrap"] = true
	} else {
		tok = authenticateOpts(w, r, true)
		if tok == nil {
			return
		}
	}
	if st := readJSONFile(statusFilePath()); st != nil {
		if tok == nil {
			// 引导期最小集：只给节点是否在线，不给对端与地址
			out["node"] = map[string]any{
				"backend_state": st["backend_state"],
				"online":        st["online"],
				"hostname":      st["hostname"],
			}
		} else {
			out["node"] = st
		}
	}
	authMu.Lock()
	st, err := loadAuth()
	authMu.Unlock()
	if err == nil {
		out["paused"] = st.Paused
		out["pairing_open"] = st.Pairing != nil && time.Now().UnixMilli() <= st.Pairing.ExpiresAtMs
		if tok != nil {
			toks := []map[string]any{}
			for _, t := range st.Tokens {
				if tok.Scope != "control" && t.ID != tok.ID {
					continue
				}
				toks = append(toks, map[string]any{
					"id": t.ID, "scope": t.Scope, "label": t.Label, "created_at_ms": t.CreatedAtMs,
				})
			}
			out["tokens"] = toks
			out["token_count"] = len(st.Tokens)
			if st.Pairing != nil {
				out["pairing_expires_at_ms"] = st.Pairing.ExpiresAtMs
				out["pairing_scope"] = st.Pairing.Scope
			}
		}
	}
	// appstate 只在已鉴权时合并；引导期（tok=nil）最小集不带 App 侧状态。
	if tok != nil {
		if app := readJSONFile(appStatePath()); app != nil {
			out["app"] = app
		}
	}
	if ack := readJSONFile(configAckPath()); ack != nil && tok != nil {
		out["last_config_ack"] = ack
	}
	_ = json.NewEncoder(w).Encode(out)
}

// POST /config/control-plane {mode: official|custom|hosted, control_url?, auth_key?, hostname?, scope?}
// validCustomControlURL：自填控制面默认要求 https；局域网/本机自建 headscale
// 允许 http（流量不出局域网，且自建场景常无公网证书）。
func validCustomControlURL(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" {
		return false
	}
	if u.Scheme == "https" {
		return true
	}
	if u.Scheme != "http" {
		return false
	}
	host := u.Hostname()
	if host == "localhost" || strings.HasSuffix(host, ".local") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && (ip.IsPrivate() || ip.IsLoopback() || ip.IsLinkLocalUnicast())
}

func handleConfigControlPlane(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, true, false)
	if !ok {
		return
	}
	var req struct {
		Mode       string `json:"mode"`
		ControlURL string `json:"control_url"`
		AuthKey    string `json:"auth_key"`
		Hostname   string `json:"hostname"`
		Scope      string `json:"scope"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&req); err != nil {
		writeJSONErr(w, http.StatusBadRequest, "bad_json", nil)
		return
	}
	if req.Mode != "official" && req.Mode != "custom" && req.Mode != "hosted" {
		writeJSONErr(w, http.StatusBadRequest, "bad_mode", map[string]any{"detail": "mode must be official|custom|hosted"})
		return
	}
	if req.Mode == "custom" && !validCustomControlURL(req.ControlURL) {
		writeJSONErr(w, http.StatusBadRequest, "bad_control_url", map[string]any{"detail": "custom mode needs an https control_url (http only for LAN/loopback hosts)"})
		return
	}
	scope := req.Scope
	if scope != "read" {
		scope = "control"
	}
	seq, err := writeConfigRequest(map[string]any{
		"action": "control-plane", "mode": req.Mode,
		"control_url": req.ControlURL, "auth_key": req.AuthKey,
		"hostname": req.Hostname, "scope": scope,
	})
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "request_write_failed", nil)
		return
	}
	recordActivity("config", "切换控制面到 "+req.Mode, tok, http.StatusOK)
	ack := waitAck(seq, 20*time.Second)
	out := map[string]any{"ok": true, "mode": req.Mode, "applied": ack != nil}
	if ack != nil {
		out["ack"] = ack
	} else {
		out["detail"] = "request written; app has not acked yet (check /config/status)"
	}
	_ = json.NewEncoder(w).Encode(out)
}

// POST /config/pair/open {scope}：让手机端生成配对码并显示（码不经 API 返回）。
func handleConfigPairOpen(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, true, false)
	if !ok {
		return
	}
	var req struct {
		Scope string `json:"scope"`
	}
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req)
	scope := req.Scope
	if scope != "read" {
		scope = "control"
	}
	seq, err := writeConfigRequest(map[string]any{"action": "pair-open", "scope": scope})
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "request_write_failed", nil)
		return
	}
	recordActivity("config", "开启配对（"+scope+"）", tok, http.StatusOK)
	ack := waitAck(seq, 15*time.Second)
	// 等 auth.json 里出现未过期的 pairing
	expires := int64(0)
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		authMu.Lock()
		st, err := loadAuth()
		authMu.Unlock()
		if err == nil && st.Pairing != nil && time.Now().UnixMilli() <= st.Pairing.ExpiresAtMs {
			expires = st.Pairing.ExpiresAtMs
			break
		}
		time.Sleep(300 * time.Millisecond)
	}
	_ = json.NewEncoder(w).Encode(map[string]any{
		"ok": true, "pairing_open": expires > 0, "expires_at_ms": expires,
		"applied": ack != nil,
		"detail":  "pairing code is shown on the phone only; ask the user to read it, then POST /pair",
	})
}

// POST /config/pair/close
func handleConfigPairClose(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, true, false)
	if !ok {
		return
	}
	err := mutateAuth(func(st *authState) error {
		st.Pairing = nil
		return nil
	})
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_save_failed", nil)
		return
	}
	recordActivity("config", "关闭配对", tok, http.StatusOK)
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
}

// POST /config/pause {paused: bool}
func handleConfigPause(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, false, true)
	if !ok {
		return
	}
	var req struct {
		Paused bool `json:"paused"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil {
		writeJSONErr(w, http.StatusBadRequest, "bad_json", nil)
		return
	}
	err := mutateAuth(func(st *authState) error {
		st.Paused = req.Paused
		return nil
	})
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_save_failed", nil)
		return
	}
	recordActivity("config", fmt.Sprintf("暂停=%v", req.Paused), tok, http.StatusOK)
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "paused": req.Paused})
}

// POST /config/token/scope {id, scope}
func handleConfigTokenScope(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, false, false)
	if !ok {
		return
	}
	var req struct {
		ID    string `json:"id"`
		Scope string `json:"scope"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil ||
		req.ID == "" || (req.Scope != "read" && req.Scope != "control") {
		writeJSONErr(w, http.StatusBadRequest, "bad_request", map[string]any{"detail": "need id and scope read|control"})
		return
	}
	found := false
	err := mutateAuth(func(st *authState) error {
		for i := range st.Tokens {
			if st.Tokens[i].ID == req.ID {
				st.Tokens[i].Scope = req.Scope
				found = true
			}
		}
		return nil
	})
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_save_failed", nil)
		return
	}
	if !found {
		writeJSONErr(w, http.StatusNotFound, "token_not_found", nil)
		return
	}
	recordActivity("config", "令牌 "+req.ID+" 分级改为 "+req.Scope, tok, http.StatusOK)
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "id": req.ID, "scope": req.Scope})
}

// POST /config/token/revoke {id} ；POST /config/token/revoke-all
func handleConfigTokenRevoke(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, false, false)
	if !ok {
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req)
	if req.ID == "" {
		writeJSONErr(w, http.StatusBadRequest, "bad_request", map[string]any{"detail": "need id"})
		return
	}
	found := false
	err := mutateAuth(func(st *authState) error {
		kept := st.Tokens[:0]
		for _, t := range st.Tokens {
			if t.ID == req.ID {
				found = true
				continue
			}
			kept = append(kept, t)
		}
		st.Tokens = kept
		return nil
	})
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_save_failed", nil)
		return
	}
	if !found {
		writeJSONErr(w, http.StatusNotFound, "token_not_found", nil)
		return
	}
	recordActivity("config", "吊销令牌 "+req.ID, tok, http.StatusOK)
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "revoked": req.ID})
}

func handleConfigTokenRevokeAll(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, false, false)
	if !ok {
		return
	}
	// PairedOnce 不清除：吊销全部后引导窗口保持关闭（S2）。
	err := mutateAuth(func(st *authState) error {
		st.Tokens = []authToken{}
		st.Pairing = nil
		st.PairedOnce = true
		return nil
	})
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_save_failed", nil)
		return
	}
	recordActivity("config", "吊销全部令牌", tok, http.StatusOK)
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
}

// GET /config/sensitive（任意有效令牌）；POST /config/sensitive/add|remove（操控令牌）
func handleConfigSensitive(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if authenticateOpts(w, r, true) == nil {
		return
	}
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "sensitive": sensitiveList()})
}

func handleConfigSensitiveAdd(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, false, false)
	if !ok {
		return
	}
	var req sensitiveEntry
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil || req.Pkg == "" {
		writeJSONErr(w, http.StatusBadRequest, "bad_request", map[string]any{"detail": "need pkg"})
		return
	}
	if req.Name == "" {
		req.Name = req.Pkg
	}
	if req.Group == "" {
		req.Group = "自定义"
	}
	err := mutateAuth(func(st *authState) error {
		if st.Sensitive == nil {
			st.Sensitive = append([]sensitiveEntry{}, defaultSensitiveEntries...)
		}
		exists := false
		for i := range st.Sensitive {
			if st.Sensitive[i].Pkg == req.Pkg {
				st.Sensitive[i] = req
				exists = true
			}
		}
		if !exists {
			st.Sensitive = append(st.Sensitive, req)
		}
		// 重新加入时清掉移除记账。
		keptRemoved := st.SensitiveRemoved[:0]
		for _, p := range st.SensitiveRemoved {
			if p != req.Pkg {
				keptRemoved = append(keptRemoved, p)
			}
		}
		st.SensitiveRemoved = keptRemoved
		return nil
	})
	if err == nil {
		writeSensitiveGuardFile()
	}
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_save_failed", nil)
		return
	}
	recordActivity("config", "禁区加 "+req.Pkg, tok, http.StatusOK)
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "sensitive": sensitiveList()})
}

func handleConfigSensitiveRemove(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	tok, ok := configAuthz(w, r, false, false)
	if !ok {
		return
	}
	var req struct {
		Pkg string `json:"pkg"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil || req.Pkg == "" {
		writeJSONErr(w, http.StatusBadRequest, "bad_request", map[string]any{"detail": "need pkg"})
		return
	}
	found := false
	err := mutateAuth(func(st *authState) error {
		if st.Sensitive == nil {
			st.Sensitive = append([]sensitiveEntry{}, defaultSensitiveEntries...)
		}
		kept := st.Sensitive[:0]
		for _, e := range st.Sensitive {
			if e.Pkg == req.Pkg {
				found = true
				continue
			}
			kept = append(kept, e)
		}
		st.Sensitive = kept
		// 默认条目被主动移除时记账，默认表合并时不加回。
		if found {
			for _, e := range defaultSensitiveEntries {
				if e.Pkg == req.Pkg {
					already := false
					for _, p := range st.SensitiveRemoved {
						if p == req.Pkg {
							already = true
						}
					}
					if !already {
						st.SensitiveRemoved = append(st.SensitiveRemoved, req.Pkg)
					}
				}
			}
		}
		return nil
	})
	if err == nil && found {
		writeSensitiveGuardFile()
	}
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_save_failed", nil)
		return
	}
	if !found {
		writeJSONErr(w, http.StatusNotFound, "not_in_list", nil)
		return
	}
	recordActivity("config", "禁区删 "+req.Pkg, tok, http.StatusOK)
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "sensitive": sensitiveList()})
}
