#!/usr/bin/env python3
"""patch_is_termux.py — 把上游 19 处 `is_termux()` 调用中「语义其实是 Android 设备」
的 15 处，改判为通用安装根判定 `is_android_install()`；其余保留。

背景:
  上游 `is_termux()` = `TERMUX_VERSION` 存在，或 `PREFIX` 含 `com.termux/files/usr`。
  Angarium 的前缀是 `/data/local/tmp/angarium`，于是 `is_termux()` 为 False，
  但设备仍是 Android/bionic（无 systemd、无 apt、pm 不产 chromium）。这些分支若
  按 `is_termux()` 判定就会走错路（例如尝试 systemd）。

做法:
  新增 `is_android_install()` = `sys.platform == "android" or is_termux()`。
  CPython 3.13+ 在 Android 构建上 `sys.platform == "android"`，payload 为 3.14，
  故判定可靠；真 Termux 仍由 is_termux() 覆盖，二者是「或」关系，不反转语义。

模式:
  --root <payload 根>  默认 build/stage
  --dry-run            只报告命中，不落盘

退出码: 0 成功；2 路径错误；7 某处片段未唯一命中（上游已变动，需人工复核）。
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

# (相对 path, 原文片段, 替换片段)
EDITS: list[tuple[str, str, str]] = [
    # --- 1/2 新增判定本体 ---
    ("app/hermes_platform/host/runtime.py",
     'def is_wsl() -> bool:\n',
     'def is_android_install() -> bool:\n'
     '    """Android/bionic device (Termux or a standalone payload), not systemd Linux."""\n'
     '    return sys.platform == "android" or is_termux()\n\n\n'
     'def is_wsl() -> bool:\n'),
    ("app/hermes_platform/host/runtime.py",
     'import os\n',
     'import os\nimport sys\n'),
    ("app/hermes_constants.py",
     'def is_wsl() -> bool:\n',
     'def is_android_install() -> bool:\n'
     '    """Delegate Android-install detection (Termux or standalone bionic payload)."""\n'
     '    from hermes_platform.host.runtime import is_android_install as detect\n\n'
     '    return detect()\n\n\n'
     'def is_wsl() -> bool:\n'),
    # --- 3 gateway.py ---
    ("app/hermes_cli/gateway.py",
     'from hermes_constants import is_container, is_termux, is_wsl\n',
     'from hermes_constants import is_android_install, is_container, is_wsl\n'),
    ("app/hermes_cli/gateway.py",
     '    if is_termux():\n        return GatewayRuntimeSnapshot(manager="Termux / manual process", gateway_pids=gateway_pids)',
     '    if is_android_install():\n        return GatewayRuntimeSnapshot(manager="Termux / manual process", gateway_pids=gateway_pids)'),
    ("app/hermes_cli/gateway.py",
     '    if not is_linux() or is_termux() or shutil.which("systemctl") is None:',
     '    if not is_linux() or is_android_install() or shutil.which("systemctl") is None:'),
    ("app/hermes_cli/gateway.py",
     '    if is_termux():\n        return None, "not supported in Termux"',
     '    if is_android_install():\n        return None, "not supported in Termux"'),
    ("app/hermes_cli/gateway.py",
     '    if is_termux() or not is_linux():\n        return False',
     '    if is_android_install() or not is_linux():\n        return False'),
    ("app/hermes_cli/gateway.py",
     '    return is_termux() or _is_apt_termux_install()',
     '    return is_android_install() or _is_apt_termux_install()'),
    ("app/hermes_cli/gateway.py",
     '    if is_termux():\n        return "termux"',
     '    if is_android_install():\n        return "termux"'),
    # --- 4 doctor_tools.py ---
    ("app/hermes_cli/doctor_tools.py",
     'from hermes_constants import is_termux as _is_termux\n',
     'from hermes_constants import is_android_install as _is_android_install\n'),
    ("app/hermes_cli/doctor_tools.py",
     '    elif _is_termux():\n        check_info("Docker backend is not available inside Termux (expected on Android)")',
     '    elif _is_android_install():\n        check_info("Docker backend is not available inside Termux (expected on Android)")'),
    ("app/hermes_cli/doctor_tools.py",
     '    if not found and should_fix and not _is_termux():',
     '    if not found and should_fix and not _is_android_install():'),
    ("app/hermes_cli/doctor_tools.py",
     '    if _pm_tool_path("node") or (_is_termux() and _safe_which("node")):',
     '    if _pm_tool_path("node") or (_is_android_install() and _safe_which("node")):'),
    ("app/hermes_cli/doctor_tools.py",
     '    elif _is_termux():\n        check_info("Node.js not found (optional; install on Termux with: pkg install nodejs)")',
     '    elif _is_android_install():\n        check_info("Node.js not found (optional; install on Termux with: pkg install nodejs)")'),
    ("app/hermes_cli/doctor_tools.py",
     '(_safe_which("npm") if _is_termux() else None)',
     '(_safe_which("npm") if _is_android_install() else None)'),
    ("app/hermes_cli/doctor_tools.py",
     '    if _is_termux():\n        check_info("Termux compatibility fallbacks:")',
     '    if _is_android_install():\n        check_info("Termux compatibility fallbacks:")'),
    # --- 5 tools_config_post_setup.py ---
    ("app/hermes_cli/tools_config_post_setup.py",
     '    from hermes_constants import is_termux\n',
     '    from hermes_constants import is_android_install\n'),
    ("app/hermes_cli/tools_config_post_setup.py",
     'not (is_termux() or BAKED_EXECUTABLE_FILE.exists())',
     'not (is_android_install() or BAKED_EXECUTABLE_FILE.exists())'),
    ("app/hermes_cli/tools_config_post_setup.py",
     '    if sys.platform == "linux" and not is_termux():',
     '    if sys.platform == "linux" and not is_android_install():'),
    # --- 7 gateway_setup_wizard.py（经 _gw() 取 gateway 命名空间的导入） ---
    ("app/hermes_cli/gateway_setup_wizard.py",
     '        elif _gw().is_termux():\n            from hermes_constants import display_hermes_home as _dhh\n            reason, home = "termux", _dhh()',
     '        elif _gw().is_android_install():\n            from hermes_constants import display_hermes_home as _dhh\n            reason, home = "termux", _dhh()'),
    # --- 8 update_contract.py（无 steward 的源码树在 Android 上同样应拒绝自更新） ---
    ("app/hermes_cli/update_contract.py",
     '            from hermes_constants import is_termux\n\n            if is_termux():',
     '            from hermes_constants import is_android_install\n\n            if is_android_install():'),
    # --- 9 doctor_platform.py（提示串：Termux 用 pkg；独立 payload 无包管理器，别乱报 sudo apt） ---
    ("app/hermes_cli/doctor_platform.py",
     '''    return f"{'pkg' if _is_termux() else 'brew' if sys.platform == 'darwin' else 'sudo apt'} install {pkg}"''',
     '''    if sys.platform == "android":
        if _is_termux():
            return f"pkg install {pkg}"
        return f"(no system package manager for {pkg} on this Android install)"
    return f"{'brew' if sys.platform == 'darwin' else 'sudo apt'} install {pkg}"'''),
    # --- 6 browser_runtime.py ---
    ("app/tools/browser_launcher.py",
     '    from hermes_constants import is_termux\n',
     '    from hermes_constants import is_android_install\n'),
    ("app/tools/browser_launcher.py",
     '    if running_in_docker() or is_termux() or _explicit_executable_configured(chromium_executable):',
     '    if running_in_docker() or is_android_install() or _explicit_executable_configured(chromium_executable):'),
    ("app/hermes_cli/browser_runtime.py",
     '    from hermes_platform.host.runtime import is_termux\n',
     '    from hermes_platform.host.runtime import is_android_install\n'),
    ("app/hermes_cli/browser_runtime.py",
     '    if is_termux():\n        return ("No Chromium found: pm builds none for Termux.',
     '    if is_android_install():\n        return ("No Chromium found: pm builds none for Termux.'),
]


# 上游 0.23.6 把 app/tools/browser_launcher.py 挪到了 app/browser/launcher.py；
# 规则里的相对路径允许登记别名，按存在者命中（旧 deb 与新 deb 都能打）。
PATH_ALIASES: dict[str, tuple[str, ...]] = {
    "app/tools/browser_launcher.py": ("app/browser/launcher.py", "app/tools/browser_launcher.py"),
}


def resolve(rel: str, root: Path) -> Path | None:
    for cand in PATH_ALIASES.get(rel, (rel,)):
        p = root / cand
        if p.is_file():
            return p
    return None


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="build/stage")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args(argv)

    root = Path(args.root)
    if not root.is_dir():
        print(f"FAIL: root 不存在: {root}", file=sys.stderr)
        return 2

    pending: dict[Path, str] = {}
    applied = already = 0
    for rel, old, new in EDITS:
        p = resolve(rel, root)
        if p is None:
            print(f"FAIL: 缺少 {rel}", file=sys.stderr)
            return 2
        text = pending.get(p) or p.read_text(encoding="utf-8")
        n = text.count(old)
        # 先判「已打过」：新片段本身往往包含旧片段（如 import os -> import os+import sys），
        # 若先按 count(old)==1 会重复插入。
        if new in text:
            already += 1           # 幂等：已打过
        elif n == 1:
            pending[p] = text.replace(old, new)
            applied += 1
        else:
            print(f"FAIL: {rel} 片段命中 {n} 次，需人工复核:\n  {old[:80]!r}", file=sys.stderr)
            return 7

    for p, text in pending.items():
        if not args.dry_run:
            p.write_text(text, encoding="utf-8")
        print(f"{'将改' if args.dry_run else '已改'} {p.relative_to(root)}")
    print(f"== patch_is_termux {'DRY-RUN' if args.dry_run else '完成'} ==")
    print(f"应用 {applied} 处；已存在（幂等跳过） {already} 处；共 {len(EDITS)} 条规则")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
