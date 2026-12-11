#!/usr/bin/env python3
"""把 mikaop 的控件树 JSON 压成给 Muse 读的紧凑文本(树优先工作流,2026-12-09)。

用法: tree-compact.py <tree-N.json> [--all]
默认只留「有文字/描述、或可点/可编辑/可滚动」的节点,纯容器剪掉;
每行带序号与中心点坐标(原始像素),点按时直接用。每行格式:
  [序号] 类名简写 "文字" @cx,cy [clickable] [editable] [bounds=l,t,r,b]
--all 时连容器也留(排版调试用)。
"""
import json
import sys


def short_class(cls: str) -> str:
    if not cls:
        return "?"
    return cls.rsplit(".", 1)[-1]


def walk(node, out, keep_all):
    text = (node.get("text") or "").strip()
    desc = (node.get("description") or "").strip()
    clickable = bool(node.get("clickable"))
    editable = bool(node.get("editable"))
    scrollable = bool(node.get("scrollable"))
    visible = node.get("visible", True)
    bounds = node.get("bounds") or []
    keep = keep_all or text or desc or clickable or editable or scrollable
    if keep and visible and len(bounds) == 4:
        l, t, r, b = bounds
        cx, cy = (l + r) // 2, (t + b) // 2
        label = text or desc
        flags = []
        if clickable:
            flags.append("clickable")
        if editable:
            flags.append("editable")
        if scrollable:
            flags.append("scrollable")
        if node.get("password"):
            flags.append("password")
        if not node.get("enabled", True):
            flags.append("disabled")
        line = f'[{len(out)}] {short_class(node.get("class", ""))}'
        if label:
            line += f' "{label}"'
        if desc and text:
            line += f' desc="{desc}"'
        line += f" @{cx},{cy}"
        if flags:
            line += " " + " ".join(flags)
        line += f" bounds={l},{t},{r},{b}"
        out.append(line)
    for child in node.get("children") or []:
        walk(child, out, keep_all)


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    keep_all = "--all" in sys.argv
    if not args:
        print("usage: tree-compact.py <tree-N.json> [--all]", file=sys.stderr)
        return 2
    with open(args[0], encoding="utf-8") as f:
        data = json.load(f)
    wins = data.get("windows")
    if not isinstance(wins, list):
        print("这不是控件树本体文件(像是命令回执,windows 是计数)。"
              "请传手机上 /data/local/tmp/mikaop/tree-<id>.json 拉回来的那份。", file=sys.stderr)
        return 2
    out = []
    for w in wins:
        title = w.get("title") or ""
        out.append(f"== window id={w.get('id')} type={w.get('type')} title={title!r} "
                   f"active={w.get('active')} focused={w.get('focused')}")
        root = w.get("root")
        if root:
            walk(root, out, keep_all)
    print("\n".join(out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
