#!/usr/bin/env python3
"""render_release_notes.py — 用 docs/release-notes-template.md 生成 Release 说明。

只做占位符替换，不联网、不猜测：所有数值都来自调用方传入的真实产物名。
"""
from __future__ import annotations

import argparse
import pathlib
import sys


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--template", default="docs/release-notes-template.md")
    ap.add_argument("--apk-name", required=True)
    ap.add_argument("--payload-name", required=True)
    ap.add_argument("--shell-version", required=True)
    ap.add_argument("--engine-version", required=True)
    ap.add_argument("--signed-with", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args(argv)

    tpl = pathlib.Path(args.template).read_text(encoding="utf-8")
    sign_note = "" if args.signed_with == "release" else (
        "（⚠️ 本版未配置正式 keystore，使用一次性 debug key 签名，仅用于试用；"
        "不保证能升级到后续正式签名版本）"
    )
    text = (tpl.replace("{APK_NAME}", args.apk_name)
               .replace("{PAYLOAD_NAME}", args.payload_name)
               .replace("{SHELL_VER}", args.shell_version)
               .replace("{ENGINE_VER}", args.engine_version)
               .replace("{SIGNED_WITH}", args.signed_with)
               .replace("{SIGN_NOTE}", sign_note))
    pathlib.Path(args.out).write_text(text, encoding="utf-8")
    print(f"notes written: {args.out} ({len(text)} chars)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
