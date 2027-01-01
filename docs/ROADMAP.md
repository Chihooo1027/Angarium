# Angarium 路线图（M0–M5）

> 标注口径：**已实测** = 本仓库或既有调研中有可复现证据；**待验证** = 尚未在真机/目标环境确认。
> 不编造未验证结论。M0 之外均为 **待验证**。

产品定位：**Hermes on Android, rooted, always current.** —— 固定 APK 壳（驿站）+ 可热替换引擎 payload（信囊）。
命名口径：仓库 `Angarium` · 包名 `io.angarium.app` · 引擎目录 `/data/local/tmp/angarium` · 环境变量 `ANGARIUM_HOME`。

---

## M0 — canary deb 解包 + 前缀重写（本地脚本与验证）

| 交付 | 状态 |
|---|---|
| `extract_deb.sh`：sha256 校验 + `dpkg-deb -x` + 清单 | **已实测**（37,063 文件 / 386 ELF / 75 文件软链 / 786,520,358 B） |
| `rewrite_prefix.py`：四类重写 + dry-run + 统计 + 幂等 + 可配前缀 | **已实测**（ELF 377、shebang 16、sysconfigdata 159 处、绝对 symlink 1） |
| `verify_prefix.sh`：残留 0 判定 + 静态 sys.prefix 证据 + PASS/FAIL | **已实测**（四项全 PASS，详见 `docs/M0-report.md`） |
| 前缀语义：mount root 重写、保留内层字面 `com.termux` 段 | **已实测**（绝对 symlink 解析成立） |

**未覆盖（诚实标注）**：`sys.prefix` 仅静态证据（宿主 x86_64 且无 qemu，未真正运行 aarch64 解释器）；解包树目录布局仍为 `data/data/com.termux/...`（迁移属 M1）；范围外文本默认值/拼接（如 `bin/hermes` 的 `PREFIX=`、`LD_LIBRARY_PATH`）未重写。

---

## M1 — 真机/模拟 aarch64 跑通引擎

目标：把 `build/stage` 迁移到设备上的 `/data/local/tmp/angarium/`，跑通三件套。

**进展（2026-12-11）**：本地可做部分已完成并验证；真机项仍 blocked（本机 x86_64、无 rooted 设备）。**已补齐 GitHub Actions 方案**（`.github/workflows/aarch64-verify.yml` + `scripts/verify_qemu.sh`）：托管 runner 用 qemu-user/binfmt 提供真实 aarch64 用户态，可覆盖 ELF 结构 / RUNPATH / 残留 / 分支语义；bionic payload 的真实 `sys.prefix`、`hermes --version`、自启仍需真机。workflow 已推送并在 GitHub Actions 实跑通过（run 52228387127，见 `docs/M1-report.md` §5.9）。

- [x] 范围外文本 59 文件处理：文本通道改写 **30 文件 / 348 处**（另有 8 处首行由 shebang 通道处理，合计 356 处），保留 82 处并逐类说明理由；二跑幂等 0。**已验证**
- [x] 上游 `is_termux()` 22 行处置：2 定义 + 1 注释保留，19 调用点改判为新增的 `is_android_install()`（对真 Termux 与桌面 Linux 行为不变），删除 0；`compileall` exit 0。**已验证**
- [x] M0 四步链在全新解包树上重跑：解包/预演/重写/校验 exit 全 0，`verify_prefix.sh` = `==== RESULT: PASS ====`，四类残留 0。**已验证**
- [x] 真机验证脚本 `scripts/verify_on_device.sh`（96 行、755、`bash -n` exit 0）就绪。**已完成，未运行**
- [ ] 暂存树从 `data/data/com.termux/files/usr` 布局**迁移**为 `/data/local/tmp/angarium` 布局（目录搬迁 + 内容 prefix 对齐）。**待验证**
- [x] aarch64 用户态验证脚本 `scripts/verify_qemu.sh`（5 节、退出码 3=未验证）+ 本地干跑 `scripts/ci_dryrun_local.sh` 全链 exit 0。**已验证（本地 x86_64 + binfmt arm64）**
- [x] GitHub Actions workflow `.github/workflows/aarch64-verify.yml`（2 job，YAML `safe_load` exit 0，`bash -n`/`sh -n` exit 0）。**已推送**
- [x] 在 GitHub 上实际跑通 workflow（2026-12-28 run `52228387127` success，1m13s；deb 由上游 canary 索引自动解析，未配仓库变量）。**已实测**
- [ ] 设备端真正运行 `python3.14 -c "import sys;print(sys.prefix)"` 等于 `/data/local/tmp/angarium`。**blocked：无可用 rooted aarch64 设备（CI 也补不了，payload 为 bionic）**
- [ ] `hermes --version` 正常输出。**blocked：同上**
- [ ] `hermes doctor` 正常。**blocked：同上**

> M0–M1 合起来足以证伪整条路线；这也是最短闭环。

---

## M2 — 更新壳（通道 B：自造壳，不走 `hermes update`）

**进展（2026-12-28）**：v0.2.0 已发布 — https://github.com/Chihooo1027/Angarium/releases/tag/v0.2.0
（run `52259727207`，4 job 全 success；壳改为 WebView GUI，`web_dist` 已进 payload；见 `docs/M2-report.md` §v0.2.0）
v0.1.0 已发布 — https://github.com/Chihooo1027/Angarium/releases/tag/v0.1.0（run `52242226592`）

- [x] 固定 APK 壳 `io.angarium.app` + 外置 payload `/sdcard/Angarium/payload.tar.gz`。**已实测（CI 构建 + 签名 + 发布）**
- [x] 更新契约：**通道 B** —— 壳管 payload 版本，不调 `hermes update`。**已实测**；更正：payload 内
  **确有** `app/install-stamp.json`（`distribution: apt-termux`、`updateMechanism: external`），
  因此通道 B 靠「永不调用 `hermes update`」，而不是靠该文件缺失。
- [x] 产物命名 `Angarium-<shell_ver>-<engine_ver>.apk` + `.sha256`（另加 `Angarium-payload-<engine_ver>.tar.gz`）。**已实测**
- [x] 无 Gradle 的 APK 构建链 `scripts/build_apk.sh`（aapt2 link / javac -source 8 -bootclasspath / d8 / zip dex / zipalign / apksigner）。**已实测**
- [x] **闪退修复（v0.2.0）**：javac 失败即 `exit 3`；新增 dex 内容门禁（≥ 4096 B、必须含
  `Lio/angarium/app/{MainActivity,ClickListener,UiHandler,Worker};` 与 `dispatchAction` /
  `startDashboard` 方法标记）。v0.2.0 dex = 14,160 B / 5 类。**已实测（CI 日志 + 下载 APK 复验）**
- [x] **WebView GUI（v0.2.0）**：壳换成 WebView，加载 `http://127.0.0.1:9119/`；按钮 = 安装引擎 /
  启动界面 / 停止服务 / 环境检查 / 引擎自检 / 刷新。**已实测（构建 + 静态验证；真机加载未验证）**
- [x] shell 环境变量契约：导出 `PREFIX` / `HOME` / `HERMES_HOME` / `TMPDIR` / `HERMES_WEB_DIST`。**已实测（脚本字面量）**
- [x] 发布流水线 `.github/workflows/release.yml`（4 job，tag `v*` 或 workflow_dispatch `publish=true`）。**已实测**
- [x] 正式 Release 签名（仓库 secret `ANGARIUM_KEYSTORE_B64/KS_PASS/KS_ALIAS`，RSA 4096）。**已实测（apksigner v2/v3 = true；v1 = false，minSdk 26 正常）**
- [x] `pack_payload.py` 排除 `__pycache__` / `*.pyc`（本地重跑不再污染树指纹）。**已实测**
- [ ] 壳内「安装引擎 / 启动界面 / 引擎自检」在真机上跑通。**blocked：无 rooted aarch64 设备**
- [ ] 壳内原子切换（`PREFIX.new` → `mv` → 删旧）在真机验证；当前只是脚本写法，未在设备执行。**待验证**

---

## M3 — 原子切换与回滚

- 双 payload 目录 + 原子 rename 切换。**待验证**
- 校验失败/启动失败自动回滚到上一版。**待验证**
- 首次解压 865 MB 体积 + Android 后台杀进程：前台服务 + 唤醒锁 + 解压进度 UI。**待验证**

---

## M4 — dashboard

- deb 内**无** `web_dist`（只有源码 `app/web/` 3.5 M，`tui_dist` 4.1 M）→ dashboard 会抛 `WebappBuildError`。**已实测**（既有调研，deb 目录核对）
- **已解决（v0.2.0）**：`scripts/fetch_web_dist.py` 用 HTTP Range 从同版本 Windows 安装包
  （`HermesBundled-*-win.msixbundle` → 内层 `*-win-arm64.msix`）只取 `hermes_cli/web_dist/`
  （48 文件 / 2,719,773 B），不下载 4.7 GB 整包；`verify_payload.py` 把 `web_dist/index.html`
  列为必备件。**已实测（CI run 52259727207，payload 校验 PASS）**
- 备选（未采用）：端上构建 `@rolldown/binding-android-arm64@1.2.13`（npm 有，2026-10-07），但 payload 的 `tools/` 无 pnpm。**待验证**
- [x] 壳侧 WebView 加载 `http://127.0.0.1:9119/`，按钮「启动界面」用
  `hermes dashboard --skip-build --no-open --host 127.0.0.1 --port 9119` 拉起。**已实测（构建 + 静态验证）**
- [ ] 真机上 WebView 加载 dashboard 成功（需要 rooted aarch64 设备）。**blocked**

---

## M5 — root / Shizuku 能力打通 + 漂移守卫

- root 与 Shizuku 双通道特权调用。**待验证**
- 只有 canary 出 deb → 追每日构建，需 **漂移守卫**：定期比对上游 `release-candidates.json` 的 tag/sha256，漂移则告警/触发重打包。**待验证**

---

## 风险与前置（既有调研结论，未在本轮复测）

- payload 中 `/data/data/com.termux/files/usr` 烧死在 386 个 ELF 的 377 个 RUNPATH → M0 已解决（**已实测**）。
- 前缀长度硬预算：既有 `set_runpath` 调研结论为 `len(P) ≤ 31`（最紧 35 B span 放 `P/lib`）；本 M0 实测 `--prefix /data/local/tmp/angarium`（24 B 量级）377/377 全部放得进（**已实测**）。
- 865 MB 安装体积 + Android 后台杀进程：见 M3。
- 上游仅 canary 出 deb：见 M5。

## 时间估算（既有调研，待验证）

M0–M1 约 1 周；M2 1–2 周；M3 2–3 周；M4 3–5 天；M5 3–5 天。合计约 6–9 周。

## M2.2（2026-12-28 真机失败 → v0.3.0）

- 真机（Xiaomi 17 Pro / HyperOS / APatch）「安装引擎」失败：**toybox tar 0.8.13 路径 bug**。
  payload 无目录条目 + `node-gyp/gyp/` 与普通文件 `gyp` 同名 → `xabspath` 失败 `bad symlink`，
  跳过 42 个文件、返回 1 → 脚本 `set -e` 中止，暂存留 724 MB 半成品。
- 修复：壳侧解压失败→按清单预建目录重试 + 条目数核对（缺项 `exit 4`）；打包侧显式写目录条目。
- 本地复现/验证：toybox 0.8.9 对无目录条目 tar 同样报 `bad symlink` 并返回 1；
  加目录条目后 rc=0、全部文件到位；用打包器产出的 tar 再经 toybox 解压 rc=0，verify_payload PASS。
- 待真机复验：装 v0.3.0 壳 → 安装引擎 → 启动界面。
