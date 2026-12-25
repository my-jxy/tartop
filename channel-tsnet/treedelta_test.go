package main

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

const treeFixture = `{"status":"ok","display_id":7,"request_id":"r1","captured_at_ms":123,"node_count":2,"windows":[{"id":1,"type":1,"title":"标题 \"x\"","active":true,"focused":false,"root":{"class":"android.widget.FrameLayout","package":"com.example","bounds":[0,0,100,200],"visible":true,"children":[{"class":"android.widget.TextView","text":"你好\n世界","bounds":[0,0,50,20],"visible":true,"password":false,"children":[]},{"class":"android.widget.EditText","text":"","bounds":[0,20,50,40],"visible":true,"password":true,"editable":true,"children":[]}]}}]}`

// 与 tools/resident.py tree_content_hash 同一 fixture 的哈希向量：
// 两边规范编码口径漂移时此测试先红。
func TestTreeContentHashVector(t *testing.T) {
	flat, err := parseTreeDoc([]byte(treeFixture))
	if err != nil {
		t.Fatal(err)
	}
	const want = "5437b5507fe8c61c911ef18d10d7b42cc28ad1e9ea64735174ccd4448ceec3e2"
	if got := treeContentHash(flat); got != want {
		t.Fatalf("hash=%s want %s", got, want)
	}
}

func deltaEnv(t *testing.T, tok, session, name, doc, base string) map[string]any {
	t.Helper()
	data := treeDeltaResponse(tok, session, name, []byte(doc), base)
	if data == nil {
		t.Fatal("nil envelope")
	}
	var env map[string]any
	if err := json.Unmarshal(data, &env); err != nil {
		t.Fatal(err)
	}
	return env
}

func bigTree(texts ...string) string {
	var sb strings.Builder
	sb.WriteString(`{"status":"ok","display_id":7,"request_id":"r","windows":[{"id":1,"type":1,"title":"t","active":true,"focused":true,"root":{"class":"F","package":"com.example","bounds":[0,0,100,900],"visible":true,"children":[`)
	for i, tx := range texts {
		if i > 0 {
			sb.WriteString(",")
		}
		fmt.Fprintf(&sb, `{"class":"T","text":%q,"bounds":[0,%d,50,%d],"visible":true,"children":[]}`, tx, i*20, i*20+20)
	}
	sb.WriteString(`]}}]}`)
	return sb.String()
}

func TestTreeDeltaSequence(t *testing.T) {
	purgeTreeSnapshots("tree-7.json")
	texts := make([]string, 40)
	for i := range texts {
		texts[i] = fmt.Sprintf("条目-%d-稳定文案填充填充", i)
	}
	doc1 := bigTree(texts...)
	env := deltaEnv(t, "tok1", "s1", "tree-7.json", doc1, "")
	if env["kind"] != "full" {
		t.Fatalf("first kind=%v", env["kind"])
	}
	hash1 := env["hash"].(string)

	// 只变挥发字段 -> unchanged
	docVol := strings.Replace(doc1, `"request_id":"r"`, `"request_id":"r2"`, 1)
	env = deltaEnv(t, "tok1", "s1", "tree-7.json", docVol, hash1)
	if env["kind"] != "unchanged" || env["hash"] != hash1 {
		t.Fatalf("volatile-only kind=%v hash=%v", env["kind"], env["hash"])
	}

	// 小改动：改一个文本 + 删最后一个节点 -> delta，set/del 精确
	texts2 := append([]string{}, texts[:39]...)
	texts2[3] = "条目-3-已更新"
	doc2 := bigTree(texts2...)
	env = deltaEnv(t, "tok1", "s1", "tree-7.json", doc2, hash1)
	if env["kind"] != "delta" {
		t.Fatalf("small change kind=%v", env["kind"])
	}
	set := env["set"].(map[string]any)
	// 0/3 文本变、0 根 children 列表变（删了 0/39）
	if len(set) != 2 || set["0/3"] == nil || set["0"] == nil {
		t.Fatalf("set=%v", set)
	}
	del := env["del"].([]any)
	if len(del) != 1 || del[0] != "0/39" {
		t.Fatalf("del=%v", del)
	}
	hash2 := env["hash"].(string)

	// 基准对不上 -> full；别的会话/令牌无快照 -> full（隔离）
	if env = deltaEnv(t, "tok1", "s1", "tree-7.json", doc2, "deadbeef"); env["kind"] != "full" {
		t.Fatalf("bad base kind=%v", env["kind"])
	}
	if env = deltaEnv(t, "tok1", "s2", "tree-7.json", doc2, hash2); env["kind"] != "full" {
		t.Fatalf("other session kind=%v", env["kind"])
	}
	if env = deltaEnv(t, "tok2", "s1", "tree-7.json", doc2, hash2); env["kind"] != "full" {
		t.Fatalf("other token kind=%v", env["kind"])
	}

	// 敏感拒绝清理后：旧基准不再命中 -> full
	purgeTreeSnapshots("tree-7.json")
	if env = deltaEnv(t, "tok1", "s1", "tree-7.json", doc2, hash2); env["kind"] != "full" {
		t.Fatalf("after purge kind=%v", env["kind"])
	}
}

func TestTreeDeltaLargeChangeFallsBackFull(t *testing.T) {
	purgeTreeSnapshots("tree-9.json")
	texts := make([]string, 40)
	for i := range texts {
		texts[i] = fmt.Sprintf("旧文案-%d-填充填充填充", i)
	}
	env := deltaEnv(t, "tok1", "s1", "tree-9.json", bigTree(texts...), "")
	hash1 := env["hash"].(string)
	for i := range texts {
		texts[i] = fmt.Sprintf("全新文案-%d-填充填充填充", i)
	}
	env = deltaEnv(t, "tok1", "s1", "tree-9.json", bigTree(texts...), hash1)
	if env["kind"] != "full" {
		t.Fatalf("large change kind=%v, want full", env["kind"])
	}
}
