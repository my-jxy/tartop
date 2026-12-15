#!/usr/bin/env python3
# 挞控配方回放器 v2:默认把配方同步到手机、由守护进程设备侧闭环回放,
# 电脑侧只触发一次并收日志/结果/存证截图;--local 退回 v1 电脑侧逐步驱动。
#   run.py <配方名|配方路径> [--from-step N] [--local]
# 退出码:0=成功 1=某步失败(已截图存证) 42=gate 人工步暂停(已写 gate-state)
#         2=用法/配方错误 3=通道或守护进程错误
# 等应用一律走守护进程 waitfor(设备侧就绪轮询),回放器自己不睡应用的觉;
# 每步与每次 mika 调用的耗时都进日志,结尾给链路分解(动作/等待/地板/开销)。
import base64
import json
import os
import re
import subprocess
import sys
import time

BASE = os.environ.get("TARTOP_HOME", os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
RECIPES_DIR = os.path.join(BASE, "recipes")
STATE_DIR = os.path.join(RECIPES_DIR, "state")
LOG_DIR = os.path.join(RECIPES_DIR, "logs")
FAIL_DIR = os.path.join(RECIPES_DIR, "failures")
ADB = os.environ.get("ADB", "adb")
PHONE_SH = os.environ.get("TARTOP_PHONE_SH") or os.path.join(BASE, "tools", "phone.sh")
SERIAL = os.environ.get("TARTOP_SERIAL") or os.environ.get("ANDROID_SERIAL", "")
CTL = "com.wangzan101.mika.shell.MikaCtlMain"
EXIT_GATE = 42

T0 = time.time()
LOG_LINES = []


def now_ms():
    return int((time.time() - T0) * 1000)


def log(msg):
    line = f"[{now_ms() / 1000:9.3f}s] {msg}"
    print(line, flush=True)
    LOG_LINES.append(line)


class MikaError(Exception):
    pass


class StepFail(Exception):
    def __init__(self, step_no, reason):
        super().__init__(reason)
        self.step_no = step_no
        self.reason = reason


class GatePause(Exception):
    def __init__(self, matched):
        super().__init__(matched)
        self.matched = matched


# 链路记账:各类耗时(毫秒)累计,结尾出分解
acct = {"action": 0, "wait": 0, "tree": 0, "calls": 0}


def mika(args, timeout=60, kind="action"):
    """经 VM 的 adbd 转发调一次守护进程命令,返回解析后的 JSON dict。"""
    cmdline = (
        "APK=$(pm path com.an.tartop | sed 's/^package://'); "
        f"CLASSPATH=$APK app_process /system/bin {CTL} " + " ".join(str(a) for a in args)
    )
    t = time.time()
    try:
        p = subprocess.run(
            [ADB] + (["-s", SERIAL] if SERIAL else []) + ["shell", cmdline],
            capture_output=True, text=True, timeout=timeout,
        )
    except subprocess.TimeoutExpired:
        raise MikaError(f"mika {' '.join(map(str, args))} 超时({timeout}s)")
    dur = int((time.time() - t) * 1000)
    acct["calls"] += 1
    if kind in acct:
        acct[kind] += dur
    out = (p.stdout or "").strip().splitlines()
    if not out:
        raise MikaError(f"mika {' '.join(map(str, args))} 无输出(守护进程没在跑?)")
    try:
        return json.loads(out[-1]), dur
    except json.JSONDecodeError:
        raise MikaError(f"mika 返回不可解析: {out[-1][:200]}")


def mika_ok(args, timeout=60, kind="action"):
    res, dur = mika(args, timeout=timeout, kind=kind)
    return res, dur


def b64json(obj):
    return base64.b64encode(json.dumps(obj, ensure_ascii=False).encode()).decode()


def do_waitfor(display, texts, timeout_ms, why):
    """调守护进程 waitfor;成功返回 (命中的文字, 实际等待ms),失败抛 StepFail 前先返回 None。"""
    res, dur = mika(
        ["waitfor", display, b64json(texts), timeout_ms],
        timeout=timeout_ms / 1000 + 30, kind="wait",
    )
    if res.get("ok"):
        log(f"    waitfor({why}) 命中「{res.get('matched')}」 设备侧等 {res.get('waitedMs')}ms / {res.get('rounds')} 轮 (调用 {dur}ms)")
        return res.get("matched"), res.get("waitedMs", 0)
    log(f"    waitfor({why}) 超时: {res.get('error')}")
    return None, dur


def fetch_tree(display):
    """经 phone.sh tree(gzip 通道)取全量树 JSON 到 VM /tmp 并读回。

    读树失败必须停步,绝不许拿上一轮的旧树点按(评审严重项 8):调
    phone.sh 前先删旧文件,phone.sh 非零退出直接抛错,读回前再验
    文件 mtime 不早于本次调用起点,三道一起堵死旧树冒充新树。
    """
    t = time.time()
    if not os.path.isfile(PHONE_SH):
        raise MikaError(f"TARTOP_PHONE_SH 指向的脚本不存在({PHONE_SH}):--local 模式读树需要 phone.sh(默认设备侧回放不需要)")
    path = f"/tmp/phone-tree-{display}.json"
    try:
        os.remove(path)
    except FileNotFoundError:
        pass
    try:
        p = subprocess.run([PHONE_SH, "tree", str(display)], capture_output=True, text=True, timeout=60)
    except subprocess.TimeoutExpired:
        # 复审修复：超时统一转 MikaError 停步（仍零点按），不 traceback 退出
        raise MikaError("读树失败(phone.sh tree 超时 60s)")
    dur = int((time.time() - t) * 1000)
    acct["calls"] += 1
    acct["tree"] += dur
    if p.returncode != 0:
        tail = ((p.stderr or "") + (p.stdout or "")).strip().splitlines()
        raise MikaError(f"读树失败(phone.sh tree 退出码 {p.returncode}): {tail[-1] if tail else '无输出'}")
    try:
        if os.path.getmtime(path) < t:
            raise MikaError(f"读树失败({path} 不是本次新拉的树,mtime 早于调用起点)")
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except MikaError:
        raise
    except Exception as e:
        raise MikaError(f"读树 JSON 失败({path}): {e}")


def node_text(node, key):
    v = node.get(key)
    return v if isinstance(v, str) else ""


def find_anchor(tree, anchor):
    """在树里按文字找锚点:精确匹配优先,其次最深、其次面积最小;返回 (cx, cy, 命中原文) 或 None。"""
    best = [None]

    def walk(node, depth):
        for key in ("text", "description"):
            cand = node_text(node, key)
            if cand and (anchor == cand or anchor in cand):
                b = node.get("bounds")
                if b and len(b) == 4 and b[2] > b[0] and b[3] > b[1]:
                    area = (b[2] - b[0]) * (b[3] - b[1])
                    score = (1 if anchor == cand else 0, depth, -area)
                    if best[0] is None or score > best[0][0]:
                        best[0] = (score, (b[0] + b[2]) // 2, (b[1] + b[3]) // 2, cand)
        for ch in node.get("children") or []:
            walk(ch, depth + 1)

    for w in tree.get("windows") or []:
        root = w.get("root")
        if root:
            walk(root, 0)
    if best[0] is None:
        return None
    _, cx, cy, cand = best[0]
    return cx, cy, cand


def pull_shot(display, dest):
    """失败/gate 存证:先瘦身 JPG;新开的空屏可能还没帧,失败再退全图 PNG。"""
    res, _ = mika(["shot", display], timeout=45)
    src = f"/data/local/tmp/mikaop/shot-{display}.jpg"
    if not res.get("ok"):
        res, _ = mika(["shotfull", display], timeout=45)
        src = f"/data/local/tmp/mikaop/shot-{display}.png"
        dest = os.path.splitext(dest)[0] + ".png"
    if not res.get("ok"):
        return None
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    p = subprocess.run(
        [ADB] + (["-s", SERIAL] if SERIAL else []) + ["pull", src, dest],
        capture_output=True, text=True, timeout=60,
    )
    return dest if p.returncode == 0 and os.path.exists(dest) else None


class Runner:
    def __init__(self, recipe, recipe_name):
        self.recipe = recipe
        self.name = recipe_name
        self.display = None
        self.step_no = 0

    # ---------- 状态文件 ----------
    def write_state(self, fname, data):
        os.makedirs(STATE_DIR, exist_ok=True)
        with open(os.path.join(STATE_DIR, fname), "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)

    def read_state(self, fname):
        try:
            with open(os.path.join(STATE_DIR, fname), encoding="utf-8") as f:
                return json.load(f)
        except Exception:
            return None

    # ---------- 步骤执行 ----------
    def wait_block(self, display, spec, why):
        texts = spec.get("texts") or []
        if not texts:
            return
        timeout_ms = int(spec.get("timeoutMs", 15000))
        matched, _ = do_waitfor(display, texts, timeout_ms, why)
        if matched is None:
            raise StepFail(self.step_no, f"等待超时({why}): {texts} 未出现")

    def run_step(self, idx, step):
        self.step_no = idx
        typ = step.get("type")
        t = time.time()
        shown = dict(step)
        if typ == "type" and "text" in shown:
            shown["text"] = f"<{len(str(shown['text']))}字,已脱敏>"
        log(f"step {idx}: {typ} {json.dumps(shown, ensure_ascii=False)[:160]}")
        # 前置等待(等上一步的结果落定;gate/verify 自带等待语义,不再套)
        if step.get("waitBefore") and typ not in ("gate", "verify"):
            self.wait_block(self.display, step["waitBefore"], "waitBefore")

        if typ == "open":
            args = ["open"]
            if any(step.get(k) for k in ("width", "height", "dpi")):
                # 守护进程按位置认宽/高/dpi:三参一起发,缺的用 "-" 占位走主屏默认,
                # 只发写了的字段会错位(如只写 dpi:320 会被当成宽)
                args += [step.get(k) or "-" for k in ("width", "height", "dpi")]
            res, _ = mika_ok(args)
            if not res.get("ok"):
                raise StepFail(idx, f"open 失败: {res.get('error')}")
            self.display = res["displayId"]
            log(f"    -> display {self.display}")
        elif typ == "close":
            res, _ = mika_ok(["close", self.display])
            if not res.get("ok"):
                raise StepFail(idx, f"close 失败: {res.get('error')}")
            self.display = None
        elif typ == "launch":
            if step.get("freshStart"):
                subprocess.run([ADB] + (["-s", SERIAL] if SERIAL else []) + ["shell",
                                f"am force-stop {step['package']}"],
                               capture_output=True, timeout=30)
                log(f"    freshStart: 已强停 {step['package']},按冷启动打开")
            res, _ = mika_ok(["launch", self.display, step["package"]])
            if not res.get("ok"):
                raise StepFail(idx, f"launch 失败: {res.get('error')}")
            if res.get("code") not in (0, 4):
                meanings = {1: "用户正在主屏用这个 App", 2: "没有可启动的入口",
                            3: "启动出错", 7: "这个 App 正在另一块虚拟屏上给别的任务用",
                            8: "该用户副本不允许"}
                hint = meanings.get(res.get("code"), res.get("meaning"))
                raise StepFail(idx, f"launch {step['package']} code={res.get('code')} ({hint})")
        elif typ == "waitfor":
            self.wait_block(self.display, step, "waitfor")
        elif typ == "verify":
            self.wait_block(self.display, step, "verify")
        elif typ == "tap":
            x, y = step.get("x"), step.get("y")
            anchor = step.get("text")
            if anchor:
                tree = fetch_tree(self.display)
                hit = find_anchor(tree, anchor)
                if hit:
                    x, y, cand = hit
                    log(f"    锚点「{anchor}」命中「{cand}」-> ({x},{y})")
                elif x is not None and y is not None:
                    log(f"    锚点「{anchor}」未找到,退回坐标兜底 ({x},{y})")
                else:
                    raise StepFail(idx, f"锚点「{anchor}」在当前界面找不到,且无坐标兜底")
            if x is None or y is None:
                raise StepFail(idx, "tap 缺坐标与锚点")
            res, _ = mika_ok(["tap", self.display, int(x), int(y)])
            if not res.get("ok"):
                raise StepFail(idx, f"tap 失败: {res.get('error')}")
        elif typ == "swipe":
            args = ["swipe", self.display, step["x1"], step["y1"], step["x2"], step["y2"]]
            if step.get("durationMs"):
                args.append(step["durationMs"])
            res, _ = mika_ok(args)
            if not res.get("ok"):
                raise StepFail(idx, f"swipe 失败: {res.get('error')}")
        elif typ == "type":
            b64 = base64.b64encode(step.get("text", "").encode()).decode()
            res, _ = mika_ok(["type", self.display, b64])
            if not res.get("ok"):
                raise StepFail(idx, f"type 失败: {res.get('error')}")
        elif typ == "key":
            res, _ = mika_ok(["key", self.display, step["key"]])
            if not res.get("ok"):
                raise StepFail(idx, f"key 失败: {res.get('error')}")
        elif typ == "gate":
            ok_texts = step.get("okTexts") or []
            cap_texts = step.get("captchaTexts") or []
            timeout_ms = int(step.get("timeoutMs", 20000))
            matched, _ = do_waitfor(self.display, ok_texts + cap_texts, timeout_ms, "gate")
            if matched is None:
                raise StepFail(idx, f"gate 等待超时: 正常标记 {ok_texts} 与验证码标记 {cap_texts} 都未出现")
            if matched in ok_texts:
                log(f"    gate: 命中正常标记「{matched}」,跳过人工步")
            elif matched in cap_texts:
                raise GatePause(matched)
            else:
                raise StepFail(idx, f"gate 命中未分类文字「{matched}」")
        else:
            raise StepFail(idx, f"未知步骤类型: {typ}")

        if step.get("waitAfter") and typ not in ("gate", "verify"):
            self.wait_block(self.display, step["waitAfter"], "waitAfter")
        # 动作本身的系统级短延时(非等应用;等应用一律走 waitfor)
        post = int(step.get("postMs", 0))
        if post > 0:
            time.sleep(post / 1000)
        log(f"    ok ({int((time.time() - t) * 1000)}ms)")

    # ---------- 主流程 ----------
    def run(self, from_step):
        steps = self.recipe.get("steps") or []
        if not steps:
            log("配方没有步骤")
            return 2
        # 地板测速:3 次 ping 取中位,给链路分解用
        pings = []
        for _ in range(3):
            _, dur = mika(["ping"], kind="other")
            pings.append(dur)
        floor_ms = sorted(pings)[1]
        log(f"配方「{self.name}」共 {len(steps)} 步,from-step={from_step};单次调用地板中位 {floor_ms}ms")

        if from_step > 1:
            st = self.read_state("gate-state.json") or self.read_state("run-state.json")
            if st and st.get("recipe") == self.name and st.get("displayId"):
                self.display = st["displayId"]
                log(f"续跑:接管已有虚拟屏 display {self.display}(来自状态文件)")
            else:
                log("续跑但找不到可接管的虚拟屏状态,请从第 1 步重跑")
                return 2

        try:
            for idx, step in enumerate(steps, start=1):
                if idx < from_step:
                    continue
                self.run_step(idx, step)
                self.write_state("run-state.json", {
                    "recipe": self.name, "displayId": self.display,
                    "lastStepDone": idx, "atMs": int(time.time() * 1000),
                })
        except GatePause as g:
            shot = None
            if self.display is not None:
                shot = pull_shot(self.display, os.path.join(
                    STATE_DIR, f"gate-{self.name}-step{self.step_no}.jpg"))
            self.write_state("gate-state.json", {
                "recipe": self.name, "step": self.step_no,
                "displayId": self.display, "matchedCaptchaText": g.matched,
                "screenshot": shot, "atMs": int(time.time() * 1000),
                "resumeFromStep": self.step_no + 1,
            })
            log(f"GATE 暂停:第 {self.step_no} 步命中验证码标记「{g.matched}」;"
                f"现场截图={shot};人工处理后用 --from-step {self.step_no + 1} 续跑")
            self.summary(floor_ms)
            return EXIT_GATE
        except StepFail as e:
            shot = None
            if self.display is not None:
                ts = time.strftime("%Y%m%d-%H%M%S")
                shot = pull_shot(self.display, os.path.join(
                    FAIL_DIR, f"{self.name}-step{e.step_no}-{ts}.jpg"))
            log(f"失败:第 {e.step_no} 步 {e.reason};存证截图={shot}")
            self.summary(floor_ms)
            return 1
        self.summary(floor_ms)
        log("配方完成 ✅")
        return 0

    def summary(self, floor_ms):
        total = now_ms()
        floor_total = floor_ms * acct["calls"]
        rest = total - acct["action"] - acct["wait"] - acct["tree"]
        log(
            f"链路分解: 总 {total}ms | 动作调用 {acct['action']}ms | "
            f"waitfor 调用 {acct['wait']}ms | 取树 {acct['tree']}ms | "
            f"其余(本地/调度) {rest}ms | 调用 {acct['calls']} 次,固定地板约 "
            f"{floor_total}ms ≈ {floor_total * 100 // max(total, 1)}%"
        )



# ---------- v2 设备侧回放(默认) ----------
PHONE_RECIPE_DIR = "/data/local/tmp/mikaop/recipes"


def adb(args, timeout=60):
    return subprocess.run([ADB] + (["-s", SERIAL] if SERIAL else []) + args,
                          capture_output=True, text=True, timeout=timeout)


def recipe_budget_s(recipe):
    """设备侧回放的电脑侧等待上限:各步超时总和 + 余量(与守护进程客户端同口径)。"""
    total = 0
    for s in recipe.get("steps") or []:
        total += int(s.get("timeoutMs", 0))
        total += int((s.get("waitBefore") or {}).get("timeoutMs", 0))
        total += int((s.get("waitAfter") or {}).get("timeoutMs", 0))
        total += int(s.get("postMs", 0)) + 5000
    return max(180, min(1800, total // 1000 + 240))


def run_device(recipe, name, path, from_step):
    """同步配方 → 触发守护进程 recipe run → 拉回日志/截图 → 对齐 v1 退出码与状态文件。"""
    t_sync = time.time()
    fname = name + ".json"
    # 一次 adb 调用完成建目录+写配方(base64 过 shell,省一次调用地板;配方文件小)
    with open(path, "rb") as f:
        raw = f.read()
    b64 = base64.b64encode(raw).decode()
    r = adb(["shell", f"mkdir -p {PHONE_RECIPE_DIR} && echo {b64} | base64 -d > "
                      f"{PHONE_RECIPE_DIR}/{fname} && wc -c < {PHONE_RECIPE_DIR}/{fname}"],
            timeout=120)
    got = (r.stdout or "").strip().splitlines()
    if r.returncode != 0 or not got or got[-1].strip() != str(len(raw)):
        log(f"通道错误: 配方同步失败 rc={r.returncode} out={r.stdout.strip()[:120]} "
            f"err={r.stderr.strip()[:200]}")
        return 3
    sync_ms = int((time.time() - t_sync) * 1000)
    budget = recipe_budget_s(recipe)
    log(f"配方「{name}」已同步到手机({sync_ms}ms),设备侧回放 from-step={from_step},等待上限 {budget}s")
    t_run = time.time()
    try:
        res, dur = mika(["recipe", "run", fname, from_step], timeout=budget, kind="other")
    except MikaError as e:
        log(f"通道错误: {e}")
        return 3
    run_ms = int((time.time() - t_run) * 1000)
    code = int(res.get("exitCode", 0 if res.get("ok") else 1))
    # 拉回设备侧逐步日志并原样打印(时间戳为设备侧相对时间)
    log_path = res.get("logPath")
    if log_path:
        local_log = os.path.join(LOG_DIR, os.path.basename(log_path))
        os.makedirs(LOG_DIR, exist_ok=True)
        if adb(["pull", log_path, local_log], timeout=120).returncode == 0:
            with open(local_log, encoding="utf-8") as f:
                for line in f.read().splitlines():
                    print(line, flush=True)
                    LOG_LINES.append(line)
            log(f"设备侧日志: {local_log}")
    # 存证截图拉回 v1 的落点(失败→failures/,gate→state/)
    shot_local = None
    shot_phone = res.get("screenshot")
    if shot_phone:
        dest_dir = STATE_DIR if code == EXIT_GATE else FAIL_DIR
        os.makedirs(dest_dir, exist_ok=True)
        shot_local = os.path.join(dest_dir, os.path.basename(shot_phone))
        if adb(["pull", shot_phone, shot_local], timeout=120).returncode != 0:
            shot_local = None
    # 状态文件与 v1 对齐(续跑/人工处理都认这份)
    runner = Runner(recipe, name)
    if code == EXIT_GATE:
        runner.write_state("gate-state.json", {
            "recipe": name, "step": res.get("gateStep"),
            "displayId": res.get("displayId"),
            "matchedCaptchaText": res.get("matchedCaptchaText"),
            "screenshot": shot_local, "atMs": int(time.time() * 1000),
            "resumeFromStep": (res.get("gateStep") or 0) + 1,
        })
        log(f"GATE 暂停:第 {res.get('gateStep')} 步命中验证码标记"
            f"「{res.get('matchedCaptchaText')}」;现场截图={shot_local};"
            f"人工处理后用 --from-step {(res.get('gateStep') or 0) + 1} 续跑")
    elif code == 1:
        log(f"失败:第 {res.get('failedStep')} 步 {res.get('error')};存证截图={shot_local}")
    elif code == 0:
        log("配方完成 ✅")
    else:
        log(f"配方错误: {res.get('error')}")
    overhead = sync_ms + max(0, run_ms - int(res.get("totalMs", 0)))
    log(f"链路分解: 设备侧回放 {res.get('totalMs')}ms | 电脑侧开销(同步+触发+回传)约 {overhead}ms"
        f" | 触发往返 {dur}ms")
    return code


def main():
    argv = sys.argv[1:]
    from_step = 1
    if "--from-step" in argv:
        i = argv.index("--from-step")
        from_step = int(argv[i + 1])
        argv = argv[:i] + argv[i + 2:]
    local_mode = "--local" in argv
    if local_mode:
        argv = [a for a in argv if a != "--local"]
    if len(argv) != 1:
        print("usage: run.py <配方名|路径> [--from-step N] [--local]")
        return 2
    arg = argv[0]
    path = arg if os.path.isfile(arg) else os.path.join(RECIPES_DIR, arg + ".json")
    if not os.path.isfile(path):
        print(f"配方不存在: {path}")
        return 2
    with open(path, encoding="utf-8") as f:
        recipe = json.load(f)
    name = recipe.get("name") or os.path.splitext(os.path.basename(path))[0]
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", str(name)) or ".." in str(name):
        print(f"配方 name 不合法: {name!r}(只许字母/数字/._-,且以字母或数字开头;它会拼进同步命令与日志文件名)")
        return 2
    os.makedirs(LOG_DIR, exist_ok=True)
    try:
        if local_mode:
            code = Runner(recipe, name).run(from_step)
        else:
            code = run_device(recipe, name, path, from_step)
    except MikaError as e:
        log(f"通道错误: {e}")
        code = 3
    logfile = os.path.join(LOG_DIR, f"{name}-{time.strftime('%Y%m%d-%H%M%S')}.log")
    with open(logfile, "w", encoding="utf-8") as f:
        f.write("\n".join(LOG_LINES) + "\n")
    print(f"日志: {logfile}")
    return code


if __name__ == "__main__":
    sys.exit(main())
