#!/usr/bin/env bash
# extract_deb.sh — 把 Hermes canary .deb 解包到 build/stage/，幂等（同输入同输出），
# 并校验 sha256。
#
# 用法:
#   scripts/extract_deb.sh --deb /tmp/fk/mirror/hermes-termux.deb
#   scripts/extract_deb.sh --deb X.deb --stage build/stage --expected-sha256 <hex>
#
# 行为:
#   1. 若给了 --expected-sha256（或同目录有 <deb>.sha256），先校验；不符即拒。
#   2. dpkg-deb -x 解到 --stage（默认 build/stage），每次先清空该目录。
#   3. 打印清单：文件数、symlink 数、总字节、ELF 数，并落一份 MANIFEST.txt。
#
# 退出码: 0 成功; 2 参数错误; 3 sha256 不符; 4 解包工具缺失/解包失败。
set -euo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
DEB=""
STAGE="$REPO_ROOT/build/stage"
EXPECTED_SHA=""
REPORT="$REPO_ROOT/build/extract-manifest.txt"

usage() {
  sed -n '2,20p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --deb) DEB="${2:-}"; shift 2 ;;
    --stage) STAGE="${2:-}"; shift 2 ;;
    --expected-sha256) EXPECTED_SHA="${2:-}"; shift 2 ;;
    --report) REPORT="${2:-}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "$DEB" || ! -f "$DEB" ]]; then
  echo "FAIL: 缺少或找不到 --deb 指定的文件: '${DEB}'" >&2
  exit 2
fi
DEB="$(cd -- "$(dirname -- "$DEB")" && pwd)/$(basename -- "$DEB")"
command -v dpkg-deb >/dev/null || { echo "FAIL: 缺少 dpkg-deb" >&2; exit 4; }
command -v sha256sum >/dev/null || { echo "FAIL: 缺少 sha256sum" >&2; exit 4; }

# sha256 期望值：显式参数优先，其次同目录 <deb>.sha256（取第一个字段）。
if [[ -z "$EXPECTED_SHA" && -f "${DEB}.sha256" ]]; then
  EXPECTED_SHA="$(awk '{print $1; exit}' "${DEB}.sha256")"
fi
ACTUAL_SHA="$(sha256sum "$DEB" | awk '{print $1}')"
DEB_BYTES="$(stat -c '%s' "$DEB")"

if [[ -n "$EXPECTED_SHA" ]]; then
  if [[ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]]; then
    echo "FAIL: sha256 不符" >&2
    echo "  esperado: $EXPECTED_SHA" >&2
    echo "  obtido:   $ACTUAL_SHA" >&2
    exit 3
  fi
  SHA_STATUS="OK (validado)"
else
  SHA_STATUS="未提供期望值（仅记录，不校验）"
fi

echo "== extract_deb =="
echo "deb:    $DEB"
echo "bytes:  $DEB_BYTES"
echo "sha256: $ACTUAL_SHA ($SHA_STATUS)"
echo "stage:  $STAGE"

# 幂等：重建暂存目录，避免旧文件混入。
rm -rf -- "$STAGE"
mkdir -p -- "$STAGE"
if ! dpkg-deb -x "$DEB" "$STAGE"; then
  echo "FAIL: dpkg-deb -x 失败" >&2
  exit 4
fi

# 清单统计（用 Python 一次性走查，避免 3 万文件多次 find 抖动）。
mkdir -p -- "$(dirname -- "$REPORT")"
python3 - "$STAGE" "$REPORT" <<'PY'
import os, sys, hashlib
stage, report = sys.argv[1], sys.argv[2]
files = links = elf = 0
total = 0
elf_list = []
for dp, _dn, fn in os.walk(stage):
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
                    elf_list.append(os.path.relpath(p, stage))
        except OSError:
            pass
lines = [
    f"stage        {stage}",
    f"deb_bytes    (见头部)",
    f"files        {files}",
    f"symlinks     {links}",
    f"elf          {elf}",
    f"total_bytes  {total}",
    "",
    "# ELF 相对路径清单",
    *sorted(elf_list),
]
with open(report, "w", encoding="utf-8") as fh:
    fh.write("\n".join(lines) + "\n")
print(f"files     {files}")
print(f"symlinks  {links}")
print(f"elf       {elf}")
print(f"bytes     {total}")
print(f"manifest  {report}")
PY

echo "== extract_deb OK =="
