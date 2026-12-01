#!/usr/bin/env python3
"""Build the Userspace engine v2 (ue2) payload that an APK build stages.

  prepare-engine-v2.py --output DIR      build, strip and describe the engine
  prepare-engine-v2.py --verify-apk APK  check an APK carries that engine

The output holds `ue2` (a static, self-relocating ARM64 executable with no
interpreter) and `ue2-runtime.json`, which pins its SHA-256. The app stages
the executable as `lib/arm64-v8a/libue2.so` so that Android extracts it
into the native library directory, where it may be executed.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

WORKSPACE = Path(__file__).resolve().parents[2] / "native" / "userspace-engine-v2"
APK_ENTRY = "lib/arm64-v8a/libue2.so"
MAX_SIZE = 4 * 1024 * 1024


def run(command, **options):
    return subprocess.run(command, check=True, text=True, capture_output=True, **options).stdout.strip()


def check_executable(data):
    """The properties the loader path depends on, from the ELF header."""
    if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        raise ValueError("ue2 is not a 64-bit little-endian ELF file")
    if int.from_bytes(data[16:18], "little") != 3:  # ET_DYN: position-independent
        raise ValueError("ue2 is not position-independent")
    if int.from_bytes(data[18:20], "little") != 183:  # EM_AARCH64
        raise ValueError("ue2 is not an ARM64 executable")
    phoff = int.from_bytes(data[32:40], "little")
    phentsize = int.from_bytes(data[54:56], "little")
    for index in range(int.from_bytes(data[56:58], "little")):
        kind = int.from_bytes(data[phoff + index * phentsize:phoff + index * phentsize + 4], "little")
        if kind == 3:  # PT_INTERP: the engine relocates itself
            raise ValueError("ue2 names a program interpreter")
    if not 0 < len(data) <= MAX_SIZE:
        raise ValueError("ue2 has an unexpected size")


def prepare(output):
    cargo = shutil.which("cargo") or str(Path.home() / ".cargo" / "bin" / "cargo")
    run([cargo, "build", "--release", "--locked", "-p", "ue2-engine"], cwd=WORKSPACE)
    built = WORKSPACE / "target" / "release" / "ue2"
    output.mkdir(parents=True, exist_ok=True)
    target = output / "ue2"
    shutil.copyfile(built, target)
    strip = os.environ.get("STRIP") or shutil.which("llvm-strip") or shutil.which("strip")
    if not strip:
        raise SystemExit("no strip tool: set STRIP")
    run([strip, "--strip-all", str(target)])
    data = target.read_bytes()
    check_executable(data)
    target.chmod(0o755)
    version = run([str(target), "--version"]).split()
    describe = {
        "engine": "ue2",
        "version": version[1],
        "source": version[2] if len(version) > 2 else "unknown",
        "sha256": hashlib.sha256(data).hexdigest(),
        "size": len(data),
    }
    (output / "ue2-runtime.json").write_text(json.dumps(describe, indent=2) + "\n")
    print(f"ue2 {describe['version']} ({describe['source']}): {describe['size']} bytes, sha256 {describe['sha256']}")


def verify_apk(apk, description):
    expected = json.loads(description.read_text())["sha256"]
    with zipfile.ZipFile(apk) as archive:
        data = archive.read(APK_ENTRY)
    if hashlib.sha256(data).hexdigest() != expected:
        raise SystemExit(f"{APK_ENTRY} does not match {description}")
    check_executable(data)
    print(f"Verified APK: {APK_ENTRY} is the pinned ue2 engine")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--verify-apk", type=Path)
    parser.add_argument("--description", type=Path, help="ue2-runtime.json to verify against")
    args = parser.parse_args()
    if args.verify_apk and args.description:
        verify_apk(args.verify_apk, args.description)
    elif args.output:
        prepare(args.output)
    else:
        parser.error("give --output, or --verify-apk with --description")
        sys.exit(2)
