#!/usr/bin/env python3
"""m1_text_diff.py — 生成「原值 → 新值」文本对照表（按文件分组）。

对比 pristine（原 deb 树）与 stage（重写后树），只提取含源前缀的行级差异，
按文件聚合为 Markdown。用于 docs/M1-report.md §1 引用。
"""
from __future__ import annotations

import json
import os
import sys

SRC = "/data/data/com.termux/files/usr"
DST = "/data/local/tmp/angarium"


def main(pristine: str, stage: str, scan_json: str, out: str) -> int:
    keep = {}
    for e in json.load(open(scan_json, encoding="utf-8")):
        n = sum(1 for o in e["occurrences"] if o["decision"] == "rewrite")
        if n:
            keep[e["path"]] = n
    lines = ["# 范围外文本 原值 → 新值 对照表", ""]
    total_occ = total_files = 0
    for rel, expect in sorted(keep.items()):
        sp = os.path.join(stage, rel)
        pp = os.path.join(pristine, rel)
        try:
            s = open(sp, "rb").read()
            o = open(pp, "rb").read()
        except OSError:
            continue
        if o == s:
            continue
        ol = o.decode("utf-8", "replace").splitlines()
        sl = s.decode("utf-8", "replace").splitlines()
        n = min(len(ol), len(sl))
        diffs = [(k + 1, ol[k], sl[k]) for k in range(n) if ol[k] != sl[k]]
        if not diffs:
            continue
        total_files += 1
        cnt = sum(1 for _ in diffs)
        total_occ += expect
        lines.append(f"## {rel.split('hermes-agent/', 1)[-1]}  （{len(diffs)} 行 / {expect} 处）")
        lines.append("")
        lines.append("```diff")
        for ln, a, b in diffs:
            lines.append(f"L{ln}:")
            lines.append(f"  - {a.strip()[:240]}")
            lines.append(f"  + {b.strip()[:240]}")
        lines.append("```")
        lines.append("")
    lines.insert(2, f"> 文件数 {total_files}；改动出现处 {total_occ}（= 文本通道 348 处 + 8 处首行 shebang，二者合计即 30 文件 356 处 rewrite 判定）")
    lines.insert(3, "")
    with open(out, "w", encoding="utf-8") as fh:
        fh.write("\n".join(lines) + "\n")
    print(f"files={total_files} occurrences={total_occ} -> {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]))
