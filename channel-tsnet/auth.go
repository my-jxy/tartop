// 阶段 3：配对与权限闸门。
//
// 鉴权状态文件（TS_AUTH_FILE，App 侧 ChannelAuth 维护，Go 侧读+配对成功时回写令牌）：
//
//	{"paused":bool,
//	 "pairing":{"codeHash":hex(sha256(code)),"expiresAtMs":n,"scope":"read|control"}|null,
//	 "tokens":[{"id":..,"hash":hex(sha256(token)),"scope":"read|control","label":..,"createdAtMs":n}]}
//
// 规则：
//   - /cmd /file 必须带 Authorization: Bearer <token>；无/错令牌 401 unpaired。
//   - paused=true 时 /cmd /file 一律 403 paused（/pair 仍可用，暂停不挡重新配对）。
//   - 作用域分级：read 只能跑只读命令；control 可跑全部白名单命令。
//   - 敏感应用禁区：tree/shot/tap/swipe/type/key/launch 命中敏感包名时 403 sensitive_app。
//   - 配对码 6 位、5 分钟过期、同一码最多试 5 次；码只在手机端显示，agent 侧只能提交校验。
package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/sys/unix"
)

type authPairing struct {
	CodeHash    string `json:"codeHash"`
	ExpiresAtMs int64  `json:"expiresAtMs"`
	Scope       string `json:"scope"`
}

type authToken struct {
	ID          string `json:"id"`
	Hash        string `json:"hash"`
	Scope       string `json:"scope"`
	Label       string `json:"label"`
	CreatedAtMs int64  `json:"createdAtMs"`
}

type sensitiveEntry struct {
	Pkg   string `json:"pkg"`
	Name  string `json:"name"`
	Group string `json:"group"`
}

type authState struct {
	Paused    bool             `json:"paused"`
	Pairing   *authPairing     `json:"pairing"`
	Tokens    []authToken      `json:"tokens"`
	Sensitive []sensitiveEntry `json:"sensitive,omitempty"`
	// SensitiveRemoved：用户主动移除过的默认条目包名；默认表扩充时合并新条目，
	// 但不把用户移除过的默认条目加回来。
	SensitiveRemoved []string `json:"sensitive_removed,omitempty"`
	// PairedOnce：首次配对成功后置位、永不清除（吊销全部也不清除）。
	// 引导期未授权配置窗口只在 PairedOnce=false 且零令牌时开放（S2 修复）：
	// 用户吊销全部令牌的本意是切断接入，不能因此把未授权窗口重开。
	PairedOnce bool `json:"pairedOnce,omitempty"`
	// PairAttempts 持久化配对尝试计数（进程重启不清零，防借重启重置 5 次上限）。
	PairAttempts *pairAttemptState `json:"pairAttempts,omitempty"`
}

type pairAttemptState struct {
	CodeHash string `json:"codeHash"`
	Count    int    `json:"count"`
}

func authFilePath() string {
	if v := os.Getenv("TS_AUTH_FILE"); v != "" {
		return v
	}
	return filepath.Join(bridgeBase(), "..", "channel", "auth.json")
}

var authMu sync.Mutex

// authFileLock 跨进程文件锁：Go 与 App 侧（Kotlin ChannelAuth）共用同一把
// auth.json.lock 的 flock，读-改-写全程持锁，防两边并发写互相覆盖（F2）。
// 锁文件只作互斥用，不存数据；拿不到锁时等待（flock 阻塞），超时 5 秒放弃。
func withAuthFileLock(fn func() error) error {
	p := authFilePath()
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		return err
	}
	lf, err := os.OpenFile(p+".lock", os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return err
	}
	defer lf.Close()
	deadline := time.Now().Add(5 * time.Second)
	for {
		err = syscallFlock(int(lf.Fd()), true)
		if err == nil {
			break
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("auth lock timeout: %w", err)
		}
		time.Sleep(20 * time.Millisecond)
	}
	defer syscallFlock(int(lf.Fd()), false)
	return fn()
}

func syscallFlock(fd int, lock bool) error {
	if lock {
		return unix.Flock(fd, unix.LOCK_EX|unix.LOCK_NB)
	}
	return unix.Flock(fd, unix.LOCK_UN)
}

func loadAuth() (*authState, error) {
	data, err := os.ReadFile(authFilePath())
	if err != nil {
		if os.IsNotExist(err) {
			return &authState{Tokens: []authToken{}}, nil
		}
		return nil, err
	}
	var st authState
	if err := json.Unmarshal(data, &st); err != nil {
		return nil, err
	}
	if st.Tokens == nil {
		st.Tokens = []authToken{}
	}
	// 旧文件迁移：已有令牌即视为配对过，引导窗口不得因字段缺失而重开。
	if len(st.Tokens) > 0 {
		st.PairedOnce = true
	}
	// 默认敏感名单合并（内存态）：默认表新增条目对老安装生效，用户主动
	// 移除过的默认条目不加回。只在内存合并、不在读路径落盘——下一次
	// mutateAuth 的 saveAuth 自然把合并结果写回，避免读路径写文件与
	// App 侧配对写入竞态（2026-12-14 实测配对写入被覆盖丢失）。
	if st.Sensitive != nil {
		removed := map[string]bool{}
		for _, p := range st.SensitiveRemoved {
			removed[p] = true
		}
		have := map[string]bool{}
		for _, e := range st.Sensitive {
			have[e.Pkg] = true
		}
		for _, e := range defaultSensitiveEntries {
			if !have[e.Pkg] && !removed[e.Pkg] {
				st.Sensitive = append(st.Sensitive, e)
			}
		}
	}
	return &st, nil
}

func saveAuth(st *authState) error {
	log.Printf("saveAuth tokens=%d pairing=%v pairedOnce=%v", len(st.Tokens), st.Pairing != nil, st.PairedOnce)
	data, err := json.Marshal(st)
	if err != nil {
		return err
	}
	p := authFilePath()
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		return err
	}
	// 临时文件名带进程区分（Go 侧 .go.tmp、App 侧 .app.tmp），防两边同名 tmp 交错写（F2）。
	tmp := p + ".go.tmp"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		return err
	}
	return os.Rename(tmp, p)
}

// mutateAuth 在 authMu + 跨进程文件锁内做一次读-改-写；fn 返回 error 时不落盘。
func mutateAuth(fn func(st *authState) error) error {
	authMu.Lock()
	defer authMu.Unlock()
	return withAuthFileLock(func() error {
		st, err := loadAuth()
		if err != nil {
			return err
		}
		if err := fn(st); err != nil {
			return err
		}
		return saveAuth(st)
	})
}

func sha256hex(s string) string {
	h := sha256.Sum256([]byte(s))
	return hex.EncodeToString(h[:])
}

// 命令分级：read=只读（读树/截图/状态查询），其余白名单命令归 control。
// 2026-12-14 小柠檬定：open 放给只读（只读需开屏才能读树）；close 只读可跑，
// 但只能关自己开的屏（见下方开屏归属登记）；closeall 仍归 control。
// shrink 不归 read：守护进程侧按任意传入路径写同名 .jpg，是写操作，归操控级
// （小号评审 b0e32e5 修复）。
var readCommands = map[string]bool{
	"ping": true, "tree": true, "shot": true, "shotjpg": true, "shotfull": true,
	"top": true, "waitfor": true,
	"open": true, "close": true,
}

func commandScope(cmd string) string {
	if readCommands[cmd] {
		return "read"
	}
	return "control"
}

// ---- 开屏归属登记（只读 close 校验） ----
// displays.json 与 auth.json 同目录：{"<displayId>": "<tokenId>"}。
// open 成功时记开屏令牌 id；close 时只读令牌只能关自己开的屏，
// 操控令牌可关任意屏；归属未知（重启前开的屏等）时只读一律拒绝。

var dispMu sync.Mutex

func displaysFilePath() string {
	return filepath.Join(filepath.Dir(authFilePath()), "displays.json")
}

func loadDisplayOwners() map[string]string {
	owners := map[string]string{}
	data, err := os.ReadFile(displaysFilePath())
	if err != nil {
		return owners
	}
	_ = json.Unmarshal(data, &owners)
	return owners
}

func saveDisplayOwners(owners map[string]string) {
	data, err := json.Marshal(owners)
	if err != nil {
		log.Printf("saveDisplayOwners marshal: %v", err)
		return
	}
	p := displaysFilePath()
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		log.Printf("saveDisplayOwners mkdir: %v", err)
		return
	}
	tmp := p + ".tmp"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		log.Printf("saveDisplayOwners write: %v", err)
		return
	}
	if err := os.Rename(tmp, p); err != nil {
		log.Printf("saveDisplayOwners rename: %v", err)
	}
}

func recordDisplayOwner(disp, tokenID string) {
	dispMu.Lock()
	defer dispMu.Unlock()
	owners := loadDisplayOwners()
	owners[disp] = tokenID
	saveDisplayOwners(owners)
}

func displayOwner(disp string) (string, bool) {
	dispMu.Lock()
	defer dispMu.Unlock()
	owner, ok := loadDisplayOwners()[disp]
	return owner, ok
}

func forgetDisplay(disp string) {
	dispMu.Lock()
	defer dispMu.Unlock()
	owners := loadDisplayOwners()
	delete(owners, disp)
	saveDisplayOwners(owners)
}

func forgetAllDisplays() {
	dispMu.Lock()
	defer dispMu.Unlock()
	saveDisplayOwners(map[string]string{})
}

func snapshotDisplayOwners() map[string]string {
	dispMu.Lock()
	defer dispMu.Unlock()
	return loadDisplayOwners()
}

// reconcileDisplayOwners 开屏登记对账（小号评审 b0e32e5 修复）：open 配额按
// displays.json 登记计数，守护进程重启后旧屏已不存在、登记却永不清，攒满
// 8 个后 open 永久被拒。守护进程 ping 回报实际 display 列表（MikaCtl 的
// "displays" 字段），据此清掉登记中不存在的僵尸条目，返回对账后的登记。
// 守护进程不可达或未报 displays（旧版）时不清登记、原样返回——宁可配额
// 暂时偏严，也不能凭猜测把活屏的归属清掉（只读 close 校验依赖归属）。
// 调用点：open 配额计数前（同步）与子进程启动时（异步，见 main.go）。
func reconcileDisplayOwners() map[string]string {
	body, status := execMikaCmd([]string{"ping"})
	if status != http.StatusOK {
		return snapshotDisplayOwners()
	}
	var out map[string]any
	if err := json.Unmarshal(body, &out); err != nil {
		return snapshotDisplayOwners()
	}
	raw, ok := out["displays"].([]any)
	if !ok {
		return snapshotDisplayOwners()
	}
	actual := map[string]bool{}
	for _, v := range raw {
		if f, ok := v.(float64); ok {
			actual[strconv.Itoa(int(f))] = true
		}
	}
	dispMu.Lock()
	defer dispMu.Unlock()
	owners := loadDisplayOwners()
	pruned := 0
	for disp := range owners {
		if !actual[disp] {
			delete(owners, disp)
			pruned++
		}
	}
	if pruned > 0 {
		saveDisplayOwners(owners)
		log.Printf("reconcileDisplayOwners: pruned %d zombie registrations, %d remain", pruned, len(owners))
	}
	return owners
}

func writeJSONErr(w http.ResponseWriter, status int, code string, extra map[string]any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	out := map[string]any{"ok": false, "error": code}
	for k, v := range extra {
		out[k] = v
	}
	_ = json.NewEncoder(w).Encode(out)
}

// authenticate 校验请求令牌；通过返回令牌记录，失败直接写响应并返回 nil。
func authenticate(w http.ResponseWriter, r *http.Request) *authToken {
	return authenticateOpts(w, r, false)
}

// authenticateOpts：allowPaused=true 时只验令牌有效性、不查暂停态。
// 暂停解除与状态读取必须走这条路，否则暂停后连解除请求都被 403 挡下（F1）。
func authenticateOpts(w http.ResponseWriter, r *http.Request, allowPaused bool) *authToken {
	authMu.Lock()
	defer authMu.Unlock()
	st, err := loadAuth()
	if err != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_state_unavailable", nil)
		return nil
	}
	hdr := r.Header.Get("Authorization")
	token := strings.TrimSpace(strings.TrimPrefix(hdr, "Bearer "))
	if token == "" || token == hdr {
		writeJSONErr(w, http.StatusUnauthorized, "unpaired", map[string]any{"detail": "pairing required"})
		return nil
	}
	h := sha256hex(token)
	var found *authToken
	for i := range st.Tokens {
		if subtle.ConstantTimeCompare([]byte(st.Tokens[i].Hash), []byte(h)) == 1 {
			tok := st.Tokens[i]
			found = &tok
			break
		}
	}
	if found == nil {
		writeJSONErr(w, http.StatusUnauthorized, "unpaired", map[string]any{"detail": "unknown token"})
		return nil
	}
	if st.Paused && !allowPaused {
		writeJSONErr(w, http.StatusForbidden, "paused", map[string]any{"detail": "channel paused by user"})
		return nil
	}
	return found
}

// bootstrapAllowed 判断是否处于首次配对前的引导期：从未配对成功且零令牌。
// 配对过一次后（PairedOnce）即使吊销全部令牌，引导窗口也不重开（S2）。
func bootstrapAllowed() bool {
	authMu.Lock()
	defer authMu.Unlock()
	st, err := loadAuth()
	if err != nil {
		return false
	}
	return !st.PairedOnce && len(st.Tokens) == 0
}

// ---- 配对 ----

func handlePair(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONErr(w, http.StatusMethodNotAllowed, "POST only", nil)
		return
	}
	var req struct {
		Code  string `json:"code"`
		Label string `json:"label"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&req); err != nil || len(req.Code) != 6 {
		writeJSONErr(w, http.StatusBadRequest, "bad_code_format", nil)
		return
	}
	var token, scope string
	var newTok *authToken
	var pairErr error
	// fn 恒返回 nil 以保证尝试计数落盘（失败尝试也要持久化计数）；
	// 配对结果经 pairErr 带出，mutateAuth 自身的错误（读/写失败）单独处理。
	saveErr := mutateAuth(func(st *authState) error {
		if st.Pairing == nil {
			pairErr = errPairNotOpen
			return nil
		}
		if time.Now().UnixMilli() > st.Pairing.ExpiresAtMs {
			pairErr = errPairExpired
			return nil
		}
		// 尝试计数持久化在 auth.json：进程重启不清零（防借重启重置 5 次上限）。
		if st.PairAttempts == nil || st.PairAttempts.CodeHash != st.Pairing.CodeHash {
			st.PairAttempts = &pairAttemptState{CodeHash: st.Pairing.CodeHash, Count: 0}
		}
		st.PairAttempts.Count++
		if st.PairAttempts.Count > 5 {
			pairErr = errPairLocked
			return nil
		}
		if subtle.ConstantTimeCompare([]byte(sha256hex(req.Code)), []byte(st.Pairing.CodeHash)) != 1 {
			pairErr = errPairBadCode
			return nil
		}
		raw := make([]byte, 32)
		if _, err := rand.Read(raw); err != nil {
			pairErr = errRNG
			return nil
		}
		token = hex.EncodeToString(raw)
		scope = st.Pairing.Scope
		if scope != "read" && scope != "control" {
			scope = "read"
		}
		idRaw := make([]byte, 8)
		_, _ = rand.Read(idRaw)
		st.Tokens = append(st.Tokens, authToken{
			ID:          hex.EncodeToString(idRaw),
			Hash:        sha256hex(token),
			Scope:       scope,
			Label:       req.Label,
			CreatedAtMs: time.Now().UnixMilli(),
		})
		st.Pairing = nil
		st.PairAttempts = nil
		st.PairedOnce = true // 引导窗口自此永久关闭（S2）
		t := st.Tokens[len(st.Tokens)-1]
		newTok = &t
		return nil
	})
	if saveErr != nil {
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_state_unavailable", nil)
		return
	}
	switch pairErr {
	case nil:
	case errPairNotOpen:
		writeJSONErr(w, http.StatusForbidden, "pairing_not_open", map[string]any{"detail": "open pairing on the phone first"})
		return
	case errPairExpired:
		writeJSONErr(w, http.StatusForbidden, "pairing_expired", nil)
		return
	case errPairLocked:
		writeJSONErr(w, http.StatusTooManyRequests, "pairing_locked", map[string]any{"detail": "too many attempts, reopen pairing on the phone"})
		return
	case errPairBadCode:
		writeJSONErr(w, http.StatusForbidden, "bad_code", nil)
		return
	case errRNG:
		writeJSONErr(w, http.StatusInternalServerError, "rng_failed", nil)
		return
	default:
		writeJSONErr(w, http.StatusServiceUnavailable, "auth_state_unavailable", nil)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "token": token, "scope": scope})
	recordActivity("pair", "新配对（"+scope+"）", newTok, http.StatusOK)
}

var (
	errPairNotOpen = fmt.Errorf("pairing_not_open")
	errPairExpired = fmt.Errorf("pairing_expired")
	errPairLocked  = fmt.Errorf("pairing_locked")
	errPairBadCode = fmt.Errorf("bad_code")
	errRNG         = fmt.Errorf("rng_failed")
)

// ---- 敏感应用禁区 ----
// 首版名单（可维护常量表）：主流银行、支付、政务类。命中时拒绝读树/截图/点按/滑动/输入/按键/启动。
// 名单口径（2026-12-14 小柠檬定）：只禁银行类与支付/金融类；
// 微信整包、12306、政务类放行，不设 cn.gov. 前缀规则。
// 名单正本在 auth.json 的 sensitive 字段（界面壳与命令 API 改同一份，互相同步）；
// 下表为首次种子（auth.json 无 sensitive 时使用并回写）。
var defaultSensitiveEntries = []sensitiveEntry{
	// 支付/金融
	{"com.eg.android.AlipayGphone", "支付宝", "支付/金融"},
	{"com.unionpay", "云闪付", "支付/金融"},
	{"com.jd.jrapp", "京东金融", "支付/金融"},
	{"com.suning.mobile.ebuy", "苏宁易购（含苏宁金融）", "支付/金融"},
	// 银行
	{"com.icbc", "中国工商银行", "银行"},
	{"com.chinamobile.ccb", "中国建设银行", "银行"},
	{"com.android.bankabc", "中国农业银行", "银行"},
	{"com.boc.bocsoft.bocmbci", "中国银行", "银行"},
	{"com.bankcomm.Bankcomm", "交通银行", "银行"},
	{"com.cmbchina.ccd.pluto.cmbActivity", "招商银行", "银行"},
	{"cmb.pb", "招商银行", "银行"},
	{"com.psbc.mobile", "中国邮政储蓄银行", "银行"},
	{"com.cib.cibmb", "兴业银行", "银行"},
	{"com.spdb.mobilebank", "浦发银行", "银行"},
	{"com.citicbank.mobile", "中信银行", "银行"},
	{"com.cebbank.mobile", "中国光大银行", "银行"},
	{"com.hxb.mobile", "华夏银行", "银行"},
	{"com.pingan.bank", "平安银行", "银行"},
	{"com.cmbc.mobile", "中国民生银行", "银行"},
	{"com.gdb.mobile", "广发银行", "银行"},
	{"com.bankofbeijing.mobile", "北京银行", "银行"},
	{"com.shbank.mobile", "上海银行", "银行"},
	// 厂商设置/安全中心别名：设置类敏感面在各厂商 ROM 上的实际前台包
	//（2026-12-14 真机实测 HyperOS 启动设置后前台为 com.miui.securitycenter）。
	{"com.miui.securitycenter", "小米安全中心", "系统设置"},
	{"com.coloros.safecenter", "OPPO 安全中心", "系统设置"},
	{"com.huawei.systemmanager", "华为手机管家", "系统设置"},
}

// sensitiveList 返回当前禁区名单（auth.json 现读；无字段时用种子表）。
// 默认表新增条目的合并在 loadAuth 内存态完成（见 loadAuth），读路径不落盘。
func sensitiveList() []sensitiveEntry {
	authMu.Lock()
	defer authMu.Unlock()
	st, err := loadAuth()
	if err != nil || st.Sensitive == nil {
		return defaultSensitiveEntries
	}
	return st.Sensitive
}

func sensitiveApp(pkg string) (string, bool) {
	for _, e := range sensitiveList() {
		if e.Pkg == pkg {
			return e.Name, true
		}
	}
	return "", false
}

// guardedCommands 需要敏感应用检查的命令（读树/截图/操控类）。
var guardedCommands = map[string]bool{
	"tree": true, "shot": true, "shotjpg": true, "shotfull": true,
	"tap": true, "swipe": true, "type": true, "key": true, "launch": true,
	"waitfor": true,
}

// foregroundActivity 向守护进程查指定虚拟屏当前前台 Activity 全名（top 命令，
// 返回形如 com.android.settings.homepage.SettingsHomepageActivity）。
func foregroundActivity(disp string) string {
	body, status := execMikaCmd([]string{"top", disp})
	if status != http.StatusOK {
		return ""
	}
	var out struct {
		TopActivity string `json:"topActivity"`
		Package     string `json:"package"`
	}
	if err := json.Unmarshal(body, &out); err != nil {
		return ""
	}
	if out.Package != "" {
		return out.Package
	}
	return out.TopActivity
}

// sensitiveActivity 判断 Activity 全名是否属于敏感包（包名即其前缀段）。
func sensitiveActivity(act string) (string, string, bool) {
	for _, e := range sensitiveList() {
		if act == e.Pkg || strings.HasPrefix(act, e.Pkg+".") {
			return e.Pkg, e.Name, true
		}
	}
	return "", "", false
}

// foregroundPackage 查指定屏前台包名（带重试，防应用切换瞬间 top 为空的竞态误判）。
func foregroundPackage(disp string) string {
	for i := 0; i < 3; i++ {
		act := foregroundActivity(disp)
		if act != "" {
			if pkg, _, hit := sensitiveActivity(act); hit {
				return pkg
			}
			return act
		}
		time.Sleep(150 * time.Millisecond)
	}
	return ""
}

// checkSensitive 对 guarded 命令做禁区检查；命中时写响应并返回 false。
// S1 修复：
//   - 通道对主屏（display 0）的 guarded 命令一律拒绝（主屏操作走本机 phone.sh，
//     不经尾网通道；旧逻辑查不到主屏前台时 tree 放行，是读树绕过的主路径）。
//   - 查不到前台时全部 guarded 命令拒绝（旧逻辑 tree 例外放行，竞态窗口真实存在）。
//   - tree/shot 执行后另有真实数据复核（verifyTreeArtifacts / shot 后前台复核），
//     本函数只做执行前检查，不再声称响应扫描兜底。
func checkSensitive(w http.ResponseWriter, argv []string) bool {
	if !guardedCommands[argv[0]] {
		return true
	}
	denyMain := func() bool {
		writeJSONErr(w, http.StatusForbidden, "main_display_denied", map[string]any{
			"detail": "channel commands cannot target the main display",
		})
		return false
	}
	denySensitive := func(pkg, name string) bool {
		writeJSONErr(w, http.StatusForbidden, "sensitive_app", map[string]any{
			"package": pkg, "app": name,
			"detail": fmt.Sprintf("%s 在敏感应用禁区内，拒绝读树与点按", name),
		})
		return false
	}
	if argv[0] == "launch" {
		if len(argv) >= 2 && argv[1] == "0" {
			return denyMain()
		}
		if len(argv) >= 3 {
			if name, hit := sensitiveApp(argv[2]); hit {
				return denySensitive(argv[2], name)
			}
		}
		return true
	}
	if len(argv) < 2 {
		writeJSONErr(w, http.StatusForbidden, "foreground_unknown", map[string]any{"detail": "missing display id"})
		return false
	}
	if argv[1] == "0" {
		return denyMain()
	}
	pkg := foregroundPackage(argv[1])
	if pkg == "" {
		writeJSONErr(w, http.StatusForbidden, "foreground_unknown", map[string]any{"detail": "cannot determine foreground app"})
		return false
	}
	if name, hit := sensitiveApp(pkg); hit {
		return denySensitive(pkg, name)
	}
	return true
}

// treeFilePackages 从真实树文件提取全部节点包名（树 JSON 节点带 package 字段）。
func treeFilePackages(path string) ([]string, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var v any
	if err := json.Unmarshal(data, &v); err != nil {
		return nil, err
	}
	seen := map[string]bool{}
	out := []string{}
	var walk func(x any)
	walk = func(x any) {
		switch t := x.(type) {
		case map[string]any:
			if p, ok := t["package"].(string); ok && p != "" && !seen[p] {
				seen[p] = true
				out = append(out, p)
			}
			for _, e := range t {
				walk(e)
			}
		case []any:
			for _, e := range t {
				walk(e)
			}
		}
	}
	walk(v)
	return out, nil
}

// treeBridgeDir 返回无障碍桥目录（App 专属外部目录的 bridge/，与通道桥
// mikaop-bridge 同级）。树结果由无障碍服务写在这里（0660，App 属主），
// 通道复核与 /file 读这份；守护进程同步到 BASE 的副本已收紧为 shell
// 独占（0600），App 进程读不到，不能再拿 BASE 副本做复核数据源。
func treeBridgeDir() string {
	if v := os.Getenv("TS_BRIDGE_DIR"); v != "" {
		return filepath.Join(filepath.Dir(v), "bridge")
	}
	return mikaopBase
}

// verifyTreeArtifacts tree 执行后复核真实树文件：任一节点包名命中禁区，
// 删除树产物并拒绝（防 top 竞态：检查时非敏感、读树瞬间切到敏感应用）。
// 返回 (命中包名, 是否放行)；读不到树文件视为复核失败，拒绝并清理。
func verifyTreeArtifacts(disp string) (string, bool) {
	jsonPath := filepath.Join(treeBridgeDir(), "tree-"+disp+".json")
	pkgs, err := treeFilePackages(jsonPath)
	if err != nil {
		_ = os.Remove(jsonPath)
		_ = os.Remove(filepath.Join(treeBridgeDir(), "tree-"+disp+".txt"))
		_ = os.Remove(filepath.Join(treeBridgeDir(), "tree-"+disp+".compact.txt"))
		_ = os.Remove(filepath.Join(mikaopBase, "tree-"+disp+".json"))
		_ = os.Remove(filepath.Join(mikaopBase, "tree-"+disp+".txt"))
		_ = os.Remove(filepath.Join(mikaopBase, "tree-"+disp+".compact.txt"))
		purgeTreeSnapshots("tree-" + disp + ".json")
		return "", false
	}
	for _, p := range pkgs {
		if _, hit := sensitiveApp(p); hit {
			_ = os.Remove(jsonPath)
			_ = os.Remove(filepath.Join(treeBridgeDir(), "tree-"+disp+".txt"))
			_ = os.Remove(filepath.Join(treeBridgeDir(), "tree-"+disp+".compact.txt"))
			_ = os.Remove(filepath.Join(mikaopBase, "tree-"+disp+".json"))
			_ = os.Remove(filepath.Join(mikaopBase, "tree-"+disp+".txt"))
			_ = os.Remove(filepath.Join(mikaopBase, "tree-"+disp+".compact.txt"))
			purgeTreeSnapshots("tree-" + disp + ".json")
			return p, false
		}
	}
	return "", true
}

// ---- 通道产物文件归属登记（/file 复核，S1） ----
// tree/shot 经通道产出文件时登记 {文件名: 令牌/屏/前台包名}；/file 取
// tree-*/shot-* 必须命中登记、调用方为登记令牌或操控令牌、且该屏当前
// 前台仍非敏感。无登记者（如本机 phone.sh 留下的主屏截图）通道一律拒绝。

type fileOwner struct {
	TokenID string `json:"tokenId"`
	Disp    string `json:"disp"`
	Pkg     string `json:"pkg"`
	AtMs    int64  `json:"atMs"`
}

var fileMu sync.Mutex

func filesRegistryPath() string {
	return filepath.Join(filepath.Dir(authFilePath()), "files.json")
}

func loadFileOwners() map[string]fileOwner {
	owners := map[string]fileOwner{}
	data, err := os.ReadFile(filesRegistryPath())
	if err != nil {
		return owners
	}
	_ = json.Unmarshal(data, &owners)
	return owners
}

func saveFileOwners(owners map[string]fileOwner) {
	data, err := json.Marshal(owners)
	if err != nil {
		log.Printf("saveFileOwners marshal: %v", err)
		return
	}
	p := filesRegistryPath()
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		log.Printf("saveFileOwners mkdir: %v", err)
		return
	}
	tmp := p + ".tmp"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		log.Printf("saveFileOwners write: %v", err)
		return
	}
	if err := os.Rename(tmp, p); err != nil {
		log.Printf("saveFileOwners rename: %v", err)
	}
}

func recordFileOwner(name, tokenID, disp, pkg string) {
	fileMu.Lock()
	defer fileMu.Unlock()
	owners := loadFileOwners()
	owners[name] = fileOwner{TokenID: tokenID, Disp: disp, Pkg: pkg, AtMs: time.Now().UnixMilli()}
	saveFileOwners(owners)
}

func forgetFileOwner(name string) {
	fileMu.Lock()
	defer fileMu.Unlock()
	owners := loadFileOwners()
	delete(owners, name)
	saveFileOwners(owners)
}

func fileOwnerOf(name string) (fileOwner, bool) {
	fileMu.Lock()
	defer fileMu.Unlock()
	o, ok := loadFileOwners()[name]
	return o, ok
}

// writeSensitiveGuardFile 把当前敏感包名清单写到守护进程可读位置，
// 守护进程对通道（http-）请求在执行前自查前台包名（TOCTOU 第二道闸）。
// 落点用桥目录（App 专属外部目录）：App 进程写不了 /data/local/tmp/mikaop
// （SELinux 只挡写），桥目录 App 可写、shell 身份守护进程可读。
func writeSensitiveGuardFile() {
	names := []string{}
	for _, e := range sensitiveList() {
		names = append(names, e.Pkg)
	}
	p := filepath.Join(bridgeBase(), "sensitive-guard.txt")
	tmp := p + ".tmp"
	if err := os.WriteFile(tmp, []byte(strings.Join(names, "\n")+"\n"), 0666); err != nil {
		log.Printf("writeSensitiveGuardFile: %v", err)
		return
	}
	_ = os.Rename(tmp, p)
}
