## Angarium · shell {SHELL_VER} + engine {ENGINE_VER}

| 产物 | 说明 |
|---|---|
| `{APK_NAME}` | 壳 APK（`io.angarium.app`，minSdk 26，targetSdk 34） |
| `{PAYLOAD_NAME}` | 引擎 payload（tar.gz，顶层映射到 `/data/local/tmp/angarium`） |
| `SHA256SUMS` | 全部产物的 sha256 |
| `verify-prefix.log` / `verify-payload.log` | 本次发布实际跑出的校验日志（PASS 行可在其中查到） |

### 安装（rooted 设备）

1. 把 `{PAYLOAD_NAME}` 放到 `/sdcard/Angarium/payload.tar.gz`
2. `adb install -r {APK_NAME}`
3. 打开 Angarium：环境检查 → 安装/更新引擎 → 引擎自检

### 已校验 / 未校验（如实标注）

已验证（在 GitHub Actions 内实际执行，日志随本 Release 附上）：

- 上游 deb 的 sha256 校验
- 前缀重写四类残留 = 0（ELF RUNPATH、shebang、sysconfigdata、绝对 symlink）
- 幂等二跑「将重写 0」
- payload 归档级校验 PASS（成员/舱单/软链契约/tree_sha256/计数）
- APK `apksigner verify` PASS：**v2 与 v3 为 true；v1（JAR signing）为 false**（minSdk 26 ≥ 24，v2 已足够；v1 未签不动）

**未验证**（需要 rooted aarch64 真机，CI 无法覆盖）：

- payload 内 bionic 二进制的实际执行：`sys.prefix`、`hermes --version`、`hermes doctor`
- 开机自启 / 后台常驻
- `hermes dashboard` 需要 `web_dist`，本 payload 尚未包含（见 ROADMAP M4）

签名：`{SIGNED_WITH}`{SIGN_NOTE}
