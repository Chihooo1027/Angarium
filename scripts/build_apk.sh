#!/usr/bin/env bash
# build_apk.sh — 无 SDK 管理器的 Angarium 壳 APK 构建（JDK + Android build-tools 直接串）。
#
# 输入：shell/AndroidManifest.xml + shell/src/**.java（纯框架 API，无第三方依赖）
# 输出：签名过的 APK（v1+v2+v3），并打印 size / sha256 / badging。
#
# 为什么不用 Gradle：
#   仓库刻意保持「文本 only + 零 Gradle 下载」；壳只用 android.* 框架 API，
#   所以 javac → d8 → aapt2 link → zip 塞 dex → zipalign → apksigner 手工串即可。
#
# 依赖（都在 CI/构建机侧，不进仓库）：
#   - JDK 17+（javac / keytool）
#   - build-tools 目录（含 aapt2、d8、zipalign、apksigner），用 --build-tools 或
#     ANDROID_BUILD_TOOLS 指定
#   - android.jar（--platform-jar 或 ANDROID_PLATFORM_JAR）
#   - zip（Info-ZIP，塞 classes.dex 用）
#
# 用法：
#   scripts/build_apk.sh --out out.apk \
#       --build-tools /path/to/build-tools/34.0.0 \
#       --platform-jar /path/to/platforms/android-34/android.jar \
#       --version-name 0.1.0 --version-code 1
#   scripts/build_apk.sh --out out.apk --keystore k.p12 --ks-pass pass:xxx --ks-alias angarium
#       （不传 keystore 时自动生成一次性的 debug key，产物仅供本地试装，
#         stdout 会打印一行 `::notice::` 明示）
#
# 退出码: 0 成功; 2 参数/缺件; 3 编译/打包失败; 4 签名或校验失败。
set -euo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
SHELL_DIR="$REPO_ROOT/shell"
OUT=""
VERSION_NAME="${ANGARIUM_SHELL_VER:-0.1.0}"
VERSION_CODE="1"
KEYSTORE=""
KS_TYPE="pkcs12"
KS_PASS=""
KS_ALIAS=""
MIN_SDK="${ANDROID_MIN_SDK:-26}"
TARGET_SDK="${ANDROID_TARGET_SDK:-34}"
BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-}"
PLATFORM_JAR="${ANDROID_PLATFORM_JAR:-}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out) OUT="${2:-}"; shift 2 ;;
    --version-name) VERSION_NAME="${2:-}"; shift 2 ;;
    --version-code) VERSION_CODE="${2:-}"; shift 2 ;;
    --keystore) KEYSTORE="${2:-}"; shift 2 ;;
    --ks-type) KS_TYPE="${2:-}"; shift 2 ;;
    --ks-pass) KS_PASS="${2:-}"; shift 2 ;;
    --ks-alias) KS_ALIAS="${2:-}"; shift 2 ;;
    --min-sdk) MIN_SDK="${2:-}"; shift 2 ;;
    --target-sdk) TARGET_SDK="${2:-}"; shift 2 ;;
    --build-tools) BUILD_TOOLS="${2:-}"; shift 2 ;;
    --platform-jar) PLATFORM_JAR="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,30p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

[[ -n "$OUT" ]] || { echo "FAIL: 缺 --out" >&2; exit 2; }
command -v javac >/dev/null || { echo "FAIL: 缺 javac（JDK 17+）" >&2; exit 2; }
command -v keytool >/dev/null || { echo "FAIL: 缺 keytool（JDK）" >&2; exit 2; }
command -v zip >/dev/null || { echo "FAIL: 缺 zip（Info-ZIP）" >&2; exit 2; }

# ---- build-tools 定位 --------------------------------------------------------
[[ -n "$BUILD_TOOLS" ]] || { echo "FAIL: 缺 --build-tools（指向含 aapt2/d8/zipalign/apksigner 的目录）" >&2; exit 2; }
BUILD_TOOLS="$(cd -- "$BUILD_TOOLS" 2>/dev/null && pwd)" || { echo "FAIL: build-tools 目录不存在" >&2; exit 2; }
AAPT2="$BUILD_TOOLS/aapt2"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"
for t in "$AAPT2" "$D8" "$APKSIGNER"; do
  [[ -x "$t" ]] || { echo "FAIL: build-tools 缺可执行文件: $t" >&2; exit 2; }
done
# build-tools 里的 aapt2/d8 动态链接 lib64/ 下的 libc++ 等；不设 LD_LIBRARY_PATH 会起不来。
for d in "$BUILD_TOOLS/lib64" "$BUILD_TOOLS/lib"; do
  [[ -d "$d" ]] && export LD_LIBRARY_PATH="$d${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
done

[[ -n "$PLATFORM_JAR" && -f "$PLATFORM_JAR" ]] || { echo "FAIL: 缺 --platform-jar（android.jar）" >&2; exit 2; }

WORK=$(mktemp -d "${TMPDIR:-/tmp}/angarium-apk.XXXXXX")
trap 'rm -rf -- "$WORK"' EXIT

echo "== build_apk =="
echo "aapt2:        $AAPT2"
echo "d8:           $D8"
echo "apksigner:    $APKSIGNER"
echo "android.jar:  $PLATFORM_JAR"
echo "shell dir:    $SHELL_DIR"
echo "version:      $VERSION_NAME ($VERSION_CODE)  sdk min=$MIN_SDK target=$TARGET_SDK"
echo "out:          $OUT"

# ---- 1. 资源（本壳暂无 res/，留分支以便以后加图标/主题） --------------------
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex"
LINK_RC=()
if [[ -d "$SHELL_DIR/res" && -n "$(ls -A "$SHELL_DIR/res" 2>/dev/null || true)" ]]; then
  "$AAPT2" compile --dir "$SHELL_DIR/res" -o "$WORK/res.zip"
  LINK_RC=(-R "$WORK/res.zip" --auto-add-overlay)
fi

# ---- 2. aapt2 link → 骨架 APK + 生成 R.java --------------------------------
"$AAPT2" link -I "$PLATFORM_JAR" \
  --manifest "$SHELL_DIR/AndroidManifest.xml" \
  --java "$WORK/gen" \
  --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  ${LINK_RC[@]+"${LINK_RC[@]}"} \
  -o "$WORK/base.apk"
echo "[1] aapt2 link OK  $(stat -c '%s' "$WORK/base.apk") B"

# ---- 3. javac → d8 → classes.dex -------------------------------------------
find "$SHELL_DIR/src" "$WORK/gen" -name '*.java' | sort > "$WORK/srcs.txt"
echo "[2] java 源 $(wc -l < "$WORK/srcs.txt") 个"
# Android 编译约定：用 `-source 8 -target 8 -bootclasspath android.jar`（JDK 21 只在
# source<=8 时允许 -bootclasspath；Gradle/AGP 走的是同一条老路）。D8 对 Java 8 字节码
# 兼容性最好；壳代码只用 android.* 框架 API，不需要更新的语言特性。
javac -encoding UTF-8 -nowarn -Xlint:-options \
  -source 8 -target 8 \
  -bootclasspath "$PLATFORM_JAR" \
  -d "$WORK/classes" @"$WORK/srcs.txt" 2>&1 | grep -v "bootstrap class path" || true
test -n "$(find "$WORK/classes" -name '*.class' -print -quit)" || { echo "FAIL: javac 没产出 class" >&2; exit 3; }

"$D8" --min-api "$MIN_SDK" --lib "$PLATFORM_JAR" \
  --output "$WORK/dex" $(find "$WORK/classes" -name '*.class' | sort)
ls -l "$WORK/dex"
echo "[3] d8 OK"

# ---- 4. 把 dex 塞进骨架 APK -------------------------------------------------
cp "$WORK/base.apk" "$WORK/unaligned.apk"
( cd "$WORK/dex" && zip -q -X "$WORK/unaligned.apk" ./*.dex )
unzip -l "$WORK/unaligned.apk" | grep -E "classes.*dex|AndroidManifest" || true
echo "[4] dex 入包 OK"

# ---- 5. zipalign ------------------------------------------------------------
if [[ -x "$ZIPALIGN" ]]; then
  "$ZIPALIGN" -f 4 "$WORK/unaligned.apk" "$WORK/aligned.apk"
else
  echo "::warning::无 zipalign，跳过 4 字节对齐"
  cp "$WORK/unaligned.apk" "$WORK/aligned.apk"
fi
echo "[5] zipalign OK"

# ---- 6. 签名 ----------------------------------------------------------------
if [[ -z "$KEYSTORE" ]]; then
  echo "::notice::未传 --keystore：用一次性 debug key 签名（仅供本地试装，不能升级正式版）"
  keytool -genkeypair -keystore "$WORK/debug.p12" -storetype pkcs12 \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 30 \
    -dname "CN=Angarium Debug,O=Angarium,C=CN" >/dev/null 2>&1
  KEYSTORE="$WORK/debug.p12"; KS_PASS="${KS_PASS:-pass:android}"; KS_ALIAS="androiddebugkey"
fi
[[ -f "$KEYSTORE" ]] || { echo "FAIL: keystore 不存在: $KEYSTORE" >&2; exit 2; }
[[ -n "$KS_ALIAS" ]] || { echo "FAIL: 缺 --ks-alias" >&2; exit 2; }
[[ -n "$KS_PASS" ]] || { echo "FAIL: 缺 --ks-pass" >&2; exit 2; }

mkdir -p "$(dirname -- "$OUT")"
"$APKSIGNER" sign \
  --ks "$KEYSTORE" --ks-type "$KS_TYPE" \
  --ks-pass "$KS_PASS" --key-pass "$KS_PASS" --ks-key-alias "$KS_ALIAS" \
  --min-sdk-version "$MIN_SDK" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT" "$WORK/aligned.apk"
echo "[6] apksigner sign OK"

# ---- 7. 校验 ----------------------------------------------------------------
"$APKSIGNER" verify --verbose --print-certs "$OUT" || { echo "FAIL: apksigner verify 不过" >&2; exit 4; }
"$AAPT2" dump badging "$OUT" | sed -n '1,4p' || true

echo
echo "== build_apk OK =="
echo "apk:     $OUT"
echo "bytes:   $(stat -c '%s' "$OUT")"
echo "sha256:  $(sha256sum "$OUT" | awk '{print $1}')"
