#!/usr/bin/env python3
"""Move CarLife resources into high type IDs of the primary 0x7f package."""

from __future__ import annotations

import argparse
import struct
import sys
import zipfile
from copy import copy
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from merge_runtime import build_pool, parse_pool
from prefix_resource_paths import build_utf8_data, decode_strings, prefix_table


PACKAGE_ID = 0x7F
TYPE_ID_OFFSET = 0x7F
FLAG_COMPLEX = 0x0001
TYPE_REFERENCE = 0x01
TYPE_ATTRIBUTE = 0x02
TYPE_DYNAMIC_REFERENCE = 0x07
TABLE_TYPE = 0x0201
XML_RESOURCE_MAP = 0x0180
XML_START_ELEMENT = 0x0102

SHADED_PREFIXES = (
    ("androidx.", "carlife.androidx."),
    ("android.support.", "carlife.android.support."),
    ("kotlin.", "carlife.kotlin."),
)


def rewrite_class_name(value: str) -> str:
    if value.startswith("androidx.graphics.path."):
        return value
    for source, destination in SHADED_PREFIXES:
        if value.startswith(source):
            return destination + value[len(source):]
    return value


def rewrite_reference(value: int) -> int:
    if value >> 24 != PACKAGE_ID:
        return value
    type_id = (value >> 16) & 0xFF
    if type_id == 0:
        return value
    mapped_type = type_id + TYPE_ID_OFFSET
    if mapped_type > 0xFF:
        raise ValueError(f"resource type {type_id:#x} cannot be relocated")
    return (PACKAGE_ID << 24) | (mapped_type << 16) | (value & 0xFFFF)


def patch_entry(chunk: bytearray, entry_offset: int) -> None:
    entry_size, flags, _ = struct.unpack_from("<HHI", chunk, entry_offset)
    if flags & FLAG_COMPLEX:
        parent, count = struct.unpack_from("<II", chunk, entry_offset + 8)
        struct.pack_into("<I", chunk, entry_offset + 8, rewrite_reference(parent))
        map_offset = entry_offset + 16
        for index in range(count):
            item_offset = map_offset + 12 * index
            name = struct.unpack_from("<I", chunk, item_offset)[0]
            struct.pack_into("<I", chunk, item_offset, rewrite_reference(name))
            value_type = chunk[item_offset + 7]
            if value_type in (TYPE_REFERENCE, TYPE_ATTRIBUTE, TYPE_DYNAMIC_REFERENCE):
                value = struct.unpack_from("<I", chunk, item_offset + 8)[0]
                struct.pack_into(
                    "<I", chunk, item_offset + 8, rewrite_reference(value)
                )
        return

    value_offset = entry_offset + entry_size
    value_type = chunk[value_offset + 3]
    if value_type in (TYPE_REFERENCE, TYPE_ATTRIBUTE, TYPE_DYNAMIC_REFERENCE):
        value = struct.unpack_from("<I", chunk, value_offset + 4)[0]
        struct.pack_into("<I", chunk, value_offset + 4, rewrite_reference(value))


def patch_resource_ids(table: bytes) -> bytes:
    output = bytearray(table)
    offset = 12
    while offset < len(output):
        kind, _, chunk_size = struct.unpack_from("<HHI", output, offset)
        if kind == 0x0200:
            package = bytearray(output[offset:offset + chunk_size])
            package_header = struct.unpack_from("<H", package, 2)[0]
            child = package_header
            while child < len(package):
                child_kind, _, child_size = struct.unpack_from("<HHI", package, child)
                if child_kind in (0x0201, 0x0202):
                    type_id = package[child + 8]
                    mapped_type = type_id + TYPE_ID_OFFSET
                    if mapped_type > 0xFF:
                        raise ValueError(f"resource type {type_id:#x} cannot be relocated")
                    package[child + 8] = mapped_type
                if child_kind == TABLE_TYPE:
                    entry_count, entries_start = struct.unpack_from(
                        "<II", package, child + 12
                    )
                    offsets_start = child + struct.unpack_from("<H", package, child + 2)[0]
                    for index in range(entry_count):
                        relative = struct.unpack_from(
                            "<I", package, offsets_start + 4 * index
                        )[0]
                        if relative != 0xFFFFFFFF:
                            patch_entry(package, child + entries_start + relative)
                child += child_size
            output[offset:offset + chunk_size] = package
        offset += chunk_size
    return bytes(output)


def patch_xml_ids(data: bytearray) -> None:
    _, header, size = struct.unpack_from("<HHI", data, 0)
    offset = header
    pool_kind, _, pool_size = struct.unpack_from("<HHI", data, offset)
    if pool_kind != 0x0001:
        raise ValueError("Android XML has no leading string pool")
    offset += pool_size
    while offset < size:
        kind, chunk_header, chunk_size = struct.unpack_from("<HHI", data, offset)
        if kind == XML_RESOURCE_MAP:
            for position in range(offset + chunk_header, offset + chunk_size, 4):
                value = struct.unpack_from("<I", data, position)[0]
                struct.pack_into("<I", data, position, rewrite_reference(value))
        elif kind == XML_START_ELEMENT:
            attribute_ext = offset + chunk_header
            attribute_start, attribute_size, attribute_count = struct.unpack_from(
                "<HHH", data, attribute_ext + 8
            )
            attributes = attribute_ext + attribute_start
            for index in range(attribute_count):
                attribute = attributes + attribute_size * index
                value_type = data[attribute + 15]
                if value_type in (
                    TYPE_REFERENCE,
                    TYPE_ATTRIBUTE,
                    TYPE_DYNAMIC_REFERENCE,
                ):
                    value = struct.unpack_from("<I", data, attribute + 16)[0]
                    struct.pack_into(
                        "<I", data, attribute + 16, rewrite_reference(value)
                    )
        offset += chunk_size


def patch_xml(data: bytes) -> bytes:
    kind, header, size = struct.unpack_from("<HHI", data, 0)
    if kind != 0x0003:
        return data
    pool_offset = header
    pool_kind, _, pool_size = struct.unpack_from("<HHI", data, pool_offset)
    if pool_kind != 0x0001:
        raise ValueError("Android XML has no leading string pool")
    pool = parse_pool(data[pool_offset:pool_offset + pool_size])
    if not (pool["flags"] & 0x0100):
        raise ValueError("Android XML string pool is not UTF-8")
    strings = decode_strings(pool)
    updated = [rewrite_class_name(value) for value in strings]
    output = bytearray(data[:size])
    if updated != strings:
        encoded, offsets = build_utf8_data(updated)
        pool["data"] = encoded
        pool["offs"] = tuple(offsets)
        pool["flags"] |= 0x0100
        replacement = build_pool(pool)
        output = bytearray(
            data[:pool_offset] + replacement + data[pool_offset + pool_size:size]
        )
    patch_xml_ids(output)
    struct.pack_into("<I", output, 4, len(output))
    return bytes(output)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(args.apk) as source, zipfile.ZipFile(
        args.output, "w", compression=zipfile.ZIP_DEFLATED
    ) as output:
        table = prefix_table(patch_resource_ids(source.read("resources.arsc")))
        output.writestr("resources.arsc", table, compress_type=zipfile.ZIP_STORED)
        output.writestr("AndroidManifest.xml", source.read("AndroidManifest.xml"))
        for info in source.infolist():
            if info.is_dir() or not info.filename.startswith("res/"):
                continue
            data = source.read(info)
            if info.filename.endswith(".xml"):
                data = patch_xml(data)
            target = copy(info)
            target.filename = "clres/" + info.filename[4:]
            output.writestr(target, data)

    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
