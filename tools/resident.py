#!/usr/bin/env python3
"""挞控电脑侧常驻长连接客户端。

背景:phone.sh 每条命令都新起 adb shell + 远端 pm path + app_process
一次性客户端,冷启动约 330ms 占端到端大头。本进程常驻在电脑侧,持有到
手机无电脑通道 /cmd 的 HTTP keep-alive 长连接;phone.sh 经本地 Unix
socket 把命令交给它转发,省掉每次的 adb/app_process 冷启动。

安全口径不变:鉴权、令牌分级、敏感禁区、暂停、限额仍全部由手机通道
HTTP 层执行,本进程只转发,不绕过、不缓存命令产物(tree/shot 文件经
/file 透传落本地,不在本进程留存)。令牌只从 0600 权限文件读,不进
日志与进程参数。

回退口径(防重复执行):
- 命令还没发出去就失败(未配置、常驻拉不起、连不上通道):退出码 10,
  phone.sh 可安全回退旧 adb 路径。
- 命令已发出但没拿到响应(超时/连接中断):退出码 11,不回退——命令
  可能已在手机上执行,回退重发会让 tap/type 执行两次。
- 通道给了明确响应(含 401/403/404 等拒绝):原样打印响应体,退出码 0,
  不回退(回退 adb 会绕过通道的敏感/暂停拒绝)。

二进制帧(提速②):截图与注入命令优先走通道 POST /bin 长度前缀帧,
截图字节随响应直传、由常驻进程直接落本地文件,免 shot 后 /file 二次
往返与 base64 膨胀;旧通道无 /bin(404,命令未执行)时内部回退
/cmd + /file,守卫口径不变。TARTOP_BINARY=0 时 phone.sh 不走二进制。

控件树增量(提速③):拉 tree-<id>.json 时带上次内容哈希,通道只回
变化节点,本进程内存保留合并基准(按文件+会话隔离,不落盘),合并
还原全量 JSON 直写本地并校验哈希;无变化回 unchanged,基准对不上/
旧通道回全量。TARTOP_TREE_DELTA=0 关增量。敏感拒绝时清本地基准。

用法:
  resident.py start|stop|status
  resident.py call [--session S] [--priority N] [--class C] [--pid PID]
                   [--binary [--out 本地路径]] -- <argv...>
  resident.py fetch <tree-N.json|shot-N.jpg> <本地路径>
  resident.py serve            (内部:start 拉起的常驻进程本体)

配置(环境变量优先,其次状态目录文件):
  TARTOP_CHANNEL_URL   通道地址,如 http://100.x.y.z:端口
                       (或 $STATE_DIR/channel-url 文件)
  TARTOP_TOKEN_FILE    令牌文件路径,权限必须 0600
                       (或 $STATE_DIR/channel-token)
  TARTOP_RESIDENT=0    禁用常驻,phone.sh 全走旧 adb 路径
  TARTOP_RESIDENT_AUTOSTART=0  不自动拉起(默认自动)
  TARTOP_RESIDENT_HEARTBEAT    心跳间隔秒,默认 60(拉长省电/省流量)
  TARTOP_RESIDENT_IDLE         空闲自动退出秒,默认 600,0=不退出
状态目录:$XDG_STATE_HOME/tartop(缺省 ~/.local/state/tartop),
可用 TARTOP_STATE_DIR 覆盖。
"""
# 薄客户端每次调用都新起解释器,重模块一律懒加载(只常驻本体/拉起时 import),
# 否则 import 成本会吃掉长连接省下的大半冷启动。
import json
import os
import re
import socket
import sys
import time

EXIT_OK = 0
EXIT_FALLBACK = 10   # 未发送,可回退旧路径
EXIT_UNCERTAIN = 11  # 已发送无响应,不可回退
EXIT_BUSY = 3        # 会话忙,与 phone.sh 口径一致
EXIT_USAGE = 2

# 与 channel-tsnet cmdAllowlist 对齐:stop/record/recipe 不经通道。
CMD_ALLOWLIST = {
    "ping", "open", "close", "closeall", "launch", "tree", "shot",
    "shotjpg", "shotfull", "tap", "swipe", "type", "key", "top",
    "waitfor", "island", "pulse", "shrink",
}
SESSION_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
MAX_LINE = 64 * 1024 * 1024

# 二进制帧协议(与 channel-tsnet/binproto.go 对齐):
# 头 14 字节大端 magic"TB" ver type flags reserved seq(4) len(4);
# type 1=CMD 2=META 3=DATA 4=END。只开放截图+注入+ping。
BIN_ALLOWLIST = {"ping", "shot", "shotjpg", "shotfull",
                 "tap", "swipe", "type", "key"}
BIN_HEADER_LEN = 14
BIN_MAX_FRAME = 1024 * 1024
BIN_MAX_DATA = 64 * 1024 * 1024


def bin_encode(ftype, seq, payload):
    import struct
    return (struct.pack(">2sBBBBII", b"TB", 1, ftype, 0, 0, seq,
                        len(payload)) + payload)


def bin_decode_header(hdr):
    """校验帧头,返回 (type, seq, payload_len);畸形抛 ValueError。"""
    import struct
    if len(hdr) != BIN_HEADER_LEN:
        raise ValueError("帧头不完整")
    magic, ver, ftype, _flags, _res, seq, n = struct.unpack(
        ">2sBBBBII", hdr)
    if magic != b"TB" or ver != 1 or ftype not in (1, 2, 3, 4):
        raise ValueError("畸形帧头")
    if n > BIN_MAX_FRAME:
        raise ValueError("帧超限")
    return ftype, seq, n


def state_dir():
    d = os.environ.get("TARTOP_STATE_DIR")
    if d:
        return d
    base = os.environ.get("XDG_STATE_HOME") or os.path.expanduser("~/.local/state")
    return os.path.join(base, "tartop")


def sock_path(sd=None):
    return os.path.join(sd or state_dir(), "resident.sock")


def meta_path(sd=None):
    return os.path.join(sd or state_dir(), "resident.json")


def load_config(sd=None):
    """返回 (url, token_file) 或 (None, 原因)。只查存在性,不读令牌内容。"""
    sd = sd or state_dir()
    url = os.environ.get("TARTOP_CHANNEL_URL", "").strip()
    if not url:
        p = os.path.join(sd, "channel-url")
        if os.path.isfile(p):
            with open(p, encoding="utf-8") as f:
                url = f.read().strip()
    token_file = os.environ.get("TARTOP_TOKEN_FILE", "").strip()
    if not token_file:
        p = os.path.join(sd, "channel-token")
        if os.path.isfile(p):
            token_file = p
    if not url:
        return None, "未配置通道地址(TARTOP_CHANNEL_URL 或 channel-url 文件)"
    if not token_file:
        return None, "未配置令牌文件(TARTOP_TOKEN_FILE 或 channel-token 文件)"
    return (url, token_file), None


def read_token(token_file):
    """读令牌并强制 0600:权限过宽直接拒绝,避免令牌被同机其他用户读走。"""
    st = os.stat(token_file)
    if st.st_mode & 0o077:
        raise PermissionError(
            f"令牌文件权限过宽({oct(st.st_mode & 0o777)}),须 chmod 600: {token_file}")
    with open(token_file, encoding="utf-8") as f:
        tok = f.read().strip()
    if not tok:
        raise ValueError(f"令牌文件为空: {token_file}")
    return tok


class TransportError(Exception):
    def __init__(self, msg, sent):
        super().__init__(msg)
        self.sent = sent  # True=请求可能已到达通道,不可回退重发


class Channel:
    """到手机通道的持久 HTTP 连接(keep-alive),断线按口径分类报错。"""

    def __init__(self, url, token):
        import http.client
        import threading
        import urllib.parse
        self._http = http.client
        u = urllib.parse.urlsplit(url)
        if u.scheme not in ("http", "https") or not u.hostname:
            raise ValueError(f"通道地址不合法: {url}")
        self.scheme = u.scheme
        self.host = u.hostname
        self.port = u.port or (443 if u.scheme == "https" else 80)
        self.base = u.path.rstrip("/")
        self.token = token
        self.conn = None
        self.lock = threading.Lock()  # noqa: F821 (上方懒加载)
        self.connect_count = 0
        self.bin_seq = 0

    def _connect(self, timeout):
        cls = (self._http.HTTPSConnection if self.scheme == "https"
               else self._http.HTTPConnection)
        conn = cls(self.host, self.port, timeout=timeout)
        try:
            conn.connect()
        except OSError as e:
            raise TransportError(f"连不上通道 {self.host}:{self.port}: {e}", sent=False)
        # TCP keepalive:长连接空闲时探活,间隔拉长省电;NODELAY 防小包
        # 请求被 Nagle+延迟 ACK 拖 ~40ms
        try:
            conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            conn.sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            if hasattr(socket, "TCP_KEEPIDLE"):
                conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPIDLE, 120)
                conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, 60)
                conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPCNT, 3)
        except OSError:
            pass
        self.conn = conn
        self.connect_count += 1

    def close(self):
        if self.conn is not None:
            try:
                self.conn.close()
            except Exception:
                pass
            self.conn = None

    def request(self, method, path, body=None, timeout=30, idempotent=False):
        """返回 (status, bytes)。失败抛 TransportError(sent 标记是否可能已送达)。
        幂等请求(文件拉取/心跳 ping)遇陈旧连接断开可重连重试一次;
        命令请求不重试,防重复执行。"""
        with self.lock:
            for attempt in (0, 1):
                if self.conn is None:
                    self._connect(timeout)
                headers = {"Authorization": "Bearer " + self.token,
                           "Connection": "keep-alive"}
                payload = None
                if body is not None:
                    payload = json.dumps(body).encode()
                    headers["Content-Type"] = "application/json"
                try:
                    self.conn.timeout = timeout
                    if self.conn.sock is not None:
                        self.conn.sock.settimeout(timeout)
                    self.conn.request(method, self.base + path, payload, headers)
                    resp = self.conn.getresponse()
                    data = resp.read()
                except (OSError, self._http.HTTPException) as e:
                    self.close()
                    if idempotent and attempt == 0:
                        continue
                    # 新连接上发送失败也可能已送达(请求已写出、响应丢失),
                    # 一律按已发送处理;只有 connect 阶段失败才是未发送。
                    raise TransportError(f"通道请求失败: {e}", sent=True)
                if resp.will_close:
                    self.close()
                return resp.status, data
            raise TransportError("通道请求失败", sent=True)  # 不可达

    def request_bin(self, argv, timeout=40):
        """POST /bin 一帧命令,返回 (meta dict, data bytes)。
        旧通道无 /bin 回 404:抛 BinUnsupported(命令确定未执行,可回退
        /cmd)。鉴权/暂停等明确拒绝回非帧 JSON:折成 meta(status=HTTP码,
        body=原文)透传,不回退。发送后失败一律 sent=True 不重试。"""
        with self.lock:
            if self.conn is None:
                self._connect(timeout)  # connect 失败 sent=False
            self.bin_seq = (self.bin_seq + 1) & 0xFFFFFFFF
            seq = self.bin_seq
            payload = bin_encode(1, seq, json.dumps(
                {"argv": argv}, ensure_ascii=False).encode())
            headers = {"Authorization": "Bearer " + self.token,
                       "Connection": "keep-alive",
                       "Content-Type": "application/octet-stream"}
            try:
                self.conn.timeout = timeout
                if self.conn.sock is not None:
                    self.conn.sock.settimeout(timeout)
                self.conn.request("POST", self.base + "/bin", payload, headers)
                resp = self.conn.getresponse()
                if resp.status == 404:
                    resp.read()
                    if resp.will_close:
                        self.close()
                    raise BinUnsupported("通道无 /bin 端点")
                if resp.status != 200:
                    data = resp.read()
                    if resp.will_close:
                        self.close()
                    return ({"status": resp.status,
                             "body": data.decode("utf-8", "replace").strip()},
                            b"")
                meta, data = self._read_bin_response(resp, seq)
                # 读到响应尾(chunked 终止符)才能复用 keep-alive 连接
                if resp.read():
                    raise ValueError("END 帧后有多余字节")
                if resp.will_close:
                    self.close()
                return meta, data
            except BinUnsupported:
                raise
            except Exception as e:
                self.close()
                raise TransportError(f"二进制通道请求失败: {e}", sent=True)

    @staticmethod
    def _read_exact(resp, n):
        buf = b""
        while len(buf) < n:
            chunk = resp.read(n - len(buf))
            if not chunk:
                raise ConnectionError("响应帧截断")
            buf += chunk
        return buf

    def _read_bin_response(self, resp, seq):
        meta = None
        chunks = []
        total = 0
        while True:
            ftype, fseq, n = bin_decode_header(
                self._read_exact(resp, BIN_HEADER_LEN))
            if fseq != seq:
                raise ValueError("帧 seq 不符")
            payload = self._read_exact(resp, n) if n else b""
            if ftype == 2 and meta is None and not chunks:
                meta = json.loads(payload.decode())
            elif ftype == 3 and meta is not None:
                total += len(payload)
                if total > BIN_MAX_DATA:
                    raise ValueError("数据帧总长超限")
                chunks.append(payload)
            elif ftype == 4 and meta is not None:
                end = json.loads(payload.decode() or b"{}")
                if end.get("bytes") != total:
                    raise ValueError("END 字节数对账不符")
                if meta.get("bytes") not in (None, 0, total):
                    raise ValueError("META 字节数对账不符")
                return meta, b"".join(chunks)
            else:
                raise ValueError(f"帧序不合法 type={ftype}")


class BinUnsupported(Exception):
    """旧通道无 /bin:命令未执行,可安全回退 /cmd + /file。"""


def cmd_timeout(argv):
    """与 channel-tsnet cmdTimeout 同口径再加余量,防薄客户端先超时误判。"""
    if not argv:
        return 35
    c = argv[0]
    if c in ("shot", "shotjpg", "shotfull", "shrink"):
        return 40
    if c == "waitfor" and len(argv) > 3:
        try:
            ms = max(0, min(300_000, int(argv[3])))
            return ms / 1000 + 25
        except ValueError:
            return 35
    return 30


def prepare_argv(argv, session, priority):
    """phone.sh 命令面 -> 通道 argv:
    - type 的文字 phone.sh 已转 Base64 单 token,通道协议要 b64: 前缀直通,
      否则会被当原始文本二次编码。
    - 会话/优先级按守护进程协议追加 --session/--priority(MCP 同口径)。"""
    out = list(argv)
    if out and out[0] == "type" and len(out) >= 3 and not out[2].startswith("b64:"):
        out[2] = "b64:" + out[2]
    if session:
        out += ["--session", session]
    if priority is not None:
        out += ["--priority", str(priority)]
    return out


# ---------- 控件树增量回传(提速③,与 channel-tsnet/treedelta.go 同协议) ----------
# 通道侧保留上一棵树快照,只回变化节点;本进程内存保留合并基准
# (按文件名+会话隔离,不落盘),合并还原全量 JSON 并校验内容哈希。
# 节点标识=窗口序号+子下标路径;内容哈希排除挥发字段
# (request_id/captured_at*/capture_ms)。合并/校验失败回退拉全量信封。

TREE_VOLATILE_KEYS = {"request_id", "captured_at_ms",
                      "captured_at_uptime_ms", "capture_ms"}
TREE_SNAP_MAX_ENTRIES = 16


def tree_canonical(v):
    """规范编码:键排序/无空格/UTF-8 原样/数字规范化,与 Go 侧逐字节一致。
    快路径走 json.dumps(C 实现);含浮点时回退逐项编码做数字规范化
    (控件树字段基本是整数/字符串/布尔,浮点罕见)。"""
    s = json.dumps(v, sort_keys=True, ensure_ascii=False,
                   separators=(",", ":"))
    if not re.search(r"[:,\[]-?\d+\.\d|[:,\[]-?\d+[eE]", s):
        return s
    return _tree_canonical_slow(v)


def _tree_canonical_slow(v):
    if v is None:
        return "null"
    if v is True:
        return "true"
    if v is False:
        return "false"
    if isinstance(v, int):
        return str(v)
    if isinstance(v, float):
        return str(int(v)) if v == int(v) and abs(v) < 1e15 else repr(v)
    if isinstance(v, str):
        return json.dumps(v, ensure_ascii=False)
    if isinstance(v, list):
        return "[" + ",".join(_tree_canonical_slow(e) for e in v) + "]"
    if isinstance(v, dict):
        return "{" + ",".join(
            json.dumps(k, ensure_ascii=False) + ":" + _tree_canonical_slow(v[k])
            for k in sorted(v)) + "}"
    raise TypeError(f"不可规范编码: {type(v)}")


def tree_flatten(doc):
    wins = doc.get("windows")
    if not isinstance(wins, list):
        raise ValueError("windows missing")
    flat = {"meta": {}, "volatile": {}, "windows": [], "nodes": {}}
    for k, v in doc.items():
        if k == "windows":
            continue
        flat["volatile" if k in TREE_VOLATILE_KEYS else "meta"][k] = v
    for wi, w in enumerate(wins):
        wm = {k: v for k, v in w.items() if k != "root"}
        root = w.get("root")
        if isinstance(root, dict):
            _flatten_node(flat, str(wi), root)
            wm["root"] = str(wi)
        else:
            wm["root"] = None
        flat["windows"].append(wm)
    return flat


def _flatten_node(flat, path, node):
    rec = {k: v for k, v in node.items() if k != "children"}
    child_paths = []
    for ci, child in enumerate(node.get("children") or []):
        if isinstance(child, dict):
            cp = f"{path}/{ci}"
            _flatten_node(flat, cp, child)
            child_paths.append(cp)
    rec["children"] = child_paths
    flat["nodes"][path] = rec


def tree_unflatten(flat):
    def build(path):
        rec = flat["nodes"][path]
        node = {k: v for k, v in rec.items() if k != "children"}
        node["children"] = [build(cp) for cp in rec.get("children") or []]
        return node
    doc = dict(flat["meta"])
    doc.update(flat["volatile"])
    doc["windows"] = []
    for wm in flat["windows"]:
        w = {k: v for k, v in wm.items() if k != "root"}
        w["root"] = build(wm["root"]) if wm.get("root") else None
        doc["windows"].append(w)
    return doc


def tree_content_hash(flat):
    import hashlib
    body = {k: flat[k] for k in ("meta", "windows", "nodes")}
    return hashlib.sha256(tree_canonical(body).encode()).hexdigest()


def tree_apply_envelope(base_flat, env, base_hash=None):
    """把 full/delta/unchanged 信封应用到基准扁平树,返回新扁平树。
    校验:delta/unchanged 的 base_hash 必须等于基准哈希,合并后哈希
    必须等于信封 hash;任一不符抛 ValueError(调用方回退全量)。"""
    kind = env.get("kind")
    if kind == "full":
        flat = {"meta": env["meta"], "volatile": env["volatile"],
                "windows": env["windows"], "nodes": env["nodes"]}
    elif kind in ("delta", "unchanged"):
        if base_flat is None or (base_hash or tree_content_hash(base_flat)) \
                != env.get("base_hash"):
            raise ValueError("增量基准对不上")
        nodes = dict(base_flat["nodes"])
        if kind == "delta":
            for p in env.get("del") or []:
                nodes.pop(p, None)
            nodes.update(env.get("set") or {})
        flat = {"meta": env["meta"], "volatile": env["volatile"],
                "windows": env["windows"], "nodes": nodes}
    else:
        raise ValueError(f"未知信封 kind: {kind}")
    if tree_content_hash(flat) != env.get("hash"):
        raise ValueError("合并后哈希不符")
    return flat


# ---------- 会话注册表(与 phone.sh sess() 同格式,常驻侧做 touch/acquire) ----------

class SessionRegistry:
    def __init__(self, sd):
        self.dir = os.path.join(sd, "sessions")
        os.makedirs(self.dir, exist_ok=True)

    def _load_all(self):
        out = {}
        for f in os.listdir(self.dir):
            if f.endswith(".json"):
                try:
                    with open(os.path.join(self.dir, f), encoding="utf-8") as fh:
                        out[f[:-5]] = json.load(fh)
                except Exception:
                    pass
        return out

    def _save(self, s):
        import tempfile
        fd, tmp = tempfile.mkstemp(dir=self.dir, prefix=s["name"] + ".", suffix=".tmp")
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(s, f)
        os.rename(tmp, os.path.join(self.dir, s["name"] + ".json"))

    @staticmethod
    def _alive(pid):
        try:
            os.kill(int(pid), 0)
            return True
        except Exception:
            return False

    def _prune(self, all_s, keep, now):
        for n, s in list(all_s.items()):
            if n == keep:
                continue
            hb = now - s.get("heartbeat", 0)
            if hb > 600 or (not self._alive(s.get("pid", -1)) and hb > 120):
                try:
                    os.remove(os.path.join(self.dir, n + ".json"))
                except OSError:
                    pass
                del all_s[n]
        return all_s

    def touch_or_acquire(self, name, cls, prio, pid, wait_s=30):
        """返回 True=可继续,False=会话忙。语义对齐 phone.sh:
        已有本会话只刷心跳;没有则按 parallel/exclusive 规则占位等待。"""
        if not SESSION_RE.match(name or ""):
            return True  # 无会话名不占位(与守护进程空名共享会话一致)
        import fcntl
        lock_f = open(os.path.join(self.dir, ".registry.lock"), "a+")
        try:
            deadline = time.time() + wait_s
            while True:
                fcntl.flock(lock_f, fcntl.LOCK_EX)
                try:
                    now = time.time()
                    all_s = self._prune(self._load_all(), name, now)
                    if name in all_s:
                        # 心跳写盘节流:30s 内不重复落盘(判僵尸线是
                        # 600s/120s,节流不影响),省每条命令一次文件写
                        if now - all_s[name].get("heartbeat", 0) >= 30:
                            all_s[name]["heartbeat"] = now
                            self._save(all_s[name])
                        return True
                    others = {n: s for n, s in all_s.items() if n != name}
                    exc_other = any(s.get("class") == "exclusive"
                                    for s in others.values())
                    ok = (not others) if cls == "exclusive" else (not exc_other)
                    if ok:
                        self._save({"name": name, "started": now, "displays": [],
                                    "class": cls, "pid": pid, "priority": prio,
                                    "heartbeat": now})
                        return True
                finally:
                    fcntl.flock(lock_f, fcntl.LOCK_UN)
                if time.time() >= deadline:
                    return False
                time.sleep(0.5)
        finally:
            lock_f.close()


# ---------- 常驻进程本体 ----------

class Resident:
    def __init__(self, sd, url, token, heartbeat=60, idle_exit=600):
        import threading
        self._threading = threading
        self.sd = sd
        self.url = url
        self.channel = Channel(url, token)
        self.heartbeat = heartbeat
        self.idle_exit = idle_exit
        self.registry = SessionRegistry(sd)
        self.started = time.time()
        self.last_cmd = time.time()
        self.last_channel = 0.0
        self.cmd_count = 0
        self.stop_flag = self._threading.Event()
        self.server = None
        # 控件树增量合并基准:(文件名,会话)->{hash,flat,at};只在内存,
        # 不落盘;敏感拒绝时清对应条目(见 _handle_file)。
        self.tree_snaps = {}
        self.tree_snap_lock = self._threading.Lock()

    def log(self, msg):
        try:
            p = os.path.join(self.sd, "resident.log")
            if os.path.isfile(p) and os.path.getsize(p) > 1024 * 1024:
                os.rename(p, p + ".1")
            with open(p, "a", encoding="utf-8") as f:
                f.write(f"{time.strftime('%Y-%m-%dT%H:%M:%S')} {msg}\n")
        except OSError:
            pass

    def handle(self, req):
        op = req.get("op")
        if op == "status":
            return {"ok": True, "running": True, "pid": os.getpid(),
                    "url": self.url, "uptime_s": round(time.time() - self.started, 1),
                    "cmd_count": self.cmd_count,
                    "channel_connects": self.channel.connect_count,
                    "tree_snapshots": len(self.tree_snaps),
                    "heartbeat_s": self.heartbeat, "idle_exit_s": self.idle_exit}
        if op == "stop":
            self.stop_flag.set()
            return {"ok": True, "stopping": True}
        if op == "bin":
            return self._handle_bin(req)
        if op == "cmd":
            argv = req.get("argv") or []
            if not argv or argv[0] not in CMD_ALLOWLIST:
                return {"ok": False, "exit": EXIT_FALLBACK,
                        "error": f"命令不经通道: {argv[0] if argv else ''}"}
            session = req.get("session") or ""
            if session and not self.registry.touch_or_acquire(
                    session, req.get("class") or "parallel",
                    int(req.get("priority") or 0), int(req.get("pid") or 0)):
                return {"ok": False, "exit": EXIT_BUSY, "step": "session-busy"}
            full = prepare_argv(argv, session, req.get("priority"))
            self.last_cmd = time.time()
            try:
                status, data = self.channel.request(
                    "POST", "/cmd", {"argv": full}, timeout=cmd_timeout(argv))
            except TransportError as e:
                self.log(f"cmd {argv[0]} transport sent={e.sent}: {e}")
                return {"ok": False,
                        "exit": EXIT_UNCERTAIN if e.sent else EXIT_FALLBACK,
                        "error": str(e)}
            self.last_channel = time.time()
            self.cmd_count += 1
            return {"ok": True, "exit": EXIT_OK, "status": status,
                    "body": data.decode("utf-8", "replace")}
        if op == "file":
            return self._handle_file(req)
        return {"ok": False, "exit": EXIT_USAGE, "error": f"未知 op: {op}"}

    def _handle_file(self, req):
        name = req.get("name") or ""
        if not re.fullmatch(r"(tree|shot)-\d+\.(json|txt|jpg|png)", name) \
                and not re.fullmatch(r"tree-\d+\.compact\.txt", name):
            return {"ok": False, "exit": EXIT_FALLBACK,
                    "error": f"文件名不经通道拉取: {name}"}
        self.last_cmd = time.time()
        import base64
        import urllib.parse
        out = req.get("out") or ""
        session = req.get("session") or ""
        if session and not SESSION_RE.fullmatch(session):
            session = ""
        is_tree_json = bool(re.fullmatch(r"tree-\d+\.json", name))
        use_delta = is_tree_json and req.get("delta", True)
        snap_key = (name, session)

        def fetch(path):
            status, data = self.channel.request(
                "GET", path, timeout=30, idempotent=True)
            self.last_channel = time.time()
            return status, data

        def finish(data, extra=None):
            resp = {"ok": True, "exit": EXIT_OK, "status": 200,
                    "bytes": len(data)}
            if extra:
                resp.update(extra)
            if out:
                try:
                    self._write_out(out, data)
                except OSError as e:
                    return {"ok": False, "exit": EXIT_UNCERTAIN,
                            "error": f"产物落本地失败: {e}"}
            else:
                resp["data_b64"] = base64.b64encode(data).decode()
            return resp

        try:
            if use_delta:
                with self.tree_snap_lock:
                    snap = self.tree_snaps.get(snap_key)
                base = snap["hash"] if snap else ""
                q = urllib.parse.urlencode(
                    {"name": name, "delta": "1", "base": base,
                     "session": session})
                status, data = fetch("/file?" + q)
                if status != 200:
                    with self.tree_snap_lock:
                        self.tree_snaps.pop(snap_key, None)
                    return {"ok": False, "exit": EXIT_UNCERTAIN,
                            "status": status,
                            "error": data.decode("utf-8", "replace").strip()}
                wire = len(data)
                try:
                    env = json.loads(data.decode())
                except Exception:
                    env = None
                if not (isinstance(env, dict)
                        and env.get("_tartop_tree_delta") == 1):
                    # 旧通道不认 delta 参数,原样回全量 JSON:照收并建基准
                    try:
                        flat = tree_flatten(json.loads(data.decode()))
                        self._store_tree_snap(snap_key, flat)
                    except Exception:
                        pass
                    return finish(data, {"kind": "full-raw",
                                         "wire_bytes": wire})
                try:
                    flat = tree_apply_envelope(
                        snap["flat"] if snap else None, env,
                        snap["hash"] if snap else None)
                except Exception:
                    # 基准对不上/合并校验失败:拉全量信封重试一次
                    q = urllib.parse.urlencode(
                        {"name": name, "delta": "1", "base": "",
                         "session": session})
                    status, data = fetch("/file?" + q)
                    if status != 200:
                        with self.tree_snap_lock:
                            self.tree_snaps.pop(snap_key, None)
                        return {"ok": False, "exit": EXIT_UNCERTAIN,
                                "status": status,
                                "error": data.decode(
                                    "utf-8", "replace").strip()}
                    wire += len(data)
                    env = json.loads(data.decode())
                    flat = tree_apply_envelope(None, env)
                self._store_tree_snap(snap_key, flat)
                full = json.dumps(tree_unflatten(flat),
                                  ensure_ascii=False).encode()
                return finish(full, {"kind": env.get("kind"),
                                     "wire_bytes": wire,
                                     "hash": env.get("hash"),
                                     "version": env.get("version")})
            status, data = fetch("/file?name=" + urllib.parse.quote(name))
        except TransportError as e:
            return {"ok": False,
                    "exit": EXIT_UNCERTAIN if e.sent else EXIT_FALLBACK,
                    "error": str(e)}
        except Exception as e:
            return {"ok": False, "exit": EXIT_UNCERTAIN,
                    "error": f"增量合并失败: {e}"}
        if status != 200:
            # 通道明确拒绝(归属/敏感复核):不回退 adb 拉取绕过复核
            if is_tree_json:
                with self.tree_snap_lock:
                    self.tree_snaps.pop(snap_key, None)
            return {"ok": False, "exit": EXIT_UNCERTAIN, "status": status,
                    "error": data.decode("utf-8", "replace").strip()}
        return finish(data, {"wire_bytes": len(data)})

    def _store_tree_snap(self, key, flat):
        with self.tree_snap_lock:
            self.tree_snaps[key] = {"hash": tree_content_hash(flat),
                                    "flat": flat, "at": time.time()}
            while len(self.tree_snaps) > TREE_SNAP_MAX_ENTRIES:
                oldest = min(self.tree_snaps,
                             key=lambda k: self.tree_snaps[k]["at"])
                del self.tree_snaps[oldest]

    def _write_out(self, out, data):
        """截图字节直写本地:同目录临时文件 + 改名,读方不见半截图。"""
        import tempfile
        d = os.path.dirname(os.path.abspath(out))
        fd, tmp = tempfile.mkstemp(dir=d, prefix=".tartop-shot-", suffix=".tmp")
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(data)
            os.rename(tmp, out)
        except BaseException:
            try:
                os.remove(tmp)
            except OSError:
                pass
            raise

    def _handle_bin(self, req):
        argv = req.get("argv") or []
        if not argv or argv[0] not in BIN_ALLOWLIST:
            return {"ok": False, "exit": EXIT_FALLBACK,
                    "error": f"命令不走二进制: {argv[0] if argv else ''}"}
        session = req.get("session") or ""
        if session and not self.registry.touch_or_acquire(
                session, req.get("class") or "parallel",
                int(req.get("priority") or 0), int(req.get("pid") or 0)):
            return {"ok": False, "exit": EXIT_BUSY, "step": "session-busy"}
        full = prepare_argv(argv, session, req.get("priority"))
        out = req.get("out") or ""
        self.last_cmd = time.time()
        try:
            meta, data = self.channel.request_bin(
                full, timeout=cmd_timeout(argv))
        except BinUnsupported:
            # 旧通道无 /bin 且命令未执行:内部回退 /cmd(+/file),不回退 adb
            return self._bin_fallback(argv, full, out)
        except TransportError as e:
            self.log(f"bin {argv[0]} transport sent={e.sent}: {e}")
            return {"ok": False,
                    "exit": EXIT_UNCERTAIN if e.sent else EXIT_FALLBACK,
                    "error": str(e)}
        self.last_channel = time.time()
        self.cmd_count += 1
        body = meta.get("body", "")
        if data:
            if not out:
                return {"ok": False, "exit": EXIT_UNCERTAIN,
                        "error": "二进制响应带数据但未给 --out 落点"}
            try:
                self._write_out(out, data)
            except OSError as e:
                return {"ok": False, "exit": EXIT_UNCERTAIN,
                        "error": f"截图落本地失败: {e}"}
        return {"ok": True, "exit": EXIT_OK, "status": meta.get("status"),
                "body": body, "bytes": len(data),
                "unchanged": bool(meta.get("unchanged"))}

    def _bin_fallback(self, argv, full, out):
        """旧通道回退:/cmd 执行,截图产物再 /file 拉(守卫同旧路径)。"""
        import urllib.parse
        try:
            status, data = self.channel.request(
                "POST", "/cmd", {"argv": full}, timeout=cmd_timeout(argv))
        except TransportError as e:
            return {"ok": False,
                    "exit": EXIT_UNCERTAIN if e.sent else EXIT_FALLBACK,
                    "error": str(e)}
        self.last_channel = time.time()
        self.cmd_count += 1
        body = data.decode("utf-8", "replace")
        unchanged = '"unchanged":true' in body.replace(" ", "")
        nbytes = 0
        if (argv[0] in ("shot", "shotjpg", "shotfull") and status == 200
                and '"ok":true' in body.replace(" ", "") and not unchanged):
            ext = ".png" if argv[0] == "shotfull" else ".jpg"
            name = f"shot-{argv[1]}{ext}"
            try:
                fst, fdata = self.channel.request(
                    "GET", "/file?name=" + urllib.parse.quote(name),
                    timeout=30, idempotent=True)
            except TransportError as e:
                return {"ok": False, "exit": EXIT_UNCERTAIN,
                        "error": f"截图已执行但拉取失败: {e}"}
            if fst != 200:
                return {"ok": False, "exit": EXIT_UNCERTAIN, "status": fst,
                        "error": fdata.decode("utf-8", "replace").strip()}
            if out:
                try:
                    self._write_out(out, fdata)
                except OSError as e:
                    return {"ok": False, "exit": EXIT_UNCERTAIN,
                            "error": f"截图落本地失败: {e}"}
            nbytes = len(fdata)
        return {"ok": True, "exit": EXIT_OK, "status": status, "body": body,
                "bytes": nbytes, "unchanged": unchanged, "fallback": "cmd"}

    def _heartbeat_loop(self):
        while not self.stop_flag.wait(1.0):
            now = time.time()
            if self.idle_exit > 0 and now - self.last_cmd > self.idle_exit:
                self.log(f"idle exit after {self.idle_exit}s")
                self.stop_flag.set()
                break
            if self.heartbeat > 0 and self.last_channel \
                    and now - self.last_channel >= self.heartbeat:
                # 拉长间隔的心跳:保活长连接,顺带探活;失败关连接,
                # 下条命令重连(connect 失败属未发送,可回退)。
                try:
                    self.channel.request("POST", "/cmd", {"argv": ["ping"]},
                                         timeout=10, idempotent=True)
                    self.last_channel = time.time()
                except TransportError as e:
                    self.log(f"heartbeat failed: {e}")
                    self.channel.close()
                    self.last_channel = 0.0

    def serve(self):
        os.makedirs(self.sd, exist_ok=True)
        try:
            os.chmod(self.sd, 0o700)
        except OSError:
            pass
        sp = sock_path(self.sd)
        if os.path.exists(sp):
            # 已有常驻在跑就拒绝重复启动;陈旧 socket 清掉
            try:
                if talk(self.sd, {"op": "status"}, timeout=2).get("running"):
                    print(json.dumps({"ok": False, "error": "常驻已在运行"}))
                    return EXIT_USAGE
            except Exception:
                pass
            try:
                os.remove(sp)
            except OSError:
                pass
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(sp)
        os.chmod(sp, 0o600)
        srv.listen(16)
        srv.settimeout(0.2)
        self.server = srv
        with open(meta_path(self.sd), "w", encoding="utf-8") as f:
            json.dump({"pid": os.getpid(), "url": self.url,
                       "started": self.started}, f)
        os.chmod(meta_path(self.sd), 0o600)
        self._threading.Thread(target=self._heartbeat_loop, daemon=True).start()
        self.log(f"serve start url={self.url} heartbeat={self.heartbeat} "
                 f"idle_exit={self.idle_exit}")

        def client_thread(conn):
            try:
                conn.settimeout(330)
                buf = b""
                while b"\n" not in buf and len(buf) <= MAX_LINE:
                    chunk = conn.recv(65536)
                    if not chunk:
                        return
                    buf += chunk
                req = json.loads(buf.split(b"\n", 1)[0].decode())
                resp = self.handle(req)
                conn.sendall((json.dumps(resp, ensure_ascii=False) + "\n").encode())
            except Exception as e:
                try:
                    conn.sendall((json.dumps(
                        {"ok": False, "exit": EXIT_UNCERTAIN,
                         "error": f"常驻内部错误: {e}"}) + "\n").encode())
                except OSError:
                    pass
            finally:
                conn.close()

        try:
            while not self.stop_flag.is_set():
                try:
                    conn, _ = srv.accept()
                except socket.timeout:
                    continue
                self._threading.Thread(target=client_thread, args=(conn,),
                                 daemon=True).start()
        finally:
            srv.close()
            self.channel.close()
            for p in (sp, meta_path(self.sd)):
                try:
                    os.remove(p)
                except OSError:
                    pass
            self.log("serve stop")
        return EXIT_OK


# ---------- 薄客户端 ----------

class NotSentError(ConnectionError):
    """连常驻 socket 都没连上:请求确定没发出,可自动拉起后重试/回退。"""


def talk(sd, req, timeout=330):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect(sock_path(sd))
    except OSError as e:
        s.close()
        raise NotSentError(str(e))
    try:
        s.sendall((json.dumps(req, ensure_ascii=False) + "\n").encode())
        buf = b""
        while b"\n" not in buf and len(buf) <= MAX_LINE:
            chunk = s.recv(262144)
            if not chunk:
                break
            buf += chunk
        if not buf:
            raise ConnectionError("常驻无响应")
        return json.loads(buf.split(b"\n", 1)[0].decode())
    finally:
        s.close()


def ensure_running(sd):
    """常驻不在且已配置时自动拉起。返回 True=可用。"""
    try:
        return bool(talk(sd, {"op": "status"}, timeout=2).get("running"))
    except Exception:
        pass
    if os.environ.get("TARTOP_RESIDENT_AUTOSTART") == "0":
        return False
    cfg, err = load_config(sd)
    if cfg is None:
        return False
    url, token_file = cfg
    try:
        read_token(token_file)  # 先验权限,拉起失败原因明确
    except Exception as e:
        print(f"常驻未启动: {e}", file=sys.stderr)
        return False
    import subprocess
    os.makedirs(sd, exist_ok=True)
    logf = open(os.path.join(sd, "resident.out"), "ab")
    subprocess.Popen(
        [sys.executable, os.path.abspath(__file__), "serve"],
        stdin=subprocess.DEVNULL, stdout=logf, stderr=logf,
        start_new_session=True, close_fds=True)
    for _ in range(50):
        time.sleep(0.1)
        try:
            if talk(sd, {"op": "status"}, timeout=2).get("running"):
                return True
        except Exception:
            continue
    return False


def cmd_call(sd, args):
    session, priority, cls, pid = "", None, "parallel", os.getppid()
    binary, out = False, ""
    i = 0
    while i < len(args):
        a = args[i]
        if a == "--":
            i += 1
            break
        if a == "--session":
            session = args[i + 1]; i += 2
        elif a == "--priority":
            priority = int(args[i + 1]); i += 2
        elif a == "--class":
            cls = args[i + 1]; i += 2
        elif a == "--pid":
            pid = int(args[i + 1]); i += 2
        elif a == "--binary":
            binary = True; i += 1
        elif a == "--out":
            out = args[i + 1]; i += 2
        else:
            break
    argv = args[i:]
    if not argv:
        print("usage: resident.py call [选项] -- <argv...>", file=sys.stderr)
        return EXIT_USAGE
    if argv[0] not in CMD_ALLOWLIST:
        return EXIT_FALLBACK
    if binary and argv[0] not in BIN_ALLOWLIST:
        return EXIT_FALLBACK
    req = {"op": "bin" if binary else "cmd", "argv": argv,
           "session": session, "priority": priority, "class": cls,
           "pid": pid, "out": out}
    try:
        try:
            resp = talk(sd, req, timeout=cmd_timeout(argv) + 10)
        except NotSentError:
            # 常驻不在:自动拉起后重试一次(请求确定没发出,重试安全)
            if not ensure_running(sd):
                return EXIT_FALLBACK
            resp = talk(sd, req, timeout=cmd_timeout(argv) + 10)
    except Exception as e:
        # 与常驻的本地连接断了:命令是否已转发未知,不回退
        print(json.dumps({"ok": False,
                          "error": f"常驻连接中断,命令可能已执行: {e}"},
                         ensure_ascii=False))
        return EXIT_UNCERTAIN
    code = resp.get("exit", EXIT_UNCERTAIN)
    if code == EXIT_OK:
        sys.stdout.write(resp.get("body", ""))
        if resp.get("body") and not resp["body"].endswith("\n"):
            sys.stdout.write("\n")
    elif code == EXIT_BUSY:
        print('{"ok":false,"step":"session-busy"}')
    elif code == EXIT_UNCERTAIN:
        print(json.dumps({"ok": False, "error": resp.get("error", "通道无响应")},
                         ensure_ascii=False))
    return code


def cmd_fetch(sd, name, local, session=""):
    # 产物由常驻进程直写本地(免 base64 过本地 socket);树 JSON 默认走
    # 增量回传,TARTOP_TREE_DELTA=0 关(回全量)。
    req = {"op": "file", "name": name,
           "out": os.path.abspath(local), "session": session,
           "delta": os.environ.get("TARTOP_TREE_DELTA", "1") != "0"}
    try:
        try:
            resp = talk(sd, req, timeout=40)
        except NotSentError:
            if not ensure_running(sd):
                return EXIT_FALLBACK
            resp = talk(sd, req, timeout=40)
    except Exception as e:
        print(f"常驻拉文件连接中断: {e}", file=sys.stderr)
        return EXIT_UNCERTAIN
    code = resp.get("exit", EXIT_UNCERTAIN)
    if code == EXIT_OK and resp.get("data_b64"):
        import base64
        data = base64.b64decode(resp["data_b64"])
        with open(local, "wb") as f:
            f.write(data)
    elif code != EXIT_FALLBACK:
        print(f"通道拉文件被拒({resp.get('status')}): {resp.get('error', '')}",
              file=sys.stderr)
    return code


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    sd = state_dir()
    if not argv:
        print(__doc__)
        return EXIT_USAGE
    cmd, rest = argv[0], argv[1:]
    if cmd == "serve":
        cfg, err = load_config(sd)
        if cfg is None:
            print(f"常驻启动失败: {err}", file=sys.stderr)
            return EXIT_USAGE
        url, token_file = cfg
        try:
            token = read_token(token_file)
        except Exception as e:
            print(f"常驻启动失败: {e}", file=sys.stderr)
            return EXIT_USAGE
        heartbeat = float(os.environ.get("TARTOP_RESIDENT_HEARTBEAT", "60"))
        idle = float(os.environ.get("TARTOP_RESIDENT_IDLE", "600"))
        r = Resident(sd, url, token, heartbeat=heartbeat, idle_exit=idle)
        import signal
        signal.signal(signal.SIGTERM, lambda *_: r.stop_flag.set())
        return r.serve()
    if cmd == "start":
        if ensure_running(sd):
            print(json.dumps(talk(sd, {"op": "status"}, timeout=2),
                             ensure_ascii=False))
            return EXIT_OK
        cfg, err = load_config(sd)
        print(json.dumps({"ok": False, "running": False,
                          "error": err or "常驻拉起失败(看 resident.log/out)"},
                         ensure_ascii=False))
        return 1
    if cmd == "stop":
        try:
            print(json.dumps(talk(sd, {"op": "stop"}, timeout=2),
                             ensure_ascii=False))
            return EXIT_OK
        except Exception:
            print(json.dumps({"ok": True, "running": False,
                              "note": "常驻本来就没在跑"}, ensure_ascii=False))
            return EXIT_OK
    if cmd == "status":
        try:
            print(json.dumps(talk(sd, {"op": "status"}, timeout=2),
                             ensure_ascii=False))
            return EXIT_OK
        except Exception:
            cfg, err = load_config(sd)
            print(json.dumps({"ok": False, "running": False,
                              "configured": cfg is not None,
                              "error": err}, ensure_ascii=False))
            return 1
    if cmd == "call":
        return cmd_call(sd, rest)
    if cmd == "fetch":
        session = ""
        args = []
        i = 0
        while i < len(rest):
            if rest[i] == "--session" and i + 1 < len(rest):
                session = rest[i + 1]
                i += 2
            else:
                args.append(rest[i])
                i += 1
        if len(args) != 2:
            print("usage: resident.py fetch [--session S] <name> <本地路径>",
                  file=sys.stderr)
            return EXIT_USAGE
        return cmd_fetch(sd, args[0], args[1], session)
    print(f"未知子命令: {cmd}", file=sys.stderr)
    return EXIT_USAGE


if __name__ == "__main__":
    sys.exit(main())
