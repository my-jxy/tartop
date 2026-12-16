#!/bin/bash
# 挞控通用入口脚本：新用户 Muse 用这一份，不依赖作者的通道。
# 连接方式二选一：
#   USB：插线、手机上允许 USB 调试后直接用（自动识别唯一设备）
#   无线调试：phone.sh pair <配对地址:端口> <配对码>，再 phone.sh connect <连接地址:端口>
#     （地址在手机「设置 → 开发者选项 → 无线调试」里；配对地址与连接地址端口不同，别混）
# 用法：
#   phone.sh status                 查连接/挞控/无障碍/守护进程状态
#   phone.sh up '岛文字'            开场：连 adb → 无障碍自愈 → 拉守护进程 → 上岛
#   phone.sh open                   开虚拟屏，打印 displayId
#   phone.sh launch <id> <包名>     在虚拟屏启动应用
#   phone.sh tree <id> [--step '步骤']   读控件树（紧凑文本，定位树优先）
#   phone.sh shot <id> [宽] [质量] [--step '步骤']  瘦身截图（0=主屏）
#   phone.sh tap <id> <x> <y>       虚拟屏点按（swipe/key 同理透传）
#   phone.sh type <id> <文字...>    输入文字（自动转 Base64，不用自己转）
#   phone.sh waitfor <id> <超时ms> <目标文字...>  等任一文字出现（自动转）
#   phone.sh recipe run <配方文件> [起始步] | recipe status   设备侧回放
#   phone.sh record start|stop|status   录制动作草稿
#   phone.sh step '步骤文字'        换岛语义步骤（≤8 字）
#   phone.sh pulse <动作> [目标] [end]   主屏动作脉冲（主屏注入前后包住）
#   phone.sh close <id>             关虚拟屏
#   phone.sh down [--disconnect]    收尾：关虚拟屏 → 停守护进程（自动收岛）→ mode 切回 virtual
#                                   （root 写得进 mode.txt 就生效，普通 shell 写不进则忽略）
# 环境变量：ADB_BIN 指定 adb 路径；TARTOP_SERIAL（或 ANDROID_SERIAL）指定设备序列号/地址
# （不指定时：优先用上次 connect 记住的地址，否则自动识别唯一在线设备）。
set -u
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ADB="${ADB_BIN:-adb}"
CTL="com.wangzan101.mika.shell.MikaCtlMain"
STATE_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/tartop"
STATE_FILE="$STATE_DIR/phone-serial"
mkdir -p "$STATE_DIR"

command -v "$ADB" >/dev/null 2>&1 || { echo "找不到 adb：装 Android platform-tools，或用 ADB_BIN 指定路径" >&2; exit 1; }

resolve_serial() {
  if [ -n "${TARTOP_SERIAL:-}" ]; then echo "$TARTOP_SERIAL"; return; fi
  if [ -n "${ANDROID_SERIAL:-}" ]; then echo "$ANDROID_SERIAL"; return; fi
  if [ -f "$STATE_FILE" ]; then
    local saved; saved="$(cat "$STATE_FILE")"
    if "$ADB" -s "$saved" shell true >/dev/null 2>&1; then echo "$saved"; return; fi
  fi
  # 自动识别：恰好一台在线设备时用它（USB 常见情形）
  local list; list="$("$ADB" devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}')"
  local n; n="$(printf '%s\n' "$list" | grep -c . || true)"
  if [ "$n" = 1 ]; then echo "$list"; return; fi
  echo ""
}

SER="$(resolve_serial)"
need_serial() {
  [ -n "$SER" ] || { echo "没连上手机：USB 插线并允许调试，或先 phone.sh pair/connect 无线调试；多台设备时用 TARTOP_SERIAL（或 ANDROID_SERIAL）指定" >&2; exit 1; }
}

mika() { # 经 adbd shell 调挞控客户端（守护进程必须走 shell 上下文）
  need_serial
  "$ADB" -s "$SER" shell "APK=\$(pm path com.an.tartop | sed 's/^package://'); CLASSPATH=\$APK app_process /system/bin $CTL $* --session $SESSION --priority $SESS_PRIO" 2>/dev/null
}
# ---------- 多会话并行 ----------
# 多个任务可同时操控:每任务一个会话(TARTOP_SESSION),各自开虚拟屏、各自收尾。
# 类:parallel(默认,异屏并行)/exclusive(动全局状态的任务,等其他会话排空)。
# 会话注册表在 $STATE_DIR/sessions;心跳超 600s 或属主 pid 已死且超 120s 判僵尸抢占。
# 环境:TARTOP_SESSION/TARTOP_CLASS/TARTOP_PRIORITY/TARTOP_LOCK_WAIT(0=忙就放弃)。
SESSION="${TARTOP_SESSION:-adhoc}"
# session 名校验:与守护进程/MCP 同一口径,非法直接报错退出(防拼进远程 shell/注册表文件名注入穿越)
case "$SESSION" in
  *[!A-Za-z0-9_-]*|"") echo "TARTOP_SESSION 非法:只允许 [A-Za-z0-9_-]{1,64}" >&2; exit 2 ;;
esac
[ "${#SESSION}" -le 64 ] || { echo "TARTOP_SESSION 非法:只允许 [A-Za-z0-9_-]{1,64}" >&2; exit 2; }
SESS_CLASS="${TARTOP_CLASS:-parallel}"
SESS_PRIO="${TARTOP_PRIORITY:-0}"
SESS_WAIT="${TARTOP_LOCK_WAIT:-120}"
SESS_DIR="$STATE_DIR/sessions"
mkdir -p "$SESS_DIR"
sess() {
  python3 - "$SESS_DIR" "$SESSION" "$SESS_CLASS" "$SESS_PRIO" "$SESS_WAIT" "${TARTOP_SESSION_PID:-$PPID}" "$@" <<'PYEOF'
import json, os, sys, time, datetime, fcntl, re, tempfile
d, name, cls, prio, wait_s, pid = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4]), int(sys.argv[5]), int(sys.argv[6])
cmd = sys.argv[7] if len(sys.argv) > 7 else ""
if not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name):
    print("invalid-session"); sys.exit(2)
now = time.time()
_lock_f = open(os.path.join(d, ".registry.lock"), "a+")
def lock():
    fcntl.flock(_lock_f, fcntl.LOCK_EX)
def unlock():
    fcntl.flock(_lock_f, fcntl.LOCK_UN)
def load_all():
    out = {}
    for f in os.listdir(d):
        if f.endswith(".json"):
            try: out[f[:-5]] = json.load(open(os.path.join(d, f)))
            except Exception: pass
    return out
def save(s):
    p = os.path.join(d, s["name"] + ".json")
    fd, tmp = tempfile.mkstemp(dir=d, prefix=s["name"] + ".", suffix=".tmp")
    with os.fdopen(fd, "w") as f: json.dump(s, f)
    os.rename(tmp, p)
def log(msg):
    with open(os.path.join(d, "channel-lock.log"), "a") as f:
        f.write(f"{datetime.datetime.now().isoformat()} {msg}\n")
def alive(p):
    try: os.kill(p, 0); return True
    except Exception: return False
def prune(all_s):
    for n, s in list(all_s.items()):
        if n == name: continue
        hb = now - s.get("heartbeat", 0)
        if hb > 600 or (not alive(s.get("pid", -1)) and hb > 120):
            log(f"steal stale session {n} hb_age={hb:.0f}s pid={s.get('pid')}")
            try: os.remove(os.path.join(d, n + ".json"))
            except Exception: pass
            del all_s[n]
    return all_s
if cmd == "acquire":
    deadline = now + wait_s
    while True:
        lock()
        try:
            all_s = prune(load_all())
            others = {n: s for n, s in all_s.items() if n != name}
            exc_other = any(s.get("class") == "exclusive" for s in others.values())
            ok = (not others) if cls == "exclusive" else (not exc_other)
            if ok:
                s = all_s.get(name, {"name": name, "started": now, "displays": []})
                s.update({"class": cls, "pid": pid, "priority": prio, "heartbeat": now})
                save(s); print("acquired"); sys.exit(0)
        finally:
            unlock()
        if time.time() >= deadline:
            print("busy"); sys.exit(3)
        time.sleep(2)
elif cmd == "release":
    lock()
    try:
        try: os.remove(os.path.join(d, name + ".json"))
        except Exception: pass
        print(len(prune(load_all())))
    finally:
        unlock()
elif cmd == "touch":
    lock()
    try:
        all_s = load_all()
        if name in all_s:
            all_s[name]["heartbeat"] = now; save(all_s[name]); print("ok")
        else:
            print("missing")
    finally:
        unlock()
elif cmd in ("add-display", "remove-display"):
    lock()
    try:
        all_s = load_all(); s = all_s.get(name)
        if s is None: print("missing"); sys.exit(0)
        did = int(sys.argv[8])
        ds = s.setdefault("displays", [])
        if cmd == "add-display" and did not in ds: ds.append(did)
        if cmd == "remove-display" and did in ds: ds.remove(did)
        s["heartbeat"] = now; save(s); print("ok")
    finally:
        unlock()
elif cmd == "displays":
    s = load_all().get(name, {})
    print(" ".join(str(x) for x in s.get("displays", [])))
elif cmd == "status":
    lock()
    try:
        print(json.dumps(prune(load_all()), ensure_ascii=False))
    finally:
        unlock()
PYEOF
}
sess_touch_or_acquire() {
  if [ "$(sess touch)" = "missing" ]; then
    SESS_WAIT=30 sess acquire >/dev/null 2>&1 || { echo '{"ok":false,"step":"session-busy"}'; return 1; }
  fi
}


fetch() { # fetch <手机路径> <本地路径> [raw|gz]，失败回退 adb pull
  local remote="$1" localf="$2" mode="${3:-raw}"
  if [ "$mode" = gz ]; then
    if "$ADB" -s "$SER" exec-out gzip -c "$remote" > "$localf.gz" 2>/dev/null \
       && gunzip -f "$localf.gz" 2>/dev/null && [ -s "$localf" ]; then return 0; fi
    rm -f "$localf.gz" "$localf"
  else
    if "$ADB" -s "$SER" exec-out cat "$remote" > "$localf" 2>/dev/null && [ -s "$localf" ]; then return 0; fi
    rm -f "$localf"
  fi
  "$ADB" -s "$SER" pull "$remote" "$localf" >/dev/null 2>&1
}

a11y_heal() { # 无障碍自愈：缺挞控组件才追加写回，不覆盖别人服务
  "$ADB" -s "$SER" shell 'C="com.an.tartop/com.wangzan101.mika.a11y.MikaAccessibilityService"; V=$(settings get --user 0 secure enabled_accessibility_services); case ":$V:" in *":$C:"*) ;; *) if [ -z "$V" ] || [ "$V" = "null" ]; then settings put --user 0 secure enabled_accessibility_services "$C"; else settings put --user 0 secure enabled_accessibility_services "$V:$C"; fi;; esac; [ "$(settings get --user 0 secure accessibility_enabled)" = "1" ] || settings put --user 0 secure accessibility_enabled 1' >/dev/null 2>&1
}

daemon_alive() {
  "$ADB" -s "$SER" shell 'p=$(cat /data/local/tmp/mikaop/daemon.pid 2>/dev/null); [ -n "$p" ] && [ -d /proc/$p ] && grep -q MikaCtlMain /proc/$p/cmdline 2>/dev/null' >/dev/null 2>&1
}

case "${1:-}" in
  pair|connect|status|up|down|lock) ;;
  *) sess_touch_or_acquire || exit 3 ;;
esac

case "${1:-}" in
  lock)
    case "${2:-status}" in
      status) sess status ;;
      acquire) sess acquire ;;
      release) sess release ;;
      *) echo "usage: phone.sh lock status|acquire|release" >&2; exit 2 ;;
    esac
    ;;
  pair)
    ADDR="${2:?需要配对地址:端口（无线调试「使用配对码配对设备」里显示）}"
    CODE="${3:?需要配对码}"
    "$ADB" pair "$ADDR" "$CODE"
    ;;
  connect)
    ADDR="${2:?需要连接地址:端口（无线调试主页面显示的 IP 地址和端口）}"
    "$ADB" connect "$ADDR"
    if "$ADB" -s "$ADDR" shell true >/dev/null 2>&1; then
      printf '%s' "$ADDR" > "$STATE_FILE"
      echo "已连接并记住：$ADDR（端口变了重新 connect 即可）"
    else
      echo "连接未通：查手机与电脑同一局域网、无线调试开着、地址端口是最新显示的" >&2; exit 1
    fi
    ;;
  status)
    "$ADB" devices
    if [ -z "$SER" ]; then echo "当前无可用设备"; exit 1; fi
    echo "serial: $SER"
    echo "挞控: $("$ADB" -s "$SER" shell 'pm path com.an.tartop' 2>/dev/null || echo 未装)"
    echo "无障碍组件: $("$ADB" -s "$SER" shell 'settings get --user 0 secure enabled_accessibility_services' 2>/dev/null)"
    if daemon_alive; then echo "守护进程: 在跑"; mika ping; else echo "守护进程: 没跑（phone.sh up 拉起）"; fi
    ;;
  up)
    need_serial
    if ! sess acquire >/dev/null; then
      echo '{"ok":false,"step":"session-busy"}'; exit 3
    fi
    TEXT="${2:-操作中}"
    "$ADB" -s "$SER" shell 'pm path com.an.tartop' >/dev/null 2>&1 \
      || { echo "挞控未装：先 adb install 挞控 APK" >&2; exit 1; }
    a11y_heal
    if ! daemon_alive; then
      "$ADB" -s "$SER" shell "mkdir -p /data/local/tmp/mikaop; APK=\$(pm path com.an.tartop | sed 's/^package://'); setsid sh -c \"CLASSPATH=\$APK app_process /system/bin $CTL daemon\" >/data/local/tmp/mikaop/daemon.out 2>&1 < /dev/null &" >/dev/null 2>&1
      "$ADB" -s "$SER" shell 'for i in $(seq 1 50); do p=$(cat /data/local/tmp/mikaop/daemon.pid 2>/dev/null); [ -n "$p" ] && [ -d /proc/$p ] && exit 0; sleep 0.2; done; exit 1' >/dev/null 2>&1
    fi
    PING="$(mika ping)"
    echo "$PING" > "$STATE_DIR/daemon-caps.json"
    if echo "$PING" | grep -q '"ok":true'; then
      mika "island step $(printf %s "$TEXT" | base64 -w0 2>/dev/null || printf %s "$TEXT" | base64) glow on" >/dev/null 2>&1
    fi
    echo "up: $PING"
    echo "$PING" | grep -q '"ok":true'
    ;;
  shot)
    STEP=""; STEP_NEXT=""; REST=()
    for a in "${@:2}"; do
      if [ -n "$STEP_NEXT" ]; then STEP="$a"; STEP_NEXT=""; continue; fi
      case "$a" in --step) STEP_NEXT=1 ;; *) REST+=("$a") ;; esac
    done
    ID="${REST[0]:?需要 displayId（0=主屏）}"; W="${REST[1]:-720}"; Q="${REST[2]:-60}"
    EXTRA=""; [ -n "$STEP" ] && EXTRA=" --step $(printf %s "$STEP" | base64 -w0 2>/dev/null || printf %s "$STEP" | base64)"
    OUT="$(mika "shotjpg $ID $W $Q$EXTRA")"
    echo "$OUT" | grep -q '"ok":true' || { echo "${OUT:-shotjpg 无输出（守护进程没在跑？先 phone.sh up）}"; exit 1; }
    LOCAL="/tmp/phone-shot-$ID.jpg"
    if echo "$OUT" | grep -q '"unchanged":true' && [ -s "$LOCAL" ]; then
      echo "$OUT"; echo "local: $LOCAL（画面未变，未重新拉图）"; exit 0
    fi
    fetch "/data/local/tmp/mikaop/shot-$ID.jpg" "$LOCAL" raw
    WANT="$(echo "$OUT" | grep -o '"bytes":[0-9]*' | grep -o '[0-9]*')"
    if [ -n "$WANT" ] && [ "$(stat -c%s "$LOCAL" 2>/dev/null || stat -f%z "$LOCAL" 2>/dev/null || echo 0)" != "$WANT" ]; then
      "$ADB" -s "$SER" pull "/data/local/tmp/mikaop/shot-$ID.jpg" "$LOCAL" >/dev/null 2>&1
    fi
    echo "$OUT"; echo "local: $LOCAL"
    ;;
  tree)
    STEP=""; STEP_NEXT=""; REST=()
    for a in "${@:2}"; do
      if [ -n "$STEP_NEXT" ]; then STEP="$a"; STEP_NEXT=""; continue; fi
      case "$a" in --step) STEP_NEXT=1 ;; *) REST+=("$a") ;; esac
    done
    ID="${REST[0]:?需要 displayId（0=主屏）}"
    EXTRA=""; [ -n "$STEP" ] && EXTRA=" --step $(printf %s "$STEP" | base64 -w0 2>/dev/null || printf %s "$STEP" | base64)"
    OUT="$(mika "tree $ID$EXTRA")"
    echo "$OUT" | grep -q '"ok":true' || { echo "${OUT:-tree 无输出（守护进程没在跑？先 phone.sh up）}"; exit 1; }
    LOCAL="/tmp/phone-tree-$ID.json"
    fetch "/data/local/tmp/mikaop/tree-$ID.json" "$LOCAL" gz
    if ! python3 -c 'import json,sys; json.load(open(sys.argv[1]))' "$LOCAL" 2>/dev/null; then
      "$ADB" -s "$SER" pull "/data/local/tmp/mikaop/tree-$ID.json" "$LOCAL" >/dev/null 2>&1
    fi
    if [ -f "$SCRIPT_DIR/tree-compact.py" ]; then
      python3 "$SCRIPT_DIR/tree-compact.py" "$LOCAL"
    else
      echo "tree json: $LOCAL（同目录缺 tree-compact.py，未压紧凑文本）"
    fi
    ;;
  step)
    TEXT="${2:?需要步骤文字}"
    mika "island step $(printf %s "$TEXT" | base64 -w0 2>/dev/null || printf %s "$TEXT" | base64)"
    ;;
  pulse)
    NAME="${2:?需要动作名（如 tap/swipe/shot/tree 或中文短标）}"
    TARGET=""; FIN=""
    for a in "${@:3}"; do
      if [ "$a" = "end" ]; then FIN="end"; else TARGET="$a"; fi
    done
    OUT="$(mika "pulse $NAME $TARGET $FIN")"
    echo "$OUT" | grep -q '"ok":true' || { echo "${OUT:-pulse 无输出（守护进程没在跑？先 phone.sh up）}"; exit 1; }
    echo "$OUT"
    ;;
  type)
    ID="${2:?需要 displayId}"; shift 2
    [ $# -ge 1 ] || { echo "需要输入的文字" >&2; exit 2; }
    B64="$(printf %s "$*" | base64 -w0 2>/dev/null || printf %s "$*" | base64)"
    OUT="$(mika "type $ID $B64")"
    echo "${OUT:-无输出（守护进程没在跑？先 phone.sh up）}"
    echo "$OUT" | grep -q '"ok":true'
    ;;
  waitfor)
    ID="${2:?需要 displayId}"
    if [ -n "${3:-}" ] && [ -n "${4:-}" ] && ! printf %s "$3" | grep -q '^[0-9][0-9]*$' && printf %s "$4" | grep -q '^[0-9][0-9]*$'; then
      OUT="$(mika "$*")"  # 旧式：waitfor <id> <Base64> <超时ms> 原样透传
    else
      TIMEOUT="${3:?需要超时毫秒}"; shift 3
      [ $# -ge 1 ] || { echo "需要目标文字" >&2; exit 2; }
      B64="$(python3 -c 'import base64,json,sys; print(base64.b64encode(json.dumps(sys.argv[1:],ensure_ascii=False).encode()).decode())' "$@")"
      OUT="$(mika "waitfor $ID $B64 $TIMEOUT")"
    fi
    echo "${OUT:-无输出（守护进程没在跑？先 phone.sh up）}"
    echo "$OUT" | grep -q '"ok":true'
    ;;
  launch)
    # 虚拟屏静音启动：id!=0 时启动前按包 AppOps PLAY_AUDIO=ignore，只静音
    # 该应用，不动系统媒体音量、不影响主屏听歌；记账，down 时恢复 allow。
    # 新守护进程自带静音引用计数(mute_refcount 能力位),脚本侧不再记账。
    if [ "${2:-0}" != "0" ] && [ -n "${3:-}" ] && ! grep -q '"mute_refcount":true' "$STATE_DIR/daemon-caps.json" 2>/dev/null; then
      need_serial
      "$ADB" -s "$SER" shell "cmd appops set $3 PLAY_AUDIO ignore" >/dev/null 2>&1 \
        && echo "$3" >> "$STATE_DIR/muted-pkgs"
    fi
    OUT="$(mika "$*")"
    echo "${OUT:-无输出（守护进程没在跑？先 phone.sh up）}"
    echo "$OUT" | grep -q '"ok":true'
    ;;
  open)
    OUT="$(mika "$*")"
    echo "${OUT:-无输出（守护进程没在跑？先 phone.sh up）}"
    if echo "$OUT" | grep -q '"ok":true'; then
      DID="$(echo "$OUT" | grep -o '"displayId":[0-9]*' | grep -o '[0-9]*' | head -1)"
      [ -n "$DID" ] && sess add-display "$DID" >/dev/null
      exit 0
    fi
    exit 1
    ;;
  close)
    OUT="$(mika "$*")"
    echo "${OUT:-无输出（守护进程没在跑？先 phone.sh up）}"
    echo "$OUT" | grep -q '"ok":true' && sess remove-display "${2:-0}" >/dev/null
    echo "$OUT" | grep -q '"ok":true'
    ;;
  closeall|tap|swipe|key|recipe|record)
    # 守护进程命令透传：launch <id> <包名> / tap <id> <x> <y> 等，参数见 docs/INTERFACE.md
    OUT="$(mika "$*")"
    echo "${OUT:-无输出（守护进程没在跑？先 phone.sh up）}"
    echo "$OUT" | grep -q '"ok":true'
    ;;
  down)
    need_serial
    # 只关本会话的屏;还有别的会话在跑就只释放本会话,不停守护进程。
    for DID in $(sess displays); do
      mika "close $DID" >/dev/null 2>&1
      sess remove-display "$DID" >/dev/null
    done
    REMAIN="$(sess release)"
    if [ "${REMAIN:-0}" != "0" ]; then
      echo "down: 会话 $SESSION 已释放,还有 $REMAIN 个会话在跑(守护进程不停)"
      exit 0
    fi
    if [ -f "$STATE_DIR/muted-pkgs" ]; then
      sort -u "$STATE_DIR/muted-pkgs" | while read -r pkg; do
        [ -n "$pkg" ] && "$ADB" -s "$SER" shell "cmd appops set $pkg PLAY_AUDIO allow" >/dev/null 2>&1
      done
      rm -f "$STATE_DIR/muted-pkgs"
    fi
    mika closeall >/dev/null 2>&1
    mika stop >/dev/null 2>&1
    # mode 切回 virtual：mode.txt 在应用私有目录，有 root（adb root 或 su）写得进就生效；
    # 普通 shell 写不进（SELinux）则忽略——它只影响岛文案，不靠它把关（见 docs/INTERFACE.md）
    "$ADB" -s "$SER" shell 'printf virtual > /data/data/com.an.tartop/files/mode.txt 2>/dev/null || su -c "printf virtual > /data/data/com.an.tartop/files/mode.txt" 2>/dev/null' >/dev/null 2>&1 || true
    if [ "${2:-}" = "--disconnect" ]; then
      "$ADB" disconnect "$SER" >/dev/null 2>&1
      rm -f "$STATE_FILE"
      echo "down: 守护进程已停，adb 已断开"
    else
      echo "down: 守护进程已停（adb 保持连接，下次 up 更快；要断开加 --disconnect）"
    fi
    ;;
  *)
    echo "usage: phone.sh pair <地址:端口> <配对码> | connect <地址:端口> | status | up '岛文字' | open | launch <id> <包名> | tree <id> | shot <id> | tap <id> <x> <y> | type <id> <文字> | waitfor <id> <超时ms> <文字...> | recipe run <配方> | record start|stop|status | step '步骤' | pulse <动作> [目标] [end] | play <路径> | close <id> | down [--disconnect]" >&2
    exit 2
    ;;
esac
