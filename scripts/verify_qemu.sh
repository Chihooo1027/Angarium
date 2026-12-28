#!/bin/sh
# verify_qemu.sh — 在 aarch64 用户态（qemu-user + binfmt）下验证前缀重写结果。
#
# 与 verify_prefix.sh / verify_on_device.sh 的分工：
#   verify_prefix.sh    —— 纯静态（readelf / 文本），宿主架构无关，已在本地跑通。
#   verify_on_device.sh —— 需要 adb + rooted Android 真机，输出 sys.prefix 等真实运行值。
#   本脚本             —— 介于两者之间：用 aarch64 用户态执行器做「能跑的那部分」，
#                          可在 GitHub Actions 托管 runner 与本地 docker 上运行。
#
# 能力边界（脚本会如实打印，不假装）：
#   可验证：aarch64 ELF 结构与 RUNPATH 指向、残留挂载根、aarch64 上运行 Python 逻辑
#           （is_android_install() 在 sys.platform 两种取值下的行为）、shebang 解释器存在性。
#   不可验证：payload 里的是 **bionic** ELF（PT_INTERP=/system/bin/linker64），
#           qemu-user 没有 Android sysroot 就无法真正 exec 它们；真机之外无法得到
#           这些二进制的真实 sys.prefix。脚本第 [4] 节专门复现并记录这一点。
#
# 用法：
#   scripts/verify_qemu.sh                       # 默认 --root build/stage
#   scripts/verify_qemu.sh --root build/stage-m0chain
#   scripts/verify_qemu.sh --image debian:trixie-slim --py-image python:3.12-slim
#
# 退出码：0 = PASS / 1 = FAIL / 2 = 参数或路径错误 / 3 = 环境不具备（未安装 docker 或
#         arm64 用户态不可用）—— 3 表示「未验证」，绝不折算成 PASS。
set -u

ROOT="build/stage"
PREFIX="/data/local/tmp/angarium"
SRC_PREFIX="/data/data/com.termux/files/usr"
IMAGE="debian:trixie-slim"
PY_IMAGE="python:3.12-slim"

while [ $# -gt 0 ]; do
  case "$1" in
    --root) ROOT="${2:-}"; shift 2 ;;
    --prefix) PREFIX="${2:-}"; shift 2 ;;
    --image) IMAGE="${2:-}"; shift 2 ;;
    --py-image) PY_IMAGE="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done
PREFIX="${PREFIX%/}"

[ -d "$ROOT" ] || { echo "FAIL: root 不存在: $ROOT" >&2; exit 2; }
# docker -v 要求绝对路径，统一转绝对
ROOT=$(cd "$ROOT" && pwd) || exit 2
command -v readelf >/dev/null 2>&1 || { echo "FAIL: 缺少 readelf（binutils）" >&2; exit 2; }

FAILS=0
pass() { echo "  [PASS] $*"; }
fail() { echo "  [FAIL] $*"; FAILS=$((FAILS + 1)); }

echo "==== verify_qemu: root=$ROOT prefix=$PREFIX ===="

# ---------------------------------------------------------------- [0] 工具链
echo
echo "---- [0] aarch64 用户态可用性 ----"
if ! command -v docker >/dev/null 2>&1; then
  echo "  SKIP: 未安装 docker —— 本脚本未执行任何 aarch64 运行验证。"
  echo "        CI 上由 docker/setup-qemu-action 提供同等能力。"
  echo "==== RESULT: SKIP (exit 3) ===="
  exit 3
fi
ARCH_OUT=$(timeout 180 docker run --rm --platform linux/arm64 "$IMAGE" uname -m 2>&1)
# docker 首次拉镜像会把 "Status: Downloaded newer image for ..." 打到 stderr；
# 2>&1 合并后必须滤掉这些行，只留真正的 stdout（否则误判为「不可用」）。
ARCH_LAST=$(echo "$ARCH_OUT" | tr -d '\r' | grep -v -E '^(Status:|Pulling|Unable to find image|Docker image.*not found|Pulled|Digest:)' | grep -v '^$' | tail -1)
if [ "$ARCH_LAST" != "aarch64" ]; then
  echo "  探测输出: $(echo "$ARCH_OUT" | tail -2 | tr '\n' ' ')"
  echo "  SKIP: 容器无法以 linux/arm64 运行 —— 本脚本未执行任何 aarch64 运行验证。"
  echo "==== RESULT: SKIP (exit 3) ===="
  exit 3
fi
pass "docker --platform linux/arm64 可用（uname -m = aarch64）"

# ------------------------------------------------------- [1] aarch64 ELF 清点
echo
echo "---- [1] aarch64 ELF 结构与解释器 ----"
# 一次 grep 批量识别 ELF magic（比逐文件 od 快两个数量级），再交给 readelf。
ELFLIST=$(mktemp)
ELFA64=$(mktemp)
INTERP_DIST=$(mktemp)
trap 'rm -f "$ELFLIST" "$ELFA64" "$INTERP_DIST"' EXIT INT TERM

# 用 grep -P 的 ELF magic 做单遍批扫（3.7 万文件约 3 秒），避免逐文件 fork。
find "$ROOT" -type f -size +1k -print0 2>/dev/null |
  xargs -0 -r grep -a -l -m1 -P '\x7fELF' 2>/dev/null > "$ELFLIST" || true
grep -v '^$' "$ELFLIST" > "$ELFLIST.tmp" 2>/dev/null && mv "$ELFLIST.tmp" "$ELFLIST"

count_lines() { n=$(grep -c . "$1" 2>/dev/null); echo "${n:-0}"; }
ELF_TOTAL=$(count_lines "$ELFLIST")
while IFS= read -r f; do
  readelf -h "$f" 2>/dev/null | grep -q 'AArch64' && echo "$f"
done < "$ELFLIST" > "$ELFA64"
A64_TOTAL=$(count_lines "$ELFA64")
echo "  ELF 文件总数 ...................... $ELF_TOTAL"
echo "  其中 AArch64 ...................... $A64_TOTAL"
[ "${A64_TOTAL:-0}" -gt 0 ] && pass "存在 aarch64 ELF" || fail "未找到 aarch64 ELF"

while IFS= read -r f; do
  readelf -l "$f" 2>/dev/null | sed -n 's/.*\[Requesting program interpreter: *\([^]]*\)\]/\1/p'
done < "$ELFA64" | sort | uniq -c | sort -rn > "$INTERP_DIST"
echo "  程序解释器分布（前 5）："
head -5 "$INTERP_DIST" | sed 's/^/    /'

# --------------------------------------------------- [2] RUNPATH 指向与残留
echo
echo "---- [2] DT_RUNPATH 指向目标前缀 / 残留挂载根 ----"
RUNPATH_TOTAL=0
RUNPATH_TO_TARGET=0
RUNPATH_RESIDUAL=0
while IFS= read -r f; do
  RP=$(readelf -d "$f" 2>/dev/null | sed -n 's/.*(RUNPATH).*\[\(.*\)\]/\1/p')
  [ -n "$RP" ] || continue
  RUNPATH_TOTAL=$((RUNPATH_TOTAL + 1))
  case ":$RP:" in *":$PREFIX"*|*"=$PREFIX"*|*"$PREFIX"*) RUNPATH_TO_TARGET=$((RUNPATH_TO_TARGET + 1)) ;; esac
  # 残留仅指以 Termux 挂载根开头的条目（内嵌字面段按设计保留）
  OLDIFS=$IFS; IFS=':'
  for e in $RP; do
    case "$e" in "$SRC_PREFIX"*) RUNPATH_RESIDUAL=$((RUNPATH_RESIDUAL + 1)) ;; esac
  done
  IFS=$OLDIFS
done < "$ELFA64"
echo "  含 RUNPATH 的 aarch64 ELF .......... $RUNPATH_TOTAL"
echo "  RUNPATH 已含目标前缀 ............... $RUNPATH_TO_TARGET"
echo "  RUNPATH 条目仍以 Termux 根开头 ..... $RUNPATH_RESIDUAL"
[ "$RUNPATH_RESIDUAL" -eq 0 ] && pass "无 Termux 挂载根残留" || fail "存在 $RUNPATH_RESIDUAL 条 Termux 根残留"

# ------------------------------------ [3] aarch64 上运行 Python 逻辑（可跑部分）
echo
echo "---- [3] aarch64 上执行 Python 逻辑（分支语义）----"
RT="$ROOT/data/data/com.termux/files/usr/lib/hermes-agent/app/hermes_platform/host/runtime.py"
if [ -f "$RT" ]; then
  TMPD=$(mktemp -d)
  cp "$RT" "$TMPD/runtime.py"
  cat > "$TMPD/check.py" <<'PYEOF'
import importlib.util, os, sys

spec = importlib.util.spec_from_file_location("runtime", "/work/runtime.py")
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

ok = True
def check(label, got, want):
    global ok
    flag = "PASS" if got == want else "FAIL"
    if got != want:
        ok = False
    print(f"  [{flag}] {label}: got={got!r} want={want!r}")

print(f"  interpreter: {sys.implementation.name} {sys.version.split()[0]} on {sys.platform}/{os.uname().machine}")
check("machine is aarch64", os.uname().machine, "aarch64")

# 场景 1：真 Android（sys.platform == "android"）
real = sys.platform
sys.platform = "android"
os.environ.pop("TERMUX_VERSION", None)
os.environ["PREFIX"] = "/data/local/tmp/angarium"
check("android: is_termux()", m.is_termux(), False)
check("android: is_android_install()", m.is_android_install(), True)

# 场景 2：真 Termux（PREFIX 含 com.termux/files/usr）
os.environ["PREFIX"] = "/data/data/com.termux/files/usr"
check("termux: is_termux()", m.is_termux(), True)
check("termux: is_android_install()", m.is_android_install(), True)

# 场景 3：桌面 Linux
sys.platform = "linux"
os.environ.pop("PREFIX", None)
os.environ.pop("TERMUX_VERSION", None)
check("linux: is_termux()", m.is_termux(), False)
check("linux: is_android_install()", m.is_android_install(), False)

sys.platform = real
raise SystemExit(0 if ok else 1)
PYEOF
  # debian:slim 不带 python3；用官方 arm64 python 镜像跑这段纯逻辑。
  if timeout 300 docker run --rm --platform linux/arm64 -v "$TMPD:/work:ro" "$PY_IMAGE" \
       python3 /work/check.py; then
    pass "aarch64 上 is_android_install() 三种场景符合预期"
  else
    fail "aarch64 上的分支语义断言未通过（见上方逐项）"
  fi
  rm -rf "$TMPD"
else
  fail "缺少 runtime.py: $RT"
fi

# ------------------------- [4] bionic 可执行性：复现并记录限制（不是失败）
echo
echo "---- [4] bionic ELF 可执行性探测（记录限制，不计失败）----"
BIONIC_PY="$ROOT/data/data/com.termux/files/usr/lib/hermes-agent/tools/python/data/data/com.termux/files/usr/bin/python3.14"
if [ -f "$BIONIC_PY" ]; then
  REL=${BIONIC_PY#"$ROOT"}
  OUT=$(timeout 120 docker run --rm --platform linux/arm64 \
        -v "$ROOT:/payload:ro" "$IMAGE" "/payload$REL" -c 'print(1)' 2>&1)
  RC=$?
  FIRST=$(echo "$OUT" | grep -v '^Unable to find image' | tail -1)
  echo "  exec exit=$RC  输出: $FIRST"
  case "$OUT" in
    *linker64*|*"No such file"*)
      echo "  [限定] qemu-user 无 Android sysroot，无法 exec bionic 二进制 —— 需真机。"
      ;;
    *)
      if [ "$RC" -eq 0 ]; then
        echo "  [意外] 该 bionic 二进制竟然执行成功，请复核环境是否被替换。"
      fi
      ;;
  esac
else
  echo "  [跳过] 未找到 payload python"
fi

# ------------------------------------------------------- [5] shebang 解释器
echo
echo "---- [5] shebang 解释器在 payload 内是否存在 ----"
SH_TOTAL=0
SH_MISS=0
BINDIR="$ROOT/data/data/com.termux/files/usr/lib/hermes-agent/bin"
if [ -d "$BINDIR" ]; then
  for f in "$BINDIR"/*; do
    [ -f "$f" ] || continue
    FIRST=$(head -c 200 "$f" | head -1)
    case "$FIRST" in
      '#!'"$PREFIX"*)
        SH_TOTAL=$((SH_TOTAL + 1))
        INTERP=$(echo "${FIRST#\#!}" | sed 's/^ *//; s/ .*$//')
        LOCAL=$(echo "$INTERP" | sed "s|^$PREFIX|$ROOT/data/data/com.termux/files/usr|")
        [ -e "$LOCAL" ] || { SH_MISS=$((SH_MISS + 1)); echo "    缺失: $(basename "$f") -> $INTERP"; }
        ;;
    esac
  done
fi
echo "  bin/ 下指向目标前缀的 shebang ... $SH_TOTAL"
echo "  其解释器在 payload 内缺失 ....... $SH_MISS"
if [ "$SH_MISS" -eq 0 ]; then
  pass "shebang 解释器均可在 payload 内解析"
else
  echo "  [WARN] $SH_MISS 个 shebang 指向 payload 内不存在的解释器。"
  echo '         payload 不自带 shell；部署时需 ln -s /system/bin/sh <prefix>/bin/sh' 
  echo "         （判据与 verify_on_device.sh §5 一致，故不计 FAIL）。"
fi

# --------------------------------------------------------------- 结论
echo
if [ "$FAILS" -eq 0 ]; then
  echo "==== RESULT: PASS ===="
  exit 0
fi
echo "==== RESULT: FAIL（$FAILS 项） ===="
exit 1
