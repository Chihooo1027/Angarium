#!/usr/bin/env python3
"""verify_payload.py — 校验打过包的 payload 归档本身（流式读，不解包到盘）。

检查项（全部真实读归档内容，不信任外部记录）：
  [1] 归档可被 tarfile 解析；成员无重复
  [2] 根舱单 payload-manifest.json 存在，schema=1 / shell_contract=1 / prefix 正确
  [3] 壳契约软链：bin/{hermes,hermes-agent,hermes-acp} -> ../lib/hermes-agent/bin/<name>
      bin/sh -> /system/bin/sh
  [4] 必备目录与文件（lib/hermes-agent/{app,venv,tools,bin,runtime-libs} 等）
  [5] 成员路径与软链目标无 Termux 挂载根残留
  [6] 按舱单口径重算 tree_sha256，必须等于舱单值（归档内容 == 被校验过的树）
  [7] 计数（files/symlinks/bytes）等于舱单值

「树」口径与 pack_payload.py 一致：不含舱单文件本身、不含 4 个壳契约软链。
  （那 5 个成员由壳侧契约产生，不来自上游解包树。）

退出码: 0 通过; 1 有项失败; 2 参数/文件错误。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
import tarfile
from pathlib import Path

SRC_PREFIX = "/data/data/com.termux/files/usr"
LAUNCHERS = ("hermes", "hermes-agent", "hermes-acp")
CONTRACT_MEMBERS = {"bin/hermes", "bin/hermes-agent", "bin/hermes-acp",
                    "bin/sh", "payload-manifest.json"}
REQ_FILES = ("lib/hermes-agent/manifest.json", "lib/hermes-agent/bin/hermes",
             "lib/hermes-agent/app/hermes_constants.py",
             "lib/hermes-agent/venv/pyvenv.cfg",
             "lib/hermes-agent/tools/facts.json",
             "lib/hermes-agent/app/hermes_cli/web_dist/index.html")
REQ_DIRS = ("lib/hermes-agent/app", "lib/hermes-agent/venv",
            "lib/hermes-agent/tools", "lib/hermes-agent/bin",
            "lib/hermes-agent/runtime-libs")


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--archive", required=True)
    ap.add_argument("--expect-prefix", default="/data/local/tmp/angarium")
    args = ap.parse_args(argv)

    fails = 0

    def ok(msg: str) -> None:
        print(f"  [PASS] {msg}")

    def bad(msg: str) -> None:
        nonlocal fails
        fails += 1
        print(f"  [FAIL] {msg}")

    arc = Path(args.archive)
    if not arc.is_file():
        print(f"FAIL: 归档不存在: {arc}", file=sys.stderr)
        return 2
    print(f"== verify_payload: {arc} ({arc.stat().st_size} B) ==")

    entries: dict[str, dict] = {}
    dup: list[str] = []
    manifest_raw: bytes | None = None
    dirs: set[str] = set()
    with tarfile.open(arc, "r:gz") as tf:
        for ti in tf:
            name = ti.name.lstrip("./") if ti.name.startswith("./") else ti.name
            if name in entries:
                dup.append(name)
            if ti.isdir():
                dirs.add(name.rstrip("/"))
                continue
            if ti.islnk():
                bad(f"[1] 出现硬链接（本契约不允许）: {name}")
                entries[name] = {"type": "hardlink", "target": ti.linkname, "mode": 0}
                continue
            if ti.issym():
                entries[name] = {"type": "symlink", "target": ti.linkname,
                                 "mode": ti.mode & 0o7777}
                continue
            fh = tf.extractfile(ti)
            h = hashlib.sha256()
            n = 0
            while True:
                b = fh.read(1 << 20)
                if not b:
                    break
                h.update(b)
                n += len(b)
            if n != ti.size:
                bad(f"[1] 读到长度与头部不符: {name} {n} != {ti.size}")
            entries[name] = {"type": "file", "size": n, "mode": ti.mode & 0o7777,
                             "sha256": h.hexdigest()}
            if name == "payload-manifest.json":
                manifest_raw = None  # 下面单独再读（避免这里用过期 fh）

    if manifest_raw is None:
        with tarfile.open(arc, "r:gz") as tf:
            for ti in tf:
                if ti.name == "payload-manifest.json":
                    manifest_raw = tf.extractfile(ti).read()
                    break

    if dup:
        bad(f"[1] 成员重复 {len(dup)} 个: {dup[:3]}")
    else:
        ok(f"[1] 归档可读，条目 {len(entries)} + 目录 {len(dirs)}")

    if manifest_raw is None:
        bad("[2] 缺 payload-manifest.json")
        print("==== RESULT: FAIL ====")
        return 1
    manifest = json.loads(manifest_raw.decode("utf-8"))

    # ---------- [2] 舱单 ----------
    if manifest.get("schema") == 1 and manifest.get("shell_contract") == 1:
        ok(f"[2] 舱单 schema=1 shell_contract=1 engine={manifest.get('engine_version')}")
    else:
        bad(f"[2] 舱单字段不对: schema={manifest.get('schema')} "
            f"contract={manifest.get('shell_contract')}")
    if manifest.get("prefix") == args.expect_prefix:
        ok(f"[2] prefix={manifest['prefix']}")
    else:
        bad(f"[2] prefix={manifest.get('prefix')!r} != {args.expect_prefix!r}")

    # ---------- [3] 壳契约软链 ----------
    for name in LAUNCHERS:
        e = entries.get(f"bin/{name}")
        want = f"../lib/hermes-agent/bin/{name}"
        if e and e["type"] == "symlink" and e["target"] == want:
            ok(f"[3] bin/{name} -> {want}")
        else:
            bad(f"[3] bin/{name} 应为软链 -> {want}，实际 {e}")
    e = entries.get("bin/sh")
    if e and e["type"] == "symlink" and e["target"] == "/system/bin/sh":
        ok("[3] bin/sh -> /system/bin/sh")
    else:
        bad(f"[3] bin/sh 应为软链 -> /system/bin/sh，实际 {e}")

    # ---------- [4] 必备件 ----------
    missing = [f for f in REQ_FILES if f not in entries]
    missing += [d for d in REQ_DIRS if not any(k.startswith(d + "/") for k in entries)]
    if missing:
        bad(f"[4] 缺必备件: {', '.join(missing[:6])}")
    else:
        ok(f"[4] 必备 {len(REQ_FILES)} 文件 / {len(REQ_DIRS)} 目录齐全")

    # ---------- [5] Termux 挂载根残留（结构层） ----------
    residual = []
    for k, e in entries.items():
        if k.startswith(SRC_PREFIX):
            residual.append(("path", k))
        if e["type"] == "symlink" and e["target"].startswith(SRC_PREFIX):
            residual.append(("symlink", f"{k} -> {e['target']}"))
    if residual:
        bad(f"[5] Termux 前缀残留 {len(residual)} 处，例: {residual[:3]}")
    else:
        ok("[5] 成员路径/软链目标无 Termux 挂载根残留")

    # ---------- [6][7] 按「树」口径复算指纹与计数 ----------
    tree = {k: e for k, e in entries.items() if k not in CONTRACT_MEMBERS}
    h = hashlib.sha256()
    for k in sorted(tree):
        e = tree[k]
        if e["type"] == "symlink":
            h.update(f"L\0{k}\0{e['target']}\n".encode("utf-8"))
        elif e["type"] == "file":
            h.update(f"F\0{k}\0{e['mode']:04o}\0{e['sha256']}\n".encode("utf-8"))
    got = h.hexdigest()
    want = manifest.get("tree_sha256")
    if got == want:
        ok(f"[6] tree_sha256 复现一致 {got[:16]}…")
    else:
        bad(f"[6] tree_sha256 不符 got={got[:16]}… want={str(want)[:16]}…")

    files = [e for e in tree.values() if e["type"] == "file"]
    links = [e for e in tree.values() if e["type"] == "symlink"]
    c = manifest.get("counts") or {}
    got_counts = (len(files), len(links), sum(e["size"] for e in files))
    want_counts = (c.get("files"), c.get("symlinks"), c.get("bytes"))
    if got_counts == want_counts:
        ok(f"[7] 计数一致 files={got_counts[0]} symlinks={got_counts[1]} bytes={got_counts[2]}")
    else:
        bad(f"[7] 计数不符 got={got_counts} want={want_counts}")

    print("==== RESULT: " + ("PASS" if fails == 0 else f"FAIL ({fails} 项)") + " ====")
    return 0 if fails == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
