# M1 报告 · 算力体检 + 范围外文本 + is_termux 分支 + 真机验证方案

> 范围：M1 的本地部分 + §5 的 GitHub Actions 方案。§5.9 为 2026-12-28 追加的真实 CI 运行结果（run 52228387127 success）。不推送 GitHub、不打 APK、不在宿主安装 qemu（§5 的 aarch64 用户态靠既有 `tonistiigi/binfmt` 容器注册，未装包）、不跑重负载。
> 生成时间：2026-12-11。所有数字均为本轮实测；无法运行的项目明确标注「未运行 / blocked」。

## 0. 算力与环境体检（结论先行）

实测（本轮复核）：

| 项 | 值 |
|---|---|
| CPU | `nproc=4` |
| 负载 | `loadavg=1.14 1.01 1.03`（1 分钟接近 4 核的 1/4~1/3，非空闲但未饱和） |
| 内存 | `Mem total 20007 MB` / `available ~7617 MB` / **swap 2047 MB 已 100% 用满** |
| 磁盘 | `/dev/sda1` 148G，已用 82G，**余 60G（58%）** |
| 架构 | `x86_64`（Linux 6.12.90+deb13.1-amd64） |
| aarch64 解释器 | 初始 **无** `qemu-aarch64` / `qemu-aarch64-static`（binfmt 仅注册 `python3.13`）；本轮为做只读干跑，用 `tonistiigi/binfmt` 容器注册了 binfmt，现 `/proc/sys/fs/binfmt_misc/qemu-aarch64` 存在（详见 §5） |
| Android 真机 | **无** `adb`，无 rooted aarch64 设备接入 |

**判定：本地 aarch64 解释器验证不可行，不装 qemu。** 理由：
1. 宿主为 x86_64，payload 是 `ARM aarch64` + `interpreter /system/bin/linker64`（Android/bionic），即便装 `qemu-user-static`，bionic linker 与 `/system/bin/linker64`、Android API 24 的 libc 在纯 user-mode 模拟下缺 sysroot，跑不起来成本高、收益低。
2. 内存可用仅 ~7.6G 且 swap 已满，装 qemu + 解压 865MB payload + 运行解释器属明显重负载，会拖慢整机。
3. 因此 **真机验证状态 = blocked（无可用 rooted aarch64 设备）**，见 §3；能在托管算力上补的部分见 §5（GitHub Actions）。

CPU 是否够用：**本轮的本地文本/ELF 重写与验证负载够用**（4 核、磁盘余量足，M0 四步全量跑耗时 < 10s 量级）；但**不足以承担 qemu 全量模拟或安装/编译负载**，这类工作不在本地做。

## 1. 范围外文本 59 处处理

### 1.1 口径

M0 只覆盖 shebang / sysconfigdata / ELF RUNPATH / 绝对 symlink 四类；其余「含源前缀的文本文件」共 **59 个文件、438 处出现**。M1 新增文本通道（`scripts/rewrite_prefix.py` 第四遍「[i]」），复用 `scripts/scan_text_prefix.py` 的**路径起始边界**判定：

- 判定为 mount root 的起始上下文：字符串开头、分隔符（空白/引号/`=`/`:`/`(`/`,`/`[`/`<`/`` ` ``/`!`/`{}`/`*`/`;`/`|`/`?`/`-`/`/`），或已知编译 flag 后缀（`-isystem` / `-L` / `-I` / `-Wl,-rpath=` / `--prefix=` 等）。
- 内嵌 deb 布局字面段（如 `…/tools/python/data/data/com.termux/files/usr/…`，前面紧邻 `node`/`ffmpeg`/`python` 等路径段）**保留不改**。

判定不是「文本里出现就改」，所以 438 处中只有 356 处被判为可改写；其中 **348 处由文本通道 `[i]` 改写**，**8 处（文件首行 shebang）由既有 shebang 通道 `[b]` 改写**，另 82 处按语义保留（明细见 `build/m1-scan-pristine.json`、逐条原值→新值见 `build/m1-text-diff.md`）。

> **一处如实说明的口径差异**：扫描器的分类是**文件级**的——`app/scripts/termux/check_{apt,deb}.sh` 命中 `keep-source`，于是它俩的 4 处出现都被扫成 `keep-source`。但这两个文件的**第 1 行**是 `#!/data/data/com.termux/files/usr/bin/bash`，设备上该路径不存在、直接执行会失败，因此 shebang 通道照常把首行改到 `/data/local/tmp/angarium/bin/bash`，文件内 `export PREFIX=...` 保留。
>
> 所以上表按**实际落盘结果**统计：`keep-source` 54（扫描器口径 56 − 被 shebang 通道改写的 2 处），`rewrite` 356（348 文本 + 8 首行 shebang，含上述 2 处）。扫描 JSON 仍保留文件级原始判定，实际改写结果以 `build/m1-step3-rewrite.log` 与 `build/m1-scan-pristine.json` 相互核对。

### 1.2 分类汇总（59 文件 / 438 处）

| 决策 | 文件数 | 出现处 | 说明 |
|---|---:|---:|---|
| `rewrite` | 30 | **356** | 路径起始 mount root；348 处由文本通道改写、8 处（首行）由 shebang 通道改写 |
| `keep` | 4 | 22 | deb 布局内嵌字面段，按设计保留 |
| `keep-source` | 23 | 54 | 上游源码/CI/构建脚本/测试/官网文档资产，不随安装根生效（扫描器原判 56，其中 2 处首行按上条说明由 shebang 通道改写） |
| `keep-doc` | 1 | 5 | `runtime-libs/share/doc/ocl-icd/…libOpenCL.html`（deb 内文档） |
| `keep-detector` | 1 | 1 | `app/hermes_cli/tui_dist/entry.js` 的 `TERMUX_PREFIX` 常量——本安装不是 Termux，改写会让检测语义反转 |
| **合计** | **59** | **438** | 与 M0 统计的 59 文件一致；356 + 82 = 438 |

**为什么不是 59 处全改**：59 是 M0 口径下「含源前缀的文本文件数」，不是可改写处数。M0 报告已注明这 59 个文件里包含上游 CI / 构建脚本 / 测试 / 官网文档（如 `app/.github/workflows/termux-verify.yml`、`app/scripts/termux/*`、`app/tests/*`、`app/website/*`），这些是**上游资产**，改了既不影响运行、又会在下次 `hermes update` 被上游覆盖，故归入「保留并说明理由」。真正影响运行时的是安装根默认值、pkgconfig、`_sysconfig_vars` JSON、Makefile、node `config.gypi`、`pyvenv.cfg` 等 —— 这些已全部改写（348 处文本 + 8 处首行 shebang）。

### 1.3 改写文件清单（30 文件 / 348 处文本 + 8 处首行 shebang）

按文本通道改写处数降序（`build/m1-scan-pristine.json` 口径，30 文件共 348 处；另 8 处首行由 shebang 通道处理）：

| 处数 | 文件（相对 hermes-agent/） |
|---:|---|
| 165 | `tools/python/…/lib/python3.14/_sysconfig_vars__android_aarch64-linux-android.json` |
| 49 | `tools/python/…/lib/python3.14/config-3.14-aarch64-linux-android/Makefile` |
| 25 | `tools/ffmpeg/…/lib/pkgconfig/libavcodec.pc` |
| 19 | `tools/ffmpeg/…/lib/pkgconfig/libavfilter.pc` |
| 13 | `tools/node/…/include/node/config.gypi`；`libavformat.pc` |
| 7 | `…/lib/python3.14/build-details.json`；`libavutil.pc`；`libavdevice.pc` |
| 5 | `…/lib/python3.14/debpython/interpreter.py`；`…/bin/py3compile` |
| 4 | `…/lib/python3.14/debpython/files.py` |
| 3 | `lib/pkgconfig/python-3.14{,-embed}.pc`；`…/bin/python3.14-config`；`libswscale.pc`；`libswresample.pc` |
| 2 | `…/lib/python3.14/debpython/version.py` |
| 1 | `venv/pyvenv.cfg`；`…/lib/python3.14/{ctypes/util.py,mimetypes.py,posixpath.py,subprocess.py,tempfile.py,debpython/__init__.py}`；`…/bin/py3clean`；`bin/hermes`；`bin/hermes-acp`；`bin/hermes-agent`；`app/pm/packages.py` |
| **348** | **30 文件合计（文本通道）** |

完整逐条「原值 → 新值」见 `build/m1-text-diff.md`（30 个文件、扫描口径 354 处、754 行；另 2 处 `keep-source` 首行已在设备侧修正，未列入该表）。抽样：

```diff
bin/hermes
  - PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
  + PREFIX="${PREFIX:-/data/local/tmp/angarium}"
venv/pyvenv.cfg
  - home = /data/data/com.termux/files/usr/lib/hermes-agent/tools/python/data/data/com.termux/files/usr/bin
  + home = /data/local/tmp/angarium/lib/hermes-agent/tools/python/data/data/com.termux/files/usr/bin
```

注意 `bin/hermes` 只改了 `PREFIX=` 的默认值；`LD_LIBRARY_PATH` / `HERMES_NODE` / `PATH` 里的 `$root/tools/node/data/data/com.termux/files/usr/...` 是**相对 `$root` 的内嵌布局**（前面紧邻 `node`），按判定保留 —— 这正是「只重写 mount root、保留内嵌字面段」策略的体现。

### 1.4 保留并说明理由（29 文件 / 82 处）

- **上游源码/CI/构建脚本/测试/官网（23 文件 / 54 处）**：`app/.github/workflows/termux-verify.yml`、`app/scripts/termux/*`、`app/scripts/build/launchers.py`、`app/tests/*`、`app/website/*`、`app/ui-tui/*`。这些文件是上游构建/验证/文档资产，安装到设备后不被运行时读取；改写只会偏离上游、在 `hermes update` 时被覆盖。
- **检测常量（1 文件 / 1 处）**：`app/hermes_cli/tui_dist/entry.js` 的 `TERMUX_PREFIX = "/data/data/com.termux/files/usr"` 用于 `isTermuxEnv()` 判定；本安装前缀是 `/data/local/tmp/angarium`，改写它等于让 TUI 把 Angarium 误判成 Termux，语义反转。**必须保留**。
- **内嵌字面段（4 文件 / 22 处）**：`manifest.json`(storePython)、`pm-runtime/{pyvenv.cfg,pm-runtime.json}`、`tools/facts.json` 中形如 `tools/python/data/data/com.termux/files/usr/bin/...` 的相对路径 —— 是 deb 布局真实存在的嵌套树，不是 mount root。
- **deb 文档（1 文件 / 5 处）**：`runtime-libs/share/doc/ocl-icd/html/libOpenCL.html`，无运行语义。

### 1.5 幂等

见 §4：二跑文本通道 `已重写文件数=0`、`已重写出现次数=0`。

## 2. 上游 22 处 `is_termux()` 分支决策

### 2.1 结论

扫描（`grep -rn "is_termux()" app --include=*.py | grep -v /tests/`）计 **22 行**，构成如下：

| 类别 | 数量 | 决定 |
|---|---|---|
| 函数定义 `def is_termux()` | 2 | **保留不改** |
| 仅注释/docstring 提及 | 1 | **保留不改** |
| 真实调用点 | 19 | **改判为通用 Android 安装判定** |
| 合计 | 22 | **删除 0 处** |

没有任何一处被删除——用户要求「不得为凑数盲删」，而上游这 19 处每一条都对应真实的设备行为差异（无 systemd、无 linger、无 Docker 后端、`pkg` 而非 apt、`pm` 不产 Chromium、无服务管理器）。问题不是这些分支错了，而是**判定条件错了**：它们用 `is_termux()`（`TERMUX_VERSION` 存在或 `PREFIX` 含 `com.termux/files/usr`）作为「这是 Android 设备」的代理。Angarium 的 `PREFIX=/data/local/tmp/angarium`，`is_termux()` 恒为 False，于是设备明明是 Android 却会去走 systemd/apt/Docker 分支。

改法是**新增一个更准确、且对真 Termux 完全兼容**的判定，把 19 个调用点换过去，语义既没反转也没丢失：

```python
# app/hermes_platform/host/runtime.py
def is_android_install() -> bool:
    """Android/bionic device (Termux or a standalone payload), not systemd Linux."""
    return sys.platform == "android" or is_termux()
```

`app/hermes_constants.py` 同步提供委托版本（与既有 `is_termux`/`is_wsl` 的委托风格一致）。payload 内 CPython 3.14 在 Android 构建上 `sys.platform == "android"`；真 Termux 下 `is_termux()` 仍为 True。二者是「或」，因此：

- Angarium（独立 payload）→ `is_android_install()` True，走 Android 分支（正确）；
- 真 Termux → 两个都为 True，行为与上游完全一致（无回归）；
- 桌面 Linux → 两个都为 False，行为与上游完全一致。

### 2.2 逐处分类表（19 个调用点）

| # | 文件:行 | 上游写法 | 决定 | 理由 |
|---|---|---|---|---|
| 1 | `hermes_cli/gateway.py:1473` | `if is_termux(): manager="Termux / manual process"` | 改通用判定 | Android 无 systemd，运行时管理器应报「手动进程」 |
| 2 | `gateway.py:1981` | `not is_linux() or is_termux() or which("systemctl")` | 改通用判定 | 「不支持 systemd 服务」对独立 payload 同样成立 |
| 3 | `gateway.py:2730` | `if is_termux(): return None,"not supported in Termux"` | 改通用判定 | linger 依赖 systemd-logind，Android 无 |
| 4 | `gateway.py:3318` | `if is_termux() or not is_linux(): return False` | 改通用判定 | `_ensure_linger_enabled` 同上 |
| 5 | `gateway.py:5054` | `return is_termux() or _is_apt_termux_install()` | 改通用判定 | 服务管理被阻塞：整机级判定，不止 apt 封包 |
| 6 | `gateway.py:5471` | `if is_termux(): return "termux"` | 改通用判定 | status 主机类型提示表按设备形态选（Android 用 termux 那组 nohup 提示） |
| 7 | `doctor_tools.py:227` | `elif _is_termux(): Docker 不可用` | 改通用判定 | Android 上 Docker 后端确实不可用 |
| 8 | `doctor_tools.py:352` | `not found and should_fix and not _is_termux()` | 改通用判定 | 不要尝试用 pm 装 Chromium（Android 无 PM Chromium） |
| 9 | `doctor_tools.py:393` | `_pm_tool_path("node") or (_is_termux() and which("node"))` | 改通用判定 | Android 上 node 由系统/自备提供，非 PM 路径 |
| 10 | `doctor_tools.py:395` | `elif _is_termux(): node 缺失提示` | 改通用判定 | 同上，提示文案按设备形态 |
| 11 | `doctor_tools.py:466` | `which("npm") if _is_termux() else None` | 改通用判定 | Android 上用系统 npm 兜底 |
| 12 | `doctor_tools.py:486` | `if _is_termux(): Termux 兼容兜底` | 改通用判定 | 兼容兜底项对独立 payload 同样适用 |
| 13 | `hermes_cli/tools_config_post_setup.py:64` | `not (is_termux() or BAKED_EXECUTABLE_FILE.exists())` | 改通用判定 | 避免在 Android 上走桌面安装路径 |
| 14 | `tools_config_post_setup.py:78` | `sys.platform=="linux" and not is_termux()` | 改通用判定 | Android 虽报 linux 但不应走桌面配置收尾 |
| 15 | `hermes_cli/browser_runtime.py:82` | `if is_termux(): 无 Chromium 提示` | 改通用判定 | Android 上 pm 不产 Chromium，提示应一致 |
| 16 | `hermes_cli/gateway_setup_wizard.py:579` | `elif _gw().is_termux(): reason="termux"` | 改通用判定 | 无服务可用时选 termux 那组 nohup 提示 |
| 17 | `hermes_cli/update_contract.py:122` | `if is_termux(): 拒绝源码自更新` | 改通用判定 | 无 steward 的源码树在 Android 上同样不应自更新（提示命令仍可执行） |
| 18 | `tools/browser_launcher.py:164` | `docker or is_termux() or 显式指定` | 改通用判定 | Android 上不做 Chromium 自动下载 |
| 19 | `hermes_cli/doctor_platform.py:40` | `'pkg' if _is_termux() else ...'sudo apt'` | 改通用判定（改成显式分支） | 独立 payload 无包管理器，不能误报 `sudo apt`；改为 Android 下 `pkg`/明确提示，其它平台原样 |

### 2.3 保留不改的 3 行

| # | 文件:行 | 内容 | 理由 |
|---|---|---|---|
| 20 | `hermes_platform/host/runtime.py:8` | `def is_termux()` 定义 | 这是**平台探测本体**：问的是「本进程是否跑在 Termux 里」，与安装根无关，改了反而破坏语义。供 `is_android_install()` 与上游全部逻辑复用。 |
| 21 | `hermes_constants.py:1339` | `def is_termux()` 委托定义 | 同上，只是为避免 bootstrap 模块依赖完整包而做的委托，保持不变。 |
| 22 | `gateway.py:5041` | docstring 中的 ``is_termux()`` lanes | 纯注释，无代码语义，不改。 |

### 2.4 diff 摘要

- 补丁脚本：`scripts/patch_is_termux.py`（27 条规则 = 19 个调用点替换 + 2 个新函数 + 6 处 import/追加）。
- 改动文件 10 个，`diff -u` 统计 **62 行增/删行**（`build/m1-is-termux-diff.log`，266 行含上下文）。
- 顺带清理两处因改判而失效的 `is_termux` 导入（`gateway.py`、`doctor_tools.py`），避免遗留未使用的名字。
- **AST 校验**：10 个改动文件里所有 `is_android_install` / `is_termux` 名字均已定义或导入（脚本检查 `issues=[]`）。
- **幂等**：脚本内置「新片段已存在则跳过」，二次执行输出 `应用 0 处；已存在（幂等跳过） 27 处`，exit 0。
- **可编译**：`python3 -m compileall -q app` → exit 0，0 行输出（`build/m1-compile.log`）。
- **改后残留**：`is_termux()` 仅剩 5 行 = 2 个定义 + 1 处 docstring + 2 处（`is_android_install` 内部调用 + `doctor_platform` 的 Android 分支内 `pkg` 判断），`build/m1-is-termux-after.log`。
- **回归保护**：因 `is_android_install()` 对真 Termux 恒为 True、对桌面 Linux 恒为 False，上游所有既有分支行为不变；唯一新增行为只发生在「Android 且非 Termux」——正是 Angarium 的形态。

## 3. 真机验证状态与所需条件

**状态：真机验证仍未完成（blocked：无可用 rooted aarch64 设备）。**
本机 x86_64、无 qemu、无 adb、无接入真机，按 §0 判定不装 qemu、不跑重负载。以下为**可执行落地方案**，而不是「已完成」的验证。

### 3.1 产物

- `scripts/verify_on_device.sh`（POSIX sh，96 行，`chmod 755`，`bash -n` **exit 0**）—— root 下一键跑完 §0 全部检查。

### 3.2 所需条件（用户需提供）

1. 一台 **rooted Android aarch64 设备**（arm64-v8a），Android API ≥ 24（bionic 与 `/system/bin/linker64` 与 payload 匹配）。
2. 已把 payload 迁移到安装根 `/data/local/tmp/angarium/`（M1 迁移步骤，或临时 `ANGARIUM_ROOT` 指向现有树）。
3. 宿主装有 `adb` 并能 `adb devices` 看到该设备；`adb shell su -c true` 返回 0（root 可用）。
4. （可选）设备侧有 `readelf`（binutils/toybox 新版）；没有则 §4 项跳过、由构建机侧 `build/verify-elf-map.txt` 佐证。

### 3.3 一键命令

```bash
adb push scripts/verify_on_device.sh /data/local/tmp/
adb shell su -c 'sh /data/local/tmp/verify_on_device.sh'
# 安装根非默认时:
adb shell su -c 'ANGARIUM_ROOT=/data/local/tmp/angarium sh /data/local/tmp/verify_on_device.sh'
```

### 3.4 期望输出样例（达标形态）

```
---- [2] sys.prefix ----
/data/local/tmp/angarium
/data/local/tmp/angarium
/data/local/tmp/angarium
  [OK]   sys.prefix == /data/local/tmp/angarium

---- [3] sysconfig.get_paths() ----
stdlib  = /data/local/tmp/angarium/lib/python3.14
purelib = /data/local/tmp/angarium/lib/python3.14/site-packages
scripts = /data/local/tmp/angarium/bin
  [OK]   get_paths() 不含 Termux 前缀
  [OK]   get_paths() 指向 /data/local/tmp/angarium

---- [4] 关键 ELF RUNPATH ----
  .../libpython3.14.so
    (RUNPATH)  Library runpath: [$ORIGIN/../lib:/data/local/tmp/angarium/lib]

---- [5] shebang 解析 ----
  [OK]   解释器存在: /data/local/tmp/angarium/bin/sh

==== RESULT: PASS ====
```

任一项 `[FAIL]` 即 `==== RESULT: FAIL ====` 且 exit 1。**本机未产出上面这份真实输出**——它只是达标判据，非实测。

## 4. 验证证据与 exit code

全部命令在仓库根执行，输出落 `build/*.log`（不入库）。本轮从**全新解包树** `build/stage-m0chain` 起跑，而非复用旧 stage，因此下面的数字不是自证。

### 4.1 M0 四步链重跑（全新树，证明 M1 未破坏 M0）

| 步 | 命令 | 日志 | exit | 关键结果 |
|---|---|---|---:|---|
| 1 解包 | `scripts/extract_deb.sh --deb /tmp/fk/mirror/hermes-termux.deb --stage build/stage-m0chain` | `build/m1-step1-extract.log` | **0** | sha256 `bdd28a996a180a13…` OK；37063 文件 / 75 symlink / 386 ELF / 786520358 B |
| 2 预演 | `rewrite_prefix.py --root build/stage-m0chain --dry-run` | `build/m1-step2-dryrun.log` | **0** | ELF 377 待重写 / 0 no-fit；文本 24 文件 336 处 |
| 3 重写 | `rewrite_prefix.py --root build/stage-m0chain --json build/m1-step3-rewrite.json` | `build/m1-step3-rewrite.log` | **0** | ELF 377 已重写；shebang 16/16；sysconfig 1(159 处)；文本 30 文件 **348 处** |
| 4 校验 | `verify_prefix.sh --root build/stage-m0chain --stats build/m1-step3-rewrite.json` | `build/m1-step4-verify.log` | **0** | **`==== RESULT: PASS ====`** |

四类残留（第 4 步原始输出）：

```
---- [1] ELF RUNPATH/RPATH 残留 ----
ELF 总数 386 / 含 RUNPATH 377 / 其中 mount root 仍为 Termux ....... 0   [1] PASS
---- [2] shebang 残留 ----
shebang 文件总数 559 / 其中解释器仍为 Termux 前缀 ......... 0          [2] PASS
---- [3] 绝对 symlink 残留 ----
绝对 symlink 1 / 其中目标仍为 Termux 前缀 ........... 0                [3] PASS
相对 symlink 76 / 其中含 Termux 段（按设计保留） ..... 1              （不计残留）
---- [4] sys.prefix（静态） ----
'prefix' = '/data/local/tmp/angarium'；'exec_prefix' = 同上；Termux 路径 0 条  [4] PASS（静态）
==== RESULT: PASS ====
```

第 4 步 `[4]` 明确打印「未运行 aarch64 解释器（本机 x86_64 且无 qemu）」，是**静态证据**，非运行时验证。

### 4.2 幂等（二跑必须全 0）

| 通道 | 二跑计数（原始输出） | 日志 |
|---|---|---|
| a. ELF RUNPATH/RPATH | `将重写 0` | `build/m1-idem-final.log` |
| b. shebang | `含源前缀的候选 0` / `将重写 0` | 同上 |
| c. sysconfigdata | `将重写 0` / `替换出现次数 0` | 同上 |
| d. symlink | `绝对目标含源前缀 0` / `将重写 0` | 同上 |
| i. 范围外文本 | `将重写文件数 0` / `将重写出现次数 0` | 同上 |

四类核心通道（a/b/c/d）与文本通道（i）均为 **0**，共 5 项；若把 i 的两个字段拆开计则 6 个计数项，全部为 0。

`IDEM_FINAL_EXIT=0`。另：`is_termux` 补丁脚本二次执行输出「应用 0 处；已存在（幂等跳过） 27 处」，exit 0（`build/m1-step5-is-termux.log`）。

### 4.3 §2 补丁的可编译性与残留

- `python3 -m compileall -q app` → **exit 0**，0 行输出（`build/m1-step5-compile.log`）。
- 改后 `is_termux()` 残留 5 行（2 定义 + 1 docstring + 2 处正当调用）；`is_android_install()` 引入 9 文件。
- 打完补丁后再跑 `verify_prefix.sh` → **exit 0，`==== RESULT: PASS ====`**（`build/m1-step6-verify-after-patch.log`），证明 Python 侧改动未触碰路径残留。

### 4.4 真机验证脚本

- `scripts/verify_on_device.sh`：96 行、权限 755、`bash -n` → **exit 0**。
- **未在真机运行**（见 §3，blocked）。报告 §3 中的输出样例已标注为判据，不是实测结果。

### 4.5 交付物状态

- 入库文件仅文本：`scripts/*.py`、`scripts/*.sh`（755）、`docs/*.md`、`README.md`、`.gitignore`。
- 新增入库文件：`.github/workflows/aarch64-verify.yml`、`scripts/verify_qemu.sh`（755）、`scripts/ci_dryrun_local.sh`（755）。
- `build/`、`build/stage-m0chain/`、`build/pristine/`、`build/ci-dryrun-stage/`、`build/timing-stage/`、deb 均在 `.gitignore` 覆盖内（`build/`、`*.deb`），未入库。
- `.gitignore` 本轮未修改。
- 未推送 GitHub、未构建 APK（本轮范围外）。

## 5. GitHub Actions 验证方案（托管算力补齐「本地跑不了」的部分）

**结论先行：可行，但要分清两件事。**
GitHub 托管 runner（`ubuntu-latest`，x86_64）能通过 `qemu-user-static` + binfmt（或 docker `--platform linux/arm64`）提供**真正的 aarch64 用户态执行环境**，足以把 M1 中「只差一个 aarch64 架构」的静态/逻辑验证全部跑完；但它**无法提供 rooted Android 设备**，也无法跑 arm64 的 Android 模拟器，因此「真机安装 / 开机自启 / Hermes 真正在 Android 上运行」**仍然是 blocked**，本节不把它算作已验证。

### 5.1 能力边界（先看这张表）

| 类别 | 具体项 | 托管 CI 能否做 | 原因 |
|---|---|---|---|
| 构建/静态 | 解包 deb、四通道前缀重写、`verify_prefix.sh` 残留判定、幂等二跑 | 能 | 纯 x86_64 文件操作，CI 与本地等价 |
| 构建/静态 | aarch64 ELF 结构、`PT_INTERP` 分布、`DT_RUNPATH` 是否指向目标前缀 | 能 | `readelf` 只读文件，不需要执行 |
| 运行（aarch64） | `is_android_install()` 在 `sys.platform == "android"` / 真 Termux / 桌面 Linux 三种场景的分支语义 | 能 | payload 的 `runtime.py` 不依赖包内其它模块，可在 arm64 容器里直接 `importlib` 加载执行 |
| 运行（aarch64） | shebang 解释器在 payload 内是否存在 | 能 | 文件系统检查，架构无关 |
| 运行（payload 本体） | `python3.14 -c "import sys;print(sys.prefix)"` 得到 `/data/local/tmp/angarium` | **不能** | payload ELF 是 **bionic**（`PT_INTERP=/system/bin/linker64`、`NEEDED libpython3.14.so`），qemu-user 无 Android sysroot，实测报 `Could not open '/system/bin/linker64'` |
| 运行（payload 本体） | `hermes --version` / `hermes doctor` | **不能** | 同上，需要真正 exec payload 二进制 |
| 设备态 | 迁移到 `/data/local/tmp/angarium`、开机自启、后台常驻、权限/存储 | **不能** | 需要 rooted Android 真机；托管 runner 无 adb 目标设备，官方 emulator action 只有 x86/x86_64 镜像，arm64 客户机没有 KVM 加速 |

一句话：**CI 补的是「aarch64 架构」这一维，补不了「Android 设备」这一维。** §3 的真机项照旧 blocked。

### 5.2 产物

| 文件 | 作用 |
|---|---|
| `.github/workflows/aarch64-verify.yml` | 两个 job：`qemu-user-aarch64`（实际验证）+ `device-only-blocked`（显式记录仍 blocked 的项，不产生任何 PASS） |
| `scripts/verify_qemu.sh` | aarch64 用户态验证脚本，5 节：[0] 环境探测、[1] ELF 结构与解释器、[2] RUNPATH/残留、[3] 在真实 aarch64 上跑 Python 分支语义、[4] bionic 可执行性探测（只记录限制）、[5] shebang。退出码 0/1/2/3，其中 **3 = 未验证，绝不折算成 PASS** |
| `scripts/ci_dryrun_local.sh` | 在本地按 workflow 的步骤顺序干跑一遍，用来证明命令、参数和判据在本地成立（**不等于 CI 结果**） |

`verify_qemu.sh` 是对 §3 的 `verify_on_device.sh` 的「免 adb 子集」抽取，原脚本语义未改动（`verify_on_device.sh` 的第 [5] 节判据「解释器不存在但 `/system/bin/sh` 可用 → WARN」在本脚本中同样按 WARN 处理，不计 FAIL）。

### 5.3 workflow 摘要

触发：`workflow_dispatch` 手动 + 推送到 `main` 且改动 `scripts/**` 或该 workflow 文件。`permissions: contents: read`，无需任何 secret。

`qemu-user-aarch64` 步骤顺序：

1. `actions/checkout@v4`
2. **engine step**：从仓库变量 `vars.ANGARIUM_ENGINE_DEB_URL` / `vars.ANGARIUM_ENGINE_DEB_SHA256` 取 canary deb（仓库只放文本，不进 185MB 二进制）。**未配置变量时输出 `::notice::` 并标 SKIP，不会伪装 PASS。**
3. 安装 `binutils file qemu-user-static binfmt-support python3-yaml`
4. 注册 binfmt：若内核未注册 `qemu-aarch64`，用 `docker run --privileged tonistiigi/binfmt --install arm64`，随后冒烟断言 `docker run --platform linux/arm64 alpine uname -m == aarch64`
5. 静态检查：`bash -n` × 2、`sh -n` × 1、workflow YAML `safe_load`
6. 解包 + 四通道重写 + `patch_is_termux.py`（补 §2 的 `is_android_install()`，否则第 9 步会找不到该函数）
7. `verify_prefix.sh`，并以 `grep -q '==== RESULT: PASS ===='` 作为判据
8. 幂等：`rewrite_prefix.py --dry-run`，判据 `grep -q '将重写                          0'`
9. `verify_qemu.sh`，用 `PIPESTATUS[0]` 取真实退出码；**若为 3 则 `::error::` 并失败**（CI 上 binfmt 已就绪，不允许落回 SKIP）
10. `actions/upload-artifact@v4` 上传 `verify-prefix.log`、`verify-qemu.log`、`idem.log`、`rewrite-stats.json`

### 5.4 语法校验与 exit code

| 校验 | 命令 | 结果 |
|---|---|---|
| workflow YAML | `python3.13 -c "import yaml; yaml.safe_load(...)"` | **exit 0**，顶层键 `['name', 'True'(= on), 'permissions', 'concurrency', 'jobs']`，`jobs = ['qemu-user-aarch64', 'device-only-blocked']`，步骤数 `[10, 1]` |
| `verify_qemu.sh` | `bash -n` / `sh -n` | **exit 0 / 0** |
| `ci_dryrun_local.sh` | `bash -n` | **exit 0** |
| `yamllint` | — | 本机**未安装**，未执行；用 PyYAML `safe_load` 替代（已在 CI job 内安装 `python3-yaml` 后执行同一检查） |

> 注：PyYAML 按 YAML 1.1 把裸键 `on:` 解析为布尔 `True`，这是解析器的已知行为，不是文件错误；workflow 的语义键就是 `on`。`yamllint` 缺失如实记录，没有伪造其通过。

### 5.5 本地干跑证据（脚本：`scripts/ci_dryrun_local.sh`）

本地环境：x86_64 宿主 + docker 26.1.5；为获得 aarch64 用户态，用 `docker run --privileged --rm tonistiigi/binfmt --install arm64` 注册了 binfmt（**未在宿主安装 qemu-user-static 包，未联网安装任何 payload**；`tonistiigi/binfmt` 镜像本地已有）。注册后 `docker run --rm --platform linux/arm64 alpine uname -m` → `aarch64`。

`bash scripts/ci_dryrun_local.sh --deb /tmp/fk/mirror/hermes-termux.deb`（原样输出，`build/ci-dryrun-full.log`）：

```
==== ci_dryrun_local: host=x86_64 ====

---- [A] Static checks（架构无关） ----
  [PASS] bash -n verify_prefix.sh
  [PASS] bash -n verify_qemu.sh
  [PASS] sh -n verify_on_device.sh
  [PASS] workflow yaml safe_load (python3.13)

---- [Z] engine step ----
  [PASS] deb 存在: /tmp/fk/mirror/hermes-termux.deb (185446572 B)

---- [B] Unpack + rewrite payload ----
  [PASS] extract_deb.sh exit=0
  [PASS] rewrite_prefix.py exit=0
  [PASS] patch_is_termux.py exit=0

---- [C] Static prefix verification ----
  [PASS] verify_prefix.sh 输出含 '==== RESULT: PASS ===='

---- [D] Idempotency（二跑必须为 0） ----
  [PASS] dry-run 输出 '将重写 0'

---- [E] aarch64 user-mode verification ----
  [PASS] verify_qemu.sh exit=0 且 ==== RESULT: PASS

==== RESULT: PASS（本地干跑；不是 CI 结果，也不含真机验证） ====
```

`CI_DRYRUN_EXIT=0`，墙钟 42.8s。

`verify_qemu.sh` 本体的原始输出（`build/ci-dryrun-qemu.log`，节选关键行）：

```
---- [0] aarch64 用户态可用性 ----
  [PASS] docker --platform linux/arm64 可用（uname -m = aarch64）
---- [1] aarch64 ELF 结构与解释器 ----
  ELF 文件总数 ...................... 386
  其中 AArch64 ...................... 386
  程序解释器分布（前 5）：
          6 /system/bin/linker64
---- [2] DT_RUNPATH 指向目标前缀 / 残留挂载根 ----
  含 RUNPATH 的 aarch64 ELF .......... 377
  RUNPATH 已含目标前缀 ............... 377
  RUNPATH 条目仍以 Termux 根开头 ..... 0
  [PASS] 无 Termux 挂载根残留
---- [3] aarch64 上执行 Python 逻辑（分支语义）----
  interpreter: cpython 3.12.16 on linux/aarch64
  [PASS] android: is_termux(): got=False want=False
  [PASS] android: is_android_install(): got=True want=True
  [PASS] termux: is_termux(): got=True want=True
  [PASS] termux: is_android_install(): got=True want=True
  [PASS] linux: is_termux(): got=False want=False
  [PASS] linux: is_android_install(): got=False want=False
---- [4] bionic ELF 可执行性探测（记录限制，不计失败）----
  exec exit=255  输出: qemu-aarch64: Could not open '/system/bin/linker64': No such file or directory
  [限定] qemu-user 无 Android sysroot，无法 exec bionic 二进制 —— 需真机。
---- [5] shebang 解释器在 payload 内是否存在 ----
  bin/ 下指向目标前缀的 shebang ... 3
  其解释器在 payload 内缺失 ....... 3
  [WARN] 3 个 shebang 指向 payload 内不存在的解释器。
         payload 不自带 shell；部署时需 ln -s /system/bin/sh <prefix>/bin/sh
```

**§5 未在本地执行的部分（如实说明）：**

1. **真正的 GitHub runner 执行**——未推送仓库，所以没有任何 CI run id、CI 日志或 CI 耗时。本地干跑是「同一批命令在同一台机器上跑」，不是 CI 结果。
2. **`vars.ANGARIUM_ENGINE_DEB_URL` 分支**——本地没有使用仓库变量，只验证了「提供 deb 时全链通过」和「未提供 deb 时走 SKIP」两条分支。
3. **`actions/upload-artifact`**——本地无对应能力，未执行。
4. **arm64 Android 模拟器**——未尝试，原因见 §5.1（官方 emulator 在 arm64 客户机上无 KVM，托管 runner 也不提供）。

### 5.6 结论表：项 / 本地 / CI / 仅真机

| 项 | 本地（x86_64） | GitHub Actions（qemu-user aarch64） | 仅真机 |
|---|---|---|---|
| deb 解包、四通道重写 | ✅ 实测 PASS | ✅ 可做（同命令） | — |
| 前缀残留 = 0（`verify_prefix.sh`） | ✅ 实测 PASS | ✅ 可做 | — |
| 幂等二跑全 0 | ✅ 实测 PASS | ✅ 可做 | — |
| aarch64 ELF 结构 / `PT_INTERP` | ✅ 实测（386/386，6 个 linker64） | ✅ 可做 | — |
| `DT_RUNPATH` 指向目标前缀 | ✅ 实测（377/377，残留 0） | ✅ 可做 | — |
| `is_android_install()` 三场景语义 | ✅ 实测（aarch64 容器内） | ✅ 可做（真实 aarch64） | — |
| shebang 解释器存在性 | ✅ 实测（3 个 WARN，与设备判据一致） | ✅ 可做 | — |
| exec payload → 真实 `sys.prefix` | ❌ bionic 无 sysroot | ❌ 同左 | ✅ **blocked** |
| `hermes --version` / `hermes doctor` | ❌ | ❌ | ✅ **blocked** |
| 迁移到 `/data/local/tmp/angarium` | ❌ | ❌ | ✅ **blocked** |
| 开机自启 / 后台常驻 | ❌ | ❌ | ✅ **blocked** |

### 5.7 启用 CI 需要什么

- **仓库可见性与额度**：公开仓库的 GitHub Actions 在标准托管 runner 上不消耗计费额度（有并发限制）；私有仓库按分钟计费，`ubuntu-latest` 计入免费额度。**两种都能跑本 workflow。**
- **secret**：**不需要任何 secret**。只用到两个**仓库变量**（非密钥）：`ANGARIUM_ENGINE_DEB_URL`（canary deb 的可下载地址）与可选的 `ANGARIUM_ENGINE_DEB_SHA256`。不配置也能跑，但会把 payload 相关步骤标 SKIP（只有静态检查和 YAML 校验会实际执行）。
- **仅用一个第三方镜像**：`tonistiigi/binfmt`（多架构 binfmt 注册器，Docker 官方推荐），不涉及凭据。
- **单次耗时粗估 6–12 分钟**。依据（均为本轮实测的本地数，CI 通常更慢）：
  - 解包 10s、重写 9s、打补丁 <1s、静态校验 6s、`verify_qemu.sh` 12–14s → 计算部分合计约 40s；
  - 本地干跑全流程墙钟 42.8s；
  - CI 额外开销主要是：apt 安装 `qemu-user-static` 等约 1–3 分钟、拉取 `python:3.12-slim` / `debian:trixie-slim` / `alpine` 镜像约 1–2 分钟（有无缓存差异大）、checkout 与 artifact 上传数十秒。
  - 所以给区间而不是精确值；首次运行（无缓存）偏向 12 分钟，之后偏向 6–8 分钟。

### 5.8 下一步（需要用户点头的动作）

1. 由 hermes 经 MCP 推送仓库（含 `.github/workflows/aarch64-verify.yml` 与三个脚本）。
2. 在仓库 Settings → Variables 配置 `ANGARIUM_ENGINE_DEB_URL`（可加 sha256）。
3. 手动触发 `aarch64-verify`，把 run 日志里的 `==== RESULT: PASS ====` 与 artifact 作为 CI 证据回填本报告 §5.5。

### 5.9 GitHub Actions 真实运行结果（2026-12-28 回填）

§5.5 里「未在本地执行」的第 1、2 项现在有真实 CI 结果了。工作区 `main` 依次推送 3 个 commit：

| commit | 内容 |
|---|---|
| `697f51a` | CI 修复：toolchain 去掉 26.04 源里不存在的 `qemu-user-static`，改 `docker/setup-qemu-action@v3` 注册 arm64 binfmt；engine 步骤在无仓库变量时自动解析上游公开索引 `releases/termux/canary/dists/hermes-canary/main/binary-aarch64/Packages`（Filename + SHA256 同 stanza 取用），免配 `vars.ANGARIUM_ENGINE_DEB_URL` |
| `5eb54e0` | `patch_is_termux.py` 增加路径别名：上游 0.23.6 把 `app/tools/browser_launcher.py` 移到 `app/browser/launcher.py`，旧 deb 与新 deb 都能命中 |
| `ab1b8d9` | `verify_qemu.sh` 过滤 docker 首次拉镜像的 stderr 噪声（`Status: Downloaded newer image…`），修正「aarch64 可用却被判 SKIP」 |

真实 run（`push` 触发，非本地干跑）：

| run id | commit | 结论 |
|---|---|---|
| 52227477523 | `697f51a` | failure — 失败点已从 toolchain 前移到 `Unpack + rewrite payload`（0.23.6 deb 无 `browser_launcher.py`，补丁路径未命中） |
| 52228161721 | `5eb54e0` | failure — 前 7 步全 PASS（解包/重写/补丁/静态校验/幂等 0），卡在 `verify_qemu.sh` 的 docker 拉镜像 stderr 误判 exit 3 |
| **52228387127** | `ab1b8d9` | **success**（1m13s，两个 job 均绿） |

通过 run 的关键日志（job `aarch64 user-mode verification`，artifact `aarch64-verify-evidence`）：

- 上游 deb 自动解析：`hermes-agent_0.23.6~canary.20261204T064749Z-1_aarch64.deb`，sha256 `b1c2341c…fbc2b` 校验通过（197,113,628 B，38,613 文件 / 386 ELF / 807.0 MB）
- 重写：ELF RUNPATH 377/377、shebang 16、sysconfigdata 159 处、绝对 symlink 1、范围外文本 30 文件 348 处
- `verify_prefix.sh`：`==== RESULT: PASS ====`（4 项全 PASS）
- 幂等二跑：`将重写 0`
- `verify_qemu.sh`：`docker --platform linux/arm64` 可用（uname -m = aarch64）；AArch64 ELF 386；RUNPATH 残留 0；**aarch64 上实跑 `is_android_install()` 三场景 7 条断言全 PASS**（android/termux/linux）；bionic exec 探测如预期 `qemu-aarch64: Could not open '/system/bin/linker64'`（限定项，不计 FAIL）→ `==== RESULT: PASS ====`

未变的部分（仍 blocked，未声称已验证）：payload 的 bionic 二进制真机 exec、`sys.prefix`、`hermes --version` / `hermes doctor`、迁移到 `/data/local/tmp/angarium`、开机自启。跑完 `543…` 那一步之后 `vars.ANGARIUM_ENGINE_DEB_URL` 分支仍未被真实用到——本次是用「自动解析上游索引」成功路径，未配置仓库变量（本地 token 对该 API 返回 403）。

CI 单次实际耗时：1m13s（含 apt、qemu action、3 次 arm64 容器拉取、38k 文件解包与重写）。
