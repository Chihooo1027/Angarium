# Angarium · 安伽瑞昂

**Hermes on Android, rooted, always current.**

以 root 托管的 Hermes 引擎，随上游 canary 随时可换：固定 APK 壳（驿站）+ 可热替换的引擎 payload（信囊）。

> 命名口径：硬约束是 **Hermes 不得出现在名称最前面**（避免被当成“又一个 Hermes 安卓客户端”）。仓库 `Angarium`，包名 `io.angarium.app`，引擎目录 `/data/local/tmp/angarium`，环境变量 `ANGARIUM_HOME`。

## 当前状态

| 里程碑 | 内容 | 状态 |
|---|---|---|
| **M0** | canary deb 解包 + 前缀重写脚本与本地验证 | ✅ **已完成** |
| **M1** | aarch64 用户态（GitHub Actions qemu）验证前缀重写与分支语义 | ✅ **已完成（CI）**；真机执行仍 blocked |
| **M2** | 发布流水线：壳 APK 构建签名 + 引擎 payload 打包校验 → GitHub Release | ✅ **已完成** — 见 [`docs/M2-report.md`](docs/M2-report.md) |
| **M2.1** | 闪退修复 + WebView GUI（dashboard 127.0.0.1:9119）+ `web_dist` 进 payload | ✅ **v0.2.0 已发布**；真机运行仍 blocked |
| M3 / M5 | 原子切换回滚 / root·Shizuku + 漂移守卫 | ⬜ 未开始（见 `docs/ROADMAP.md`） |

**最新版本 v0.2.0**：<https://github.com/Chihooo1027/Angarium/releases/tag/v0.2.0>
（run `52259727207` 4/4 绿；壳 APK 20,883 B，dex 14,160 B / 5 类齐全；payload 261,648,660 B 含 `web_dist`）
v0.1.0（<https://github.com/Chihooo1027/Angarium/releases/tag/v0.1.0>）已废弃：其 APK 的 `classes.dex` 只有 1,116 B，
`MainActivity` 主体缺失 → 打开即闪退。

构建与校验全部在 GitHub Actions runner 上执行，**仓库里只有文本脚本，没有 deb / payload / APK / SDK**。

> **未验证边界（如实标注）**：payload 内是 bionic aarch64 ELF，CI 的 qemu-user 无法执行（`/system/bin/linker64` 不存在），
> 因此 `sys.prefix`、`hermes --version`、`hermes doctor`、开机自启、`su -c` 授权仍需 rooted aarch64 真机实测。

## 发布方式

```bash
# 方式 A：推 tag 即发布
git tag v0.2.0 && git push origin v0.2.0

# 方式 B：手动触发（publish=false 只构建归档；publish=true 建 Release）
gh workflow run release.yml -f publish=true -f shell_version=0.2.0 -f tag=v0.2.0
```

流水线 4 个 job：`resolve`（解析上游 canary deb）→ `payload`（解包/重写/校验/**web_dist Range 抽取**/打包/归档校验）→
`shell`（build-tools 34 + android.jar → javac/d8/aapt2/zipalign/apksigner，带 dex 内容门禁）→ `publish`（SHA256SUMS + Release）。

签名：仓库 secret `ANGARIUM_KEYSTORE_B64` / `ANGARIUM_KS_PASS` / `ANGARIUM_KS_ALIAS`（缺省时降级为一次性 debug key 并明确告警）。

## 目录结构

```
angarium/
├── .gitignore              # 排除 build/ dist/ stage/ *.deb payload/ work/
├── README.md
├── docs/
│   ├── M0-report.md        # 环境、材料 sha256、命令序列、实测计数、残留 0 证据、已知限制
│   └── ROADMAP.md          # M0–M5 清单，逐项标注「已实测 / 待验证」
├── scripts/
│   ├── extract_deb.sh      # 校验 sha256 -> dpkg-deb -x 到 build/stage -> 输出清单
│   ├── rewrite_prefix.py   # 四类前缀重写（ELF RUNPATH / shebang / sysconfigdata / symlink）
│   ├── verify_prefix.sh    # 残留 0 判定 + sysconfigdata 静态证据，输出 PASS/FAIL
│   └── lib/elf.py          # 原地读写 ELF RUNPATH（改编自上游 app/pm/elf.py::set_runpath）
└── build/                  # 运行产物（git 忽略）：stage/ 解包树、各 console.log、stats JSON
```

## 用法

前置：Linux 宿主机，需 `dpkg-deb`、`readelf`、`sha256sum`、`python3`。deb 与解包树**不进仓库**。

```bash
# 0. 准备 canary deb（示例本地路径；可从上游 release-candidates 重新下载）
DEB=/tmp/fk/mirror/hermes-termux.deb
printf 'bdd28a996a180a137c27df0ecdd518d954b0417650516321c09469ca3f16fe39  %s\n' "$DEB" > "$DEB.sha256"

# 1. 解包（幂等，会先清空 build/stage，并校验 sha256）
scripts/extract_deb.sh --deb "$DEB"

# 2. 预演：只报告将改什么，不落盘
python3 scripts/rewrite_prefix.py --dry-run --json build/rewrite-dryrun.json

# 3. 真实重写（目标前缀可配：--prefix 或 ANGARIUM_HOME，默认 /data/local/tmp/angarium）
python3 scripts/rewrite_prefix.py --json build/rewrite-stats.json
#   例：python3 scripts/rewrite_prefix.py --prefix /data/local/tmp/angarium
#       ANGARIUM_HOME=/data/local/tmp/angarium python3 scripts/rewrite_prefix.py

# 4. 验证（全量 readelf 残留扫描 + sysconfigdata 静态证据）
scripts/verify_prefix.sh
```

`rewrite_prefix.py` 退出码：`0` 成功；`2` 参数/路径错误；`5` 某 ELF 新值放不进旧 span；`6` 目标前缀非法。
`verify_prefix.sh` 退出码：`0` = PASS；`1` = FAIL。

### 前缀语义（mount root）

payload 自带的嵌套 Python 树位于 `.../tools/python/data/data/com.termux/files/usr/...`，这是 deb 布局里的**字面目录名**而非新的挂载根。因此 ELF RUNPATH / shebang / 绝对 symlink 只重写路径**起始**的 mount root（`/data/data/com.termux/files/usr` → `/data/local/tmp/angarium`），保留内层字面段；`sysconfigdata` 则按安装根全量替换。原因与验证见 `docs/M0-report.md`。

## 许可 / 来源

ELF 重写逻辑改编自 Hermes 上游 `app/pm/elf.py`（MIT 类项目 Hermes）。本仓库代码为 Angarium 自有。
