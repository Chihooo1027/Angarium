# Angarium · 安伽瑞昂

**Hermes on Android, rooted, always current.**

以 root 托管的 Hermes 引擎，随上游 canary 随时可换：固定 APK 壳（驿站）+ 可热替换的引擎 payload（信囊）。

> 命名口径：硬约束是 **Hermes 不得出现在名称最前面**（避免被当成“又一个 Hermes 安卓客户端”）。仓库 `Angarium`，包名 `io.angarium.app`，引擎目录 `/data/local/tmp/angarium`，环境变量 `ANGARIUM_HOME`。

## 当前状态

| 里程碑 | 内容 | 状态 |
|---|---|---|
| **M0** | canary deb 解包 + 前缀重写脚本与本地验证 | ✅ **已完成（本地）** |
| M1 | 真机/模拟 aarch64 跑通 `hermes --version` / `hermes doctor` | ⬜ 未开始 |
| M2–M5 | 更新壳 / 原子切换回滚 / dashboard / root·Shizuku | ⬜ 未开始（见 `docs/ROADMAP.md`） |

M0 只在本机（x86_64）对真实 canary deb 做了解包、前缀重写与静态校验；**未接真机、未打 APK、未推送 GitHub**。详见 [`docs/M0-report.md`](docs/M0-report.md)。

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
