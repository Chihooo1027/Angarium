#!/usr/bin/env python3
"""pack_payload.py — 把重写后的暂存树打成可分发、可校验的引擎 payload 归档。

输入：M0/M1 的暂存树（deb 原始布局 `<stage>/data/data/com.termux/files/usr/...`，
      已由 rewrite_prefix.py 重写前缀、patch_is_termux.py 打补丁）。
输出：`<out>.tar.gz`（顶层即目标前缀根：`lib/hermes-agent/...`、`bin/...`）
      + `<out>.tar.gz.sha256`（同目录）
      + 归档内 `payload-manifest.json`（版本、契约号、计数、整树 sha256）。

为什么是 tar.gz 而不是 zip：
  payload 里有 75 个 symlink + 需要保留可执行位。tar 原生保存两者，
  Android（toybox tar，Android 9+ 自带）解包即可复原；Info-ZIP 的 zip
  虽然也能存 symlink，但 toybox unzip 不保证还原。壳的解包命令统一用
  `tar -xzf`。

契约号 shell_contract=1 的含义（壳侧按此实现）：
  - 归档顶层映射到 `/data/local/tmp/angarium`（即 `prefix` 字段）
  - `bin/hermes`、`bin/hermes-agent`、`bin/hermes-acp` 是指向
    `../lib/hermes-agent/bin/<name>` 的软链
  - `bin/sh` 是指向 `/system/bin/sh` 的软链（上游 launcher 的 shebang 需要它）
  - 舱单在归档根 `payload-manifest.json`，字段见上

退出码: 0 成功; 2 参数/路径错误; 4 暂存树缺关键目录。
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import os
import sys
import tarfile
from pathlib import Path

REQUIRED_DIRS = ("lib/hermes-agent", "lib/hermes-agent/app", "lib/hermes-agent/venv",
                 "lib/hermes-agent/tools", "lib/hermes-agent/bin")
REQUIRED_FILES = ("lib/hermes-agent/manifest.json",
                  "lib/hermes-agent/bin/hermes")
# 默认裁剪（文档里的 M0 计划：删 tests / website / contributors）
DEFAULT_PRUNE = ("lib/hermes-agent/app/tests",
                 "lib/hermes-agent/app/website",
                 "lib/hermes-agent/app/contributors")
LAUNCHERS = ("hermes", "hermes-agent", "hermes-acp")


def _sha256_file(path: Path, buf: int = 1 << 20) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            b = fh.read(buf)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def collect(stage_usr: Path, prune: tuple[str, ...]) -> tuple[list[dict], list[str]]:
    """走查 stage_usr，返回 (条目列表, 被裁剪路径列表)。条目与 tar 成员一一对应。"""
    entries: list[dict] = []
    pruned: list[str] = []
    prune_set = {p.strip("/") for p in prune}
    for dirpath, dirnames, filenames in os.walk(stage_usr):
        rel_dir = os.path.relpath(dirpath, stage_usr)
        rel_dir = "" if rel_dir == "." else rel_dir.replace(os.sep, "/")
        # 目录裁剪（就地改 dirnames，os.walk 不再深入）
        keep = []
        for d in sorted(dirnames):
            rel = f"{rel_dir}/{d}" if rel_dir else d
            if rel in prune_set:
                pruned.append(rel)
                continue
            if d == "__pycache__" or d == ".mypy_cache" or d == ".pytest_cache":
                pruned.append(rel)
                continue
            keep.append(d)
        dirnames[:] = keep
        for name in sorted(filenames):
            rel = f"{rel_dir}/{name}" if rel_dir else name
            if name.endswith((".pyc", ".pyo")):
                pruned.append(rel)
                continue
            p = Path(dirpath) / name
            st = p.lstat()
            if p.is_symlink():
                entries.append({"path": rel, "type": "symlink",
                                "target": os.readlink(p), "mode": st.st_mode & 0o7777})
            else:
                entries.append({
                    "path": rel, "type": "file", "size": st.st_size,
                    "mode": st.st_mode & 0o7777,
                    # 可执行位决定 tar 物化后的 mode，也进树指纹
                    "sha256": _sha256_file(p),
                })
    entries.sort(key=lambda e: e["path"])
    return entries, pruned


def tree_fingerprint(entries: list[dict]) -> str:
    h = hashlib.sha256()
    for e in entries:
        if e["type"] == "symlink":
            h.update(f"L\0{e['path']}\0{e['target']}\n".encode("utf-8"))
        else:
            h.update(f"F\0{e['path']}\0{e['mode']:04o}\0{e['sha256']}\n".encode("utf-8"))
    return h.hexdigest()


def build_manifest(entries: list[dict], *, engine_version: str, deb_sha256: str,
                   prefix: str, prune: tuple[str, ...], source_commit: str) -> dict:
    files = [e for e in entries if e["type"] == "file"]
    return {
        "schema": 1,
        "name": "angarium-payload",
        "shell_contract": 1,
        "prefix": prefix,
        "engine_version": engine_version,
        "engine_deb_sha256": deb_sha256 or None,
        "built_from_commit": source_commit or None,
        "counts": {
            "files": len(files),
            "symlinks": len(entries) - len(files),
            "bytes": sum(e["size"] for e in files),
        },
        "pruned": list(prune),
        "tree_sha256": tree_fingerprint(entries),
        "requires": {"abi": "arm64-v8a", "interpreter": "/system/bin/linker64"},
    }


def write_archive(stage_usr: Path, entries: list[dict], manifest: dict, out: Path) -> None:
    out.parent.mkdir(parents=True, exist_ok=True)
    # 固定 gzip mtime=0、tar 成员时间统一为 SOURCE_EPOCH_DATE，保证同一输入同字节输出。
    epoch = int(os.environ.get("SOURCE_DATE_EPOCH", "1767225600"))  # 2026-01-01T00:00:00Z
    with open(out, "wb") as raw:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0) as gz:
            with tarfile.open(fileobj=gz, mode="w", format=tarfile.PAX_FORMAT) as tf:
                # 1. 舱单
                mb = json.dumps(manifest, indent=2, ensure_ascii=False,
                                sort_keys=True).encode("utf-8")
                ti = tarfile.TarInfo("payload-manifest.json")
                ti.size = len(mb)
                ti.mtime = epoch
                ti.mode = 0o644
                tf.addfile(ti, io.BytesIO(mb))
                # 2. 壳契约软链
                for name in LAUNCHERS:
                    ti = tarfile.TarInfo(f"bin/{name}")
                    ti.type = tarfile.SYMTYPE
                    ti.linkname = f"../lib/hermes-agent/bin/{name}"
                    ti.mtime = epoch
                    ti.mode = 0o777
                    tf.addfile(ti)
                ti = tarfile.TarInfo("bin/sh")
                ti.type = tarfile.SYMTYPE
                ti.linkname = "/system/bin/sh"
                ti.mtime = epoch
                ti.mode = 0o777
                tf.addfile(ti)
                # 2b. 目录条目：toybox tar 0.8.13 在「无目录条目 + 目录名与同级普通文件同名」
                # 时会解析错路径（报 bad symlink、跳过条目、返回 1）。显式写目录条目可避开
                # 该路径（本地 toybox 0.8.9 与 0.8.13 同类 bug 已复现/验证）。
                dirs = set()
                for e in entries:
                    d = e["path"].rsplit("/", 1)[0] if "/" in e["path"] else ""
                    while d:
                        dirs.add(d)
                        d = d.rsplit("/", 1)[0] if "/" in d else ""
                for d in sorted(dirs):
                    ti = tarfile.TarInfo(d)
                    ti.type = tarfile.DIRTYPE
                    ti.mode = 0o755
                    ti.mtime = epoch
                    tf.addfile(ti)
                # 3. 正文条目（按 path 排序，已含 symlink）
                for e in entries:
                    p = stage_usr / e["path"]
                    ti = tarfile.TarInfo(e["path"])
                    ti.mtime = epoch
                    if e["type"] == "symlink":
                        ti.type = tarfile.SYMTYPE
                        ti.linkname = e["target"]
                        ti.mode = 0o777
                        tf.addfile(ti)
                    else:
                        ti.type = tarfile.REGTYPE
                        ti.mode = e["mode"]
                        ti.size = e["size"]
                        with open(p, "rb") as fh:
                            tf.addfile(ti, fh)


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description="打包 Angarium 引擎 payload（tar.gz）")
    ap.add_argument("--stage-usr", required=True,
                    help="暂存树的 usr 目录（.../data/data/com.termux/files/usr）")
    ap.add_argument("--out", required=True, help="输出归档路径，如 build/Angarium-payload-<ver>.tar.gz")
    ap.add_argument("--prefix", default="/data/local/tmp/angarium")
    ap.add_argument("--engine-version", default="0.0.0")
    ap.add_argument("--deb-sha256", default="")
    ap.add_argument("--source-commit", default=os.environ.get("GITHUB_SHA", ""))
    ap.add_argument("--prune", action="append", default=None,
                    help="额外裁剪的相对目录（可重复）；传空串表示不裁剪默认项")
    ap.add_argument("--no-default-prune", action="store_true")
    args = ap.parse_args(argv)

    stage_usr = Path(args.stage_usr)
    if not stage_usr.is_dir():
        print(f"FAIL: 暂存树不存在: {stage_usr}", file=sys.stderr)
        return 2
    for d in REQUIRED_DIRS:
        if not (stage_usr / d).is_dir():
            print(f"FAIL: 暂存树缺关键目录: {d}", file=sys.stderr)
            return 4
    for f in REQUIRED_FILES:
        if not (stage_usr / f).is_file():
            print(f"FAIL: 暂存树缺关键文件: {f}", file=sys.stderr)
            return 4

    prune: tuple[str, ...] = () if args.no_default_prune else tuple(DEFAULT_PRUNE)
    if args.prune:
        extra = tuple(p for p in args.prune if p)
        prune = () if extra == ("",) else prune + extra

    print(f"扫描: {stage_usr}")
    entries, pruned = collect(stage_usr, prune)
    manifest = build_manifest(entries, engine_version=args.engine_version,
                              deb_sha256=args.deb_sha256, prefix=args.prefix,
                              prune=prune, source_commit=args.source_commit)
    out = Path(args.out)
    print(f"写入: {out}")
    write_archive(stage_usr, entries, manifest, out)
    sha = _sha256_file(out)
    Path(str(out) + ".sha256").write_text(f"{sha}  {out.name}\n", encoding="utf-8")

    print(f"files     {manifest['counts']['files']}")
    print(f"symlinks  {manifest['counts']['symlinks']}")
    print(f"bytes     {manifest['counts']['bytes']}")
    print(f"pruned    {', '.join(pruned) or '(none)'}")
    print(f"tree_sha256 {manifest['tree_sha256']}")
    print(f"archive   {out}  {out.stat().st_size} B  sha256={sha}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
