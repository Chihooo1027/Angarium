## Angarium · shell {SHELL_VER} + engine {ENGINE_VER}

| 产物 | 说明 |
|---|---|
| `{APK_NAME}` | 壳 APK（`io.angarium.app`，minSdk 26，targetSdk 34，含 WebView GUI） |
| `{PAYLOAD_NAME}` | 引擎 payload（tar.gz，顶层映射到 `/data/local/tmp/angarium`，含 `web_dist`） |
| `SHA256SUMS` | 全部产物的 sha256 |
| `verify-prefix.log` / `verify-payload.log` | 本次发布实际跑出的校验日志（PASS 行可在其中查到） |

### 本版修了什么（v0.3.0）

- **「安装引擎」在真机上失败已修**：真机（Xiaomi 17 Pro / HyperOS）上点「安装引擎」停在解压阶段
  报错。根因是 Android 自带 **toybox tar 0.8.13 的路径解析 bug**：payload 不带目录条目，
  解到 `node-gyp/gyp/` 时遇到「目录 `gyp/` 与同级普通文件 `gyp` 同名」，`xabspath` 解析出错，
  跳过 42 个 `pylib/gyp/*.py` 并让 `tar` 返回 1；安装脚本 `set -e` 因此中止，校验与切换
  都没执行。修复两层：
  - 壳侧：解压返回非零时，按 tar 清单预建全部目录再解一遍，并用「清单条目数 == 实际文件数」
    核对完整性（缺项即 `exit 4` 拒装，不再静默继续）。
  - 打包侧：`pack_payload.py` 现在**显式写入目录条目**，从源头绕开该 bug（本地用 toybox
    0.8.9 复现了同样的 bad symlink 现象并验证了目录条目修复）。
- v0.2.0 的改动见历史 Release（闪退修复 / WebView GUI / web_dist 进 payload）。

### v0.2.0 改了什么（历史）

- **闪退已修**：v0.1.0 的 `classes.dex` 只有 1,116 B —— `scripts/build_apk.sh` 把 `javac`
  失败吞掉了（`| grep -v … || true`）且只检查「有没有 .class」，两个 `obtainMessage`
  编译错误没拦住，导致 `MainActivity` 主体和 `UiHandler` / `Worker` 不在 dex 里，
  点开即 `ClassNotFoundException`。现在 javac 失败即 `exit 3`，并新增 **dex 内容门禁**：
  dex ≥ 4096 B、必须含 `Lio/angarium/app/{MainActivity,ClickListener,UiHandler,Worker};`
  以及 `dispatchAction / startDashboard` 方法标记。本版 dex = 14,160 B，5 个类齐全。
- **GUI**：壳从「按钮 + 日志」改成 WebView 界面，加载 `http://127.0.0.1:9119/`；
  按钮改为 安装引擎 / 启动界面 / 停止服务 / 环境检查 / 引擎自检 / 刷新。
  面板服务由 `hermes dashboard --skip-build --no-open --host 127.0.0.1 --port 9119`
  拉起（`HERMES_WEB_DIST` 指向 payload 内 `hermes_cli/web_dist`）。
- **`web_dist` 进 payload**：termux deb 不带构建好的前端；现在流水线用 HTTP Range
  从同版本的 Windows 安装包（`HermesBundled-*-win.msixbundle` 的 arm64 内层）只取
  `hermes_cli/web_dist/` 的 48 个文件（2.7 MB），不下载 4.7 GB 整包。`verify_payload.py`
  新增必备件 `web_dist/index.html`。
- **环境变量契约修正**：壳导出 `PREFIX` / `HOME` / `HERMES_HOME` / `TMPDIR` /
  `HERMES_WEB_DIST`（上游不读 `ANGARIUM_HOME`）。
- **打包裁剪**：`pack_payload.py` 现在排除 `__pycache__` / `*.pyc`（v0.3.0 起还显式写入目录条目）。

### 安装（rooted 设备）

1. 把 `{PAYLOAD_NAME}` 重命名为 `payload.tar.gz`，放到 `/sdcard/Angarium/payload.tar.gz`
2. `adb install -r {APK_NAME}`（或手机上直接点装；签名与 v0.1.0 同 key，可直接覆盖升级）
3. 打开 Angarium → 「安装引擎」（解压到 `/data/local/tmp/angarium`）→ 「启动界面」
   （首次起面板服务可能要几十秒）→ WebView 加载 Hermes dashboard

### 已校验 / 未校验（如实标注）

已验证（在 GitHub Actions 内实际执行，日志随本 Release 附上）：

- 上游 deb 的 sha256 校验
- 前缀重写四类残留 = 0（ELF RUNPATH、shebang、sysconfigdata、绝对 symlink）
- 幂等二跑「将重写 0」
- `web_dist` 抽取：48 文件 / 2,719,773 B，`index.html` 引用 10 个资源 0 缺失
- payload 归档级校验 PASS（成员/舱单/软链契约/tree_sha256/计数/含 web_dist）
- APK `apksigner verify` PASS：**v2 与 v3 为 true；v1（JAR signing）为 false**（minSdk 26 ≥ 24，v2 已足够；v1 未签不动）
- APK 内 `classes.dex` 14,160 B，`strings` 可见 5 个 `Lio/angarium/app/*` 类

**未验证**（需要 rooted aarch64 真机，CI 无法覆盖）：

- payload 内 bionic 二进制的实际执行：`sys.prefix`、`hermes --version`、`hermes doctor`
- WebView 能否在真机上成功加载 dashboard（前台服务 / 后台保活未做，见 ROADMAP M3）
- 开机自启 / 后台常驻
- 首次解压 865 MB 经 `su -c` 的耗时与中断风险（未做进度 UI）

签名：`{SIGNED_WITH}`{SIGN_NOTE}
