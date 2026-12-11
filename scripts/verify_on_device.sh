#!/system/bin/sh
# verify_on_device.sh — rooted Android 一键验证 Angarium 引擎（root 下运行）。
#
# 用法:
#   adb push scripts/verify_on_device.sh /data/local/tmp/
#   adb shell su -c 'sh /data/local/tmp/verify_on_device.sh'
#   环境变量 ANGARIUM_ROOT 指定安装根（默认 /data/local/tmp/angarium）
#
# 检查: 安装根布局 / sys.prefix / sysconfig.get_paths() / 关键 ELF RUNPATH /
#       shebang 解析 / hermes --version（可选）。
# 退出码: 0 = PASS; 1 = FAIL; 2 = 环境错误。
set -u
ROOT="${ANGARIUM_ROOT:-/data/local/tmp/angarium}"
HA="$ROOT/lib/hermes-agent"
PY="$ROOT/tools/python/data/data/com.termux/files/usr/bin/python3.14"
[ -x "$PY" ] || PY="$HA/tools/python/data/data/com.termux/files/usr/bin/python3.14"
RC=0
say(){ printf '%s\n' "$*"; }
ok(){ printf '  [OK]   %s\n' "$*"; }
bad(){ printf '  [FAIL] %s\n' "$*"; RC=1; }
warn(){ printf '  [WARN] %s\n' "$*"; }

say "=============== verify_on_device ==============="
say "root:   $ROOT"
say "python: $PY"
say "id:     $(id -u 2>/dev/null) ($(id -un 2>/dev/null))"

say; say "---- [0] 权限 ----"
[ "$(id -u 2>/dev/null)" = 0 ] && ok "以 root 运行" || bad "非 root"

say; say "---- [1] 安装根布局 ----"
[ -d "$HA" ] && ok "存在 $HA" || bad "缺少 $HA（payload 未迁移？）"
[ -d "$ROOT/bin" ] && ok "存在 $ROOT/bin" || warn "缺少 $ROOT/bin（shebang #!$ROOT/bin/sh 无法解析）"
[ -x "$PY" ] && ok "解释器可执行" || bad "解释器不存在/不可执行: $PY"

say; say "---- [2] sys.prefix ----"
if [ -x "$PY" ]; then
  OUT="$("$PY" -c 'import sys;print(sys.prefix);print(sys.exec_prefix);print(sys.base_prefix)' 2>&1)"; PRC=$?
  say "$OUT"
  if [ $PRC -eq 0 ]; then
    P1="$(printf '%s\n' "$OUT" | sed -n 1p)"
    [ "$P1" = "$ROOT" ] && ok "sys.prefix == $ROOT" || bad "sys.prefix=$P1 期望 $ROOT"
  else bad "解释器启动失败 exit=$PRC（libpython3.14.so 或 /system/bin/linker64 权限？）"; fi
else bad "跳过（解释器不可执行）"; fi

say; say "---- [3] sysconfig.get_paths() ----"
if [ -x "$PY" ]; then
  OUT="$("$PY" -c 'import sysconfig;d=sysconfig.get_paths()
for k in ("stdlib","purelib","platlib","scripts","include"): print(k+" =", d.get(k))' 2>&1)"; PRC=$?
  say "$OUT"
  if [ $PRC -eq 0 ]; then
    printf '%s\n' "$OUT" | grep -q "/data/data/com.termux/files/usr" \
      && bad "get_paths() 仍含 Termux 前缀" || ok "get_paths() 不含 Termux 前缀"
    printf '%s\n' "$OUT" | grep -q "$ROOT" && ok "get_paths() 指向 $ROOT" || warn "get_paths() 未出现 $ROOT"
  else bad "get_paths() 执行失败 exit=$PRC"; fi
else bad "跳过（解释器不可执行）"; fi

say; say "---- [4] 关键 ELF RUNPATH（不应含 Termux 前缀） ----"
if command -v readelf >/dev/null 2>&1; then
  HIT=0
  for f in "$PY" \
    "$ROOT/tools/python/data/data/com.termux/files/usr/lib/libpython3.14.so" \
    "$HA/tools/python/data/data/com.termux/files/usr/lib/libpython3.14.so" \
    "$ROOT/tools/node/data/data/com.termux/files/usr/bin/node" \
    "$HA/tools/node/data/data/com.termux/files/usr/bin/node"; do
    [ -f "$f" ] || continue
    RP="$(readelf -d "$f" 2>/dev/null | grep -E '\((RUNPATH|RPATH)\)' | head -n 1)"
    say "  $f"; say "    ${RP:-<无 RUNPATH>}"
    case "$RP" in *"/data/data/com.termux/files/usr"*) bad "RUNPATH 仍为 Termux 前缀"; HIT=1;; esac
  done
  [ $HIT -eq 0 ] && ok "已检 ELF 无 Termux RUNPATH 残留"
else warn "设备无 readelf，跳过；构建机侧见 build/verify-elf-map.txt"; fi

say; say "---- [5] shebang 解析 ----"
for f in "$ROOT/bin/hermes" "$ROOT/bin/hermes-agent" "$HA/bin/hermes"; do
  [ -f "$f" ] || continue
  SB="$(head -n 1 "$f" 2>/dev/null)"; say "  $f"; say "    $SB"
  case "$SB" in
    '#!'*)
      I="${SB#\#!}"; I="${I%% *}"
      if [ -x "$I" ]; then ok "解释器存在: $I"
      elif [ -x /system/bin/sh ]; then warn "解释器 '$I' 不存在；可 ln -s /system/bin/sh $ROOT/bin/sh 兜底"
      else bad "解释器 '$I' 不存在且无 /system/bin/sh"; fi ;;
    *) warn "首行不是 shebang" ;;
  esac
done

say; say "---- [6] hermes --version（可选） ----"
if [ -x "$ROOT/bin/hermes" ]; then
  OUT="$("$ROOT/bin/hermes" --version 2>&1 | head -n 5)"; PRC=$?
  say "$OUT"
  [ $PRC -eq 0 ] && ok "hermes --version exit=0" || warn "hermes --version exit=$PRC"
else warn "$ROOT/bin/hermes 不存在，跳过"; fi

say
if [ "$RC" -eq 0 ]; then say "==== RESULT: PASS ===="; exit 0; else say "==== RESULT: FAIL ===="; exit 1; fi
