#!/usr/bin/env python3
"""Overlay the CarLife-enabled DiPlay APK onto an auth-bearing DiPlay APK."""

from __future__ import annotations

import argparse
import re
import shutil
import tempfile
import zipfile
from copy import copy
from pathlib import Path

from package_debug import ROOT, build_tools, run, tool


AUTH_PREFIX = "assets/offline-mfi/"
REQUIRED_AUTH = {
    "assets/offline-mfi/certificate.p7b",
    "assets/offline-mfi/identity.pk8",
}


def is_signature_entry(name: str) -> bool:
    upper = name.upper()
    return upper.startswith("META-INF/") and (
        upper == "META-INF/MANIFEST.MF"
        or upper.endswith((".SF", ".RSA", ".DSA", ".EC"))
    )


def badging(apk: Path, aapt2: str) -> tuple[str, str]:
    output = run([aapt2, "dump", "badging", str(apk)], capture=True).stdout
    match = re.search(
        r"^package: name='([^']+)' versionCode='([^']+)'",
        output,
        flags=re.MULTILINE,
    )
    if match is None:
        raise SystemExit(f"Unable to read package identity from {apk}")
    return match.group(1), match.group(2)


def copy_opaque_entry(
    source: zipfile.ZipFile,
    source_info: zipfile.ZipInfo,
    output: zipfile.ZipFile,
) -> None:
    target = copy(source_info)
    target.compress_type = source_info.compress_type
    target.flag_bits = 0
    target.header_offset = 0
    target.CRC = 0
    target.compress_size = 0
    target.file_size = 0
    with source.open(source_info, "r") as src, output.open(target, "w") as dst:
        shutil.copyfileobj(src, dst)


def overlay(
    base_path: Path,
    overlay_path: Path,
    output_path: Path,
    aapt2: str,
) -> None:
    base_package, base_version = badging(base_path, aapt2)
    overlay_package, overlay_version = badging(overlay_path, aapt2)
    if base_package != overlay_package:
        raise SystemExit(
            f"Package mismatch: base={base_package}, overlay={overlay_package}"
        )

    with zipfile.ZipFile(base_path) as base, zipfile.ZipFile(overlay_path) as overlay_zip:
        base_names = set(base.namelist())
        missing_auth = sorted(REQUIRED_AUTH - base_names)
        if missing_auth:
            raise SystemExit(
                "Authentication entries missing from base: " + ", ".join(missing_auth)
            )

        overlay_auth = sorted(
            name for name in overlay_zip.namelist() if name.startswith(AUTH_PREFIX)
        )
        if overlay_auth:
            raise SystemExit(
                "Overlay must not contain authentication entries: "
                + ", ".join(overlay_auth)
            )

        preserved = [
            info
            for info in base.infolist()
            if info.filename.startswith(AUTH_PREFIX) and not info.is_dir()
        ]

        with zipfile.ZipFile(
            output_path,
            "w",
            compression=zipfile.ZIP_DEFLATED,
        ) as output:
            written: set[str] = set()
            for info in overlay_zip.infolist():
                name = info.filename
                if info.is_dir() or is_signature_entry(name) or name.startswith(AUTH_PREFIX):
                    continue
                if name in written:
                    raise SystemExit(f"Duplicate overlay entry: {name}")
                target = copy(info)
                if name.startswith("lib/"):
                    target.compress_type = zipfile.ZIP_STORED
                else:
                    target.compress_type = info.compress_type
                target.flag_bits = 0
                target.header_offset = 0
                target.CRC = 0
                target.compress_size = 0
                target.file_size = 0
                with overlay_zip.open(info, "r") as src, output.open(target, "w") as dst:
                    shutil.copyfileobj(src, dst)
                written.add(name)

            for info in preserved:
                copy_opaque_entry(base, info, output)
                written.add(info.filename)

    print(
        f"overlay package={overlay_package} versions={base_version}->{overlay_version} "
        f"preserved_auth={len(preserved)}"
    )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True, type=Path)
    parser.add_argument("--overlay", required=True, type=Path)
    parser.add_argument(
        "--output",
        type=Path,
        default=ROOT
        / ".private/carlife/output/DiPlay-CarLife-2026-hud-authbase-debug.apk",
    )
    parser.add_argument("--build-tools", help="Android build-tools directory")
    parser.add_argument("--keystore", type=Path, default=Path.home() / ".android" / "debug.keystore")
    parser.add_argument("--ks-alias", default="androiddebugkey")
    parser.add_argument("--ks-pass", default="android")
    parser.add_argument("--key-pass", default="android")
    args = parser.parse_args()

    if not args.base.is_file():
        raise SystemExit(f"Authentication base APK not found: {args.base}")
    if not args.overlay.is_file():
        raise SystemExit(f"CarLife overlay APK not found: {args.overlay}")
    if not args.keystore.is_file():
        raise SystemExit(f"Keystore not found: {args.keystore}")

    tools = build_tools(args.build_tools)
    aapt2 = tool(tools, "aapt2")
    zipalign = tool(tools, "zipalign")
    apksigner = tool(tools, "apksigner")
    args.output.parent.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="diplay-authbase-", dir=args.output.parent) as temporary:
        work = Path(temporary)
        unsigned = work / "overlay-unsigned.apk"
        aligned = work / "overlay-aligned.apk"

        overlay(args.base, args.overlay, unsigned, aapt2)
        run([zipalign, "-f", "-p", "4", str(unsigned), str(aligned)])
        run(
            [
                apksigner,
                "sign",
                "--ks",
                str(args.keystore),
                "--ks-key-alias",
                args.ks_alias,
                "--ks-pass",
                f"pass:{args.ks_pass}",
                "--key-pass",
                f"pass:{args.key_pass}",
                "--out",
                str(args.output),
                str(aligned),
            ]
        )

    aligned_check = run([zipalign, "-c", "-p", "4", str(args.output)], capture=True)
    verify = run([apksigner, "verify", "--verbose", "--print-certs", str(args.output)], capture=True)
    print(aligned_check.stdout.strip())
    for line in verify.stdout.splitlines():
        if line.startswith(
            (
                "Verifies",
                "Verified using",
                "Signer #1 certificate DN:",
                "Signer #1 certificate SHA-256",
            )
        ):
            print(line)
    print(f"signed {args.output} ({args.output.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
