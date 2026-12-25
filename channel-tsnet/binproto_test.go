package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestBinFrameRoundTrip(t *testing.T) {
	var buf bytes.Buffer
	payload := bytes.Repeat([]byte("x"), 200_000) // 大帧分片由调用方切，单帧上限内往返
	if err := writeBinFrame(&buf, binFrame{Type: binFrameData, Seq: 42, Payload: payload}); err != nil {
		t.Fatal(err)
	}
	f, err := readBinFrame(&buf, binMaxFrameLen)
	if err != nil {
		t.Fatal(err)
	}
	if f.Type != binFrameData || f.Seq != 42 || !bytes.Equal(f.Payload, payload) {
		t.Fatalf("round trip mismatch type=%d seq=%d len=%d", f.Type, f.Seq, len(f.Payload))
	}
}

func TestBinFrameMalformed(t *testing.T) {
	cases := [][]byte{
		[]byte("XX\x01\x01\x00\x00\x00\x00\x00\x01\x00\x00\x00\x00"), // magic 错
		[]byte("TB\x09\x01\x00\x00\x00\x00\x00\x01\x00\x00\x00\x00"), // version 错
		[]byte("TB\x01\x01\x00\x00\x00\x00\x00\x01\x7f\xff\xff\xff"), // len 超限
		[]byte("TB\x01"), // 截断
	}
	for i, c := range cases {
		if _, err := readBinFrame(bytes.NewReader(c), binMaxCmdPayload); err == nil {
			t.Fatalf("case %d: malformed frame accepted", i)
		}
	}
	// 超单帧上限的 payload 写入直接拒绝
	var buf bytes.Buffer
	if err := writeBinFrame(&buf, binFrame{Type: binFrameData, Payload: make([]byte, binMaxFrameLen+1)}); err == nil {
		t.Fatal("oversize frame written")
	}
}

func TestRespPollInterval(t *testing.T) {
	if respPollInterval(0) != 2*time.Millisecond ||
		respPollInterval(200*time.Millisecond) != 5*time.Millisecond ||
		respPollInterval(time.Second) != 20*time.Millisecond ||
		respPollInterval(10*time.Second) != 50*time.Millisecond {
		t.Fatal("poll interval tiers changed")
	}
}

func setupBinAuth(t *testing.T, scope string, paused bool) {
	t.Helper()
	dir := t.TempDir()
	st := authState{
		Paused:     paused,
		PairedOnce: true,
		Tokens: []authToken{
			{ID: "t1", Hash: sha256hex("test-token"), Scope: scope},
		},
	}
	data, _ := json.Marshal(st)
	p := filepath.Join(dir, "auth.json")
	if err := os.WriteFile(p, data, 0600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("TS_AUTH_FILE", p)
}

func binRequest(t *testing.T, argv []string, token string) *httptest.ResponseRecorder {
	t.Helper()
	payload, _ := json.Marshal(map[string]any{"argv": argv})
	var buf bytes.Buffer
	if err := writeBinFrame(&buf, binFrame{Type: binFrameCmd, Seq: 7, Payload: payload}); err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest(http.MethodPost, "/bin", &buf)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	rec := httptest.NewRecorder()
	handleBin(rec, req)
	return rec
}

func readMeta(t *testing.T, rec *httptest.ResponseRecorder) (binMeta, int) {
	t.Helper()
	body := rec.Body.Bytes()
	f, err := readBinFrame(bytes.NewReader(body), binMaxFrameLen)
	if err != nil {
		t.Fatalf("meta frame: %v body=%q", err, body)
	}
	if f.Type != binFrameMeta || f.Seq != 7 {
		t.Fatalf("first frame type=%d seq=%d", f.Type, f.Seq)
	}
	var meta binMeta
	if err := json.Unmarshal(f.Payload, &meta); err != nil {
		t.Fatal(err)
	}
	rest := body[binHeaderLen+len(f.Payload):]
	dataBytes := 0
	for len(rest) > 0 {
		fr, err := readBinFrame(bytes.NewReader(rest), binMaxFrameLen)
		if err != nil {
			t.Fatal(err)
		}
		if fr.Type == binFrameData {
			dataBytes += len(fr.Payload)
		}
		rest = rest[binHeaderLen+len(fr.Payload):]
	}
	return meta, dataBytes
}

func TestHandleBinAuthAndGuards(t *testing.T) {
	// 无令牌：401 JSON，不执行
	setupBinAuth(t, "control", false)
	if rec := binRequest(t, []string{"ping"}, ""); rec.Code != http.StatusUnauthorized {
		t.Fatalf("no token code=%d", rec.Code)
	}
	// 暂停：403，不执行（phone_only 语义与 /cmd 一致）
	setupBinAuth(t, "control", true)
	if rec := binRequest(t, []string{"tap", "7", "1", "2"}, "test-token"); rec.Code != http.StatusForbidden {
		t.Fatalf("paused code=%d body=%s", rec.Code, rec.Body)
	}
	// 非白名单命令：帧内 403，无数据帧
	setupBinAuth(t, "control", false)
	meta, n := readMeta(t, binRequest(t, []string{"launch", "7", "com.example"}, "test-token"))
	if meta.Status != http.StatusForbidden || n != 0 {
		t.Fatalf("non-allowlist meta=%+v data=%d", meta, n)
	}
	// 只读令牌注入：runCmd 分级拒绝 scope_denied，无数据帧
	setupBinAuth(t, "read", false)
	meta, n = readMeta(t, binRequest(t, []string{"tap", "7", "1", "2"}, "test-token"))
	if meta.Status != http.StatusForbidden || n != 0 {
		t.Fatalf("read tap meta=%+v data=%d", meta, n)
	}
	if !bytes.Contains([]byte(meta.Body), []byte("scope_denied")) {
		t.Fatalf("read tap body=%s", meta.Body)
	}
}

func TestHandleBinMalformedNoExec(t *testing.T) {
	setupBinAuth(t, "control", false)
	req := httptest.NewRequest(http.MethodPost, "/bin", bytes.NewReader([]byte("not a frame at all")))
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	handleBin(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("malformed code=%d", rec.Code)
	}
}
