// 挞控无电脑通道阶段 1：tsnet 子进程（嵌入 APK 由前台服务拉起）。
// 模式（TS_MODE）：
//
//	server（默认）：加入尾网，在尾网接口监听 HTTP（/health /status /ping）
//	dial：加入尾网后周期性探测 TS_TARGET（host:port/path），结果打日志（验收用）
//
// 环境变量：TS_HOSTNAME, TS_AUTHKEY, TS_CONTROL_URL（空=官方）, TS_DIR, TS_PORT, TS_TARGET
package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/net/dnscache"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func main() {
	log.SetFlags(log.LstdFlags | log.Lmicroseconds)
	hostname := env("TS_HOSTNAME", "tartop")
	dir := env("TS_DIR", "./tsnet-state")
	port := env("TS_PORT", "18081")
	mode := env("TS_MODE", "server")
	controlURL := os.Getenv("TS_CONTROL_URL")
	authKey := os.Getenv("TS_AUTHKEY")

	if runtime.GOOS == "android" {
		os.Setenv("GODEBUG", "netdns=go")
		setupAndroidEnv()
	}

	if mode == "provision" {
		// 托管领钥匙:只发一次 HTTPS 请求,不起 tsnet(见 provision.go)。
		// 必须在 srv.Up 之前分发,否则会先卡在入网(2026-12-14 冒烟定位:
		// 分发曾被同步覆盖丢失,领钥匙子进程误走 server 路径 exit=1)。
		runProvision()
		return
	}

	srv := &tsnet.Server{
		Hostname:   hostname,
		Dir:        dir,
		AuthKey:    authKey,
		ControlURL: controlURL,
		UserLogf:   log.Printf,
	}
	defer srv.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	st, err := srv.Up(ctx)
	if err != nil {
		log.Fatalf("tsnet Up failed: %v", err)
	}
	log.Printf("UP hostname=%s ips=%v backend=%s", hostname, st.TailscaleIPs, st.BackendState)

	lc, err := srv.LocalClient()
	if err != nil {
		log.Fatalf("LocalClient: %v", err)
	}

	if mode == "dial" {
		runDial(srv)
		return
	}
	if mode == "cmdtest" {
		runCmdTest(srv)
		return
	}
	if mode == "stage3test" {
		runStage3Test(srv)
		return
	}
	if mode == "stage4test" {
		runStage4Test(srv)
		return
	}
	if mode == "auditf2" {
		runAuditF2Test(srv)
		return
	}

	started := time.Now()
	mux := http.NewServeMux()
	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":       true,
			"hostname": hostname,
			"uptime_s": int(time.Since(started).Seconds()),
		})
	})
	mux.HandleFunc("/ping", func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintln(w, "pong")
	})
	mux.HandleFunc("/status", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		// /status 鉴权（S3）：无令牌只回存活信息；对端与地址需有效令牌。
		if authenticateOpts(w, r, true) == nil {
			// authenticateOpts 已写 401；此处不再输出任何节点信息
			return
		}
		out := map[string]any{
			"hostname":    hostname,
			"control_url": controlURL,
			"goos":        runtime.GOOS,
			"goarch":      runtime.GOARCH,
			"time":        time.Now().Format(time.RFC3339),
			"uptime_s":    int(time.Since(started).Seconds()),
		}
		if st2, err := lc.Status(r.Context()); err == nil {
			out["backend_state"] = st2.BackendState
			if st2.Self != nil {
				out["self_ips"] = st2.Self.TailscaleIPs
				out["relay"] = st2.Self.Relay
				out["online"] = st2.Self.Online
				out["cur_addr"] = st2.Self.CurAddr
			}
			out["peer_count"] = len(st2.Peer)
			peers := []map[string]any{}
			for _, p := range st2.Peer {
				peers = append(peers, map[string]any{
					"hostname": p.HostName,
					"relay":    p.Relay,
					"online":   p.Online,
					"active":   p.Active,
					"cur_addr": p.CurAddr,
				})
			}
			out["peers"] = peers
		} else {
			out["status_error"] = err.Error()
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(out)
	})

	mux.HandleFunc("/cmd", handleCmd)
	mux.HandleFunc("/bin", handleBin)
	mux.HandleFunc("/mcp", handleMCP)
	mux.HandleFunc("/file", handleFile)
	mux.HandleFunc("/pair", handlePair)
	mux.HandleFunc("/config/status", handleConfigStatus)
	mux.HandleFunc("/config/control-plane", handleConfigControlPlane)
	mux.HandleFunc("/config/pair/open", handleConfigPairOpen)
	mux.HandleFunc("/config/pair/close", handleConfigPairClose)
	mux.HandleFunc("/config/pause", handleConfigPause)
	mux.HandleFunc("/config/token/scope", handleConfigTokenScope)
	mux.HandleFunc("/config/token/revoke", handleConfigTokenRevoke)
	mux.HandleFunc("/config/token/revoke-all", handleConfigTokenRevokeAll)
	mux.HandleFunc("/config/sensitive", handleConfigSensitive)
	mux.HandleFunc("/config/sensitive/add", handleConfigSensitiveAdd)
	mux.HandleFunc("/config/sensitive/remove", handleConfigSensitiveRemove)

	// 阶段 4 界面壳状态文件：周期性把节点状态与最近活动写到本机文件，
	// 壳进程读它显示实时读数（壳够不着尾网接口，只能读文件）。
	go statusWriter(lc, hostname, controlURL, started)

	ln, err := srv.Listen("tcp", ":"+port)
	if err != nil {
		log.Fatalf("Listen: %v", err)
	}
	// 守护进程侧敏感自查清单（通道请求执行前复核用），启动与名单变更时刷新。
	writeSensitiveGuardFile()
	// 启动时开屏登记对账（清守护进程重启遗留的僵尸登记）：守护进程可能还没
	// 拉起，异步跑不挡监听；open 前还会再同步对账一次。
	go reconcileDisplayOwners()
	log.Printf("LISTENING tailnet :%s", port)
	log.Fatal(http.Serve(ln, mux))
}

// runCmdTest（验收用）：经尾网对目标节点依次发命令口请求，验证读树/截图/点按全通。
func runCmdTest(srv *tsnet.Server) {
	target := env("TS_TARGET", "") // host:port
	if target == "" {
		log.Fatal("cmdtest needs TS_TARGET=host:port")
	}
	client := srv.HTTPClient()
	client.Timeout = 60 * time.Second
	cmd := func(argv ...string) map[string]any {
		payload, _ := json.Marshal(map[string]any{"argv": argv})
		t0 := time.Now()
		resp, err := client.Post("http://"+target+"/cmd", "application/json", strings.NewReader(string(payload)))
		if err != nil {
			log.Fatalf("CMD %v ERR %v", argv, err)
		}
		defer resp.Body.Close()
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
		var out map[string]any
		_ = json.Unmarshal(body, &out)
		log.Printf("CMD %v -> %d (%.2fs) %s", argv, resp.StatusCode, time.Since(t0).Seconds(), string(body))
		return out
	}
	ping := cmd("ping")
	if ping["ok"] != true {
		log.Fatalf("ping failed")
	}
	open := cmd("open")
	dispF, _ := open["displayId"].(float64)
	disp := strconv.Itoa(int(dispF))
	if open["ok"] != true || disp == "0" {
		log.Fatalf("open failed: %v", open)
	}
	cmd("launch", disp, "com.android.settings")
	time.Sleep(3 * time.Second)
	tree := cmd("tree", disp)
	if tree["ok"] != true {
		log.Printf("WARN tree not ok (a11y may be off): %v", tree)
	}
	shot := cmd("shotjpg", disp)
	if shot["ok"] == true {
		resp, err := client.Get("http://" + target + "/file?name=shot-" + disp + ".jpg")
		if err != nil {
			log.Printf("FILE shot ERR %v", err)
		} else {
			data, _ := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
			resp.Body.Close()
			log.Printf("FILE shot-%s.jpg -> %d bytes=%d head=%q", disp, resp.StatusCode, len(data), string(data[:min(10, len(data))]))
			_ = os.WriteFile("/tmp/cmdtest-shot.jpg", data, 0644)
		}
	}
	// 点按屏幕中部（设置页列表区），只验证点按命令被执行
	cmd("tap", disp, "540", "1200")
	cmd("close", disp)
	log.Printf("CMDTEST DONE")
}

func runDial(srv *tsnet.Server) {
	target := env("TS_TARGET", "")
	if target == "" {
		log.Fatal("dial mode needs TS_TARGET=host:port/path")
	}
	client := srv.HTTPClient()
	client.Timeout = 15 * time.Second
	for i := 1; ; i++ {
		t0 := time.Now()
		resp, err := client.Get("http://" + target)
		if err != nil {
			log.Printf("DIAL #%d ERR %v (%.2fs)", i, err, time.Since(t0).Seconds())
		} else {
			body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
			resp.Body.Close()
			log.Printf("DIAL #%d %d %s (%.2fs) body=%s", i, resp.StatusCode, target, time.Since(t0).Seconds(), string(body))
		}
		time.Sleep(10 * time.Second)
	}
}

// setupAndroidEnv 处理安卓三坑（DroidPod 已验证解法）：
// ① netlink_route_socket 被 SELinux 拒 → RegisterInterfaceGetter 喂接口快照
//
//	（快照由 App 侧写 TS_IFACES_FILE，接口变化时 App 重写文件，getter 每次现读）；
//
// ② 无 resolv.conf → 纯 Go 解析器硬编码拨国内 DNS；
// ③ CA 目录指向 Conscrypt 系统证书目录。
func setupAndroidEnv() {
	for _, d := range []string{"/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts"} {
		if st, err := os.Stat(d); err == nil && st.IsDir() {
			os.Setenv("SSL_CERT_DIR", d)
			break
		}
	}
	dnsServers := []string{"223.5.5.5:53", "119.29.29.29:53", "8.8.8.8:53"}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			var d net.Dialer
			var lastErr error
			for _, s := range dnsServers {
				c, err := d.DialContext(ctx, "udp", s)
				if err == nil {
					return c, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}
	// dnscache 单例自带 Forward(读 resolv.conf,安卓上落 [::1]:53),fwd() 优先用它、
	// 不看 DefaultResolver:不接管则域名控制面(hs/自填)解析全挂,IP 字面量与
	// 官方 DERP 引导兜底会蒙混过去(2026-12-14 托管验收定位,见托管报告 2.1)。
	dnscache.Get().Forward = net.DefaultResolver
	netmon.RegisterInterfaceGetter(getInterfacesFromSnapshot)
	log.Printf("android env: interface getter registered, dns=%v", dnsServers)
	if ifs, err := net.Interfaces(); err != nil {
		log.Printf("diag net.Interfaces err: %v", err)
	} else {
		log.Printf("diag net.Interfaces ok: %d", len(ifs))
	}
	if lst, err := netmon.GetInterfaceList(); err != nil {
		log.Printf("diag GetInterfaceList err: %v", err)
	} else {
		log.Printf("diag GetInterfaceList ok: %d", len(lst))
	}
}

type ifaceSnap struct {
	Name  string   `json:"name"`
	Index int      `json:"index"`
	MTU   int      `json:"mtu"`
	Flags int      `json:"flags"` // net.Flags 位
	Addrs []string `json:"addrs"` // CIDR
}

func getInterfacesFromSnapshot() ([]netmon.Interface, error) {
	path := env("TS_IFACES_FILE", "")
	if path == "" {
		return nil, fmt.Errorf("TS_IFACES_FILE unset")
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var snaps []ifaceSnap
	if err := json.Unmarshal(data, &snaps); err != nil {
		return nil, err
	}
	if len(snaps) == 0 {
		return nil, fmt.Errorf("empty interface snapshot")
	}
	out := make([]netmon.Interface, 0, len(snaps))
	for _, s := range snaps {
		iface := &net.Interface{
			Index:        s.Index,
			MTU:          s.MTU,
			Name:         s.Name,
			Flags:        net.Flags(s.Flags),
			HardwareAddr: nil,
		}
		addrs := []net.Addr{}
		for _, a := range s.Addrs {
			a = strings.TrimSpace(a)
			if a == "" {
				continue
			}
			// 去掉 zone（如 fe80::1%eth0/64），ParseCIDR 不认 zone
			if i := strings.Index(a, "%"); i >= 0 {
				if j := strings.Index(a, "/"); j > i {
					a = a[:i] + a[j:]
				} else {
					a = a[:i]
				}
			}
			if ip, ipnet, err := net.ParseCIDR(a); err == nil {
				ipnet.IP = ip
				addrs = append(addrs, ipnet)
			} else if ip := net.ParseIP(a); ip != nil {
				addrs = append(addrs, &net.IPNet{IP: ip})
			}
		}
		out = append(out, netmon.Interface{Interface: iface, AltAddrs: addrs})
	}
	return out, nil
}

// ---- 阶段 4：界面壳状态文件与最近活动 ----
// 壳进程够不着尾网接口（tsnet 是子进程内的用户态 netstack），状态经本机文件传递：
// 子进程每 10 秒把节点状态原子写到 status.json，壳读文件显示并按 written_at_ms 判过期。

var actMu sync.Mutex
var lastActivity = map[string]any{}

func recordActivity(kind, detail string, tok *authToken, status int) {
	actMu.Lock()
	defer actMu.Unlock()
	a := map[string]any{
		"kind":   kind,
		"detail": detail,
		"status": status,
		"at_ms":  time.Now().UnixMilli(),
	}
	if tok != nil {
		a["token_id"] = tok.ID
		a["scope"] = tok.Scope
	}
	lastActivity = a
}

func statusFilePath() string {
	if v := os.Getenv("TS_STATUS_FILE"); v != "" {
		return v
	}
	return filepath.Join(filepath.Dir(authFilePath()), "status.json")
}

func statusWriter(lc *local.Client, hostname, controlURL string, started time.Time) {
	write := func() {
		out := map[string]any{
			"hostname":      hostname,
			"control_url":   controlURL,
			"uptime_s":      int(time.Since(started).Seconds()),
			"written_at_ms": time.Now().UnixMilli(),
		}
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		st2, err := lc.Status(ctx)
		cancel()
		if err == nil {
			out["backend_state"] = st2.BackendState
			if st2.Self != nil {
				ips := []string{}
				for _, ip := range st2.Self.TailscaleIPs {
					ips = append(ips, ip.String())
				}
				out["self_ips"] = ips
				out["relay"] = st2.Self.Relay
				out["online"] = st2.Self.Online
				out["cur_addr"] = st2.Self.CurAddr
			}
			out["peer_count"] = len(st2.Peer)
			peers := []map[string]any{}
			for _, p := range st2.Peer {
				peers = append(peers, map[string]any{
					"hostname": p.HostName,
					"relay":    p.Relay,
					"online":   p.Online,
					"active":   p.Active,
					"cur_addr": p.CurAddr,
				})
			}
			out["peers"] = peers
		} else {
			out["status_error"] = err.Error()
		}
		actMu.Lock()
		act := make(map[string]any, len(lastActivity))
		for k, v := range lastActivity {
			act[k] = v
		}
		actMu.Unlock()
		out["last_activity"] = act
		data, err := json.Marshal(out)
		if err != nil {
			return
		}
		p := statusFilePath()
		tmp := p + ".tmp"
		if err := os.WriteFile(tmp, data, 0600); err == nil {
			_ = os.Rename(tmp, p)
		}
	}
	write()
	t := time.NewTicker(10 * time.Second)
	defer t.Stop()
	for range t.C {
		write()
	}
}

// 协议与 MikaCtl 客户端一致：命令一行写 /data/local/tmp/mikaop/req/req-<id>.txt
// （先 .tmp 再改名），守护进程把单行 JSON 写 resp/resp-<id>.txt。
// 桥只监听尾网接口（tsnet Listen），不绑本地回环以外地址。
// 命令白名单与 phone.sh 命令面对齐；stop（杀守护进程）与 record/recipe 不开放，
// 作用域分级在阶段 3 做。

const mikaopBase = "/data/local/tmp/mikaop"

// bridgeBase 返回通道桥目录（App 专属外部目录，SELinux 允许 app uid 读写）；
// 未设置 TS_BRIDGE_DIR 时退回守护进程主目录（shell 身份调试用）。
func bridgeBase() string {
	if v := os.Getenv("TS_BRIDGE_DIR"); v != "" {
		return v
	}
	return mikaopBase
}

var cmdAllowlist = map[string]bool{
	"ping": true, "open": true, "close": true, "closeall": true,
	"launch": true, "tree": true, "shot": true, "shotjpg": true, "shotfull": true,
	"tap": true, "swipe": true, "type": true, "key": true, "top": true,
	"waitfor": true, "island": true, "pulse": true, "shrink": true,
}

func cmdTimeout(argv []string) time.Duration {
	switch argv[0] {
	case "tree":
		return 20 * time.Second
	case "shot", "shotjpg", "shotfull", "shrink":
		return 30 * time.Second
	case "waitfor":
		if len(argv) > 3 {
			if ms, err := strconv.Atoi(argv[3]); err == nil {
				// 钳制到 300s（与守护进程 waitFor 的 coerceIn(0, 300_000) 同口径，
				// 小号评审 b0e32e5 修复）：超限钳制不拒绝，避免只读令牌用超大
				// timeout 把 handler 挂任意久；handleCmd 转发前同样钳制 argv。
				if ms < 0 {
					ms = 0
				}
				if ms > 300_000 {
					ms = 300_000
				}
				return time.Duration(ms)*time.Millisecond + 15*time.Second
			}
		}
		return 25 * time.Second
	default:
		return 20 * time.Second
	}
}

// captureWriter 捕获 handler 写出的状态码与响应体，供 runCmd 把同一套
// 命令执行逻辑以函数形式复用（/cmd 与 /mcp 共用，鉴权路径不分叉）。
type captureWriter struct {
	header http.Header
	code   int
	body   []byte
}

func (c *captureWriter) Header() http.Header {
	if c.header == nil {
		c.header = http.Header{}
	}
	return c.header
}

func (c *captureWriter) WriteHeader(code int) { c.code = code }

func (c *captureWriter) Write(p []byte) (int, error) {
	if c.code == 0 {
		c.code = http.StatusOK
	}
	c.body = append(c.body, p...)
	return len(p), nil
}

// runCmd 执行一条通道命令并返回 (响应体, HTTP 状态码)。令牌分级、只读
// close 归属、敏感禁区、open 限额、type 协议转换、执行后复核全部在此，
// /cmd 与 /mcp 工具调用共用同一实现，不另开权限口。
func runCmd(tok *authToken, argv []string) ([]byte, int) {
	rec := &captureWriter{}
	handleCmdCore(rec, tok, argv)
	if rec.code == 0 {
		rec.code = http.StatusOK
	}
	return rec.body, rec.code
}

func handleCmd(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method != http.MethodPost {
		w.WriteHeader(http.StatusMethodNotAllowed)
		fmt.Fprintln(w, `{"ok":false,"error":"POST only"}`)
		return
	}
	tok := authenticate(w, r)
	if tok == nil {
		recordActivity("cmd", "未配对请求被拒", nil, http.StatusUnauthorized)
		return
	}
	var req struct {
		Argv []string `json:"argv"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 65536)).Decode(&req); err != nil || len(req.Argv) == 0 {
		w.WriteHeader(http.StatusBadRequest)
		fmt.Fprintln(w, `{"ok":false,"error":"argv required"}`)
		return
	}
	body, status := runCmd(tok, req.Argv)
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

func handleCmdCore(w http.ResponseWriter, tok *authToken, argvIn []string) {
	req := struct{ Argv []string }{Argv: argvIn}
	if !cmdAllowlist[req.Argv[0]] {
		w.WriteHeader(http.StatusForbidden)
		fmt.Fprintf(w, `{"ok":false,"error":"command not allowed: %s"}`+"\n", req.Argv[0])
		return
	}
	for _, a := range req.Argv {
		if strings.ContainsAny(a, "\n\r") {
			w.WriteHeader(http.StatusBadRequest)
			fmt.Fprintln(w, `{"ok":false,"error":"newline in argv"}`)
			return
		}
	}
	if commandScope(req.Argv[0]) == "control" && tok.Scope != "control" {
		recordActivity("cmd", req.Argv[0]+" 被拒（只读令牌）", tok, http.StatusForbidden)
		writeJSONErr(w, http.StatusForbidden, "scope_denied", map[string]any{
			"detail": "read-only token cannot run control commands", "command": req.Argv[0],
		})
		return
	}
	// 只读 close 校验：只能关自己开的屏（2026-12-14 小柠檬定）；操控令牌可关任意屏。
	if req.Argv[0] == "close" && tok.Scope != "control" {
		disp := ""
		if len(req.Argv) >= 2 {
			disp = req.Argv[1]
		}
		owner, known := displayOwner(disp)
		if !known || owner != tok.ID {
			writeJSONErr(w, http.StatusForbidden, "not_display_owner", map[string]any{
				"detail": "read-only token can only close displays it opened", "displayId": disp,
			})
			return
		}
	}
	if !checkSensitive(w, req.Argv) {
		return
	}
	// open 限额（防只读令牌无限开屏耗尽显示资源）：每令牌至多 4 块、全局至多 8 块；
	// 尺寸参数夹紧到合理范围。计数前先与守护进程实际屏列表对账，清掉守护进程
	// 重启遗留的僵尸登记（见 reconcileDisplayOwners）。
	if req.Argv[0] == "open" {
		owners := reconcileDisplayOwners()
		mine := 0
		for _, o := range owners {
			if o == tok.ID {
				mine++
			}
		}
		if mine >= 4 || len(owners) >= 8 {
			writeJSONErr(w, http.StatusTooManyRequests, "display_limit", map[string]any{
				"detail": "too many open displays for this token",
			})
			return
		}
		clamp := func(idx, lo, hi int) {
			if len(req.Argv) > idx {
				if n, err := strconv.Atoi(req.Argv[idx]); err == nil {
					if n < lo {
						n = lo
					}
					if n > hi {
						n = hi
					}
					req.Argv[idx] = strconv.Itoa(n)
				}
			}
		}
		clamp(1, 240, 4096)
		clamp(2, 240, 4096)
		clamp(3, 120, 640)
	}
	// waitfor 超时钳制（小号评审 b0e32e5 修复）：argv[3] 钳制到 300_000ms
	// （与 cmdTimeout、守护进程同口径），超限钳制不拒绝；转发给守护进程与
	// 活动记录都用钳制后的值。
	if req.Argv[0] == "waitfor" && len(req.Argv) > 3 {
		if ms, err := strconv.Atoi(req.Argv[3]); err == nil {
			if ms < 0 {
				ms = 0
			}
			if ms > 300_000 {
				ms = 300_000
			}
			req.Argv[3] = strconv.Itoa(ms)
		}
	}
	// type 协议（F3）：通道侧收原始文本（argv[2:] 以空格拼回），统一 base64 后
	// 交守护进程；守护进程只认 base64 单 token。旧客户端若已传 base64 单 token，
	// 以 "b64:" 前缀标记直通，避免二次编码。
	daemonArgv := req.Argv
	if req.Argv[0] == "type" && len(req.Argv) >= 3 {
		text := strings.Join(req.Argv[2:], " ")
		if strings.HasPrefix(text, "b64:") {
			text = strings.TrimPrefix(text, "b64:")
			daemonArgv = []string{"type", req.Argv[1], text}
		} else {
			daemonArgv = []string{"type", req.Argv[1], base64.StdEncoding.EncodeToString([]byte(text))}
		}
	}
	body, status := execMikaCmd(daemonArgv)
	if status == http.StatusOK {
		var out struct {
			OK        bool    `json:"ok"`
			DisplayID float64 `json:"displayId"`
		}
		_ = json.Unmarshal(body, &out)
		switch req.Argv[0] {
		case "open":
			if out.OK && out.DisplayID != 0 {
				recordDisplayOwner(strconv.Itoa(int(out.DisplayID)), tok.ID)
			}
		case "close":
			if len(req.Argv) >= 2 {
				forgetDisplay(req.Argv[1])
			}
		case "closeall":
			forgetAllDisplays()
		}
	}
	// tree 执行后复核真实树文件（S1）：命中禁区删产物并拒绝；通过则登记文件归属。
	// 守护进程自身报错（ok=false，如无障碍未就绪）时透传其错误，不误报禁区。
	if req.Argv[0] == "tree" && status == http.StatusOK && len(req.Argv) >= 2 {
		var daemonOut struct {
			OK bool `json:"ok"`
		}
		_ = json.Unmarshal(body, &daemonOut)
		if daemonOut.OK {
			disp := req.Argv[1]
			if pkg, ok := verifyTreeArtifacts(disp); !ok {
				writeJSONErr(w, http.StatusForbidden, "sensitive_app", map[string]any{
					"package": pkg, "detail": "敏感应用禁区，拒绝读树",
				})
				recordActivity("cmd", "tree 被拒（树内容命中禁区）", tok, http.StatusForbidden)
				return
			}
			fg := foregroundPackage(disp)
			recordFileOwner("tree-"+disp+".json", tok.ID, disp, fg)
			recordFileOwner("tree-"+disp+".txt", tok.ID, disp, fg)
			recordFileOwner("tree-"+disp+".compact.txt", tok.ID, disp, fg)
		}
	}
	// shot 执行后复核前台（S1/TOCTOU）：截完前台已切到敏感应用则删图拒绝；
	// 通过则登记文件归属供 /file 复核。
	if (req.Argv[0] == "shot" || req.Argv[0] == "shotjpg" || req.Argv[0] == "shotfull") &&
		status == http.StatusOK && len(req.Argv) >= 2 {
		disp := req.Argv[1]
		ext := ".jpg"
		if req.Argv[0] == "shotfull" {
			ext = ".png"
		}
		name := "shot-" + disp + ext
		fg := foregroundPackage(disp)
		if _, hit := sensitiveApp(fg); hit || fg == "" {
			_ = os.Remove(filepath.Join(mikaopBase, name))
			writeJSONErr(w, http.StatusForbidden, "sensitive_app", map[string]any{
				"package": fg, "detail": "敏感应用禁区，拒绝截图",
			})
			recordActivity("cmd", req.Argv[0]+" 被拒（截图后前台命中禁区）", tok, http.StatusForbidden)
			return
		}
		recordFileOwner(name, tok.ID, disp, fg)
	}
	// waitfor 执行后复核（防敏感界面文字探针）：命中返回前再查前台，
	// 已切到敏感应用则抑制命中结果。
	if req.Argv[0] == "waitfor" && status == http.StatusOK && len(req.Argv) >= 2 {
		var out struct {
			OK bool `json:"ok"`
		}
		_ = json.Unmarshal(body, &out)
		if out.OK {
			fg := foregroundPackage(req.Argv[1])
			if _, hit := sensitiveApp(fg); hit || fg == "" {
				writeJSONErr(w, http.StatusForbidden, "sensitive_app", map[string]any{
					"package": fg, "detail": "敏感应用禁区，拒绝等待结果",
				})
				return
			}
		}
	}
	w.WriteHeader(status)
	_, _ = w.Write(body)
	if len(body) == 0 || body[len(body)-1] != '\n' {
		fmt.Fprintln(w)
	}
	recordActivity("cmd", activityDetail(req.Argv), tok, status)
}

// activityDetail 活动记录文案：type 只记字数不记原文（防密码进 status.json）。
func activityDetail(argv []string) string {
	if len(argv) >= 3 && argv[0] == "type" {
		text := strings.Join(argv[2:], " ")
		return fmt.Sprintf("type（%d 字）", len([]rune(text)))
	}
	return strings.Join(argv, " ")
}

var reqSeqCounter uint64

// respPollInterval 见 execMikaCmd 自适应轮询注释。
func respPollInterval(elapsed time.Duration) time.Duration {
	switch {
	case elapsed < 100*time.Millisecond:
		return 2 * time.Millisecond
	case elapsed < 500*time.Millisecond:
		return 5 * time.Millisecond
	case elapsed < 2*time.Second:
		return 20 * time.Millisecond
	default:
		return 50 * time.Millisecond
	}
}

func execMikaCmd(argv []string) ([]byte, int) {
	reqDir := filepath.Join(bridgeBase(), "req")
	// resp 由守护进程回写主目录：App 能读 /data/local/tmp/mikaop（SELinux 只挡写），
	// 写进桥目录的 shell 属主文件会被 FUSE 挡住读不到。
	respDir := filepath.Join(mikaopBase, "resp")
	if err := os.MkdirAll(reqDir, 0777); err != nil {
		return []byte(fmt.Sprintf(`{"ok":false,"error":"reqdir: %v"}`, err)), http.StatusServiceUnavailable
	}
	_ = os.MkdirAll(respDir, 0777)
	// 请求 id 必须全局唯一（S4）：纳秒 + 原子计数，防同毫秒并发命令串话。
	id := fmt.Sprintf("http-%d-%d-%d", os.Getpid(), time.Now().UnixNano(), atomic.AddUint64(&reqSeqCounter, 1))
	tmp := filepath.Join(reqDir, "req-"+id+".tmp")
	final := filepath.Join(reqDir, "req-"+id+".txt")
	if err := os.WriteFile(tmp, []byte(strings.Join(argv, " ")+"\n"), 0666); err != nil {
		return []byte(fmt.Sprintf(`{"ok":false,"error":"write req: %v"}`, err)), http.StatusServiceUnavailable
	}
	if err := os.Rename(tmp, final); err != nil {
		return []byte(fmt.Sprintf(`{"ok":false,"error":"rename req: %v"}`, err)), http.StatusServiceUnavailable
	}
	respFile := filepath.Join(respDir, "resp-"+id+".txt")
	start := time.Now()
	deadline := start.Add(cmdTimeout(argv))
	for time.Now().Before(deadline) {
		if data, err := os.ReadFile(respFile); err == nil {
			_ = os.Remove(respFile)
			return data, http.StatusOK
		}
		// 自适应轮询（提速②）：旧固定 50ms 给每条命令平均添 ~25ms 量化延迟。
		// 多数命令（注入/截图快速通道）在几十 ms 内回，前段密轮询、后段退避，
		// 长等待（waitfor/tree）不空转烧 CPU。
		time.Sleep(respPollInterval(time.Since(start)))
	}
	_ = os.Remove(final)
	return []byte(`{"ok":false,"error":"timeout waiting for daemon (is it running?)"}`), http.StatusGatewayTimeout
}

// handleFile 只服务通道产物（tree-*/shot-*），且必须命中归属登记（S1）：
// 调用方须为登记令牌或操控令牌，取文件时复核该屏当前前台仍非敏感；
// 无登记者（本机 phone.sh 留下的主屏产物等）通道一律拒绝。
// readChannelFile 按 /file 的全部复核规则读取通道产物（归属登记、令牌
// 归属、主屏拒绝、前台敏感复核），返回 (数据, Content-Type, 状态码, 错误体)。
// /file 与 /mcp 的 tree/screenshot 工具共用，不分叉校验。
func readChannelFile(tok *authToken, name string) ([]byte, string, int, []byte) {
	errBody := func(code string) []byte {
		return []byte(fmt.Sprintf(`{"ok":false,"error":%q}`, code))
	}
	if name == "" || filepath.Base(name) != name || strings.Contains(name, "..") {
		return nil, "", http.StatusBadRequest, errBody("bad name")
	}
	isTree := strings.HasPrefix(name, "tree-") && (strings.HasSuffix(name, ".json") || strings.HasSuffix(name, ".txt"))
	isShot := strings.HasPrefix(name, "shot-") && (strings.HasSuffix(name, ".jpg") || strings.HasSuffix(name, ".png"))
	if !isTree && !isShot {
		return nil, "", http.StatusForbidden, errBody("file_not_served")
	}
	owner, known := fileOwnerOf(name)
	if !known {
		return nil, "", http.StatusForbidden, errBody("file_not_owned")
	}
	if tok.Scope != "control" && owner.TokenID != tok.ID {
		return nil, "", http.StatusForbidden, errBody("file_not_owned")
	}
	if owner.Disp == "0" {
		return nil, "", http.StatusForbidden, errBody("main_display_denied")
	}
	fg := foregroundPackage(owner.Disp)
	if _, hit := sensitiveApp(fg); hit || fg == "" {
		_ = os.Remove(filepath.Join(mikaopBase, name))
		_ = os.Remove(filepath.Join(treeBridgeDir(), name))
		forgetFileOwner(name)
		purgeTreeSnapshots(name)
		return nil, "", http.StatusForbidden, errBody("sensitive_app")
	}
	// 树产物读无障碍桥目录那份（App 属主 0660）；BASE 副本已收紧为
	// shell 独占，App 进程读不到。截图仍在 BASE（守护进程写入即可读）。
	path := filepath.Join(mikaopBase, name)
	if isTree {
		path = filepath.Join(treeBridgeDir(), name)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, "", http.StatusNotFound, errBody("not found")
	}
	ct := "text/plain; charset=utf-8"
	switch filepath.Ext(name) {
	case ".png":
		ct = "image/png"
	case ".jpg", ".jpeg":
		ct = "image/jpeg"
	case ".json":
		ct = "application/json"
	}
	return data, ct, http.StatusOK, nil
}

func handleFile(w http.ResponseWriter, r *http.Request) {
	tok := authenticate(w, r)
	if tok == nil {
		return
	}
	name := r.URL.Query().Get("name")
	data, ct, status, errB := readChannelFile(tok, name)
	if status != http.StatusOK {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = w.Write(errB)
		return
	}
	// 控件树增量回传（提速③）：delta=1 且是树 JSON 时回增量信封；
	// 归属/敏感复核已在 readChannelFile 全部做完，拒绝路径走不到这里，
	// 快照也不会在拒绝时更新。旧客户端不带参数，行为原样。
	if r.URL.Query().Get("delta") == "1" &&
		strings.HasPrefix(name, "tree-") && strings.HasSuffix(name, ".json") {
		session := r.URL.Query().Get("session")
		if session != "" && !sessionNameRe.MatchString(session) {
			session = ""
		}
		if env := treeDeltaResponse(tok.ID, session, name, data,
			r.URL.Query().Get("base")); env != nil {
			w.Header().Set("Content-Type", "application/vnd.tartop.tree-delta+json")
			_, _ = w.Write(env)
			return
		}
	}
	w.Header().Set("Content-Type", ct)
	_, _ = w.Write(data)
}
