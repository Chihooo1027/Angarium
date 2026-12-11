#!/usr/bin/env python3
"""scan_text_prefix.py — 扫描 payload 内「范围外文本」中的源前缀，输出判定清单。

范围与 rewrite_prefix.py 的第四遍一致：含有源前缀、且不是
shebang 首行命中、也不是 `_sysconfigdata*.py`、也不是 ELF 的文本文件。

判定口径（mount root vs 内嵌字面段）:
  仅当源前缀出现位置是「路径起始」时视为 mount root —— 即前面是字符串开头、
  或分隔符（空白/引号/=/:(,[<>`!{}*;|?-/），或已知编译 flag 后缀
  （-isystem/-L/-I/-Wl,-rpath= …）。否则视为 deb 布局内嵌字面段，保留不改。

输出 JSON: [{path, occurrences:[{line, col, value, decision, reason}]}]
决策:
  rewrite   — 路径起始的 mount root，将在安装根重写通道中改写。
  keep      — 内嵌字面段（tools/python/data/data/com.termux/files/usr/...）保留。
  keep-source — 上游源码/CI/文档资产（.github、scripts/termux、tests、website），
                不随安装根生效，保留并说明理由。
"""
from __future__ import annotations

import json
import os
import sys

SRC = "/data/data/com.termux/files/usr"

DELIM = set(' \t\r\n"\'=:(,[<>`!{}*;|?/-')
FLAGS = (
    "-isystem", "-L", "-I", "-Wl,-rpath=", "-Wl,-rpath,",
    "--prefix=", "--libdir=", "--includedir=", "--sbindir=",
    "--exec-prefix=", "--sysconfdir=", "--datarootdir=", "--with-",
)

# 上游源码 / CI / 文档资产：不随安装根生效，保留。
SOURCE_MARKERS = (
    "/app/.github/",
    "/app/scripts/termux/",
    "/app/scripts/build/",
    "/app/tests/",
    "/app/website/",
    "/app/ui-tui/",
)
# 检测 Termux 的常量：本安装不是 Termux，改写会让语义反转。
DETECTOR_MARKERS = (
    "/app/hermes_cli/tui_dist/entry.js",
)
# 纯文档（deb 内 share/doc），改写无语义收益。
DOC_MARKERS = ("/share/doc/",)


def _is_start(text: str, j: int) -> bool:
    if j == 0:
        return True
    if text[j - 1] in DELIM:
        return True
    pre = text[:j]
    return any(pre.endswith(f) for f in FLAGS)


def _needle(rel: str) -> str:
    return "/" + rel.split("hermes-agent/", 1)[-1]


def _classify(rel: str) -> str | None:
    """返回文件级排除类别，或 None 表示可作为重写候选。"""
    n = _needle(rel)
    if any(m in n for m in SOURCE_MARKERS):
        return "keep-source"
    if any(m in n for m in DETECTOR_MARKERS):
        return "keep-detector"
    if any(m in n for m in DOC_MARKERS):
        return "keep-doc"
    return None


def main(root: str, out: str) -> int:
    entries = []
    for dp, _dn, fn in os.walk(root):
        for name in fn:
            p = os.path.join(dp, name)
            if os.path.islink(p):
                continue
            try:
                with open(p, "rb") as fh:
                    if fh.read(4) == b"\x7fELF":
                        continue
                data = open(p, "rb").read()
            except OSError:
                continue
            if SRC.encode() not in data:
                continue
            head = data[:256]
            if head.startswith(b"#!"):
                first, _, rest = data.partition(b"\n")
                # 只有「首行命中且其余行无源前缀」才是纯 shebang 文件（归 [b] 通道）；
                # 首行之外仍有源前缀的（如 bin/hermes）仍属文本通道，须统计。
                if SRC.encode() in first and SRC.encode() not in rest:
                    continue
            if name.startswith("_sysconfigdata") and name.endswith(".py"):
                continue
            try:
                text = data.decode("utf-8")
            except UnicodeDecodeError:
                text = data.decode("latin-1")
            rel = os.path.relpath(p, root)
            excluded = _classify(rel)
            occ = []
            i = 0
            while True:
                j = text.find(SRC, i)
                if j < 0:
                    break
                line = text.count("\n", 0, j) + 1
                if excluded == "keep-source":
                    dec, why = "keep-source", "上游源码/CI/文档资产，不随安装根生效"
                elif excluded == "keep-detector":
                    dec, why = "keep-detector", "检测 Termux 的常量，改写会反转语义"
                elif excluded == "keep-doc":
                    dec, why = "keep-doc", "deb 内文档，改写无语义收益"
                elif _is_start(text, j):
                    dec, why = "rewrite", "路径起始 mount root"
                else:
                    dec, why = "keep", "deb 布局内嵌字面段（非路径起始）"
                occ.append({"line": line, "col": j, "value": SRC,
                            "decision": dec, "reason": why})
                i = j + 1
            entries.append({"path": rel, "occurrences": occ})
    with open(out, "w", encoding="utf-8") as fh:
        json.dump(entries, fh, ensure_ascii=False, indent=2)
    return 0


if __name__ == "__main__":
    root = sys.argv[1] if len(sys.argv) > 1 else "build/stage"
    out = sys.argv[2] if len(sys.argv) > 2 else "build/m1-scan.json"
    raise SystemExit(main(root, out))
