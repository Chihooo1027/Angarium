#!/usr/bin/env python3
"""fetch_web_dist.py — 从上游 win arm64 msixbundle 里用 HTTP Range 只取 web_dist。

为什么：
  termux deb 没有构建好的 dashboard 前端（`hermes_cli/web_dist`），也没有 pnpm/node
  依赖树来现场 build。同版本 Windows 安装包里带了一份同源 build 的 web_dist，
  可以用 Range 读 ZIP 中央目录、只抓这几十个文件（~1 MB 压缩），不必下载 4.7 GB。

做法（全部只读 HTTP Range）：
  1. 由引擎版本推出 tag：`0.23.6~canary.20261204T064749Z-1`
     → tag `canary.20261204T064749Z-v0.23.6`
  2. S3 ListObjects 找 releases/tag/<tag>/ 下的 `.msixbundle`
  3. 解析外层 ZIP（ZIP64 EOCD/locator）→ 找到 `*-win-arm64.msix` 条目
  4. 进入内层 msix（也是 ZIP64，offset 相对内层起点）→ 列出 `hermes_cli/web_dist/`
  5. 按相邻间隔聚类，成块 Range 抓取，按本地文件头解压（stored / deflate）
  6. 校验：index.html 存在，且它引用的 /assets/... 都在

退出码: 0 成功; 2 参数/HTTP 错误; 3 找不到/解不出 web_dist; 4 校验失败。
"""
from __future__ import annotations

import argparse
import json
import os
import re
import struct
import sys
import time
import urllib.request
import zlib
from pathlib import Path

ASSETS_BASE = "https://hermes-assets.nousresearch.com"
CHUNK = 4 << 20  # 4 MiB


def _get(url: str, a: int | None = None, b: int | None = None, retries: int = 4) -> bytes:
    headers = {}
    if a is not None:
        headers["Range"] = f"bytes={a}-{b}"
    last = None
    for i in range(retries):
        try:
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=300) as r:
                return r.read()
        except Exception as exc:  # noqa: BLE001
            last = exc
            time.sleep(2 * (i + 1))
    raise last


def _head_len(url: str) -> int:
    req = urllib.request.Request(url, method="HEAD")
    with urllib.request.urlopen(req, timeout=60) as r:
        return int(r.headers["Content-Length"])


class ZipView:
    """只读 ZIP/ZIP64 索引：解析中央目录，按条目取数据（用 base 偏移支持嵌套 zip）。"""

    def __init__(self, url: str, base: int, size: int):
        self.url, self.base, self.size = url, base, size
        tail = _get(url, base + max(0, size - 70000), base + size - 1)
        j = tail.rfind(b"PK\x06\x07")
        if j >= 0:
            zoff = struct.unpack("<Q", tail[j + 8:j + 16])[0]
            z = _get(url, base + zoff, base + zoff + 100)
            sig, _, _, _, _, _, _, _, cd_size, cd_off = struct.unpack("<IQHHIIQQQQ", z[:56])
            if sig != 0x06064B50:
                raise ValueError("bad zip64 EOCD")
        else:
            e = tail.rfind(b"PK\x05\x06")
            if e < 0:
                raise ValueError("no EOCD")
            _, _, _, _, _, cd_size, cd_off = struct.unpack("<IHHHHIIH", tail[e:e + 22])
        self.cd_off, self.cd_size = cd_off, cd_size
        cd = _get(url, base + cd_off, base + cd_off + cd_size - 1)
        self.entries = []
        p = 0
        while p + 46 <= len(cd) and cd[p:p + 4] == b"PK\x01\x02":
            (_, _, _, _, meth, _, _, crc, csize, usize, nlen, elen, clen,
             _, _, _, lho) = struct.unpack("<IHHHHHHIIIHHHHHII", cd[p:p + 46])
            name = cd[p + 46:p + 46 + nlen].decode("utf-8", "replace")
            self.entries.append({"name": name, "method": meth, "csize": csize,
                                 "usize": usize, "lho": lho})
            p += 46 + nlen + elen + clen

    def read(self, entry: dict) -> bytes:
        # 本地文件头 30 字节 + name + extra；用头里真实的 nlen/elen 定位数据起点。
        hdr = _get(self.url, self.base + entry["lho"], self.base + entry["lho"] + 30 + 1024)
        sig, _, _, _, _, _, _, _, _, nlen, elen = struct.unpack("<IHHHHHIIIHH", hdr[:30])
        if sig != 0x04034B50:
            raise ValueError(f"bad local header for {entry['name']}")
        start = self.base + entry["lho"] + 30 + nlen + elen
        data = _get(self.url, start, start + entry["csize"] - 1)
        if entry["method"] == 8:
            data = zlib.decompress(data, -15)
        elif entry["method"] != 0:
            raise ValueError(f"unsupported method {entry['method']}")
        return data


def version_to_tag(version: str) -> tuple[str, str]:
    """0.23.6~canary.20261204T064749Z-1 → ('0.23.6', 'canary.20261204T064749Z-v0.23.6')"""
    v = version.replace("~", "+")
    v = re.sub(r"-\d+$", "", v)  # 去掉 deb revision
    semver, _, rest = v.partition("+")
    if not rest:
        raise ValueError(f"版本里没有 build 标识: {version}")
    return semver, f"{rest}-v{semver}"


def find_bundle(tag: str) -> str:
    listing = _get(f"{ASSETS_BASE}/?list-type=2&prefix=releases/tag/{tag}/").decode("utf-8", "replace")
    keys = re.findall(r"<Key>([^<]+)</Key>", listing)
    candidates = [k for k in keys if k.endswith(".msixbundle")]
    if not candidates:
        raise FileNotFoundError(f"tag {tag} 下没有 msixbundle: {keys[:5]}")
    return f"{ASSETS_BASE}/{sorted(candidates)[-1]}"


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description="Range 抽取 web_dist 到目标目录")
    ap.add_argument("--version", required=True, help="引擎 deb 版本，如 0.23.6~canary.20261204T064749Z-1")
    ap.add_argument("--dest", required=True, help="输出目录（payload 的 app/hermes_cli/web_dist）")
    ap.add_argument("--json", default="", help="可选 JSON 报告输出路径")
    args = ap.parse_args(argv)

    try:
        semver, tag = version_to_tag(args.version)
        bundle_url = find_bundle(tag)
        print(f"bundle: {bundle_url}")
        outer = ZipView(bundle_url, 0, _head_len(bundle_url))
        inner = None
        for e in outer.entries:
            if e["name"].endswith("-win-arm64.msix"):
                inner = e
                break
        if inner is None:
            raise FileNotFoundError("bundler 里没有 *-win-arm64.msix")
        # 外层条目 stored：内层起始 = lho + 30 + nlen
        inner_base = inner["lho"] + 30 + len(inner["name"].encode("utf-8"))
        iz = ZipView(bundle_url, inner_base, inner["csize"])
        marker = "/hermes_cli/web_dist/"
        web = [e for e in iz.entries if marker in e["name"] and not e["name"].endswith("/")]
        if not web:
            raise FileNotFoundError("内层 msix 里没有 hermes_cli/web_dist")
        print(f"web_dist entries: {len(web)}")

        dest = Path(args.dest)
        dest.mkdir(parents=True, exist_ok=True)
        files = 0
        total = 0
        for e in web:
            rel = e["name"].split(marker, 1)[1]
            data = iz.read(e)
            t = dest / rel
            t.parent.mkdir(parents=True, exist_ok=True)
            t.write_bytes(data)
            files += 1
            total += len(data)
        print(f"wrote {files} files, {total} bytes -> {dest}")
    except Exception as exc:  # noqa: BLE001
        print(f"FAIL: {exc}", file=sys.stderr)
        return 3

    # 校验：index.html + 它引用的本地资源
    index = dest / "index.html"
    if not index.is_file():
        print("FAIL: 缺 index.html", file=sys.stderr)
        return 4
    html = index.read_text(encoding="utf-8", errors="replace")
    refs = re.findall(r'(?:src|href)="(/[^"]+)"', html)
    missing = [r for r in refs if not (dest / r.lstrip("/")).is_file()]
    if missing:
        print(f"FAIL: index.html 引用的资源缺失: {missing[:8]}", file=sys.stderr)
        return 4
    print(f"verify: index.html refs {len(refs)}, missing 0")
    if args.json:
        Path(args.json).write_text(json.dumps({
            "tag": tag, "bundle": bundle_url, "entries": files, "bytes": total,
            "index_refs": len(refs),
        }, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
