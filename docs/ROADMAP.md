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

- [ ] 暂存树从 `data/data/com.termux/files/usr` 布局**迁移**为 `/data/local/tmp/angarium` 布局（目录搬迁 + 内容 prefix 对齐）。**待验证**
- [ ] 设备端真正运行 `python3.14 -c "import sys;print(sys.prefix)"` 等于 `/data/local/tmp/angarium`。**待验证**（M0 只有静态证据）
- [ ] `hermes --version` 正常输出。**待验证**
- [ ] `hermes doctor` 正常。**待验证**
- [ ] 处理上游 22 处 `is_termux()` 分支：新前缀不含 `com.termux/files/usr` → `is_termux()` 返回 False → browser_launcher / gateway ×6 / doctor_tools ×6 / tools_config_post_setup ×2 / doctor_platform / browser_runtime / update_contract 等改道。**待验证**（数量来自既有调研，未在本轮复核源码）

> M0–M1 合起来足以证伪整条路线；这也是最短闭环。

---

## M2 — 更新壳（通道 B：自造壳，不走 `hermes update`）

- 固定 APK 壳 `io.angarium.app` + 外置 payload `/sdcard/Angarium/payload.zip`。**待验证**
- 更新契约：payload 内 `install-stamp.json` 的 `distribution="apt-termux"` 会让上游 update 拒绝（「The package manager owns the code tree」）。M2 采用**通道 B**：不带 stamp，由壳管 payload 版本，绕开 `hermes update`。**待验证**
- 产物命名 `Angarium-<shell_ver>-<engine_ver>.apk` + `.sha256`。**待验证**

---

## M3 — 原子切换与回滚

- 双 payload 目录 + 原子 rename 切换。**待验证**
- 校验失败/启动失败自动回滚到上一版。**待验证**
- 首次解压 865 MB 体积 + Android 后台杀进程：前台服务 + 唤醒锁 + 解压进度 UI。**待验证**

---

## M4 — dashboard

- deb 内**无** `web_dist`（只有源码 `app/web/` 3.5 M，`tui_dist` 4.1 M）→ dashboard 会抛 `WebappBuildError`。**已实测**（既有调研，deb 目录核对）
- 解法：从 macOS 桌面包继承 `agent-payload/.../hermes_cli/web_dist/`（约 70 条目：index.html + 53 assets + 8 字体）。**待验证**
- 备选：端上构建 `@rolldown/binding-android-arm64@1.2.13`（npm 有，2026-10-07），但 payload 的 `tools/` 无 pnpm。**待验证**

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
