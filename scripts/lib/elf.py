"""原地读写 ELF64 的 DT_RUNPATH/DT_RPATH，不执行、不重新链接。

改编自 Hermes 上游 `app/pm/elf.py`（0.23.5~canary），其 `set_runpath` 是本模块
的行为基准。沿用同样技法：旧字符串原地覆盖，剩余空间填 NUL；文件内不做任何
位移，因此新值必须放得进旧 span。

相对上游的增补：
  * 无 RUNPATH 时回退到 DT_RPATH（tag 15），不只 DT_RUNPATH（tag 29）；
  * 暴露 `read_runpath()` 只读查看；
  * 写入时保留文件原有的只读权限。

上游原注：“Read and rewrite an ELF's DT_RUNPATH in place, without executing
or relinking the file.”（项目 Hermes）
"""
from __future__ import annotations

import stat
import struct
from pathlib import Path

_PT_LOAD, _PT_DYNAMIC = 1, 2
_DT_NULL = 0
_DT_STRTAB = 5
_DT_RPATH = 15
_DT_RUNPATH = 29
_MIN_PHDR_SIZE = 40
_ELF_MAGIC = b"\x7fELF"


class ElfError(ValueError):
    """不是本模块可读的 ELF64 LE，或改动放不进旧 span。"""


def is_elf(path: str | Path) -> bool:
    try:
        with open(path, "rb") as fh:
            return fh.read(4) == _ELF_MAGIC
    except OSError:
        return False


def _span_for(data: bytes | bytearray, tag: int) -> tuple[int, int]:
    if data[:6] != b"\x7fELF\x02\x01":
        raise ElfError("not a little-endian ELF64")
    table = struct.unpack_from("<Q", data, 0x20)[0]
    size, count = struct.unpack_from("<HH", data, 0x36)
    if size < _MIN_PHDR_SIZE:
        raise ElfError(f"program header entry too small: {size}")
    segments = [struct.unpack_from("<IIQQQQ", data, table + i * size) for i in range(count)]
    dynamic = next(
        ((off, ln) for kind, _, off, _, _, ln in segments if kind == _PT_DYNAMIC), None
    )
    if dynamic is None:
        raise ElfError("no dynamic segment")
    entries: dict[int, int] = {}
    for at in range(dynamic[0], dynamic[0] + dynamic[1], 16):
        t, value = struct.unpack_from("<qQ", data, at)
        if t == _DT_NULL:
            break
        entries.setdefault(t, value)
    if tag not in entries or _DT_STRTAB not in entries:
        raise ElfError(f"no DT_{'RUNPATH' if tag == _DT_RUNPATH else 'RPATH'}")
    strings = entries[_DT_STRTAB]
    for kind, _, offset, address, _, length in segments:
        if kind == _PT_LOAD and address <= strings < address + length:
            start = offset + strings - address + entries[tag]
            end = offset + length
            if start >= end:
                raise ElfError("runpath outside loaded segment")
            return start, data.index(b"\0", start, end) - start
    raise ElfError("string table outside every loaded segment")


def _runpath_span(data: bytes | bytearray) -> tuple[int, int]:
    try:
        return _span_for(data, _DT_RUNPATH)
    except ElfError:
        return _span_for(data, _DT_RPATH)


def read_runpath(binary: str | Path) -> str:
    """返回 ELF 的 RUNPATH（无则 RPATH）；没有则抛 ElfError。"""
    if not is_elf(binary):
        raise ElfError("not an ELF")
    data = Path(binary).read_bytes()
    start, length = _runpath_span(data)
    try:
        return data[start:start + length].decode()
    except UnicodeDecodeError as exc:
        raise ElfError(f"RUNPATH is not text: {exc}") from exc


def set_runpath(binary: str | Path, value: str) -> bool:
    """原地覆盖 RUNPATH/RPATH 字符串，剩余字节填 NUL。

    返回 True 表示已写入；False 表示值本来就相同（幂等）。
    若新值放不进旧 span 则抛 ElfError。
    """
    binary = Path(binary)
    data = bytearray(binary.read_bytes())
    start, length = _runpath_span(data)
    encoded = value.encode()
    if b"\0" in encoded:
        raise ElfError("RUNPATH cannot hold a NUL")
    if len(encoded) > length:
        raise ElfError(f"RUNPATH {value!r} ({len(encoded)} B) 放不进 span {length} B")
    if data[start:start + length].split(b"\0", 1)[0] == encoded:
        return False
    data[start:start + length] = encoded.ljust(length, b"\0")
    mode = stat.S_IMODE(binary.stat().st_mode)
    if mode & stat.S_IWUSR:
        binary.write_bytes(data)
        return True
    binary.chmod(mode | stat.S_IWUSR)
    try:
        binary.write_bytes(data)
    finally:
        binary.chmod(mode)
    return True
