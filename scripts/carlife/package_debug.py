#!/usr/bin/env python3
"""Merge, align, and sign the DiPlay + CarLife debug APK."""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


def sdk_from_local_properties() -> Path | None:
    local = ROOT / "local.properties"
    if not local.is_file():
        return None
    for line in local.read_text(encoding="utf-8").splitlines():
        if line.strip().startswith("sdk.dir="):
            return Path(line.split("=", 1)[1].strip().replace("\\:", ":"))
    return None


def find_sdk() -> Path:
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(name)
        if value:
            return Path(value)
    local = sdk_from_local_properties()
    if local is not None:
        return local
    raise SystemExit("Android SDK not found; set ANDROID_HOME or sdk.dir in local.properties")


def version_key(name: str) -> tuple[int, ...]:
    numbers = [int(part) for part in re.findall(r"\d+", name)]
    return tuple(numbers)


def build_tools(explicit: str | None) -> Path:
    if explicit:
        path = Path(explicit)
        if not path.is_dir():
            raise SystemExit(f"Build-tools directory not found: {path}")
        return path
    base = find_sdk() / "build-tools"
    if not base.is_dir():
        raise SystemExit(f"Android build-tools not found under {base}")
    return max((path for path in base.iterdir() if path.is_dir()), key=lambda path: version_key(path.name))


def tool(directory: Path, name: str) -> str:
    candidates = [name, f"{name}.bat", f"{name}.exe"]
    for candidate in candidates:
        path = directory / candidate
        if path.is_file():
            return str(path)
    found = shutil.which(name)
    if found:
        return found
    raise SystemExit(f"Required tool not found: {name} in {directory}")


def run(command: list[str], *, capture: bool = False) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        command,
        check=True,
        text=True,
        stdout=subprocess.PIPE if capture else None,
        stderr=subprocess.STDOUT if capture else None,
    )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", type=Path, default=ROOT / "mobile/build/outputs/apk/debug/mobile-debug.apk")
    parser.add_argument("--runtime", type=Path, default=ROOT / ".private/carlife/runtime-r122-final")
    parser.add_argument("--output", type=Path, default=ROOT / ".private/carlife/output/DiPlay-CarLife-2026-debug.apk")
    parser.add_argument("--build-tools", help="Android build-tools directory")
    parser.add_argument("--keystore", type=Path, default=Path.home() / ".android" / "debug.keystore")
    parser.add_argument("--ks-alias", default="androiddebugkey")
    parser.add_argument("--ks-pass", default="android")
    parser.add_argument("--key-pass", default="android")
    args = parser.parse_args()

    if not args.base.is_file():
        raise SystemExit(f"Base APK not found: {args.base}")
    if not (args.runtime / "resources.apk").is_file():
        raise SystemExit(f"CarLife runtime not found: {args.runtime}")
    if not args.keystore.is_file():
        raise SystemExit(f"Keystore not found: {args.keystore}")

    tools = build_tools(args.build_tools)
    zipalign = tool(tools, "zipalign")
    apksigner = tool(tools, "apksigner")
    args.output.parent.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="diplay-carlife-", dir=args.output.parent) as temporary:
        work = Path(temporary)
        unsigned = work / "merged-unsigned.apk"
        aligned = work / "merged-aligned.apk"

        run(
            [
                sys.executable,
                str(Path(__file__).with_name("merge_runtime.py")),
                "--base",
                str(args.base),
                "--runtime",
                str(args.runtime),
                "--output",
                str(unsigned),
            ]
        )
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
        if line.startswith(("Verifies", "Verified using", "Signer #1 certificate DN:", "Signer #1 certificate SHA-256")):
            print(line)
    print(f"signed {args.output} ({args.output.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
