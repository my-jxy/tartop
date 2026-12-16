package main

import (
	"encoding/base64"
	"net/http"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
)

func toolBuild(t *testing.T, name string, args map[string]any) ([]string, error) {
	t.Helper()
	tool := findMCPTool(name)
	if tool == nil {
		t.Fatalf("tool not found: %s", name)
	}
	return tool.build(args)
}

// 修复 1：open 可选位置参数不许错位——只给 dpi/height 时填占位，
// 值不许被当 width；越界与非整数直接报错。
func TestOpenDisplayArgs(t *testing.T) {
	cases := []struct {
		args    map[string]any
		want    []string
		wantErr bool
	}{
		{map[string]any{}, []string{"open"}, false},
		{map[string]any{"width": 720.0}, []string{"open", "720"}, false},
		{map[string]any{"dpi": 320.0}, []string{"open", "-", "-", "320"}, false},
		{map[string]any{"height": 1280.0}, []string{"open", "-", "1280"}, false},
		{map[string]any{"width": 720.0, "dpi": 320.0}, []string{"open", "720", "-", "320"}, false},
		{map[string]any{"width": 720.0, "height": 1280.0, "dpi": 320.0}, []string{"open", "720", "1280", "320"}, false},
		{map[string]any{"width": 100.0}, nil, true},
		{map[string]any{"dpi": 1000.0}, nil, true},
		{map[string]any{"width": 720.5}, nil, true},
		{map[string]any{"width": "720"}, nil, true},
	}
	for _, c := range cases {
		got, err := toolBuild(t, "tartop_open_display", c.args)
		if c.wantErr {
			if err == nil {
				t.Errorf("open %v: want error, got argv %v", c.args, got)
			}
			continue
		}
		if err != nil {
			t.Errorf("open %v: unexpected error %v", c.args, err)
			continue
		}
		if !reflect.DeepEqual(got, c.want) {
			t.Errorf("open %v: got %v want %v", c.args, got, c.want)
		}
	}
}

// 修复 1：screenshot/shrink 只给 quality 时填默认 max_width，不静默丢弃；
// full=true 与 max_width/quality 同给报错；越界报错。
func TestShotShrinkArgs(t *testing.T) {
	got, err := toolBuild(t, "tartop_screenshot", map[string]any{"display_id": 3.0, "quality": 80.0})
	if err != nil || !reflect.DeepEqual(got, []string{"shot", "3", "720", "80"}) {
		t.Errorf("screenshot quality-only: got %v err %v", got, err)
	}
	got, err = toolBuild(t, "tartop_screenshot", map[string]any{"display_id": 3.0})
	if err != nil || !reflect.DeepEqual(got, []string{"shot", "3"}) {
		t.Errorf("screenshot bare: got %v err %v", got, err)
	}
	if _, err := toolBuild(t, "tartop_screenshot", map[string]any{"display_id": 3.0, "full": true, "quality": 80.0}); err == nil {
		t.Errorf("screenshot full+quality: want error")
	}
	if _, err := toolBuild(t, "tartop_screenshot", map[string]any{"display_id": 3.0, "quality": 100.0}); err == nil {
		t.Errorf("screenshot quality=100: want error")
	}
	if _, err := toolBuild(t, "tartop_screenshot", map[string]any{"display_id": 3.0, "max_width": 50.0}); err == nil {
		t.Errorf("screenshot max_width=50: want error")
	}
	got, err = toolBuild(t, "tartop_shrink", map[string]any{"path": "/sdcard/a.png", "quality": 30.0})
	if err != nil || !reflect.DeepEqual(got, []string{"shrink", "/sdcard/a.png", "720", "30"}) {
		t.Errorf("shrink quality-only: got %v err %v", got, err)
	}
}

// 修复 3：type 多行拒绝；b64: 开头字面文本转义后守护进程解码仍是原文。
func TestTypeArgs(t *testing.T) {
	if _, err := toolBuild(t, "tartop_type", map[string]any{"display_id": 3.0, "text": "a\nb"}); err == nil {
		t.Errorf("type multiline: want error")
	}
	got, err := toolBuild(t, "tartop_type", map[string]any{"display_id": 3.0, "text": "hello"})
	if err != nil || !reflect.DeepEqual(got, []string{"type", "3", "hello"}) {
		t.Errorf("type plain: got %v err %v", got, err)
	}
	got, err = toolBuild(t, "tartop_type", map[string]any{"display_id": 3.0, "text": "b64:hello"})
	if err != nil {
		t.Fatalf("type b64 literal: unexpected error %v", err)
	}
	tok := got[2]
	if !strings.HasPrefix(tok, "b64:") {
		t.Fatalf("type b64 literal: token %q lacks b64: escape", tok)
	}
	dec, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(tok, "b64:"))
	if err != nil || string(dec) != "b64:hello" {
		t.Errorf("type b64 literal: decoded %q err %v, want literal b64:hello", dec, err)
	}
}

// 低项：format 枚举校验、坐标/时长范围、waitfor 超时钳制与负数拒绝。
func TestRangeAndEnumArgs(t *testing.T) {
	if _, err := toolBuild(t, "tartop_tree", map[string]any{"display_id": 3.0, "format": "yaml"}); err == nil {
		t.Errorf("tree format=yaml: want error")
	}
	if _, err := toolBuild(t, "tartop_tree", map[string]any{"display_id": 3.0, "format": "json"}); err != nil {
		t.Errorf("tree format=json: unexpected error %v", err)
	}
	if _, err := toolBuild(t, "tartop_tap", map[string]any{"display_id": 3.0, "x": -1.0, "y": 10.0}); err == nil {
		t.Errorf("tap x=-1: want error")
	}
	if _, err := toolBuild(t, "tartop_swipe", map[string]any{
		"display_id": 3.0, "x1": 0.0, "y1": 0.0, "x2": 1.0, "y2": 1.0, "duration_ms": 99999.0,
	}); err == nil {
		t.Errorf("swipe duration=99999: want error")
	}
	got, err := toolBuild(t, "tartop_waitfor", map[string]any{
		"display_id": 3.0, "targets": []any{"蓝牙"}, "timeout_ms": 999999.0,
	})
	if err != nil || got[len(got)-1] != "300000" {
		t.Errorf("waitfor clamp: got %v err %v", got, err)
	}
	if _, err := toolBuild(t, "tartop_waitfor", map[string]any{
		"display_id": 3.0, "targets": []any{"蓝牙"}, "timeout_ms": -5.0,
	}); err == nil {
		t.Errorf("waitfor timeout=-5: want error")
	}
}

// 修复 2：附件回读失败必须置 isError=true；命令成功且附件正常则不置。
func TestCallResultAttachFailed(t *testing.T) {
	body := []byte(`{"ok":true,"displayId":3}`)
	parsed := map[string]any{"ok": true}
	extra := []map[string]any{{"type": "text", "text": "tree file unavailable: {}"}}
	r := mcpCallResult(body, http.StatusOK, parsed, extra, true)
	if r["isError"] != true {
		t.Errorf("attachFailed: isError=%v want true", r["isError"])
	}
	r = mcpCallResult(body, http.StatusOK, parsed, nil, false)
	if _, has := r["isError"]; has {
		t.Errorf("attach ok: unexpected isError")
	}
	r = mcpCallResult([]byte(`{"ok":false}`), http.StatusForbidden, map[string]any{"ok": false}, nil, false)
	if r["isError"] != true {
		t.Errorf("cmd denied: isError=%v want true", r["isError"])
	}
}

// 修复 2：per-display 锁同屏串行、异屏互不阻塞。
func TestDisplayLockSerializes(t *testing.T) {
	if mcpDisplayLock("41") != mcpDisplayLock("41") {
		t.Fatalf("same display must share one mutex")
	}
	if mcpDisplayLock("41") == mcpDisplayLock("42") {
		t.Fatalf("different displays must not share a mutex")
	}
	mu := mcpDisplayLock("43")
	mu.Lock()
	done := make(chan struct{})
	go func() {
		m2 := mcpDisplayLock("43")
		m2.Lock()
		m2.Unlock()
		close(done)
	}()
	select {
	case <-done:
		t.Fatalf("second lock acquisition should block while first held")
	case <-time.After(100 * time.Millisecond):
	}
	mu.Unlock()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatalf("second lock acquisition should proceed after unlock")
	}
	// 并发临界区不交错：计数器在锁内自增，最终值必须精确。
	var wg sync.WaitGroup
	counter := 0
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			m := mcpDisplayLock("44")
			m.Lock()
			c := counter
			time.Sleep(time.Millisecond)
			counter = c + 1
			m.Unlock()
		}()
	}
	wg.Wait()
	if counter != 16 {
		t.Errorf("counter=%d want 16 (critical sections interleaved)", counter)
	}
}

// 多会话并行（2026-12-16）：open/closeall 的 session/priority 参数透传守护进程
// --session/--priority；非法会话名与越界优先级报错，不静默丢弃。
func TestSessionArgs(t *testing.T) {
	cases := []struct {
		tool    string
		args    map[string]any
		want    []string
		wantErr bool
	}{
		{"tartop_open_display", map[string]any{"session": "task-a"}, []string{"open", "--session", "task-a"}, false},
		{"tartop_open_display", map[string]any{"session": "task-a", "priority": 100.0}, []string{"open", "--session", "task-a", "--priority", "100"}, false},
		{"tartop_open_display", map[string]any{"dpi": 320.0, "session": "t2"}, []string{"open", "-", "-", "320", "--session", "t2"}, false},
		{"tartop_open_display", map[string]any{"session": "bad name!"}, nil, true},
		{"tartop_open_display", map[string]any{"session": ""}, []string{"open"}, false},
		{"tartop_open_display", map[string]any{"priority": 101.0}, nil, true},
		{"tartop_open_display", map[string]any{"priority": -100.0}, []string{"open", "--priority", "-100"}, false},
		{"tartop_close_all_displays", map[string]any{}, []string{"closeall"}, false},
		{"tartop_close_all_displays", map[string]any{"session": "task-a"}, []string{"closeall", "--session", "task-a"}, false},
		{"tartop_close_all_displays", map[string]any{"session": "a/b"}, nil, true},
	}
	for _, c := range cases {
		got, err := toolBuild(t, c.tool, c.args)
		if c.wantErr {
			if err == nil {
				t.Errorf("%s %v: want error, got argv %v", c.tool, c.args, got)
			}
			continue
		}
		if err != nil {
			t.Errorf("%s %v: unexpected error %v", c.tool, c.args, err)
			continue
		}
		if !reflect.DeepEqual(got, c.want) {
			t.Errorf("%s %v: got %v want %v", c.tool, c.args, got, c.want)
		}
	}
}
