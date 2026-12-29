#!/usr/bin/env python3
"""Merge the self-contained CarLife runtime into the assembled DiPlay APK."""

from __future__ import annotations

import argparse
import struct
import zipfile
from copy import copy
from pathlib import Path


TYPE_REFERENCE = 0x01
TYPE_STRING = 0x03
TYPE_DYNAMIC_REFERENCE = 0x07
FLAG_COMPLEX = 0x0001
STRING_POOL_UTF8 = 0x100
TYPE_SPEC = 0x0202
TYPE_TABLE = 0x0201
RESOURCE_TYPE_OFFSET = 0x7F


def parse_pool(chunk: bytes) -> dict:
    header, size = struct.unpack_from("<HI", chunk, 2)
    string_count, style_count, flags, strings_start, styles_start = struct.unpack_from(
        "<IIIII", chunk, 8
    )
    offsets = struct.unpack_from("<" + "I" * string_count, chunk, header)
    style_offsets = struct.unpack_from("<" + "I" * style_count, chunk, header + 4 * string_count)
    data = chunk[strings_start:styles_start if styles_start else size]
    styles = chunk[styles_start:] if styles_start else b""
    return {
        "flags": flags,
        "sc": string_count,
        "st": style_count,
        "offs": offsets,
        "stoffs": style_offsets,
        "data": data,
        "styles": styles,
        "hdr": header,
        "size": size,
    }


def build_pool(pool: dict) -> bytes:
    flags = pool["flags"] & ~1
    string_count = pool["sc"]
    style_count = pool["st"]
    header = 28
    strings_start = header + 4 * string_count + 4 * style_count
    styles_start = strings_start + len(pool["data"]) if style_count else 0
    size = styles_start + len(pool["styles"]) if style_count else strings_start + len(pool["data"])
    output = bytearray(size)
    struct.pack_into("<HHI", output, 0, 0x0001, header, size)
    struct.pack_into(
        "<IIIII",
        output,
        8,
        string_count,
        style_count,
        flags,
        strings_start,
        styles_start,
    )
    for index, offset in enumerate(pool["offs"]):
        struct.pack_into("<I", output, header + 4 * index, offset)
    for index, offset in enumerate(pool["stoffs"]):
        struct.pack_into("<I", output, header + 4 * string_count + 4 * index, offset)
    output[strings_start:strings_start + len(pool["data"])] = pool["data"]
    if style_count:
        output[styles_start:styles_start + len(pool["styles"])] = pool["styles"]
    return bytes(output)


def decode_pool_strings(pool: dict) -> list[str]:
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

        if pool["flags"] & STRING_POOL_UTF8:
            read_length()
            byte_length = read_length()
            strings.append(data[position:position + byte_length].decode("utf-8"))
        else:
            length = struct.unpack_from("<H", data, offset)[0]
            strings.append(
                data[position + 2:position + 2 + length * 2].decode("utf-16-le")
            )
    return strings


def encode_length(value: int) -> bytes:
    if value > 0x7F:
        return bytes((0x80 | (value >> 8), value & 0xFF))
    return bytes((value,))


def build_pool_from_strings(strings: list[str], flags: int = STRING_POOL_UTF8) -> bytes:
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
    return build_pool(
        {
            "flags": flags | STRING_POOL_UTF8,
            "sc": len(strings),
            "st": 0,
            "offs": tuple(offsets),
            "stoffs": (),
            "data": bytes(data),
            "styles": b"",
            "hdr": 28,
            "size": 0,
        }
    )


def merge_pools(primary: dict, secondary: dict) -> tuple[bytes, int]:
    offsets = list(primary["offs"]) + [len(primary["data"]) + item for item in secondary["offs"]]
    style_offsets = list(primary["stoffs"]) + [
        len(primary["styles"]) + item for item in secondary["stoffs"]
    ]
    merged = {
        "flags": (primary["flags"] & ~1) | (secondary["flags"] & ~1),
        "sc": primary["sc"] + secondary["sc"],
        "st": primary["st"] + secondary["st"],
        "offs": offsets,
        "stoffs": style_offsets,
        "data": primary["data"] + secondary["data"],
        "styles": primary["styles"] + secondary["styles"],
        "hdr": 28,
    }
    return build_pool(merged), primary["sc"]


def patch_runtime_type_chunk(
    chunk: bytes,
    string_delta: int,
    key_delta: int,
) -> bytes:
    kind, header, _ = struct.unpack_from("<HHI", chunk, 0)
    if kind != TYPE_TABLE:
        raise ValueError(f"unexpected package child {kind:#x}")
    if chunk[9] != 0:
        raise ValueError(f"unsupported compact type chunk flags {chunk[9]:#x}")
    entry_count = struct.unpack_from("<I", chunk, 12)[0]
    entries_start = struct.unpack_from("<I", chunk, 16)[0]
    output = bytearray(chunk)
    for index in range(entry_count):
        relative = struct.unpack_from("<I", chunk, header + 4 * index)[0]
        if relative == 0xFFFFFFFF:
            continue
        entry_offset = entries_start + relative
        entry_size, flags, _ = struct.unpack_from("<HHI", output, entry_offset)
        key_index = struct.unpack_from("<I", output, entry_offset + 4)[0]
        struct.pack_into("<I", output, entry_offset + 4, key_index + key_delta)
        value_offset = entry_offset + entry_size
        if flags & FLAG_COMPLEX:
            _, count = struct.unpack_from("<II", output, entry_offset + 8)
            for item in range(count):
                value = value_offset + 12 * item + 4
                _, _, value_type, data = struct.unpack_from("<HBBI", output, value)
                if value_type == TYPE_STRING:
                    struct.pack_into("<I", output, value + 4, data + string_delta)
        else:
            _, _, value_type, data = struct.unpack_from("<HBBI", output, value_offset)
            if value_type == TYPE_STRING:
                struct.pack_into("<I", output, value_offset + 4, data + string_delta)
    return bytes(output)


def split_package(chunk: bytes) -> tuple[int, bytes, bytes, list[bytes]]:
    kind, header, size = struct.unpack_from("<HHI", chunk, 0)
    if kind != 0x0200:
        raise ValueError(f"unexpected resource package {kind:#x}")
    type_strings, _, key_strings, _, _ = struct.unpack_from("<IIIII", chunk, 268)
    type_pool = None
    key_pool = None
    others = []
    offset = header
    while offset < size:
        child_kind, _, child_size = struct.unpack_from("<HHI", chunk, offset)
        child = chunk[offset:offset + child_size]
        if offset == type_strings:
            type_pool = child
        elif offset == key_strings:
            key_pool = child
        else:
            others.append(child)
        offset += child_size
    if type_pool is None or key_pool is None:
        raise ValueError("resource package is missing its type or key string pool")
    return header, type_pool, key_pool, others


def merge_packages(
    primary: bytes,
    runtime: bytes,
    global_string_delta: int,
) -> bytes:
    primary_header, primary_types, primary_keys, primary_children = split_package(primary)
    runtime_header, runtime_types, runtime_keys, runtime_children = split_package(runtime)
    if primary_header != runtime_header:
        raise ValueError("primary and CarLife package headers differ")

    primary_type_strings = decode_pool_strings(parse_pool(primary_types))
    runtime_type_strings = decode_pool_strings(parse_pool(runtime_types))
    if len(primary_type_strings) > RESOURCE_TYPE_OFFSET:
        raise ValueError(
            f"primary package has {len(primary_type_strings)} types; "
            f"only {RESOURCE_TYPE_OFFSET} are available below relocated types"
        )
    placeholders = [
        f"carlife_reserved_{index:03d}"
        for index in range(len(primary_type_strings) + 1, RESOURCE_TYPE_OFFSET + 1)
    ]
    type_pool = build_pool_from_strings(
        primary_type_strings + placeholders + runtime_type_strings
    )

    primary_key_strings = decode_pool_strings(parse_pool(primary_keys))
    runtime_key_pool = parse_pool(runtime_keys)
    if runtime_key_pool["st"]:
        raise ValueError("CarLife key string pool unexpectedly contains styles")
    runtime_key_strings = decode_pool_strings(runtime_key_pool)
    key_pool = build_pool_from_strings(primary_key_strings + runtime_key_strings)
    key_delta = len(primary_key_strings)

    merged_runtime_children = []
    for child in runtime_children:
        child_kind = struct.unpack_from("<H", child, 0)[0]
        if child_kind == TYPE_TABLE:
            child = patch_runtime_type_chunk(child, global_string_delta, key_delta)
        elif child_kind != TYPE_SPEC:
            raise ValueError(f"unsupported CarLife package child {child_kind:#x}")
        merged_runtime_children.append(child)

    output = bytearray(primary[:primary_header])
    output += type_pool
    key_strings_offset = len(output)
    output += key_pool
    for child in primary_children:
        output += child
    for child in merged_runtime_children:
        output += child
    struct.pack_into("<I", output, 4, len(output))
    struct.pack_into("<I", output, 268, primary_header)
    struct.pack_into("<I", output, 276, key_strings_offset)
    return bytes(output)


def split_table(data: bytes) -> tuple[bytes, list[bytes]]:
    kind, header, size = struct.unpack_from("<HHI", data, 0)
    if kind != 0x0002:
        raise ValueError(f"unexpected resource table {kind:#x}")
    offset = header
    string_pool = None
    packages = []
    while offset < size:
        chunk_kind, _, chunk_size = struct.unpack_from("<HHI", data, offset)
        chunk = data[offset:offset + chunk_size]
        if chunk_kind == 0x0001:
            string_pool = chunk
        elif chunk_kind == 0x0200:
            packages.append(chunk)
        else:
            raise ValueError(f"unsupported resource table chunk {chunk_kind:#x}")
        offset += chunk_size
    if string_pool is None:
        raise ValueError("resource table has no global string pool")
    return string_pool, packages


def merge_arsc(primary_data: bytes, runtime_data: bytes) -> bytes:
    primary_pool, primary_packages = split_table(primary_data)
    runtime_pool, runtime_packages = split_table(runtime_data)
    if len(primary_packages) != 1 or len(runtime_packages) != 1:
        raise ValueError("both APKs must contain exactly one resource package")
    merged_pool, delta = merge_pools(parse_pool(primary_pool), parse_pool(runtime_pool))
    package = merge_packages(primary_packages[0], runtime_packages[0], delta)
    chunks = [merged_pool, package]
    body = b"".join(chunks)
    total_size = 12 + len(body)
    output = bytearray(total_size)
    struct.pack_into("<HHII", output, 0, 0x0002, 12, total_size, len(chunks) - 1)
    output[12:] = body
    return bytes(output)


def dex_number(name: str) -> int | None:
    if name == "classes.dex":
        return 1
    if name.startswith("classes") and name.endswith(".dex"):
        middle = name[7:-4]
        if middle.isdigit():
            return int(middle)
    return None


def class_descriptors(dex: bytes) -> set[bytes]:
    """Read class_defs, not references to types that may be absent at runtime."""
    def u32(offset: int) -> int:
        return struct.unpack_from("<I", dex, offset)[0]

    strings, types = u32(60), u32(68)
    count, definitions = u32(96), u32(100)
    result = set()
    for index in range(count):
        class_index = u32(definitions + 32 * index)
        string_index = u32(types + 4 * class_index)
        offset = u32(strings + 4 * string_index)
        while dex[offset] & 0x80:  # Skip the ULEB128 length.
            offset += 1
        result.add(dex[offset + 1:dex.index(0, offset + 1)])
    return result


def verify_components(base: zipfile.ZipFile, runtime_dex: list[bytes]) -> None:
    stubs = Path(__file__).resolve().parents[2] / "mobile/src/carlifeStubs/java"
    components = {
        ("L" + path.relative_to(stubs).with_suffix("").as_posix() + ";").encode()
        for path in stubs.rglob("*.java")
    }
    if not components:
        raise SystemExit("Missing CarLife manifest component declarations")
    for name in base.namelist():
        if dex_number(name) and components.intersection(class_descriptors(base.read(name))):
            raise SystemExit("CarLife component already in base APK. Check compileOnly and base selection.")
    for dex in runtime_dex:
        components.difference_update(class_descriptors(dex))
    if components:
        raise SystemExit(f"Missing CarLife component definitions: {sorted(components)}")


def copy_entry(
    output: zipfile.ZipFile,
    name: str,
    data: bytes,
    compression: int = zipfile.ZIP_DEFLATED,
    source: zipfile.ZipInfo | None = None,
) -> None:
    if source is not None:
        info = copy(source)
        info.compress_type = compression
        output.writestr(info, data)
    else:
        output.writestr(name, data, compress_type=compression)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True, type=Path)
    parser.add_argument("--runtime", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()

    resources_apk = args.runtime / "resources.apk"
    if not resources_apk.is_file():
        raise SystemExit(f"Missing CarLife resources: {resources_apk}")

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(args.base) as base, zipfile.ZipFile(resources_apk) as runtime_resources:
        base_names = set(base.namelist())
        # The SDK and launcher share a callback contract. Older runtime bundles
        # cannot dispatch transport ownership or open the authorized AOA node.
        runtime_dex = [path.read_bytes() for path in sorted((args.runtime / "dex").glob("*.dex"))]
        if not runtime_dex:
            raise SystemExit("Missing CarLife runtime DEX")
        verify_components(base, runtime_dex)
        audio_callbacks = (b"managesFocus", b"trackCreated", b"trackStarted", b"trackEnded")
        expects_focus = any(b"managesFocus" in base.read(name) for name in base_names if dex_number(name))
        runtime_focus = {name for name in audio_callbacks if any(name in dex for dex in runtime_dex)}
        if (expects_focus and len(runtime_focus) != len(audio_callbacks)) or (not expects_focus and b"managesFocus" in runtime_focus):
            raise SystemExit("Incompatible CarLife audio callbacks. Rebuild base and runtime together.")
        handoff = b"Lcom/shilapi/xcertplay/CarLifeUsbHandoff;"
        if any(handoff in base.read(name) for name in base_names if dex_number(name)):
            required = (handoff, b"scannerDevice", b"bindTransport", b"acceptsTransport", b"permitSelection")
            if not all(any(symbol in dex for dex in runtime_dex) for symbol in required):
                raise SystemExit("Obsolete CarLife USB callbacks. Rebuild with provision_runtime_2026.py.")

        dex_numbers = [number for name in base_names if (number := dex_number(name)) is not None]
        next_dex = max(dex_numbers, default=1) + 1

        with zipfile.ZipFile(args.output, "w", compression=zipfile.ZIP_DEFLATED) as output:
            for info in base.infolist():
                name = info.filename
                if name == "resources.arsc":
                    merged = merge_arsc(base.read(name), runtime_resources.read("resources.arsc"))
                    copy_entry(output, name, merged, zipfile.ZIP_STORED, info)
                elif name.startswith("META-INF/") and (
                    name == "META-INF/MANIFEST.MF"
                    or name.endswith((".SF", ".RSA", ".DSA"))
                ):
                    continue
                else:
                    output.writestr(copy(info), base.read(name))

            for index, dex in enumerate(runtime_dex, next_dex):
                copy_entry(output, f"classes{index}.dex", dex)

            for info in runtime_resources.infolist():
                if info.is_dir() or not info.filename.startswith("clres/"):
                    continue
                if info.filename in base_names:
                    raise SystemExit(f"CarLife resource collision: {info.filename}")
                output.writestr(copy(info), runtime_resources.read(info))

            for folder in ("lib", "assets", "META-INF/services"):
                root = args.runtime / folder
                if not root.is_dir():
                    continue
                compression = zipfile.ZIP_STORED if folder == "lib" else zipfile.ZIP_DEFLATED
                for path in sorted(root.rglob("*")):
                    if not path.is_file():
                        continue
                    name = path.relative_to(args.runtime).as_posix()
                    if name in base_names:
                        raise SystemExit(f"CarLife payload collision: {name}")
                    copy_entry(output, name, path.read_bytes(), compression)

    print(f"merged {args.base.name} + CarLife runtime -> {args.output}")


if __name__ == "__main__":
    main()
