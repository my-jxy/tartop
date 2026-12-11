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
#   phone.sh step '步骤文字'        换岛语义步骤（≤9 字）
#   phone.sh pulse <动作> [目标] [end]   主屏动作脉冲（主屏注入前后包住）
#   phone.sh play <手机上音频路径>  语音播报（文件放 /data/local/tmp/）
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
  "$ADB" -s "$SER" shell "APK=\$(pm path com.an.tartop | sed 's/^package://'); CLASSPATH=\$APK app_process /system/bin $CTL $*" 2>/dev/null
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
    TEXT="${2:-操作中}"
    "$ADB" -s "$SER" shell 'pm path com.an.tartop' >/dev/null 2>&1 \
      || { echo "挞控未装：先 adb install 挞控 APK" >&2; exit 1; }
    a11y_heal
    if ! daemon_alive; then
      "$ADB" -s "$SER" shell "mkdir -p /data/local/tmp/mikaop; APK=\$(pm path com.an.tartop | sed 's/^package://'); setsid sh -c \"CLASSPATH=\$APK app_process /system/bin $CTL daemon\" >/data/local/tmp/mikaop/daemon.out 2>&1 < /dev/null &" >/dev/null 2>&1
      "$ADB" -s "$SER" shell 'for i in $(seq 1 50); do p=$(cat /data/local/tmp/mikaop/daemon.pid 2>/dev/null); [ -n "$p" ] && [ -d /proc/$p ] && exit 0; sleep 0.2; done; exit 1' >/dev/null 2>&1
    fi
    PING="$(mika ping)"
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
  play)
    PATH_ARG="${2:?需要音频文件路径（如 /data/local/tmp/voice.wav）}"
    OUT="$(mika "play $PATH_ARG")"
    echo "${OUT:-play 无输出（守护进程没在跑？先 phone.sh up）}"
    echo "$OUT" | grep -q '"ok":true'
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
    if [ "${2:-0}" != "0" ] && [ -n "${3:-}" ]; then
      need_serial
      "$ADB" -s "$SER" shell "cmd appops set $3 PLAY_AUDIO ignore" >/dev/null 2>&1 \
        && echo "$3" >> "$STATE_DIR/muted-pkgs"
    fi
    OUT="$(mika "$*")"
    echo "${OUT:-无输出（守护进程没在跑？先 phone.sh up）}"
    echo "$OUT" | grep -q '"ok":true'
    ;;
  open|close|closeall|tap|swipe|key|recipe|record)
    # 守护进程命令透传：open / launch <id> <包名> / tap <id> <x> <y> 等，参数见 docs/INTERFACE.md
    OUT="$(mika "$*")"
    echo "${OUT:-无输出（守护进程没在跑？先 phone.sh up）}"
    echo "$OUT" | grep -q '"ok":true'
    ;;
  down)
    need_serial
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
