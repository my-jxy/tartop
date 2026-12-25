package main

// 控件树增量回传（提速③）：/file 拉 tree-<id>.json 时带 delta=1&base=<hash>
// &session=<名>，通道侧保留上一棵树快照（按令牌+会话+文件名隔离），只回
// 变化节点（增/改=set、删=del）+窗口/顶层元数据+新版本号与内容哈希；
// 客户端（tools/resident.py）本地合并还原全量 JSON 并校验哈希。
// 无变化回 unchanged（只带新挥发元数据），首次/版本对不上/快照失效/
// 增量不比全量小回 full。旧客户端不带 delta 参数，/file 行为原样。
//
// 节点标识：窗口序号+子节点下标路径（如 "0/2/1"）。无障碍树没有稳定
// 节点 id，路径是唯一可复现标识；插入/重排会让后续路径内容整体变化，
// diff 变大但合并结果仍与全量等价（大改动自动回 full 兜底）。
// 内容哈希排除挥发字段（request_id/captured_at*/capture_ms，每次读树
// 都变），否则 unchanged 永不命中；挥发字段随每个响应单独下发合并。

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

var treeVolatileKeys = map[string]bool{
	"request_id": true, "captured_at_ms": true,
	"captured_at_uptime_ms": true, "capture_ms": true,
}

const (
	treeDeltaMaxEntries  = 32
	treeDeltaMaxTotal    = 16 << 20 // 快照总上限 16MiB（按规范编码字节估）
	treeDeltaMaxSnapshot = 4 << 20  // 单快照上限，超了不缓存、恒回 full
	treeDeltaTTL         = 10 * time.Minute
)

// flatTree 是树文档的扁平形态：meta=顶层非 windows 字段（不含挥发），
// volatile=挥发字段，windows=窗口元数据（root 换成路径或 null），
// nodes=路径->节点字段（children 换成子路径列表）。
type flatTree struct {
	Meta     map[string]any            `json:"meta"`
	Volatile map[string]any            `json:"volatile"`
	Windows  []map[string]any          `json:"windows"`
	Nodes    map[string]map[string]any `json:"nodes"`
}

func flattenTree(doc map[string]any) (*flatTree, error) {
	wins, ok := doc["windows"].([]any)
	if !ok {
		return nil, fmt.Errorf("windows missing")
	}
	flat := &flatTree{
		Meta: map[string]any{}, Volatile: map[string]any{},
		Windows: []map[string]any{}, Nodes: map[string]map[string]any{},
	}
	for k, v := range doc {
		if k == "windows" {
			continue
		}
		if treeVolatileKeys[k] {
			flat.Volatile[k] = v
		} else {
			flat.Meta[k] = v
		}
	}
	for wi, wv := range wins {
		w, ok := wv.(map[string]any)
		if !ok {
			return nil, fmt.Errorf("window %d not object", wi)
		}
		wm := map[string]any{}
		for k, v := range w {
			if k != "root" {
				wm[k] = v
			}
		}
		if root, ok := w["root"].(map[string]any); ok {
			path := strconv.Itoa(wi)
			flattenNode(flat, path, root)
			wm["root"] = path
		} else {
			wm["root"] = nil
		}
		flat.Windows = append(flat.Windows, wm)
	}
	return flat, nil
}

func flattenNode(flat *flatTree, path string, node map[string]any) {
	rec := map[string]any{}
	for k, v := range node {
		if k != "children" {
			rec[k] = v
		}
	}
	childPaths := []any{}
	if children, ok := node["children"].([]any); ok {
		for ci, cv := range children {
			if child, ok := cv.(map[string]any); ok {
				cp := path + "/" + strconv.Itoa(ci)
				flattenNode(flat, cp, child)
				childPaths = append(childPaths, cp)
			}
		}
	}
	rec["children"] = childPaths
	flat.Nodes[path] = rec
}

// canonicalJSON 与 resident.py 的 canonical 逐字节同口径：键排序、
// 无空格、UTF-8 原样、数字保留原文（json.Number）。两边哈希才对得上。
func canonicalJSON(v any, buf *bytes.Buffer) {
	switch t := v.(type) {
	case nil:
		buf.WriteString("null")
	case bool:
		if t {
			buf.WriteString("true")
		} else {
			buf.WriteString("false")
		}
	case json.Number:
		// 规范化数字（1.0->1、1.50->1.5），与 resident.py 同口径
		if i, err := t.Int64(); err == nil {
			buf.WriteString(strconv.FormatInt(i, 10))
		} else if f, err := t.Float64(); err == nil {
			buf.WriteString(strconv.FormatFloat(f, 'g', -1, 64))
		} else {
			buf.WriteString(t.String())
		}
	case float64:
		buf.WriteString(strconv.FormatFloat(t, 'g', -1, 64))
	case string:
		writeCanonicalString(buf, t)
	case []any:
		buf.WriteByte('[')
		for i, e := range t {
			if i > 0 {
				buf.WriteByte(',')
			}
			canonicalJSON(e, buf)
		}
		buf.WriteByte(']')
	case map[string]any:
		keys := make([]string, 0, len(t))
		for k := range t {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		buf.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeCanonicalString(buf, k)
			buf.WriteByte(':')
			canonicalJSON(t[k], buf)
		}
		buf.WriteByte('}')
	default:
		// flatTree 的结构体字段经 map 转换后不会走到这里；兜底走标准编码
		data, _ := json.Marshal(t)
		buf.Write(data)
	}
}

func writeCanonicalString(buf *bytes.Buffer, s string) {
	buf.WriteByte('"')
	for _, r := range s {
		switch r {
		case '"':
			buf.WriteString(`\"`)
		case '\\':
			buf.WriteString(`\\`)
		case '\b':
			buf.WriteString(`\b`)
		case '\f':
			buf.WriteString(`\f`)
		case '\n':
			buf.WriteString(`\n`)
		case '\r':
			buf.WriteString(`\r`)
		case '\t':
			buf.WriteString(`\t`)
		default:
			if r < 0x20 {
				fmt.Fprintf(buf, `\u%04x`, r)
			} else {
				buf.WriteRune(r)
			}
		}
	}
	buf.WriteByte('"')
}

func flatToMap(flat *flatTree, includeVolatile bool) map[string]any {
	wins := make([]any, len(flat.Windows))
	for i, w := range flat.Windows {
		wins[i] = w
	}
	nodes := make(map[string]any, len(flat.Nodes))
	for p, rec := range flat.Nodes {
		nodes[p] = rec
	}
	m := map[string]any{"meta": flat.Meta, "windows": wins, "nodes": nodes}
	if includeVolatile {
		m["volatile"] = flat.Volatile
	}
	return m
}

// treeContentHash 内容哈希（不含挥发字段）：unchanged 判定与合并校验用。
func treeContentHash(flat *flatTree) string {
	var buf bytes.Buffer
	canonicalJSON(flatToMap(flat, false), &buf)
	sum := sha256.Sum256(buf.Bytes())
	return hex.EncodeToString(sum[:])
}

func flatSize(flat *flatTree) int {
	var buf bytes.Buffer
	canonicalJSON(flatToMap(flat, true), &buf)
	return buf.Len()
}

func parseTreeDoc(data []byte) (*flatTree, error) {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	var doc map[string]any
	if err := dec.Decode(&doc); err != nil {
		return nil, err
	}
	return flattenTree(doc)
}

type treeSnapshot struct {
	hash    string
	version uint64
	flat    *flatTree
	size    int
	at      time.Time
}

var (
	treeSnapMu    sync.Mutex
	treeSnapshots = map[string]*treeSnapshot{}
	treeSnapSeq   uint64
)

// purgeTreeSnapshots 敏感拒绝/产物清理时清掉该树文件全部快照：
// 拒绝后不留可增量比对的旧树，也不让下一次请求拿旧快照拼新内容。
func purgeTreeSnapshots(name string) {
	treeSnapMu.Lock()
	defer treeSnapMu.Unlock()
	suffix := "|" + name
	for k := range treeSnapshots {
		if strings.HasSuffix(k, suffix) {
			delete(treeSnapshots, k)
		}
	}
}

func storeTreeSnapshot(key string, flat *flatTree, hash string) uint64 {
	size := flatSize(flat)
	treeSnapMu.Lock()
	defer treeSnapMu.Unlock()
	if size > treeDeltaMaxSnapshot {
		delete(treeSnapshots, key)
		treeSnapSeq++
		return treeSnapSeq
	}
	now := time.Now()
	// 清过期 + 总量/条数上限时淘汰最旧
	total := size
	for k, s := range treeSnapshots {
		if k == key {
			continue
		}
		if now.Sub(s.at) > treeDeltaTTL {
			delete(treeSnapshots, k)
			continue
		}
		total += s.size
	}
	for len(treeSnapshots) >= treeDeltaMaxEntries || total > treeDeltaMaxTotal {
		oldestKey, varOldest := "", time.Time{}
		for k, s := range treeSnapshots {
			if k == key {
				continue
			}
			if oldestKey == "" || s.at.Before(varOldest) {
				oldestKey, varOldest = k, s.at
			}
		}
		if oldestKey == "" {
			break
		}
		total -= treeSnapshots[oldestKey].size
		delete(treeSnapshots, oldestKey)
	}
	treeSnapSeq++
	treeSnapshots[key] = &treeSnapshot{
		hash: hash, version: treeSnapSeq, flat: flat, size: size, at: now,
	}
	return treeSnapSeq
}

// treeDeltaResponse 生成增量信封。baseHash 与快照对不上/无快照回 full；
// 内容没变回 unchanged；增量编码不比全量小 10% 以上也回 full。
func treeDeltaResponse(tokID, session, name string, data []byte, baseHash string) []byte {
	flat, err := parseTreeDoc(data)
	if err != nil {
		return nil // 解析不了就让调用方回原始全量，不硬凑
	}
	hash := treeContentHash(flat)
	key := tokID + "|" + session + "|" + name
	treeSnapMu.Lock()
	snap := treeSnapshots[key]
	treeSnapMu.Unlock()
	version := storeTreeSnapshot(key, flat, hash)
	wins := make([]any, len(flat.Windows))
	for i, w := range flat.Windows {
		wins[i] = w
	}
	env := map[string]any{
		"_tartop_tree_delta": 1,
		"version":            version,
		"hash":               hash,
		"meta":               flat.Meta,
		"volatile":           flat.Volatile,
		"windows":            wins,
	}
	fullEnv := func() []byte {
		env["kind"] = "full"
		nodes := make(map[string]any, len(flat.Nodes))
		for p, rec := range flat.Nodes {
			nodes[p] = rec
		}
		env["nodes"] = nodes
		var buf bytes.Buffer
		canonicalJSON(env, &buf)
		return buf.Bytes()
	}
	if baseHash == "" || snap == nil || snap.hash != baseHash {
		return fullEnv()
	}
	if snap.hash == hash {
		env["kind"] = "unchanged"
		env["base_hash"] = baseHash
		var buf bytes.Buffer
		canonicalJSON(env, &buf)
		return buf.Bytes()
	}
	set := map[string]any{}
	for path, rec := range flat.Nodes {
		old, ok := snap.flat.Nodes[path]
		if !ok || !canonicalEqual(old, rec) {
			set[path] = rec
		}
	}
	del := []any{}
	for path := range snap.flat.Nodes {
		if _, ok := flat.Nodes[path]; !ok {
			del = append(del, path)
		}
	}
	sort.Slice(del, func(i, j int) bool { return del[i].(string) < del[j].(string) })
	env["kind"] = "delta"
	env["base_hash"] = baseHash
	env["set"] = set
	env["del"] = del
	var buf bytes.Buffer
	canonicalJSON(env, &buf)
	if buf.Len()*10 >= len(data)*9 {
		return fullEnv()
	}
	return buf.Bytes()
}

func canonicalEqual(a, b map[string]any) bool {
	var ba, bb bytes.Buffer
	canonicalJSON(a, &ba)
	canonicalJSON(b, &bb)
	return bytes.Equal(ba.Bytes(), bb.Bytes())
}
