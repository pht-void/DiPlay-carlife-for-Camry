#!/usr/bin/env python3
"""Rewrite a baksmali tree for same-package CarLife integration."""

from __future__ import annotations

import argparse
import re
import shutil
import struct
import zipfile
from pathlib import Path


OLD_PACKAGE = "com.tencent.wecarnavi"
NEW_PACKAGE = "com.gtmc.app.fengyunyx.b819"
RESOURCE_PACKAGE = "com.tencent.wecarnavi"

MOVES = (
    ("androidx", "carlife/androidx"),
    ("com/google", "carlife/google"),
    ("kotlinx", "carlife/kotlinx"),
    ("kotlin", "carlife/kotlin"),
    ("android/support", "carlife/support"),
)

NAMESPACES = (
    ("androidx", "carlife/androidx", "carlife.androidx"),
    ("com/google", "carlife/google", "carlife.google"),
    ("kotlinx", "carlife/kotlinx", "carlife.kotlinx"),
    ("kotlin", "carlife/kotlin", "carlife.kotlin"),
    ("android/support", "carlife/support", "carlife.support"),
)

GET_IDENTIFIER_FIXES = {
    "OooO0OO/OooO0o/OooO0OO/OooO0OO.smali": (
        "    invoke-virtual {p1}, Landroid/content/Context;->getPackageName()Ljava/lang/String;\n"
        "\n"
        "    move-result-object v8\n",
        f'    const-string v8, "{RESOURCE_PACKAGE}"\n',
    ),
    "OooO0OO/OooO0o/OooO0OO/OooO0O0.smali": (
        "    invoke-virtual {v1}, Landroid/content/Context;->getPackageName()Ljava/lang/String;\n"
        "\n"
        "    move-result-object v1\n",
        f'    const-string v1, "{RESOURCE_PACKAGE}"\n',
    ),
    "OooO0OO/OooO0o/OooO0OO/OooO0o.smali": (
        "    invoke-virtual {v0}, Landroid/content/Context;->getPackageName()Ljava/lang/String;\n"
        "\n"
        "    move-result-object v7\n",
        f'    const-string v7, "{RESOURCE_PACKAGE}"\n',
    ),
}


def namespace_pattern(path: str, dotted: str) -> re.Pattern[str]:
    return re.compile(rf"L{re.escape(path)}/|{re.escape(path)}/|{re.escape(dotted)}\.")


def rewrite_namespaces(text: str) -> str:
    for path, shaded_path, shaded_dotted in NAMESPACES:
        dotted = path.replace("/", ".")
        pattern = namespace_pattern(path, dotted)

        def replace(match: re.Match[str]) -> str:
            value = match.group(0)
            if value.startswith("L"):
                return f"L{shaded_path}/"
            if value.startswith(dotted + "."):
                return shaded_dotted + "."
            return shaded_path + "/"

        text = pattern.sub(replace, text)

    package_pattern = re.compile(
        rf"L{re.escape(OLD_PACKAGE.replace('.', '/'))}/|"
        rf"{re.escape(OLD_PACKAGE.replace('.', '/'))}/|"
        rf"(?<![A-Za-z0-9_]){re.escape(OLD_PACKAGE)}(?![A-Za-z0-9_])"
    )

    def replace_package(match: re.Match[str]) -> str:
        value = match.group(0)
        if value.startswith("L"):
            return "L" + NEW_PACKAGE.replace(".", "/") + "/"
        if value == OLD_PACKAGE:
            return NEW_PACKAGE
        return NEW_PACKAGE.replace(".", "/") + "/"

    return package_pattern.sub(replace_package, text)


def resource_counts(apk: Path) -> dict[int, int]:
    with zipfile.ZipFile(apk) as archive:
        arsc = archive.read("resources.arsc")
    _, size = struct.unpack_from("<HI", arsc, 2)
    offset = struct.unpack_from("<H", arsc, 2)[0]
    packages = []
    while offset < size:
        kind, _, chunk_size = struct.unpack_from("<HHI", arsc, offset)
        if kind == 0x0200:
            packages.append(arsc[offset:offset + chunk_size])
        offset += chunk_size
    if len(packages) != 1:
        raise ValueError(f"expected one resource package in {apk}, found {len(packages)}")
    package = packages[0]
    counts: dict[int, int] = {}
    offset = struct.unpack_from("<H", package, 2)[0]
    while offset < len(package):
        kind, _, chunk_size = struct.unpack_from("<HHI", package, offset)
        if kind == 0x0201:
            counts[package[offset + 8]] = struct.unpack_from("<I", package, offset + 12)[0]
        offset += chunk_size
    return counts


def move_tree(source: Path, destination: Path) -> None:
    if not source.exists():
        return
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists():
        shutil.copytree(source, destination, dirs_exist_ok=True)
        shutil.rmtree(source)
    else:
        shutil.move(str(source), str(destination))


def guard_native_init(text: str) -> str:
    pattern = re.compile(
        r"(\.method static final constructor <clinit>\(\)V\n"
        r"    \.registers 3\n\n)"
        r"    invoke-static \{\}, Lcarlife/support/v4/app/acc/AccApplication;->initAcc\(\)V\n\n"
        r"    return-void\n"
        r"\.end method"
    )
    replacement = (
        r"\1"
        "    :try_start_0\n"
        "    invoke-static {}, Lcarlife/support/v4/app/acc/AccApplication;->initAcc()V\n"
        "    :try_end_3\n"
        "    .catch Ljava/lang/Throwable; {:try_start_0 .. :try_end_3} :catch_4\n\n"
        "    return-void\n\n"
        "    :catch_4\n"
        "    move-exception v0\n\n"
        '    const-string v1, "CarLifeUsbRouter"\n\n'
        '    const-string v2, "AccApplication.initAcc failed, continue without native stub"\n\n'
        "    invoke-static {v1, v2, v0}, Landroid/util/Log;->w(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)I\n\n"
        "    return-void\n"
        ".end method"
    )
    return pattern.sub(replacement, text, count=1)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--resources-apk", required=True, type=Path)
    parser.add_argument("smali_dirs", nargs="+", type=Path)
    args = parser.parse_args()

    counts = resource_counts(args.resources_apk)
    resource_pattern = re.compile(r"(?<!-)0x7f([0-9a-fA-F]{2})([0-9a-fA-F]{4})")
    rewritten_ids = 0
    rewritten_files = 0

    for root in args.smali_dirs:
        for excluded in ("bin/mt/signature", "org/lsposed"):
            path = root / excluded
            if path.exists():
                shutil.rmtree(path)
        for old, new in MOVES:
            move_tree(root / old, root / new)

        for path in root.rglob("*"):
            if not path.is_file():
                continue
            text = path.read_text(encoding="utf-8", errors="surrogateescape")
            updated = text
            if path.name == "VehicleApplication.smali":
                updated = updated.replace(
                    ".super Lbin/mt/signature/KillerApplication;",
                    ".super Landroid/app/Application;",
                )
            updated = rewrite_namespaces(updated)
            if path.name == "VehicleApplication.smali":
                updated = guard_native_init(updated)

            def replace_id(match: re.Match[str]) -> str:
                nonlocal rewritten_ids
                type_id = int(match.group(1), 16)
                entry_id = int(match.group(2), 16)
                if entry_id < counts.get(type_id, 0):
                    rewritten_ids += 1
                    return "0x80" + match.group(1) + match.group(2)
                return match.group(0)

            updated = resource_pattern.sub(replace_id, updated)
            if updated != text:
                path.write_text(updated, encoding="utf-8", errors="surrogateescape")
                rewritten_files += 1

    for relative, (old, new) in GET_IDENTIFIER_FIXES.items():
        matches = list(
            root / relative
            for root in args.smali_dirs
            if (root / relative).is_file()
        )
        if not matches:
            continue
        for path in matches:
            text = path.read_text(encoding="utf-8", errors="surrogateescape")
            if old not in text:
                raise SystemExit(f"Expected getIdentifier block not found in {path}")
            path.write_text(text.replace(old, new, 1), encoding="utf-8", errors="surrogateescape")
            rewritten_files += 1

    print(f"rewrote {rewritten_files} smali files and {rewritten_ids} resource IDs")


if __name__ == "__main__":
    main()
