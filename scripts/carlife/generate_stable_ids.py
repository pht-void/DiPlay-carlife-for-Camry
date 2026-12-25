#!/usr/bin/env python3
"""Generate aapt2 stable resource IDs from the source CarLife APK."""

from __future__ import annotations

import argparse
import re
import subprocess
from pathlib import Path


RESOURCE = re.compile(r"^\s*resource (0x[0-9a-fA-F]+) ([^\s]+)")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--aapt2", required=True)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--package", default="com.tencent.wecarnavi")
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()

    dumped = subprocess.run(
        [args.aapt2, "dump", "resources", str(args.apk)],
        check=True,
        text=True,
        stdout=subprocess.PIPE,
    ).stdout
    mapping: dict[str, str] = {}
    for line in dumped.splitlines():
        match = RESOURCE.match(line)
        if not match:
            continue
        resource_id = match.group(1).lower()
        if not resource_id.startswith("0x7f"):
            continue
        mapping.setdefault(match.group(2), "0x80" + resource_id[4:])
    if not mapping:
        raise SystemExit(f"No resources found in {args.apk}")

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w", encoding="utf-8") as stream:
        for name in sorted(mapping):
            stream.write(f"{args.package}:{name} = {mapping[name]}\n")
    print(f"wrote {len(mapping)} stable IDs to {args.output}")


if __name__ == "__main__":
    main()
