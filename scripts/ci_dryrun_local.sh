#!/bin/bash
# ci_dryrun_local.sh — 在本地按 .github/workflows/aarch64-verify.yml 的步骤顺序「干跑」一遍。
#
# 目的：证明 workflow 里的命令、参数与判据在本地可执行且成立；它**不等于** CI 结果，
#       也不代表真机验证。CI 上的 run id / 日志必须由 GitHub 实际产生。
#
# 与 workflow 的对应关系（步骤名一致）：
#   Static checks                        -> 本脚本 [A]
#   Unpack + rewrite payload             -> 本脚本 [B]
#   Static prefix verification           -> 本脚本 [C]
#   Idempotency                          -> 本脚本 [D]
#   aarch64 user-mode verification       -> 本脚本 [E]（需要 docker + arm64 binfmt）
#   engine step（缺失 deb URL 时 SKIP）  -> 本脚本 [Z]，直接跳过 [B]~[E]
#
# 用法:
#   scripts/ci_dryrun_local.sh --deb /tmp/fk/mirror/hermes-termux.deb
#   scripts/ci_dryrun_local.sh                      # 无 --deb 时只跑 [A]，其余标 SKIP
#
# 退出码: 0 = 本地干跑全部通过；1 = 某步失败；3 = 关键步骤未执行（缺 deb / 无 docker）。
set -u

DEB=""
STAGE="build/ci-dryrun-stage"
REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$REPO_ROOT" || exit 2

while [ $# -gt 0 ]; do
  case "$1" in
    --deb) DEB="${2:-}"; shift 2 ;;
    --stage) STAGE="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

mkdir -p build
FAILS=0
step() { echo; echo "---- $* ----"; }
ok()   { echo "  [PASS] $*"; }
bad()  { echo "  [FAIL] $*"; FAILS=$((FAILS + 1)); }
skip() { echo "  [SKIP] $*"; }

echo "==== ci_dryrun_local: host=$(uname -m) root=$REPO_ROOT ===="

step "[A] Static checks（架构无关）"
bash -n scripts/verify_prefix.sh && ok "bash -n verify_prefix.sh" || bad "bash -n verify_prefix.sh"
bash -n scripts/verify_qemu.sh   && ok "bash -n verify_qemu.sh"   || bad "bash -n verify_qemu.sh"
sh -n scripts/verify_on_device.sh && ok "sh -n verify_on_device.sh" || bad "sh -n verify_on_device.sh"
if command -v python3 >/dev/null 2>&1 && python3 -c "import yaml" 2>/dev/null; then
  python3 -c "import yaml;yaml.safe_load(open('.github/workflows/aarch64-verify.yml',encoding='utf-8'))" \
    && ok "workflow yaml safe_load" || bad "workflow yaml safe_load"
elif command -v python3.13 >/dev/null 2>&1 && python3.13 -c "import yaml" 2>/dev/null; then
  python3.13 -c "import yaml;yaml.safe_load(open('.github/workflows/aarch64-verify.yml',encoding='utf-8'))" \
    && ok "workflow yaml safe_load (python3.13)" || bad "workflow yaml safe_load"
else
  skip "本机无 PyYAML；CI 上由 apt python3-yaml 提供"
fi

step "[Z] engine step（对应 workflow 的 vars.ANGARIUM_ENGINE_DEB_URL）"
if [ -z "$DEB" ] || [ ! -f "$DEB" ]; then
  skip "未提供 --deb（或文件不存在）—— 等价于 CI 未设置 ANGARIUM_ENGINE_DEB_URL，标 SKIP 而非 PASS"
  echo
  echo "==== RESULT: SKIP (exit 3) ===="
  exit 3
fi
ok "deb 存在: $DEB ($(stat -c %s "$DEB") B)"

step "[B] Unpack + rewrite payload"
bash scripts/extract_deb.sh --deb "$DEB" --stage "$STAGE" > build/ci-dryrun-extract.log 2>&1 \
  && ok "extract_deb.sh exit=0" || bad "extract_deb.sh（见 build/ci-dryrun-extract.log）"
python3 scripts/rewrite_prefix.py --root "$STAGE" --json build/ci-dryrun-stats.json \
  > build/ci-dryrun-rewrite.log 2>&1 \
  && ok "rewrite_prefix.py exit=0" || bad "rewrite_prefix.py（见 build/ci-dryrun-rewrite.log）"
HA="$STAGE/data/data/com.termux/files/usr/lib/hermes-agent"
python3 scripts/patch_is_termux.py --root "$HA" > build/ci-dryrun-patch.log 2>&1 \
  && ok "patch_is_termux.py exit=0" || bad "patch_is_termux.py（见 build/ci-dryrun-patch.log）"

step "[C] Static prefix verification"
bash scripts/verify_prefix.sh --root "$STAGE" --stats build/ci-dryrun-stats.json \
  > build/ci-dryrun-prefix.log 2>&1
grep -q '==== RESULT: PASS ====' build/ci-dryrun-prefix.log \
  && ok "verify_prefix.sh 输出含 '==== RESULT: PASS ===='" \
  || bad "verify_prefix.sh 未 PASS（见 build/ci-dryrun-prefix.log）"

step "[D] Idempotency（二跑必须为 0）"
python3 scripts/rewrite_prefix.py --root "$STAGE" --dry-run --json build/ci-dryrun-idem.json \
  > build/ci-dryrun-idem.log 2>&1
grep -q '将重写                          0' build/ci-dryrun-idem.log \
  && ok "dry-run 输出 '将重写 0'" || bad "dry-run 非 0（见 build/ci-dryrun-idem.log）"

step "[E] aarch64 user-mode verification"
sh scripts/verify_qemu.sh --root "$STAGE" > build/ci-dryrun-qemu.log 2>&1
QRC=$?
case "$QRC" in
  0) ok "verify_qemu.sh exit=0 且 $(grep -o '==== RESULT: [A-Z]*' build/ci-dryrun-qemu.log | tail -1)" ;;
  3) skip "verify_qemu.sh exit=3（无 docker / arm64 用户态不可用，未验证）" ;;
  *) bad "verify_qemu.sh exit=$QRC（见 build/ci-dryrun-qemu.log）" ;;
esac

echo
if [ "$FAILS" -eq 0 ]; then
  echo "==== RESULT: PASS（本地干跑；不是 CI 结果，也不含真机验证） ===="
  exit 0
fi
echo "==== RESULT: FAIL（$FAILS 项） ===="
exit 1
