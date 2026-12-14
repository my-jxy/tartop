package main

import (
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"
)

// runProvision：托管入网领钥匙（TS_MODE=provision）。
// App 侧 Conscrypt 的 TLS 指纹在国内路径上对托管域名会被中途 RST（2026-12-14 实测：
// 同路径 Go/OpenSSL 通、Conscrypt 握手被重置），故领钥匙改由本进程（Go TLS）代发。
// 入参走环境变量，结果 JSON 写 TS_PROVISION_OUT 文件，退出码 0=成功。
func runProvision() {
	outPath := env("TS_PROVISION_OUT", "")
	fail := func(msg string) {
		log.Printf("provision failed: %s", msg)
		if outPath != "" {
			_ = os.WriteFile(outPath, []byte(`{"ok":false,"error":`+strconv.Quote(msg)+`}`), 0o600)
		}
		os.Exit(1)
	}
	base := env("TS_PROVISION_URL", "https://prov.example.com") // 占位域名，正式托管构建注入真实地址
	deviceID := os.Getenv("TS_DEVICE_ID")
	codeHash := os.Getenv("TS_CODE_HASH")
	if deviceID == "" || codeHash == "" {
		fail("missing TS_DEVICE_ID/TS_CODE_HASH")
	}
	body, _ := json.Marshal(map[string]string{"device_id": deviceID, "code_hash": codeHash})
	client := &http.Client{Timeout: 30 * time.Second}
	resp, err := client.Post(base+"/provision/phone", "application/json", strings.NewReader(string(body)))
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
	res["ok"] = true
	out, _ := json.Marshal(res)
	if outPath != "" {
		if err := os.WriteFile(outPath, out, 0o600); err != nil {
			fail("write out: " + err.Error())
		}
	}
	log.Printf("provision ok user=%v", res["user"])
}
