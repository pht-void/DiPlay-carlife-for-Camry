#!/usr/bin/env python3
"""Provision the ignored 2026 CarLife runtime from an authorized APK."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path


SHADED_PREFIXES = (
    ("androidx.", "carlife.androidx."),
    ("android.support.", "carlife.android.support."),
    ("kotlin.", "carlife.kotlin."),
)

EXCLUDED_SERVICE_IMPLEMENTATIONS = {
    "t7.e": {"n7.c"},
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def run(command: list[str]) -> None:
    subprocess.run(command, check=True)


def java_command(explicit: str | None) -> str:
    if explicit:
        return explicit
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if candidate.is_file():
            return str(candidate)
    return "java"


def rewrite_service_name(value: str) -> str:
    if value.startswith("androidx.graphics.path."):
        return value
    for source, destination in SHADED_PREFIXES:
        if value.startswith(source):
            return destination + value[len(source):]
    return value


def same_entry(base: zipfile.ZipFile, name: str, data: bytes) -> bool:
    if name not in base.namelist():
        return False
    if base.read(name) != data:
        raise SystemExit(f"Conflicting entry already exists in base APK: {name}")
    return True


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source-apk", required=True, type=Path)
    parser.add_argument("--base-apk", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--baksmali-jar", required=True, type=Path)
    parser.add_argument("--smali-jar", required=True, type=Path)
    parser.add_argument("--java")
    args = parser.parse_args()

    if args.output.exists():
        raise SystemExit(f"Runtime output already exists: {args.output}")
    java = java_command(args.java)
    scripts = Path(__file__).resolve().parent
    args.output.mkdir(parents=True)

    with tempfile.TemporaryDirectory(
        prefix="carlife-runtime-", dir=args.output
    ) as temporary:
        work = Path(temporary)
        with zipfile.ZipFile(args.source_apk) as source:
            dexs = [
                name
                for name in source.namelist()
                if name.startswith("classes") and name.endswith(".dex")
            ]
            if len(dexs) != 1:
                raise SystemExit(f"Expected one source DEX, found: {dexs}")
            dex = work / dexs[0]
            dex.write_bytes(source.read(dexs[0]))

        smali = work / "smali"
        run(
            [
                java,
                "-Xmx2g",
                "-jar",
                str(args.baksmali_jar),
                "disassemble",
                str(dex),
                "-o",
                str(smali),
            ]
        )
        run(
            [
                sys.executable,
                str(scripts / "prepare_smali_2026.py"),
                "--source-apk",
                str(args.source_apk),
                str(smali),
            ]
        )
        dex_output = args.output / "dex" / "carlife1.dex"
        dex_output.parent.mkdir(parents=True)
        run(
            [
                java,
                "-Xmx2g",
                "-jar",
                str(args.smali_jar),
                "assemble",
                str(smali),
                "-o",
                str(dex_output),
            ]
        )

        run(
            [
                sys.executable,
                str(scripts / "prepare_runtime_resources.py"),
                "--apk",
                str(args.source_apk),
                "--output",
                str(args.output / "resources.apk"),
            ]
        )

        copied_libs: list[str] = []
        copied_assets: list[str] = []
        copied_services: list[str] = []
        with zipfile.ZipFile(args.base_apk) as base, zipfile.ZipFile(
            args.source_apk
        ) as source:
            base_names = set(base.namelist())
            base_abis = {
                name.split("/")[1]
                for name in base_names
                if name.startswith("lib/") and len(name.split("/")) >= 3
            }
            for name in source.namelist():
                if name.endswith("/"):
                    continue
                if name.startswith("lib/"):
                    parts = name.split("/")
                    if len(parts) < 3 or parts[1] not in base_abis:
                        continue
                    data = source.read(name)
                    if same_entry(base, name, data):
                        continue
                    target = args.output / name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(data)
                    copied_libs.append(name)
                elif name.startswith("assets/"):
                    if name.startswith("assets/dexopt/"):
                        continue
                    data = source.read(name)
                    if same_entry(base, name, data):
                        continue
                    target = args.output / name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(data)
                    copied_assets.append(name)
                elif name.startswith("META-INF/services/"):
                    data = source.read(name)
                    suffix = name[len("META-INF/services/"):]
                    target_suffix = rewrite_service_name(suffix)
                    lines = [
                        rewrite_service_name(line.strip())
                        for line in data.decode("utf-8").splitlines()
                        if line.strip()
                    ]
                    target_name = f"META-INF/services/{target_suffix}"
                    excluded = EXCLUDED_SERVICE_IMPLEMENTATIONS.get(
                        target_suffix, set()
                    )
                    lines = [line for line in lines if line not in excluded]
                    if not lines:
                        continue
                    if same_entry(base, target_name, data):
                        continue
                    target = args.output / target_name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_text("\n".join(lines) + "\n", encoding="utf-8")
                    copied_services.append(target_name)

        metadata = {
            "profile": "carlife-2026",
            "sourceApkSha256": sha256(args.source_apk),
            "baseApkSha256": sha256(args.base_apk),
            "dex": ["dex/carlife1.dex"],
            "resources": "resources.apk",
            "nativeLibraries": sorted(copied_libs),
            "assets": sorted(copied_assets),
            "services": sorted(copied_services),
        }
        (args.output / "runtime.json").write_text(
            json.dumps(metadata, indent=2) + "\n", encoding="utf-8"
        )

    print(f"provisioned {args.output}")


if __name__ == "__main__":
    main()
