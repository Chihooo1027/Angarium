# M2 报告 · 发布流水线（壳 APK + 引擎 payload → GitHub Release）

日期：2026-12-28
首个 Release：https://github.com/Chihooo1027/Angarium/releases/tag/v0.1.0
发布 run：**52242226592**（workflow `release`，workflow_dispatch `publish=true`，4/4 job success）
构建（不发布）验证 run：**52240916534**（`publish=false`，resolve + payload + shell 全绿，publish skipped）

## 1. 这次发布做了什么

| 产物 | 文件 | 大小 | sha256 |
|---|---|---|---|
| 壳 APK | `Angarium-0.1.0-0.23.6+canary.20261204T064749Z-1.apk` | 16,787 B | `f7eeea2c…02bda95` |
| 引擎 payload | `Angarium-payload-0.23.6+canary.20261204T064749Z-1.tar.gz` | 260,646,107 B | `0140a95c…00c0c97` |
| | `SHA256SUMS` / `verify-prefix.log` / `verify-payload.log` | | |

引擎版本：`0.23.6~canary.20261204T064749Z-1`（上游 termux canary 索引自动解析，deb sha256 `b1c2341c…54fbc2b`）。

APK 签名：**正式 release keystore**（`ANGARIUM_KEYSTORE_B64/KS_PASS/KS_ALIAS` 三个仓库 secret）；
`apksigner verify` 结果：**v2 = true、v3 = true、v1(JAR) = false**，Signer #1 = `CN=Angarium Release, O=Angarium, C=CN`，RSA 4096，
证书 SHA-256 `2baf0ab4…c5219b`。v1 为 false 是 minSdk 26 ≥ 24 下正常结果（v2/v3 足够），Release notes 已如实写明。

## 2. 流水线结构（`.github/workflows/release.yml`）

4 个 job，全程在 GitHub 托管 runner 上执行，**本地不下载任何大文件**：

1. `resolve engine deb` — `scripts/resolve_engine.sh` 从上游 canary `Packages` 解析 url/sha256/版本（无仓库变量依赖）
2. `build payload (rewrite + pack + verify)` — 下载 deb → `extract_deb.sh` → `rewrite_prefix.py` → `patch_is_termux.py`
   → `verify_prefix.sh`（PASS）→ 幂等二跑（将重写 0）→ `pack_payload.py` → `verify_payload.py`（PASS）→ 上传 artifact
3. `build shell apk` — 下载 build-tools 34 + platform-34 android.jar → `build_apk.sh`（javac → d8 → aapt2 link → zip dex → zipalign → apksigner）
4. `publish release` — 收 artifact → `SHA256SUMS` → `render_release_notes.py` → `gh release create/upload --clobber`

触发：`push: tags: v*` 或 `workflow_dispatch`（`publish` / `shell_version` / `tag` 输入）。

## 3. 这次修掉的 3 个真问题（每个都有真实 CI 证据）

1. **workflow 重复 YAML 键 → 注册即失败**：run `52236412291` 0 s failure、0 job、`log not found`。
   原因是 `release.yml` 顶部 `env:` 重复了 `ANDROID_BUILD_TOOLS_ZIP` / `ANDROID_PLATFORM_ZIP`。
   修法：删重复键 + 加入**严格 loader 重复键检查**（`yaml.safe_load` 查不出来）。
2. **d8（build-tools 34 自带 R8 8.2）对匿名内部类报内部 NPE**：run `52236829056` shell job 失败，
   `Error in MainActivity$1.class: java.lang.NullPointerException: Cannot invoke "String.length()" because "<parameter1>" is null`。
   修法：壳源码改成**零匿名内部类 / 零 lambda / 零非静态内部类**——`ClickListener` / `UiHandler` / `Worker`
   全部具名顶层类，按钮动作走 `view.getTag()` 整数路由。改后 `[2] java 源 5 个` → d8 OK → 签名 PASS。
3. **payload job `curl: (23) client returned ERROR on write of 8183 bytes`**：run `52236829056` payload 失败。
   原因是仓库 `.gitignore` 忽略 `build/`，checkout 后 `build/` 目录不存在 → `curl -o build/...` 直接写失败。
   修法：下载前 `mkdir -p build` + `df -h .` 打印磁盘余量。
4. （附带）**`publish` job 的 `if:` 布尔输入坑**：`inputs.publish == 'true'` 在 `if:` 里恒 false（boolean 输入是布尔值），
   导致首次 `publish=true` 的 run `52241660347` 三个构建 job 全绿但 publish **skipped**。
   修法：改用 `github.event.inputs.publish == 'true'`（字符串比较）。run `52242226592` 才真正发布。

## 4. 实测数字（CI 日志，非本地推算）

- 解包树：`files 38613 / symlinks 75`，deb sha256 `b1c2341c…` 校验 `OK`
- `verify_prefix.sh`：`==== RESULT: PASS ====`；`期望 '/data/local/tmp/angarium' -> OK`
- 幂等二跑：`将重写 0`
- 打包：`files 24601 / symlinks 75`（裁剪 `app/contributors`、`app/tests`、`app/website`），
  `tree_sha256 bbafdcafcb0ccce38f4be29cace20c2d2c0e203705dab67593a10d5e2e8d059c`，归档 260,646,143 B
- `verify_payload.py`：`[7] 计数一致 files=24601 symlinks=75 bytes=692205659` → `==== RESULT: PASS ====`
- APK：`aapt2 link OK 1051 B` → `java 源 5 个` → `d8 OK` → `dex 入包 OK` → `zipalign OK` → `apksigner sign OK`
  → `apksigner verify` v2/v3 true → `bytes: 16787`，`sha256 5e4b6ea1…`（构建 run 52240916534）

> 注意：CI 里 payload 归档 sha 随 tar 元数据（mtime/顺序）变化，两次 run 数值不同（`260646143` vs `260646107`），
> 但 `tree_sha256` 是内容指纹、两次一致（`bbafdcaf…`）。**校验口径应对 tree_sha256，不要对 tar 字节做跨 run 比对。**

## 5. 与本地参照的差异（如实记录）

- 本地参考打包（M1 结束时的 `payload-test.tar.gz`）：28334 files / 765,150,764 B / `tree_sha256 570e7bc5…`
- CI 实测：24601 files / 692,205,659 B / `tree_sha256 bbafdcaf…`
- 差异原因：**本地 stage 树里有 13442 个 `.pyc` / 455 个 `__pycache__` 目录**（M1 时在本机跑过 python，生成了字节码），
  而上游 deb 里 `__pycache__` 计数为 0（`dpkg-deb --fsys-tarfile | tar -tf | grep -c __pycache__` → 0）。
  也就是说 **CI 的 24601 才是「干净上游」的正确数字**，本地 28334 是污染过的旧参照。两者差 3733 files（是 `tests` 之外的余量，
  差异来自 `__pycache__` 里的 .pyc 被 `collect()` 计入）。
- 已解决（v0.2.0）：`pack_payload.py` 的 `collect()` 现在排除 `__pycache__` / `.mypy_cache` / `.pytest_cache` / `*.pyc` / `*.pyo`。

## 7b. v0.2.0（同日）：闪退修复 + WebView GUI + `web_dist`

发布 run **52259727207**（`publish=true shell_version=0.2.0 tag=v0.2.0`，4/4 job success），
Release：<https://github.com/Chihooo1027/Angarium/releases/tag/v0.2.0>

| 产物 | 大小 | sha256 |
|---|---|---|
| `Angarium-0.2.0-0.23.6+canary.20261204T064749Z-1.apk` | 20,883 B | `865657e7…fb09e3f` |
| `Angarium-payload-0.23.6+canary.20261204T064749Z-1.tar.gz` | 261,648,660 B | `b4cd28e6…b766f80c` |

- **闪退根因**：v0.1.0 的 `classes.dex` 只有 1,116 B，`strings` 只有 `ClickListener` + 半截 `MainActivity`，
  没有 `UiHandler` / `Worker`。原因是 `scripts/build_apk.sh` 把 javac 输出管道给
  `grep -v "bootstrap class path" || true`，编译错误（`MainActivity.java:105/126` 静态调用
  `UiHandler.obtainMessage`）被吞掉，且只校验「有没有 .class」而不是「有哪些类」。
- **修法**：javac 失败即 `exit 3`；class 数必须等于源文件数；禁止匿名/内部类（`$X.class`）；
  必须存在 `MainActivity/ClickListener/UiHandler/Worker` 四个 class；新增 dex 内容门禁
  （≥ 4096 B，含四个 `Lio/angarium/app/*;` 类描述符 + `dispatchAction` / `startDashboard` / `runRoot` 方法标记）。
  v0.2.0 dex = **14,160 B / 5 类**（含 `R`）。
- **GUI**：`MainActivity` 重写为 WebView 壳（`INTERNET` 权限 + `usesCleartextTraffic`），
  按钮：安装引擎 / 启动界面 / 停止服务 / 环境检查 / 引擎自检 / 刷新。
  「启动界面」跑 `hermes dashboard --skip-build --no-open --host 127.0.0.1 --port 9119`
  （`setsid/nohup` 后台，pid 落 `$PREFIX/run/dashboard.pid`，日志 `dashboard.log`），
  然后轮询 `127.0.0.1:9119` 直到可连（最多 120 s）再 `web.loadUrl`。壳额外导出
  `PREFIX / HOME / HERMES_HOME / TMPDIR / HERMES_WEB_DIST`（上游不读 `ANGARIUM_HOME`）。
- **`web_dist`**：`scripts/fetch_web_dist.py` 按引擎版本推出 tag，S3 list 找
  `HermesBundled-*-win.msixbundle`，解析外层 ZIP64 → 内层 `*-win-arm64.msix` ZIP64 中央目录，
  用 HTTP Range 只抓 `hermes_cli/web_dist/`（48 文件 / 2,719,773 B；`index.html` 10 个引用 0 缺失）。
  `verify_payload.py` 必备件新增 `web_dist/index.html`；`pack_payload.py` 新增 `__pycache__`/`*.pyc` 排除。
- **新数字**：payload `files 24649 / symlinks 75 / bytes 694925432`（v0.1.0 是 24601，+48 = web_dist 文件数），
  `tree_sha256 f3f6c17dc8e8fac015091d836e5fe5d1b65a39032fe3ef0b420d1c0532590708`，
  `verify_payload` PASS。
- **仍未验证**：真机上 WebView 是否真的加载出 dashboard（无 rooted aarch64 设备）。

## 6. 仍未验证 / 剩余事项

- **真机验证**：payload 内是 bionic ELF（`PT_INTERP=/system/bin/linker64`），CI 无法执行；
  `sys.prefix` / `hermes --version` / `hermes doctor` / 开机自启 / `su -c` 授权 需 rooted aarch64 设备实测。
- payload 里 `libcairo.so.2`（1 处 NEEDED）无提供者 — 未排查。
- `web_dist` 不在 payload 内（`hermes dashboard` 需 M4）；已确认可从 mac-arm64 zip 的 132 个 `web_dist` 条目按 range 抽取。
- `vars.ANGARIUM_ENGINE_DEB_URL` 覆盖分支仍未被执行过（token 403 无法设仓库变量）。
- 5 处 0.23.6 新增 `is_termux()` 调用点未纳入补丁（刻意保持最小行为变更）。
- stage 树布局仍在 `data/data/com.termux/files/usr/...`（归档顶层才映射到 `/data/local/tmp/angarium`），磁盘上未实际迁移。

## 7. 关键文件

- `.github/workflows/release.yml`（4 job，`release` workflow）
- `scripts/{resolve_engine.sh, pack_payload.py, verify_payload.py, build_apk.sh, render_release_notes.py}`
- `shell/AndroidManifest.xml`、`shell/src/io/angarium/app/{MainActivity,ClickListener,UiHandler,Worker}.java`
- `docs/release-notes-template.md`
- 发布凭据：`/root/.hermes/vault/angarium-ks-pass.txt`（chmod 600）+ 仓库 secret 三件套
