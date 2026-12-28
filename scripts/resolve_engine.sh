#!/usr/bin/env bash
# resolve_engine.sh — 解析「要打包的 Hermes 引擎 deb」的 URL / sha256 / 版本号。
#
# 解析顺序（与 aarch64-verify.yml 保持一致）：
#   1. 仓库变量 ANGARIUM_ENGINE_DEB_URL（若设了，优先；可配 ANGARIUM_ENGINE_DEB_SHA256）
#   2. 上游公开 canary APT 索引 .../dists/hermes-canary/main/binary-aarch64/Packages
#      取最后一条 hermes-agent 记录的 Filename + SHA256 + Version（无需凭据）
#   3. 都取不到 → 输出 available=false，调用方决定 SKIP（绝不伪装 PASS）
#
# 用法:
#   scripts/resolve_engine.sh                 # 打印 key=value
#   GITHUB_OUTPUT=/path scripts/resolve_engine.sh   # 同时写 $GITHUB_OUTPUT
#
# 输出键: available(true/false) engine_url engine_sha256 engine_version
#         engine_version_asset（文件名安全：~ 已换成 +） engine_filename resolved_from
# 退出码: 0 解析成功或明确 available=false; 2 参数/环境错误。
set -euo pipefail

UPSTREAM_INDEX="${ANGARIUM_UPSTREAM_INDEX:-https://hermes-assets.nousresearch.com/releases/termux/canary/dists/hermes-canary/main/binary-aarch64/Packages}"
BASE_URL="https://hermes-assets.nousresearch.com/releases/termux/canary/"
URL="${ANGARIUM_ENGINE_DEB_URL:-}"
SHA="${ANGARIUM_ENGINE_DEB_SHA256:-}"
VER=""
FROM=""

TMP=$(mktemp -d "${TMPDIR:-/tmp}/angarium-resolve.XXXXXX")
trap 'rm -rf -- "$TMP"' EXIT

if [[ -z "$URL" ]]; then
  echo "::notice::未设置 ANGARIUM_ENGINE_DEB_URL，尝试自动解析上游 canary 索引" >&2
  if curl -fsSL --retry 3 --max-time 60 -o "$TMP/Packages" "$UPSTREAM_INDEX" 2>/dev/null && [[ -s "$TMP/Packages" ]]; then
    # 同一 stanza 内取 Package/Filename/SHA256/Version，避免跨版本串字段。
    RESOLVED=$(awk '
      /^Package:/  { pkg=$2 }
      /^Version:/  { ver=$2 }
      /^Filename:/ { fn=$2 }
      /^SHA256:/   { sha=$2 }
      /^$/ { if (pkg=="hermes-agent" && fn!="") { print fn "\t" sha "\t" ver; fn=""; sha=""; ver=""; pkg="" } }
      END  { if (pkg=="hermes-agent" && fn!="") print fn "\t" sha "\t" ver }
    ' "$TMP/Packages" | tail -1)
    if [[ -n "$RESOLVED" ]]; then
      FN=$(printf '%s' "$RESOLVED" | cut -f1)
      SHA=$(printf '%s' "$RESOLVED" | cut -f2)
      VER=$(printf '%s' "$RESOLVED" | cut -f3)
      URL="${BASE_URL}${FN}"
      FROM="upstream-index"
      echo "::notice::自动解析上游 deb: $FN (version=$VER sha256=$SHA)" >&2
    fi
  fi
fi

if [[ -z "$URL" ]]; then
  echo "::notice::既无 ANGARIUM_ENGINE_DEB_URL 也未解析到上游索引（available=false，SKIP）" >&2
  {
    echo "available=false"
    echo "resolved_from=none"
  } | { [[ -n "${GITHUB_OUTPUT:-}" ]] && tee -a "$GITHUB_OUTPUT" || cat; }
  exit 0
fi
[[ -n "$FROM" ]] || FROM="repo-variable"
# URL 自带版本号时无法从文件名稳定反推，统一用 URL 末段作为兜底版本号。
VER="${VER:-$(basename "$URL" | sed -E 's/^hermes-agent_(.+)_aarch64\.deb$/\1/; s/\.deb$//')}"
VER_ASSET=$(printf '%s' "$VER" | tr '~' '+')

{
  echo "available=true"
  echo "engine_url=$URL"
  echo "engine_sha256=$SHA"
  echo "engine_version=$VER"
  echo "engine_version_asset=$VER_ASSET"
  echo "engine_filename=$(basename "$URL")"
  echo "resolved_from=$FROM"
} | { [[ -n "${GITHUB_OUTPUT:-}" ]] && tee -a "$GITHUB_OUTPUT" || cat; }
