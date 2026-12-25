#!/usr/bin/env python3
"""resident.py 单测:mock 通道验证 keep-alive 复用、回退口径、会话、令牌权限。

跑法:python3 -m unittest tools.test_resident(仓库根)或
     python3 tools/test_resident.py
"""
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import resident  # noqa: E402


class MockChannel:
    """模拟手机通道 /cmd + /file,记录连接数与收到的 argv。"""

    def __init__(self, token="test-token"):
        self.token = token
        self.connections = 0
        self.requests = []          # (path, argv or name)
        self.mode = "ok"            # ok|forbid|drop|nobin(旧通道无/bin)
        self.bin_shot = b"\xff\xd8" + b"J" * 150_000 + b"\xff\xd9"
        self.lock = threading.Lock()
        outer = self

        class H(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def setup(self):
                super().setup()
                # Go 通道服务端默认 TCP_NODELAY;mock 不设会被 Nagle+延迟
                # ACK 拖 ~40ms,耗时对比失真
                self.connection.setsockopt(
                    socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                with outer.lock:
                    outer.connections += 1

            def log_message(self, *a):
                pass

            def _auth_ok(self):
                return self.headers.get("Authorization") == "Bearer " + outer.token

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                body = self.rfile.read(n) if n else b""
                if self.path == "/bin":
                    return self._do_bin(body)
                argv = json.loads(body or b"{}").get("argv", [])
                with outer.lock:
                    outer.requests.append(("/cmd", argv))
                    mode = outer.mode
                if mode == "drop":
                    # 收下请求后直接断连接,不回响应(已发送无响应)
                    self.close_connection = True
                    try:
                        self.connection.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    self.connection.close()
                    return
                if not self._auth_ok() or mode == "forbid":
                    data = b'{"ok":false,"error":"sensitive_app"}\n'
                    self.send_response(403)
                else:
                    data = (json.dumps({"ok": True, "echo": argv}) + "\n").encode()
                    self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def _do_bin(self, body):
                with outer.lock:
                    mode = outer.mode
                if mode == "nobin":
                    data = b"404 page not found\n"
                    self.send_response(404)
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    return
                ftype, seq, n = resident.bin_decode_header(
                    body[:resident.BIN_HEADER_LEN])
                argv = json.loads(body[resident.BIN_HEADER_LEN:
                                       resident.BIN_HEADER_LEN + n])["argv"]
                with outer.lock:
                    outer.requests.append(("/bin", argv))
                if not self._auth_ok() or mode == "forbid":
                    meta = {"status": 403,
                            "body": '{"ok":false,"error":"sensitive_app"}'}
                    payload = resident.bin_encode(
                        2, seq, json.dumps(meta).encode())
                    payload += resident.bin_encode(
                        4, seq, json.dumps({"bytes": 0}).encode())
                elif argv[0] in ("shot", "shotjpg", "shotfull"):
                    shot = outer.bin_shot
                    meta = {"status": 200, "bytes": len(shot),
                            "contentType": "image/jpeg",
                            "body": json.dumps(
                                {"ok": True, "bytes": len(shot)},
                                separators=(",", ":"))}
                    payload = resident.bin_encode(
                        2, seq, json.dumps(meta).encode())
                    for i in range(0, len(shot), 65536):
                        payload += resident.bin_encode(
                            3, seq, shot[i:i + 65536])
                    payload += resident.bin_encode(
                        4, seq, json.dumps({"bytes": len(shot)}).encode())
                else:
                    meta = {"status": 200,
                            "body": json.dumps({"ok": True, "echo": argv},
                                           separators=(",", ":"))}
                    payload = resident.bin_encode(
                        2, seq, json.dumps(meta).encode())
                    payload += resident.bin_encode(
                        4, seq, json.dumps({"bytes": 0}).encode())
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def do_GET(self):
                with outer.lock:
                    outer.requests.append((self.path, None))
                    mode = outer.mode
                if not self._auth_ok() or mode == "forbid":
                    data = b'{"ok":false,"error":"sensitive_app"}\n'
                    self.send_response(403)
                elif "shot-" in self.path:
                    data = outer.bin_shot
                    self.send_response(200)
                else:
                    data = b'{"windows":[]}'
                    self.send_response(200)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.port = self.server.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def stop(self):
        self.server.shutdown()
        self.server.server_close()


class ResidentTest(unittest.TestCase):
    def setUp(self):
        self.sd = tempfile.mkdtemp(prefix="tartop-resident-test-")
        self.mock = MockChannel()
        self.token_file = os.path.join(self.sd, "channel-token")
        with open(self.token_file, "w") as f:
            f.write("test-token\n")
        os.chmod(self.token_file, 0o600)
        with open(os.path.join(self.sd, "channel-url"), "w") as f:
            f.write(self.mock.url + "\n")
        self.env = dict(os.environ, TARTOP_STATE_DIR=self.sd)
        self.env.pop("TARTOP_CHANNEL_URL", None)
        self.env.pop("TARTOP_TOKEN_FILE", None)

    def tearDown(self):
        self.cli("stop")
        self.mock.stop()

    def cli(self, *args, env_extra=None):
        env = dict(self.env, **(env_extra or {}))
        p = subprocess.run(
            [sys.executable, os.path.join(os.path.dirname(
                os.path.abspath(__file__)), "resident.py"), *args],
            capture_output=True, text=True, env=env, timeout=30)
        return p.returncode, p.stdout, p.stderr

    def call(self, *argv, session="task-a", priority="5"):
        return self.cli("call", "--session", session, "--priority", priority,
                        "--class", "parallel", "--pid", str(os.getpid()),
                        "--", *argv)

    def test_keepalive_reuse_and_session_passthrough(self):
        for _ in range(3):
            rc, out, _ = self.call("ping")
            self.assertEqual(rc, 0, out)
            self.assertIn('"ok": true', out)
        # 三条命令只建一条到通道的连接
        self.assertEqual(self.mock.connections, 1)
        argv = self.mock.requests[0][1]
        self.assertEqual(argv, ["ping", "--session", "task-a",
                                "--priority", "5"])

    def test_type_b64_prefix(self):
        rc, out, _ = self.call("type", "7", "aGVsbG8=")
        self.assertEqual(rc, 0, out)
        argv = self.mock.requests[-1][1]
        self.assertEqual(argv[:3], ["type", "7", "b64:aGVsbG8="])

    def test_not_allowlisted_is_fallback(self):
        rc, _, _ = self.call("stop")
        self.assertEqual(rc, resident.EXIT_FALLBACK)
        rc, _, _ = self.call("record", "start")
        self.assertEqual(rc, resident.EXIT_FALLBACK)
        self.assertEqual(self.mock.requests, [])

    def test_channel_refusal_no_fallback(self):
        self.mock.mode = "forbid"
        rc, out, _ = self.call("tree", "7")
        self.assertEqual(rc, 0)  # 明确响应原样透传,phone.sh 不回退 adb
        self.assertIn("sensitive_app", out)

    def test_sent_no_response_is_uncertain_no_retry(self):
        self.mock.mode = "drop"
        rc, out, _ = self.call("tap", "7", "100", "200")
        self.assertEqual(rc, resident.EXIT_UNCERTAIN)
        self.assertIn('"ok": false', out)
        # 只发了一次,不重试(防 tap 重复执行)
        self.assertEqual(len(self.mock.requests), 1)

    def test_unreachable_channel_is_fallback(self):
        # 通道端口没人听:connect 阶段失败=未发送,可回退
        s = socket.socket()
        s.bind(("127.0.0.1", 0))
        dead_port = s.getsockname()[1]
        s.close()
        with open(os.path.join(self.sd, "channel-url"), "w") as f:
            f.write(f"http://127.0.0.1:{dead_port}\n")
        rc, _, _ = self.call("ping")
        self.assertEqual(rc, resident.EXIT_FALLBACK)

    def test_token_permission_enforced(self):
        os.chmod(self.token_file, 0o644)
        with self.assertRaises(PermissionError):
            resident.read_token(self.token_file)
        rc, out, _ = self.cli("start")
        self.assertNotEqual(rc, 0)
        self.assertIn("权限过宽", out + _)

    def test_file_fetch_and_refusal(self):
        rc, _, _ = self.call("tree", "7")
        self.assertEqual(rc, 0)
        local = os.path.join(self.sd, "tree-7.json")
        rc, _, err = self.cli("fetch", "tree-7.json", local)
        self.assertEqual(rc, 0, err)
        with open(local, "rb") as f:
            self.assertEqual(f.read(), b'{"windows":[]}')
        self.mock.mode = "forbid"
        rc, _, err = self.cli("fetch", "tree-7.json", local)
        # 通道复核拒绝:不回退(退出码不是 FALLBACK)
        self.assertEqual(rc, resident.EXIT_UNCERTAIN)
        self.assertIn("被拒", err)

    def test_session_busy_exclusive(self):
        # 先占 exclusive 会话(属主 pid=本进程,心跳新鲜)
        rc, out, _ = self.cli("call", "--session", "owner", "--priority", "0",
                              "--class", "exclusive", "--pid", str(os.getpid()),
                              "--", "ping")
        self.assertEqual(rc, 0, out)
        # 另一会话 parallel 应被挡(常驻侧等待 30s 太久,直接测注册表短等待)
        reg = resident.SessionRegistry(self.sd)
        self.assertFalse(reg.touch_or_acquire(
            "other", "parallel", 0, os.getpid(), wait_s=0.2))
        # 本会话 touch 正常刷心跳
        self.assertTrue(reg.touch_or_acquire(
            "owner", "exclusive", 0, os.getpid(), wait_s=0.2))

    def test_heartbeat_and_idle_exit(self):
        env = {"TARTOP_RESIDENT_HEARTBEAT": "0.3",
               "TARTOP_RESIDENT_IDLE": "1.2"}
        rc, out, _ = self.cli("call", "--session", "hb", "--priority", "0",
                              "--", "ping", env_extra=env)
        self.assertEqual(rc, 0, out)
        # 心跳:空闲超过间隔后常驻自动发 ping 保活
        deadline = time.time() + 3
        while time.time() < deadline:
            pings = [r for r in self.mock.requests if r[1] and r[1][0] == "ping"]
            if len(pings) >= 2:
                break
            time.sleep(0.1)
        self.assertGreaterEqual(len(pings), 2)
        # 空闲自动退出
        deadline = time.time() + 5
        while time.time() < deadline:
            rc, out, _ = self.cli("status")
            if rc != 0:
                break
            time.sleep(0.2)
        self.assertNotEqual(rc, 0, "空闲超时后常驻应自动退出")

    def bin_call(self, *argv, out=None):
        args = ["call", "--session", "task-a", "--priority", "5",
                "--class", "parallel", "--pid", str(os.getpid()), "--binary"]
        if out:
            args += ["--out", out]
        return self.cli(*args, "--", *argv)

    def test_binary_shot_direct_write(self):
        local = os.path.join(self.sd, "shot-7.jpg")
        rc, out, err = self.bin_call("shotjpg", "7", "720", "60", out=local)
        self.assertEqual(rc, 0, out + err)
        self.assertIn('"ok":true', out)
        with open(local, "rb") as f:
            self.assertEqual(f.read(), self.mock.bin_shot)
        # 只走 /bin 一次,不再 /file 二次拉取
        paths = [p for p, _ in self.mock.requests]
        self.assertEqual(paths, ["/bin"])

    def test_binary_inject_same_connection(self):
        rc, out, _ = self.bin_call("tap", "7", "100", "200")
        self.assertEqual(rc, 0, out)
        rc, out, _ = self.bin_call("key", "7", "back")
        self.assertEqual(rc, 0, out)
        self.assertEqual(self.mock.connections, 1)
        self.assertEqual([p for p, _ in self.mock.requests],
                         ["/bin", "/bin"])

    def test_binary_refusal_no_artifact(self):
        self.mock.mode = "forbid"
        local = os.path.join(self.sd, "shot-7.jpg")
        rc, out, _ = self.bin_call("shotjpg", "7", out=local)
        self.assertEqual(rc, 0, out)  # 明确拒绝透传,不回退
        self.assertIn("sensitive_app", out)
        self.assertFalse(os.path.exists(local))

    def test_binary_old_channel_fallback(self):
        # 旧通道无 /bin(404):内部回退 /cmd + /file,产物照常落本地
        self.mock.mode = "nobin"
        local = os.path.join(self.sd, "shot-7.jpg")
        rc, out, err = self.bin_call("shotjpg", "7", "720", "60", out=local)
        self.assertEqual(rc, 0, out + err)
        with open(local, "rb") as f:
            self.assertEqual(f.read(), self.mock.bin_shot)
        paths = [p for p, _ in self.mock.requests]
        self.assertIn("/cmd", paths)
        self.assertTrue(any(p.startswith("/file") for p in paths))

    def test_binary_frame_codec(self):
        frame = resident.bin_encode(3, 9, b"abc")
        ftype, seq, n = resident.bin_decode_header(
            frame[:resident.BIN_HEADER_LEN])
        self.assertEqual((ftype, seq, n), (3, 9, 3))
        for bad in (b"XX" + frame[2:resident.BIN_HEADER_LEN],
                    frame[:2] + b"\x09" + frame[3:resident.BIN_HEADER_LEN]):
            with self.assertRaises(ValueError):
                resident.bin_decode_header(bad)

    def test_status_stop(self):
        rc, out, _ = self.cli("start")
        self.assertEqual(rc, 0, out)
        st = json.loads(out)
        self.assertTrue(st["running"])
        rc, out, _ = self.cli("stop")
        self.assertEqual(rc, 0)
        deadline = time.time() + 5
        while time.time() < deadline:
            rc, out, _ = self.cli("status")
            if rc != 0:
                break
            time.sleep(0.2)
        self.assertNotEqual(rc, 0)
        self.assertFalse(json.loads(out)["running"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
