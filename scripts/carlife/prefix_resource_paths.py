#!/usr/bin/env python3
"""Move a linked CarLife resource APK from res/ to clres/ paths."""

from __future__ import annotations

import struct
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from merge_runtime import build_pool, parse_pool


def decode_strings(pool: dict) -> list[str]:
    data = pool["data"]
    strings = []
    for offset in pool["offs"]:
        position = offset

        def read_length() -> int:
            nonlocal position
            first = data[position]
            position += 1
            if first & 0x80:
                second = data[position]
                position += 1
                return ((first & 0x7F) << 8) | second
            return first

        if pool["flags"] & 0x100:
            read_length()
            byte_length = read_length()
            strings.append(data[position:position + byte_length].decode("utf-8"))
        else:
            length = struct.unpack_from("<H", data, offset)[0]
            strings.append(data[position + 2:position + 2 + length * 2].decode("utf-16-le"))
    return strings


def encode_length(value: int) -> bytes:
    if value > 0x7F:
        return bytes((0x80 | (value >> 8), value & 0xFF))
    return bytes((value,))


def build_utf8_data(strings: list[str]) -> tuple[bytes, list[int]]:
    data = bytearray()
    offsets = []
    for text in strings:
        offsets.append(len(data))
        raw = text.encode("utf-8")
        utf16_length = len(text.encode("utf-16-le")) // 2
        data += encode_length(utf16_length)
        data += encode_length(len(raw))
        data += raw
        data.append(0)
    while len(data) % 4:
        data.append(0)
    return bytes(data), offsets


def prefix_table(table: bytes) -> bytes:
    header_size, total_size = struct.unpack_from("<HI", table, 2)
    offset = header_size
    chunks = []
    string_pool = None
    while offset < total_size:
        kind, _, chunk_size = struct.unpack_from("<HHI", table, offset)
        chunk = table[offset:offset + chunk_size]
        chunks.append(chunk)
        if kind == 0x0001:
            string_pool = parse_pool(chunk)
        offset += chunk_size
    if string_pool is None:
        raise ValueError("resource table has no global string pool")

    strings = decode_strings(string_pool)
    updated = ["clres/" + text[4:] if text.startswith("res/") else text for text in strings]
    data, offsets = build_utf8_data(updated)
    string_pool["flags"] = (string_pool["flags"] & ~1) | 0x100
    string_pool["offs"] = tuple(offsets)
    string_pool["data"] = data
    chunks[0] = build_pool(string_pool)

    body = b"".join(chunks)
    output = bytearray(header_size + len(body))
    output[:header_size] = table[:header_size]
    output[header_size:] = body
    struct.pack_into("<I", output, 4, len(output))
    return bytes(output)


def main() -> None:
    source, destination = map(Path, sys.argv[1:3])
    with zipfile.ZipFile(source) as input_zip, zipfile.ZipFile(
        destination, "w", compression=zipfile.ZIP_DEFLATED
    ) as output_zip:
        output_zip.writestr(
            "resources.arsc",
            prefix_table(input_zip.read("resources.arsc")),
            compress_type=zipfile.ZIP_STORED,
        )
        output_zip.writestr("AndroidManifest.xml", input_zip.read("AndroidManifest.xml"))
        for info in input_zip.infolist():
            if not info.filename.startswith("res/") or info.is_dir():
                continue
            output_zip.writestr("clres/" + info.filename[4:], input_zip.read(info))
    print(f"wrote {destination}")


if __name__ == "__main__":
    main()
