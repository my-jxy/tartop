package main

import (
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// runProvision：托管入网领钥匙（TS_MODE=provision）。
// App 侧 Conscrypt 的 TLS 指纹在国内路径上对托管域名会被中途 RST（2026-12-14 实测：
// 同路径 Go/OpenSSL 通、Conscrypt 握手被重置），故领钥匙改由本进程（Go TLS）代发。
// 入参走环境变量，结果 JSON 写 TS_PROVISION_OUT 文件，退出码 0=成功。
//
// 客户端侧校验（小号评审 b0e32e5 修复）：
//   - 请求目标 TS_PROVISION_URL 须为 HTTPS 且主机在白名单（托管 provisioning
//     域名，与 App 侧 ChannelConfig.PROVISION_URL 一致）；本机/局域网 http
//     只放行本地开发联调。
//   - 服务端返回的 control_url 同样校验（HTTPS + 托管控制面域名白名单，
//     与 ChannelConfig.HOSTED_CONTROL_URL 一致）；缺省时补托管默认，
//     不合规直接判失败，绝不把任意 control_url 交给 App 落盘。
//   - auth_key 为空判失败（旧逻辑无条件置 ok=true，会把空钥匙报成成功）。
//   - 日志与失败信息不出现 device_id 全文（统一脱敏后再打）。
//
// 服务端凭证口径（客户端依赖、协议语义不变）：provisioning 服务端应按节点
// 隔离 ACL（每台手机独立用户/节点、互不可见）、对铸造 pre-auth key 限流，
// 且 6 位配对码绑定短时有效（托管首配窗口 600s，与 ChannelAuth 的
// HOSTED_PAIR_TTL_MS 对齐）；本客户端只按 code_hash 换一次性钥匙，
// 不放宽上述口径。

// 托管端点构建期注入（公开代码脱敏）：真实值经 -ldflags -X 注入，
// 未注入时为 example.com 占位（托管模式不可用）。注入命令见 README。
var (
	hostedProvisionHost = "prov.example.com"
	hostedControlHost   = "hs.example.com"
	hostedControlURL    = "https://hs.example.com"
)

// isLocalHost 判断主机名是否为本机/局域网（本地开发联调放行 http 用）。
func isLocalHost(host string) bool {
	if host == "localhost" || strings.HasSuffix(host, ".local") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && (ip.IsPrivate() || ip.IsLoopback() || ip.IsLinkLocalUnicast())
}

// validProvisionBase 校验领钥匙请求目标：HTTPS + 白名单主机（或本地联调地址），
// 且不带多余路径（请求固定拼 /provision/phone）。
func validProvisionBase(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" || (u.Path != "" && u.Path != "/") {
		return false
	}
	if u.Scheme == "https" {
		return u.Hostname() == hostedProvisionHost
	}
	return u.Scheme == "http" && isLocalHost(u.Hostname())
}

// validHostedControlURL 校验服务端返回的托管 control_url：HTTPS + 托管控制面
// 白名单主机（或本地联调地址）。
func validHostedControlURL(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" {
		return false
	}
	if u.Scheme == "https" {
		return u.Hostname() == hostedControlHost
	}
	return u.Scheme == "http" && isLocalHost(u.Hostname())
}

func runProvision() {
	outPath := env("TS_PROVISION_OUT", "")
	deviceID := os.Getenv("TS_DEVICE_ID")
	codeHash := os.Getenv("TS_CODE_HASH")
	// 脱敏：失败信息与日志在输出前抹掉 device_id 全文（服务端回显、URL 错误
	// 串话等都可能带上它）。
	redact := func(s string) string {
		if deviceID != "" {
			return strings.ReplaceAll(s, deviceID, "<device>")
		}
		return s
	}
	fail := func(msg string) {
		msg = redact(msg)
		log.Printf("provision failed: %s", msg)
		if outPath != "" {
			_ = os.WriteFile(outPath, []byte(`{"ok":false,"error":`+strconv.Quote(msg)+`}`), 0o600)
		}
		os.Exit(1)
	}
	base := env("TS_PROVISION_URL", "https://"+hostedProvisionHost)
	if !validProvisionBase(base) {
		fail("untrusted provision url")
	}
	if deviceID == "" || codeHash == "" {
		fail("missing TS_DEVICE_ID/TS_CODE_HASH")
	}
	body, _ := json.Marshal(map[string]string{"device_id": deviceID, "code_hash": codeHash})
	client := &http.Client{Timeout: 30 * time.Second}
	resp, err := client.Post(strings.TrimSuffix(base, "/")+"/provision/phone", "application/json", strings.NewReader(string(body)))
	if err != nil {
		fail(err.Error())
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		fail(fmt.Sprintf("http=%d %s", resp.StatusCode, string(data)))
	}
	var res map[string]any
	if err := json.Unmarshal(data, &res); err != nil {
		fail("bad json: " + err.Error())
	}
	if okv, present := res["ok"].(bool); present && !okv {
		detail, _ := res["error"].(string)
		fail("provision rejected by server: " + detail)
	}
	authKey, _ := res["auth_key"].(string)
	if strings.TrimSpace(authKey) == "" {
		fail("empty auth_key in provision response")
	}
	controlURL, _ := res["control_url"].(string)
	if strings.TrimSpace(controlURL) == "" {
		// 服务端未给 control_url 时补托管默认（与 App 侧兜底口径一致），
		// 不把空串交给 App 落盘。
		res["control_url"] = hostedControlURL
	} else if !validHostedControlURL(controlURL) {
		fail("untrusted control_url in provision response")
	}
	res["ok"] = true
	out, _ := json.Marshal(res)
	if outPath != "" {
		if err := os.WriteFile(outPath, out, 0o600); err != nil {
			fail("write out: " + err.Error())
		}
	}
	log.Printf("provision ok user=%v", redact(fmt.Sprint(res["user"])))
}
