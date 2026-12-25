package main

// 二进制帧协议（提速第二轮②）：截图字节与注入命令走同一条 keep-alive
// 长连接，免 shot 后再 /file 二次往返、免 resident 内 base64 膨胀。
//
// 形态：POST /bin，鉴权与 /cmd 完全相同（Bearer 令牌、暂停 403）。
// 请求体是一个 CMD 帧，响应体是帧序列 META -> DATA* -> END。
// 执行全部复用 runCmd（令牌分级、敏感禁区、暂停、执行后复核同一管线），
// 截图产物再经 readChannelFile 复核（归属/前台敏感）后才发 DATA 帧；
// 任一拒绝只回 META（status 非 200 或 body ok=false），不带任何数据帧。
// 本端点只开放截图与注入类命令，不成为绕过路径；旧 /cmd、/file 保留。
//
// 帧格式（12 字节头，大端）：
//   [0:2] magic "TB"  [2] version=1  [3] type  [4] flags  [5] reserved=0
//   [6:10] seq uint32  [10:12] ... 见下：实际布局为
//   magic(2) ver(1) type(1) flags(1) reserved(1) seq(4) len(4) = 14 字节。
// type: 1=CMD（请求，payload=JSON {"argv":[...]}）
//       2=META（响应首帧，payload=JSON {status,body,contentType,bytes,unchanged}）
//       3=DATA（截图字节分片，单帧 <=64KiB）
//       4=END（响应尾帧，payload=JSON {bytes}，与 DATA 总长对账）
// 上限：CMD payload <=64KiB，单帧 payload <=1MiB，DATA 总长 <=64MiB。
// 畸形帧（magic/ver/type/len 不合）在执行前拒绝，不产生任何命令副作用。

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
)

const (
	binMagic0    = 'T'
	binMagic1    = 'B'
	binVersion   = 1
	binHeaderLen = 14

	binFrameCmd  = 1
	binFrameMeta = 2
	binFrameData = 3
	binFrameEnd  = 4

	binMaxCmdPayload = 64 * 1024
	binMaxFrameLen   = 1024 * 1024
	binMaxDataTotal  = 64 * 1024 * 1024
	binDataChunk     = 64 * 1024
)

// 只开放截图 + 注入 + ping（心跳/探活）；其余命令继续走 /cmd。
var binAllowlist = map[string]bool{
	"ping": true,
	"shot": true, "shotjpg": true, "shotfull": true,
	"tap": true, "swipe": true, "type": true, "key": true,
}

type binFrame struct {
	Type    byte
	Flags   byte
	Seq     uint32
	Payload []byte
}

func writeBinFrame(w io.Writer, f binFrame) error {
	if len(f.Payload) > binMaxFrameLen {
		return fmt.Errorf("frame payload too large: %d", len(f.Payload))
	}
	var hdr [binHeaderLen]byte
	hdr[0] = binMagic0
	hdr[1] = binMagic1
	hdr[2] = binVersion
	hdr[3] = f.Type
	hdr[4] = f.Flags
	// hdr[5] reserved = 0
	binary.BigEndian.PutUint32(hdr[6:10], f.Seq)
	binary.BigEndian.PutUint32(hdr[10:14], uint32(len(f.Payload)))
	if _, err := w.Write(hdr[:]); err != nil {
		return err
	}
	if len(f.Payload) > 0 {
		_, err := w.Write(f.Payload)
		return err
	}
	return nil
}

var errBinMalformed = errors.New("malformed bin frame")

func readBinFrame(r io.Reader, maxPayload int) (binFrame, error) {
	var hdr [binHeaderLen]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return binFrame{}, err
	}
	if hdr[0] != binMagic0 || hdr[1] != binMagic1 || hdr[2] != binVersion {
		return binFrame{}, errBinMalformed
	}
	n := binary.BigEndian.Uint32(hdr[10:14])
	if n > uint32(maxPayload) || n > binMaxFrameLen {
		return binFrame{}, errBinMalformed
	}
	f := binFrame{Type: hdr[3], Flags: hdr[4], Seq: binary.BigEndian.Uint32(hdr[6:10])}
	if n > 0 {
		f.Payload = make([]byte, n)
		if _, err := io.ReadFull(r, f.Payload); err != nil {
			return binFrame{}, err
		}
	}
	return f, nil
}

type binMeta struct {
	Status      int    `json:"status"`
	Body        string `json:"body"`
	ContentType string `json:"contentType,omitempty"`
	Bytes       int    `json:"bytes,omitempty"`
	Unchanged   bool   `json:"unchanged,omitempty"`
}

// handleBin 见文件头。鉴权失败/畸形帧回普通 JSON 错误（非帧），
// 客户端据此判定「明确拒绝、不回退」；进入执行后一律 200 + 帧序列，
// 真实状态在 META.status / META.body 里，与 /cmd 口径一致。
func handleBin(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusMethodNotAllowed)
		fmt.Fprintln(w, `{"ok":false,"error":"POST only"}`)
		return
	}
	tok := authenticate(w, r)
	if tok == nil {
		recordActivity("bin", "未配对请求被拒", nil, http.StatusUnauthorized)
		return
	}
	frame, err := readBinFrame(io.LimitReader(r.Body, binHeaderLen+binMaxCmdPayload+1), binMaxCmdPayload)
	if err != nil || frame.Type != binFrameCmd {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusBadRequest)
		fmt.Fprintln(w, `{"ok":false,"error":"bad bin frame"}`)
		return
	}
	var req struct {
		Argv []string `json:"argv"`
	}
	if err := json.Unmarshal(frame.Payload, &req); err != nil || len(req.Argv) == 0 {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusBadRequest)
		fmt.Fprintln(w, `{"ok":false,"error":"argv required"}`)
		return
	}

	meta := binMeta{}
	var data []byte
	if !binAllowlist[req.Argv[0]] {
		meta.Status = http.StatusForbidden
		meta.Body = fmt.Sprintf(`{"ok":false,"error":"command not allowed on /bin: %s"}`, req.Argv[0])
	} else {
		body, status := runCmd(tok, req.Argv)
		meta.Status = status
		meta.Body = strings.TrimRight(string(body), "\n")
		// 截图成功才附数据帧：产物经 readChannelFile 全套复核
		// （归属登记、令牌归属、主屏拒绝、前台敏感），复核不过只回 META。
		if isShotCmd(req.Argv[0]) && status == http.StatusOK && len(req.Argv) >= 2 {
			var out struct {
				OK        bool `json:"ok"`
				Unchanged bool `json:"unchanged"`
			}
			_ = json.Unmarshal(body, &out)
			if out.OK && out.Unchanged {
				// 画面未变：不重发字节，客户端复用本地图（本地没有再走 /file）
				meta.Unchanged = true
			} else if out.OK {
				ext := ".jpg"
				if req.Argv[0] == "shotfull" {
					ext = ".png"
				}
				name := "shot-" + req.Argv[1] + ext
				d, ct, st, errB := readChannelFile(tok, name)
				if st != http.StatusOK {
					meta.Status = st
					meta.Body = string(errB)
				} else if len(d) > binMaxDataTotal {
					meta.Status = http.StatusRequestEntityTooLarge
					meta.Body = `{"ok":false,"error":"screenshot too large for /bin, use /file"}`
				} else {
					data = d
					meta.ContentType = ct
					meta.Bytes = len(d)
				}
			}
		}
	}

	w.Header().Set("Content-Type", "application/octet-stream")
	w.WriteHeader(http.StatusOK)
	flusher, _ := w.(http.Flusher)
	seq := frame.Seq
	metaJSON, _ := json.Marshal(meta)
	if err := writeBinFrame(w, binFrame{Type: binFrameMeta, Seq: seq, Payload: metaJSON}); err != nil {
		return
	}
	if flusher != nil {
		flusher.Flush()
	}
	sent := 0
	for sent < len(data) {
		end := sent + binDataChunk
		if end > len(data) {
			end = len(data)
		}
		if err := writeBinFrame(w, binFrame{Type: binFrameData, Seq: seq, Payload: data[sent:end]}); err != nil {
			return
		}
		sent = end
		if flusher != nil {
			flusher.Flush()
		}
	}
	endJSON, _ := json.Marshal(map[string]int{"bytes": sent})
	_ = writeBinFrame(w, binFrame{Type: binFrameEnd, Seq: seq, Payload: endJSON})
	if flusher != nil {
		flusher.Flush()
	}
	recordActivity("bin", activityDetail(req.Argv)+" ("+strconv.Itoa(sent)+"B)", tok, meta.Status)
}

func isShotCmd(cmd string) bool {
	return cmd == "shot" || cmd == "shotjpg" || cmd == "shotfull"
}
