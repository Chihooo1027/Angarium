#!/usr/bin/env python3
"""rewrite_prefix.py — 把 Hermes payload 里的 Termux 前缀重写为目标前缀。

源前缀（固定，来自 canary deb）:
    /data/data/com.termux/files/usr
目标前缀（可配置）:
    --prefix <P>   或环境变量 ANGARIUM_HOME=<P>
    默认: /data/local/tmp/angarium

覆盖四类，每类独立计数：

  a. ELF  — 所有 ELF 的 DT_RUNPATH（无则 DT_RPATH）。复用
            `scripts/lib/elf.py`（改编自上游 `app/pm/elf.py::set_runpath`）：
            原地覆盖字符串，新值必须能放进旧 span。
  b. shebang — 以 `#!` 开头的文本文件的首行解释器路径。ELF/二进制跳过。
  c. sysconfigdata — 所有 `_sysconfigdata*.py`：替换全部源前缀出现处
            （这些文件里的每一处都是安装根，包括 -L 等编译参数）。
  d. symlink — 仅处理目标为**绝对路径**且以源前缀开头的软链；相对链接
            一律不动（即使文本里含该段）。

关键语义（mount root）:
    payload 内在 `tools/python/data/data/com.termux/files/usr/...` 处自带一棵
    **嵌套** Python 树；这段是 deb 布局里的字面目录名，并非新的挂载根。
    因此 a/b/d 只重写路径**起始**的 mount root，保留内层字面段，避免把
    同一条路径里的前缀替换两次（否则绝对 symlink 会指向不存在的嵌套项）。
    c（sysconfigdata）例外：那里每一处都是安装根，按下标全量替换。

模式:
    --dry-run   只报告将改动什么，不落盘。
    （默认）    真实执行并落盘。

输出：可读统计块 +（可选）--json 计数文件。
退出码: 0 成功; 2 参数/路径错误; 5 某个 ELF 新值放不进 span; 6 目标前缀非法。
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from dataclasses import dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / "lib"))
import elf as elflib  # noqa: E402

SRC_PREFIX = "/data/data/com.termux/files/usr"
DEFAULT_PREFIX = "/data/local/tmp/angarium"


@dataclass
class Stats:
    dry_run: bool = False
    # a. ELF
    elf_total: int = 0
    elf_with_runpath: int = 0
    elf_rewritten: int = 0
    elf_unchanged: int = 0
    elf_no_fit: int = 0
    elf_no_runpath: int = 0
    # b. shebang
    shebang_candidates: int = 0
    shebang_rewritten: int = 0
    shebang_unchanged: int = 0
    # c. sysconfigdata
    sysconfig_files: int = 0
    sysconfig_rewritten: int = 0
    sysconfig_occurrences: int = 0
    # d. symlink
    symlinks_total: int = 0
    symlinks_absolute_prefixed: int = 0
    symlinks_rewritten: int = 0
    symlinks_relative_prefixed: int = 0  # 只统计含该段的相对链接；从不改动
    symlink_examples: list = field(default_factory=list)
    # e. 范围外文本（M1 新增：路径起始 mount root 重写）
    text_files_scanned: int = 0
    text_files_rewritten: int = 0
    text_occurrences_rewritten: int = 0
    text_occurrences_kept: int = 0
    text_kept_files: int = 0
    text_examples: list = field(default_factory=list)
    # 其他（仅统计，不在重写范围）
    other_text_prefixed: int = 0
    no_fit_paths: list = field(default_factory=list)


# --- 文本类（e）判定口径：与 scripts/scan_text_prefix.py 一致 -----------------
TEXT_DELIM = set(' \t\r\n"\'=:(,[<>`!{}*;|?/-')
TEXT_FLAGS = (
    "-isystem", "-L", "-I", "-Wl,-rpath=", "-Wl,-rpath,",
    "--prefix=", "--libdir=", "--includedir=", "--sbindir=",
    "--exec-prefix=", "--sysconfdir=", "--datarootdir=", "--with-",
)
# 上游源码/CI/文档资产、检测常量、deb 文档：保留不改（理由见 docs/M1-report.md §1）。
TEXT_KEEP_SOURCE = ("/app/.github/", "/app/scripts/termux/", "/app/scripts/build/",
                    "/app/tests/", "/app/website/", "/app/ui-tui/")
TEXT_KEEP_DETECTOR = ("/app/hermes_cli/tui_dist/entry.js",)
TEXT_KEEP_DOC = ("/share/doc/",)


def _text_keep_reason(rel: str) -> str | None:
    needle = "/" + rel.split("hermes-agent/", 1)[-1]
    if any(m in needle for m in TEXT_KEEP_SOURCE):
        return "keep-source"
    if any(m in needle for m in TEXT_KEEP_DETECTOR):
        return "keep-detector"
    if any(m in needle for m in TEXT_KEEP_DOC):
        return "keep-doc"
    return None


def _at_path_start(text: str, j: int) -> bool:
    if j == 0 or text[j - 1] in TEXT_DELIM:
        return True
    pre = text[:j]
    return any(pre.endswith(f) for f in TEXT_FLAGS)


def _rewrite_text_occurrences(text: str, src: str, dst: str) -> tuple[str, int, int]:
    """只重写路径起始的 mount root；返回 (新文本, 改写数, 保留数)。"""
    out, i, n = [], 0, 0
    kept = 0
    while True:
        j = text.find(src, i)
        if j < 0:
            break
        out.append(text[i:j])
        if _at_path_start(text, j):
            out.append(dst)
            n += 1
        else:
            out.append(src)
            kept += 1
        i = j + len(src)
    out.append(text[i:])
    return "".join(out), n, kept


def _remap_path(value: str, src: str, dst: str) -> str:
    """只重写路径起始的 mount root（源前缀 -> 目标前缀）。

    payload 内层字面段（如 tools/python/data/data/com.termux/files/usr/）
    属于 deb 自身布局，按设计保留；因此只处理开头那一处，避免双重替换。
    """
    if value.startswith(src):
        return dst + value[len(src):]
    return value


def _remap_runpath(value: str, src: str, dst: str) -> str:
    """对 RUNPATH/RPATH 按 ':' 拆分后，逐个条目重写起始 mount root。"""
    return ":".join(_remap_path(entry, src, dst) for entry in value.split(":"))


def _is_text_shebang(path: Path) -> bytes | None:
    """若文件是文本且以 '#!' 开头，返回首行（不含换行）；否则 None。

    用于跳过 ELF/二进制，避免破坏非文本文件。
    """
    try:
        with open(path, "rb") as fh:
            head = fh.read(512)
    except OSError:
        return None
    if head[:4] == b"\x7fELF":
        return None
    if not head.startswith(b"#!"):
        return None
    nl = head.find(b"\n")
    first = head if nl < 0 else head[:nl]
    if b"\x00" in first:
        return None
    return first


def _rewrite_shebang(path: Path, dry: bool) -> bool:
    """重写首行解释器（仅 mount root）。返回是否（将）改动。"""
    data = path.read_bytes()
    nl = data.find(b"\n")
    first = data if nl < 0 else data[:nl]
    text = first.decode("latin-1")
    if not text.startswith("#!"):
        return False
    body = text[2:]
    lead = body[: len(body) - len(body.lstrip(" \t"))]
    interp = body[len(lead):]
    new_interp = _remap_path(interp, SRC_PREFIX, _PREFIX)
    new_first = ("#!" + lead + new_interp).encode("latin-1")
    if new_first == first:
        return False
    if not dry:
        rest = b"" if nl < 0 else data[nl:]
        path.write_bytes(new_first + rest)
    return True


def _rewrite_sysconfig(path: Path, dry: bool) -> int:
    """全量替换源前缀；返回被替换的出现次数。"""
    try:
        text = path.read_text(encoding="utf-8")
    except (UnicodeDecodeError, OSError):
        return 0
    n = text.count(SRC_PREFIX)
    if n == 0:
        return 0
    if not dry:
        path.write_text(text.replace(SRC_PREFIX, _PREFIX), encoding="utf-8")
    return n


def _rewrite_symlink(path: Path, dry: bool) -> tuple[str, str, str] | None:
    """仅处理绝对目标且以源前缀开头的软链（mount root）。"""
    target = os.readlink(path)
    if target.startswith("/"):
        if target.startswith(SRC_PREFIX):
            new = _remap_path(target, SRC_PREFIX, _PREFIX)
            if new != target and not dry:
                path.unlink()
                os.symlink(new, path)
            return ("absolute", target, new)
        return None
    # 相对链接：一律不动。
    return None


def run(root: Path, stats: Stats) -> None:
    py_sysconfig_names: set[str] = set()

    # --- 第一遍：symlink、shebang；顺手收集 sysconfigdata ---
    for dirpath, dirnames, filenames in os.walk(root):
        # 目录软链出现在 dirnames 中（os.walk 不跟随）。
        dir_symlinks = [n for n in dirnames if (Path(dirpath) / n).is_symlink()]
        for name in list(dir_symlinks) + list(filenames):
            p = Path(dirpath) / name
            if p.is_symlink():
                stats.symlinks_total += 1
                target = os.readlink(p)
                if target.startswith("/"):
                    if target.startswith(SRC_PREFIX):
                        stats.symlinks_absolute_prefixed += 1
                        if len(stats.symlink_examples) < 5:
                            stats.symlink_examples.append(
                                (str(p.relative_to(root)), target)
                            )
                        if _rewrite_symlink(p, stats.dry_run):
                            stats.symlinks_rewritten += 1
                elif SRC_PREFIX in target:
                    stats.symlinks_relative_prefixed += 1
                continue

            if name.startswith("_sysconfigdata") and name.endswith(".py"):
                py_sysconfig_names.add(str(p))

            first = _is_text_shebang(p)
            if first is not None and SRC_PREFIX.encode() in first:
                stats.shebang_candidates += 1
                if _rewrite_shebang(p, stats.dry_run):
                    stats.shebang_rewritten += 1
                else:
                    stats.shebang_unchanged += 1

    # --- 第二遍：sysconfigdata ---
    for sp in sorted(py_sysconfig_names):
        stats.sysconfig_files += 1
        n = _rewrite_sysconfig(Path(sp), stats.dry_run)
        if n:
            stats.sysconfig_rewritten += 1
            stats.sysconfig_occurrences += n

    # --- 第三遍：ELF ---
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            p = Path(dirpath) / name
            if p.is_symlink() or not elflib.is_elf(p):
                continue
            stats.elf_total += 1
            try:
                old = elflib.read_runpath(p)
            except elflib.ElfError:
                stats.elf_no_runpath += 1
                continue
            stats.elf_with_runpath += 1
            if SRC_PREFIX not in old:
                continue
            new = _remap_runpath(old, SRC_PREFIX, _PREFIX)
            if new == old:
                continue
            try:
                changed = elflib.set_runpath(p, new) if not stats.dry_run else True
            except elflib.ElfError:
                stats.elf_no_fit += 1
                stats.no_fit_paths.append(
                    f"{p.relative_to(root)}  old={old!r} want={new!r}"
                )
                continue
            if changed:
                stats.elf_rewritten += 1
            else:
                stats.elf_unchanged += 1

    # --- 第四遍：范围外文本（路径起始 mount root 重写；内嵌字面段保留） ---
    for dirpath, _d, filenames in os.walk(root):
        for name in filenames:
            p = Path(dirpath) / name
            if p.is_symlink():
                continue
            try:
                with open(p, "rb") as fh:
                    if fh.read(4) == b"\x7fELF":
                        continue
                raw = p.read_bytes()
            except OSError:
                continue
            if SRC_PREFIX.encode() not in raw:
                continue
            if name.startswith("_sysconfigdata") and name.endswith(".py"):
                continue
            first = _is_text_shebang(p)
            if first is not None and SRC_PREFIX.encode() in first:
                stats.other_text_prefixed += 1
                continue
            rel = str(p.relative_to(root))
            stats.text_files_scanned += 1
            reason = _text_keep_reason(rel)
            try:
                text = raw.decode("utf-8")
                enc = "utf-8"
            except UnicodeDecodeError:
                try:
                    text = raw.decode("latin-1")
                    enc = "latin-1"
                except UnicodeDecodeError:
                    continue
            if reason:
                stats.text_occurrences_kept += text.count(SRC_PREFIX)
                stats.text_kept_files += 1
                continue
            new_text, n, kept = _rewrite_text_occurrences(text, SRC_PREFIX, _PREFIX)
            stats.text_occurrences_kept += kept
            if n:
                stats.text_files_rewritten += 1
                stats.text_occurrences_rewritten += n
                if len(stats.text_examples) < 8:
                    stats.text_examples.append(f"{rel}  ×{n}")
                if not stats.dry_run:
                    p.write_bytes(new_text.encode(enc))
            else:
                stats.text_kept_files += 1


def report(stats: Stats) -> None:
    mode = "DRY-RUN（不落盘）" if stats.dry_run else "真实执行"
    print(f"== rewrite_prefix [{mode}] ==")
    print(f"源前缀:   {SRC_PREFIX}")
    print(f"目标前缀: {_PREFIX}")
    print()
    print("[a] ELF RUNPATH/RPATH")
    print(f"    ELF 总数 .................... {stats.elf_total}")
    print(f"    含 RUNPATH/RPATH ............ {stats.elf_with_runpath}")
    print(f"    {('将重写' if stats.dry_run else '已重写'):<28} {stats.elf_rewritten}")
    print(f"    已在目标（no-op） ........... {stats.elf_unchanged}")
    print(f"    新值放不进 span ............. {stats.elf_no_fit}")
    print(f"    无 RUNPATH（跳过） ........... {stats.elf_no_runpath}")
    print("[b] shebang（文本）")
    print(f"    含源前缀的候选 .............. {stats.shebang_candidates}")
    print(f"    {('将重写' if stats.dry_run else '已重写'):<28} {stats.shebang_rewritten}")
    print(f"    已在目标（no-op） ........... {stats.shebang_unchanged}")
    print("[c] sysconfigdata")
    print(f"    _sysconfigdata 文件数 ....... {stats.sysconfig_files}")
    print(f"    {('将重写' if stats.dry_run else '已重写'):<28} {stats.sysconfig_rewritten}")
    print(f"    替换出现次数 ................ {stats.sysconfig_occurrences}")
    print("[d] symlink")
    print(f"    symlink 总数 ................. {stats.symlinks_total}")
    print(f"    绝对目标含源前缀 ............ {stats.symlinks_absolute_prefixed}")
    print(f"    {('将重写' if stats.dry_run else '已重写'):<28} {stats.symlinks_rewritten}")
    print(f"    相对目标含源前缀段 .......... {stats.symlinks_relative_prefixed}（按设计保留，不改）")
    print("[i] 范围外文本（M1：路径起始 mount root 重写）")
    print(f"    含源前缀的文本文件（不含 shebang/sysconfig） {stats.text_files_scanned}")
    print(f"    {('将重写' if stats.dry_run else '已重写')}文件数 ............ {stats.text_files_rewritten}")
    print(f"    {('将重写' if stats.dry_run else '已重写')}出现次数 ............ {stats.text_occurrences_rewritten}")
    print(f"    保留出现次数（内嵌/资产/文档） {stats.text_occurrences_kept}")
    print(f"    保留文件数（无可改/资产） ..... {stats.text_kept_files}")
    for line in stats.text_examples:
        print(f"    改: {line}")
    for rel, tgt in stats.symlink_examples:
        print(f"    symlink 例: {rel} -> {tgt}")
    for line in stats.no_fit_paths[:10]:
        print(f"    放不进: {line}")


def main(argv: list[str]) -> int:
    global _PREFIX
    ap = argparse.ArgumentParser(description="重写 Hermes payload 的 Termux 前缀。")
    ap.add_argument("--root", default=None,
                    help="payload 根（默认 build/stage，或环境变量 ANGARIUM_STAGE）")
    ap.add_argument("--prefix", default=None,
                    help=f"目标前缀（默认 ANGARIUM_HOME 或 {DEFAULT_PREFIX}）")
    ap.add_argument("--dry-run", action="store_true", help="只报告，不落盘")
    ap.add_argument("--json", default=None, help="把计数写入 JSON")
    args = ap.parse_args(argv)

    repo = Path(__file__).resolve().parent.parent
    root = Path(args.root or os.environ.get("ANGARIUM_STAGE") or repo / "build" / "stage")
    _PREFIX = (args.prefix or os.environ.get("ANGARIUM_HOME") or DEFAULT_PREFIX).rstrip("/")

    if not root.is_dir():
        print(f"FAIL: payload 根不存在: {root}", file=sys.stderr)
        return 2
    if not _PREFIX.startswith("/"):
        print(f"FAIL: 目标前缀必须为绝对路径: {_PREFIX}", file=sys.stderr)
        return 6
    if _PREFIX == SRC_PREFIX:
        print("FAIL: 目标前缀与源前缀相同，无需处理。", file=sys.stderr)
        return 6

    stats = Stats(dry_run=args.dry_run)
    run(root, stats)
    report(stats)
    print()
    print(f"== {('DRY-RUN 完成' if args.dry_run else '真实执行完成')} ==")

    if args.json:
        Path(args.json).write_text(json.dumps(stats.__dict__, indent=2, ensure_ascii=False))
        print(f"json: {args.json}")

    return 5 if stats.elf_no_fit else 0


_PREFIX = DEFAULT_PREFIX
if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
