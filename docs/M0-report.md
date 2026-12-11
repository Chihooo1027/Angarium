# M0 报告 · canary deb 解包 + 前缀重写与验证（本地）

> 范围：**仅 M0**。不接真机、不打 APK、不推送 GitHub、不改 Hermes 上游 `is_termux()` 分支。
> 生成时间：2026-12-11。所有数字均为本轮实测；无法运行的项目明确标注「未运行」。

## 1. 环境

| 项 | 值 |
|---|---|
| 宿主 | Linux 6.12.90+deb13.1-amd64（Debian 13），**x86_64** |
| qemu | **无**（`which qemu-aarch64` 空）→ 无法在本机真正执行 aarch64 解释器 |
| 工具 | `dpkg-deb` / `readelf`（binutils）/ `sha256sum` / `python3` 3.14.9 |
| 工作目录 | `<workspace>/angarium/`（产物见 §7） |

因宿主非 aarch64 且无 qemu，`sys.prefix` 只能给**静态证据**（见 §5 [4]），不把静态推断写成运行验证。

## 2. 材料来源与校验

| 项 | 值 |
|---|---|
| 文件 | `/tmp/fk/mirror/hermes-termux.deb` |
| 字节数 | **185,446,572 B** |
| sha256 | `bdd28a996a180a137c27df0ecdd518d954b0417650516321c09469ca3f16fe39` |
| 包元信息 | `Package: hermes-agent`，`Version: 0.23.5~canary.20261129T064533Z-1`，`Architecture: aarch64`，`Installed-Size: 865404` |
| 来源 | 上游 Hermes release-candidates（**canary** tag 才出 termux/aarch64 deb；stable tag 不出 deb）。本轮复用 `/tmp/fk` 既有材料，未另行联网重下。 |
| 校验 | `sha256sum` 与上表一致，见 `build/extract-console.log` 首段 `sha256: ... (OK (validado))` |

## 3. 命令序列（可复现）

```bash
DEB=/tmp/fk/mirror/hermes-termux.deb
scripts/extract_deb.sh --deb "$DEB"          > build/extract-console.log  2>&1   # exit 0
python3 scripts/rewrite_prefix.py --dry-run --json build/rewrite-dryrun.json > build/dryrun-console.log 2>&1  # exit 0
python3 scripts/rewrite_prefix.py --json build/rewrite-stats.json > build/rewrite-console.log 2>&1           # exit 0
scripts/verify_prefix.sh                     > build/verify-console.log   2>&1   # exit 0
```

四个命令本轮全部 `exit=0`。原始输出落盘于 `build/*-console.log`。

## 4. 实测计数

解包（`build/extract-console.log`）：

```
files     37063
symlinks  75          # os.walk 的文件软链；含目录软链共 77（见 verify [3]）
elf       386
bytes     786520358
```

重写（`build/rewrite-console.log` / `build/rewrite-stats.json`）：

| 类别 | 计数 |
|---|---|
| ELF 总数 | **386** |
| 含 RUNPATH/RPATH（且含源前缀） | **377** |
| ELF 已重写 | **377**（放不进 span 的 = 0） |
| shebang 已重写 | **16** |
| `_sysconfigdata*.py` 文件 | 1，已重写 1 次，**替换 159 处出现** |
| symlink 总数 | **77**；其中绝对目标含源前缀 **1**（已重写），相对目标含源前缀段 **1**（按设计保留，不改） |
| 范围外文本仍含源前缀（仅统计，不重写） | 59 |

**关于「377」**：与既有调研结论**一致**。注意口径为「含 RUNPATH 的 ELF 数=377」，而 ELF 总数=386（另 9 个无 RUNPATH：2 个无 dynamic 段 + 7 个有 dynamic 但无 RUNPATH）。重写前后 `readelf -d` 全量扫描确认：前 377 个命中，后 0 个残留。

## 5. 验证结果（`build/verify-console.log` 原文节选）

```
---- [1] ELF RUNPATH/RPATH 残留（mount root 仍为 Termux） ----
ELF 总数 .......................... 386
ELF 含 RUNPATH/RPATH ............... 377
其中 mount root 仍为 Termux ....... 0
  [1] PASS

---- [2] shebang 残留（解释器仍为 Termux 前缀） ----
shebang 文件总数 ................... 559
其中解释器仍为 Termux 前缀 ......... 0
  [2] PASS

---- [3] 绝对 symlink 残留（目标仍以 Termux 前缀开头） ----
绝对 symlink 总数 .................. 1
其中目标仍为 Termux 前缀 ........... 0
相对 symlink 总数 .................. 76
其中含 Termux 段（按设计保留） ..... 1
  [3] PASS

---- [4] sys.prefix ----
未运行 aarch64 解释器（本机 x86_64 且无 qemu）。静态证据如下：
  文件: .../python3.14/_sysconfigdata__android_aarch64-linux-android.py
    'prefix'      = '/data/local/tmp/angarium'
    'exec_prefix' = '/data/local/tmp/angarium'
    以 Termux 前缀开头的路径条数 = 0
    期望 '/data/local/tmp/angarium' -> OK
  [4] PASS（静态）

---- [5] 总量 / 耗时 ----
文件总数 .......................... 37063
ELF 总数 ........................... 386
被改文件数 (rewrite-stats) ......... 395
  elf=377 shebang=16 sysconfig=1(159 处) symlink=1
耗时 ............................... 5.77s

==== RESULT: PASS ====
```

### 5.1 残留 0 的独立佐证（改写前后样本）

改写前（pristine deb）：

```
python3.14 RUNPATH: [$ORIGIN/../lib:/data/data/com.termux/files/usr/lib]
bin/hermes  shebang: #!/data/data/com.termux/files/usr/bin/sh
venv/bin/python -> /data/data/com.termux/files/usr/lib/hermes-agent/tools/python/data/data/com.termux/files/usr/bin/python3.14
```

改写后：

```
python3.14 RUNPATH: [$ORIGIN/../lib:/data/local/tmp/angarium/lib]
lib-dynload/*.so RUNPATH: [/data/local/tmp/angarium/lib:/data/local/tmp/angarium/lib]
bin/hermes  shebang: #!/data/local/tmp/angarium/bin/sh
venv/bin/python -> /data/local/tmp/angarium/lib/hermes-agent/tools/python/data/data/com.termux/files/usr/bin/python3.14
```

绝对 symlink 已 `readlink` 解析：按 deb 布局把挂载根 `/data/local/tmp/angarium` 映射回 `build/stage/data/data/com.termux/files/usr` 后，目标文件存在（`exists? YES`）。

### 5.2 关键语义：为什么不是「全字符串替换」

payload 自带**嵌套** Python 树 `tools/python/data/data/com.termux/files/usr/...`，这是 deb 布局里的字面目录名，不是新的挂载根。若对路径做全量字符串替换，`venv/bin/python` 这条绝对软链会把前缀替换**两次**：

```
/data/local/tmp/angarium/lib/hermes-agent/tools/python/data/local/tmp/angarium/bin/python3.14   ← 错误（路径不存在）
```

因此 ELF RUNPATH / shebang / 绝对 symlink 只重写路径**起始**的 mount root，内层 `com.termux` 字面段原样保留。`sysconfigdata` 例外：其中每处都是安装根（含 `-L...` 编译参数），按安装根全量替换（159 处）。验证脚本的「残留」因此定义为「mount root 仍为 Termux 前缀」，而非「文本中出现 com.termux」。

## 6. 幂等性与可配置性（已实测）

- **幂等**：对已重写的树再跑一次 `rewrite_prefix.py`，四类「已重写」均为 0（ELF/shebang/sysconfig/symlink），无二次改动。
- **可配置前缀**：在临时副本上重置为源前缀后，`--prefix /data/data/com.angarium/usr --dry-run` 正确报告「将重写」目标；`ANGARIUM_HOME` 与 `--prefix` 同口径（代码 `args.prefix or ANGARIUM_HOME or DEFAULT`）。

## 7. 产物清单（仓库内，绝对路径）

- `angarium/scripts/extract_deb.sh`
- `angarium/scripts/rewrite_prefix.py`
- `angarium/scripts/verify_prefix.sh`
- `angarium/scripts/lib/elf.py`
- `angarium/.gitignore`
- `angarium/README.md`
- `angarium/docs/M0-report.md`（本文）
- `angarium/docs/ROADMAP.md`
- 运行产物（`.gitignore` 排除，不入库）：`angarium/build/stage/`、`angarium/build/*-console.log`、`angarium/build/rewrite-stats.json`、`angarium/build/rewrite-dryrun.json`、`angarium/build/extract-manifest.txt`、`angarium/build/verify-elf-map.txt`

## 8. 已知限制

1. **`sys.prefix` 仅为静态证据**：本机 x86_64 且无 qemu，无法真正运行 aarch64 解释器。§5 [4] 是静态解析 `_sysconfigdata__android_aarch64-linux-android.py` 的 `prefix`/`exec_prefix` 常量，以及文件头首行，**不是运行验证**。真正跑 `python3.14 -c "import sys;print(sys.prefix)"` 留待 M1。
2. **树的目录布局仍为 `data/data/com.termux/...`**：本轮只重写**内容里的**前缀，暂存树路径仍保留 deb 原始布局。把树搬到 `/data/local/tmp/angarium/...` 属 **M1 迁移**事项，不在 M0。
3. **范围外文本 59 个仍含源前缀**：如 `bin/hermes` 里的 `PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"`、`LD_LIBRARY_PATH` 拼装等。M0 按需求只覆盖 shebang / sysconfigdata 两类文本；这些运行时默认值/拼接需在 M1 结合 `is_termux()` 分支（上游 22 处）一并处理，未做，如实保留。
4. **未执行上游 `/tmp/fk` 中提到的清理**（删 `app/tests` / `app/website` / `app/contributors`）：不属 M0 脚本职责，未做。
5. 未联网重下 deb：`/tmp/fk` 材料完整且 sha256 吻合，直接复用。

## 9. 结论

M0 在本地对真实 canary deb 完整跑通「解包 → dry-run → 真实重写 → 验证」四步，四项校验（ELF 残留 0 / shebang 残留 0 / 绝对 symlink 残留 0 / sysconfigdata 静态 prefix 等于目标前缀）全部 **PASS**；377 与实测一致，重写幂等且前缀可配。路线可行性的**运行期**结论（`hermes --version`/`doctor`）留待 **M1** 真机验证。
