#!/usr/bin/env bash
# verify_prefix.sh — 校验前缀重写后的 payload，输出 PASS/FAIL 与原始命令结果。
#
# 用法:
#   scripts/verify_prefix.sh
#   scripts/verify_prefix.sh --root build/stage --prefix /data/local/tmp/angarium
#
# 语义（与 rewrite_prefix.py 一致）:
#   「残留」仅指 mount root 仍指向 Termux 前缀，即路径**起始**为
#   /data/data/com.termux/files/usr。payload 内层的字面段
#   （如 tools/python/data/data/com.termux/files/usr/...）是 deb 自身布局，
#   按设计保留，不视为残留。
#
# 检查项（全部打印原始结果，不做静默推断）:
#   1. readelf -d 全量扫描：RUNPATH/RPATH 各条目中仍以 Termux 前缀开头的
#      ELF 文件数 == 0
#   2. 残留以 Termux 前缀开头的 shebang 文件数 == 0
#   3. 残留以 Termux 前缀开头的绝对 symlink 数 == 0（相对链接不计、不误改）
#   4. sys.prefix：本机无 qemu / 非 aarch64，无法真正运行解释器，故给出
#      「未运行，静态证据如下」，静态解析 _sysconfigdata 的 prefix/exec_prefix
#      是否等于目标前缀
#   5. 打印总文件数、ELF 数、被改文件数（读 rewrite-stats JSON）、耗时
#
# 退出码: 0 = PASS; 1 = FAIL; 2 = 参数/路径错误。
set -uo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
ROOT="$REPO_ROOT/build/stage"
PREFIX="${ANGARIUM_HOME:-/data/local/tmp/angarium}"
STATS="$REPO_ROOT/build/rewrite-stats.json"
SRC_PREFIX="/data/data/com.termux/files/usr"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --root) ROOT="${2:-}"; shift 2 ;;
    --prefix) PREFIX="${2:-}"; shift 2 ;;
    --stats) STATS="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,26p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done
PREFIX="${PREFIX%/}"

[[ -d "$ROOT" ]] || { echo "FAIL: root 不存在: $ROOT" >&2; exit 2; }
command -v readelf >/dev/null || { echo "FAIL: 缺少 readelf" >&2; exit 2; }

START=$(date +%s.%N)
FAILED=0

echo "================= verify_prefix ================="
echo "root:      $ROOT"
echo "prefix:    $PREFIX"
echo "source:    $SRC_PREFIX"

# ---- 1. ELF RUNPATH 残留 ----------------------------------------------------
echo
echo "---- [1] ELF RUNPATH/RPATH 残留（mount root 仍为 Termux） ----"
MAP="$REPO_ROOT/build/verify-elf-map.txt"
python3 - "$ROOT" "$MAP" "$SRC_PREFIX" <<'PY'
import os, sys, subprocess
root, out, src = sys.argv[1], sys.argv[2], sys.argv[3]
rows = []      # (relpath, runpath)
elf_total = 0
for dp, _dn, fn in os.walk(root):
    for name in fn:
        p = os.path.join(dp, name)
        if os.path.islink(p):
            continue
        try:
            with open(p, "rb") as fh:
                if fh.read(4) != b"\x7fELF":
                    continue
        except OSError:
            continue
        elf_total += 1
        r = subprocess.run(["readelf", "-d", p], capture_output=True, text=True)
        for line in r.stdout.splitlines():
            if "(RUNPATH)" in line or "(RPATH)" in line:
                rows.append((os.path.relpath(p, root), line.split("[", 1)[1].rsplit("]", 1)[0]))
                break
resid = [rel for rel, val in rows
         if any(entry.startswith(src) for entry in val.split(":"))]
with open(out, "w", encoding="utf-8") as fh:
    fh.write(f"# ELF total: {elf_total}\n")
    for rel, val in rows:
        fh.write(f"{rel}\t{val}\n")
print(f"ELF 总数 .......................... {elf_total}")
print(f"ELF 含 RUNPATH/RPATH ............... {len(rows)}")
print(f"其中 mount root 仍为 Termux ....... {len(resid)}")
for r in resid[:5]:
    print("    " + r)
sys.exit(0 if not resid else 3)
PY
if [[ $? -eq 0 ]]; then echo "  [1] PASS"; else echo "  [1] FAIL"; FAILED=1; fi

# ---- 2. shebang 残留 --------------------------------------------------------
echo
echo "---- [2] shebang 残留（解释器仍为 Termux 前缀） ----"
python3 - "$ROOT" "$SRC_PREFIX" <<'PY'
import os, sys
root, src = sys.argv[1], sys.argv[2]
hits = []
total = 0
for dp, _dn, fn in os.walk(root):
    for name in fn:
        p = os.path.join(dp, name)
        if os.path.islink(p):
            continue
        try:
            with open(p, "rb") as fh:
                head = fh.read(256)
        except OSError:
            continue
        if head[:4] == b"\x7fELF" or not head.startswith(b"#!"):
            continue
        nl = head.find(b"\n")
        first = head if nl < 0 else head[:nl]
        if b"\x00" in first:
            continue
        total += 1
        # 解释器就是 '#'!' 之后、去掉前导空白后的部分
        body = first[2:].decode("latin-1")
        interp = body.lstrip(" \t")
        if interp.startswith(src):
            hits.append(os.path.relpath(p, root))
print(f"shebang 文件总数 ................... {total}")
print(f"其中解释器仍为 Termux 前缀 ......... {len(hits)}")
for h in hits[:5]:
    print("    " + h)
sys.exit(0 if not hits else 3)
PY
if [[ $? -eq 0 ]]; then echo "  [2] PASS"; else echo "  [2] FAIL"; FAILED=1; fi

# ---- 3. 绝对 symlink 残留 ---------------------------------------------------
echo
echo "---- [3] 绝对 symlink 残留（目标仍以 Termux 前缀开头） ----"
python3 - "$ROOT" "$SRC_PREFIX" <<'PY'
import os, sys
root, src = sys.argv[1], sys.argv[2]
abs_hit, rel_hit, abs_total, rel_total = [], [], 0, 0
for dp, dn, fn in os.walk(root):
    for name in list(dn) + list(fn):
        p = os.path.join(dp, name)
        if not os.path.islink(p):
            continue
        t = os.readlink(p)
        if t.startswith("/"):
            abs_total += 1
            if t.startswith(src):
                abs_hit.append((os.path.relpath(p, root), t))
        else:
            rel_total += 1
            if src in t:
                rel_hit.append((os.path.relpath(p, root), t))
print(f"绝对 symlink 总数 .................. {abs_total}")
print(f"其中目标仍为 Termux 前缀 ........... {len(abs_hit)}")
print(f"相对 symlink 总数 .................. {rel_total}")
print(f"其中含 Termux 段（按设计保留） ..... {len(rel_hit)}")
for r, t in abs_hit[:5]:
    print(f"    {r} -> {t}")
sys.exit(0 if not abs_hit else 3)
PY
if [[ $? -eq 0 ]]; then echo "  [3] PASS"; else echo "  [3] FAIL"; FAILED=1; fi

# ---- 4. sys.prefix（静态证据） ---------------------------------------------
echo
echo "---- [4] sys.prefix ----"
echo "未运行 aarch64 解释器（本机 x86_64 且无 qemu）。静态证据如下："
python3 - "$ROOT" "$PREFIX" "$SRC_PREFIX" <<'PY'
import os, sys, re
root, prefix, src = sys.argv[1], sys.argv[2], sys.argv[3]
files = []
for dp, _dn, fn in os.walk(root):
    for name in fn:
        if name.startswith("_sysconfigdata") and name.endswith(".py"):
            files.append(os.path.join(dp, name))
if not files:
    print("  (未找到 _sysconfigdata*.py)  => 静态 FAIL")
    sys.exit(3)
ok = True
for f in sorted(files):
    txt = open(f, encoding="utf-8", errors="replace").read()
    def grab(key):
        m = re.search(rf"^\s*'{key}':\s*'([^']*)'", txt, re.M)
        return m.group(1) if m else None
    p, ep = grab("prefix"), grab("exec_prefix")
    head = open(f, encoding="utf-8", errors="replace").readline().rstrip()
    print(f"  文件: {os.path.relpath(f, root)}")
    print(f"    首行: {head[:80]}")
    print(f"    'prefix'      = {p!r}")
    print(f"    'exec_prefix' = {ep!r}")
    print(f"    以 Termux 前缀开头的路径条数 = {len(re.findall(re.escape(src), txt))}")
    good = (p == prefix and ep == prefix and src not in txt)
    print(f"    期望 {prefix!r} -> {'OK' if good else 'MISMATCH'}")
    ok = ok and good
sys.exit(0 if ok else 3)
PY
if [[ $? -eq 0 ]]; then echo "  [4] PASS（静态）"; else echo "  [4] FAIL（静态）"; FAILED=1; fi

# ---- 5. 总量 / 耗时 --------------------------------------------------------
echo
echo "---- [5] 总量 / 耗时 ----"
python3 - "$ROOT" <<'PY'
import os, sys
root = sys.argv[1]
files = links = elf = total = 0
for dp, _dn, fn in os.walk(root):
    for name in fn:
        p = os.path.join(dp, name)
        if os.path.islink(p):
            links += 1
            continue
        try:
            st = os.lstat(p)
        except OSError:
            continue
        files += 1
        total += st.st_size
        try:
            with open(p, "rb") as fh:
                if fh.read(4) == b"\x7fELF":
                    elf += 1
        except OSError:
            pass
print(f"文件总数 .......................... {files}")
print(f"symlink 总数 ....................... {links}")
print(f"ELF 总数 ........................... {elf}")
print(f"总字节 ............................. {total}")
PY
if [[ -f "$STATS" ]]; then
  python3 - "$STATS" <<'PY'
import json, sys
s = json.load(open(sys.argv[1]))
changed = (s.get("elf_rewritten", 0) + s.get("shebang_rewritten", 0)
           + s.get("sysconfig_rewritten", 0) + s.get("symlinks_rewritten", 0))
print(f"被改文件数 (rewrite-stats) ......... {changed}")
print(f"  elf={s.get('elf_rewritten')} shebang={s.get('shebang_rewritten')} "
      f"sysconfig={s.get('sysconfig_rewritten')}({s.get('sysconfig_occurrences')} 处) "
      f"symlink={s.get('symlinks_rewritten')}")
PY
else
  echo "被改文件数 ......................... n/a（无 $STATS）"
fi
END=$(date +%s.%N)
echo "耗时 ............................... $(awk "BEGIN{printf \"%.2fs\", $END-$START}")"

echo
if [[ "$FAILED" == "0" ]]; then
  echo "==== RESULT: PASS ===="
  exit 0
else
  echo "==== RESULT: FAIL ===="
  exit 1
fi
