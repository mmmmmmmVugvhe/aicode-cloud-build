#!/usr/bin/env python3
"""Run the official AAPT2 8.9.3 (x86-64) against Android 36 resources natively
on x86-64, or via project-local QEMU user-mode emulation and x86-64 glibc.

The workspace filesystem does not preserve the executable bit, so the two
binaries are staged under /tmp with mode 0755 before execution.
"""
from __future__ import annotations

import argparse
import hashlib
import os
import platform
import shutil
import subprocess
import sys
from pathlib import Path

RT = Path(__file__).resolve().parent
VENDOR = RT / "vendor"
QEMU_SRC = VENDOR / "qemu-x86_64/usr/bin/qemu-x86_64"
AAPT2_SRC = VENDOR / "aapt2-8.9.3/aapt2"
X86ROOT = VENDOR / "x86root"

EXPECTED_SHA256 = {
    "vendor/qemu-x86_64/usr/bin/qemu-x86_64": "66a3c42b9275c8468c7b12305be1ded0264e332758bfb6c86e9a1cd476732a22",
    "vendor/aapt2-8.9.3/aapt2": "9fa58e0125a111756f1c26acfe75a95a4fc273513bc2588781ced7b4ee1d2081",
}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_vendor() -> dict[str, str]:
    actual = {}
    for rel, expected in EXPECTED_SHA256.items():
        path = RT / rel
        if not path.is_file():
            raise RuntimeError(f"missing vendored tool: {path}")
        got = sha256_file(path)
        if got != expected:
            raise RuntimeError(f"sha256 mismatch for {path}: {got} != {expected}")
        actual[rel] = got
    for required in (
        X86ROOT / "lib64/ld-linux-x86-64.so.2",
        X86ROOT / "lib/x86_64-linux-gnu/libc.so.6",
        X86ROOT / "lib/x86_64-linux-gnu/libgcc_s.so.1",
    ):
        if not required.is_file():
            raise RuntimeError(f"missing x86-64 runtime file: {required}")
    return actual


def stage() -> tuple[Path, Path]:
    stage_dir = Path(os.environ.get("BM_RT_STAGE", "/tmp/bm-resource-toolchain"))
    stage_dir.mkdir(parents=True, exist_ok=True)
    staged = []
    for source, name in ((QEMU_SRC, "qemu-x86_64"), (AAPT2_SRC, "aapt2")):
        target = stage_dir / name
        source_hash = sha256_file(source)
        if not target.is_file() or sha256_file(target) != source_hash:
            shutil.copyfile(source, target)
        target.chmod(0o755)
        staged.append(target)
    return staged[0], staged[1]


def command(args: list[str]) -> list[str]:
    qemu, aapt2 = stage()
    if platform.machine() == "x86_64":
        return [str(aapt2), *args]
    return [str(qemu), "-L", str(X86ROOT), str(aapt2), *args]


def launcher() -> Path:
    """Create an executable shim that accepts the same CLI as aapt2."""
    verify_vendor()
    qemu, aapt2 = stage()
    stage_dir = Path(os.environ.get("BM_RT_STAGE", "/tmp/bm-resource-toolchain"))
    script = stage_dir / "aapt2-launcher"
    if platform.machine() == "x86_64":
        body = f"#!/bin/sh\nexec '{aapt2}' \"$@\"\n"
    else:
        body = (
            "#!/bin/sh\n"
            f"exec '{qemu}' -L '{X86ROOT}' '{aapt2}' \"$@\"\n"
        )
    if not script.is_file() or script.read_text(encoding="utf-8") != body:
        script.write_text(body, encoding="utf-8")
    script.chmod(0o755)
    return script


def run(args: list[str], *, timeout: int = 600, check: bool = False) -> subprocess.CompletedProcess:
    verify_vendor()
    result = subprocess.run(
        command(args), capture_output=True, text=True, timeout=timeout, check=False
    )
    if check and result.returncode != 0:
        raise RuntimeError(
            f"aapt2 {' '.join(args[:2])} failed rc={result.returncode}:\n"
            f"{result.stdout}\n{result.stderr}"
        )
    return result


def version() -> str:
    result = run(["version"], timeout=60, check=True)
    return (result.stdout + result.stderr).strip()


def compile_dir(source: Path, archive: Path) -> subprocess.CompletedProcess:
    return run(["compile", "--dir", str(source), "-o", str(archive)], check=True)


def link(
    *,
    manifest: Path,
    android_jar: Path,
    inputs: list[Path],
    output: Path,
    java_dir: Path | None = None,
    extra: list[str] | None = None,
) -> subprocess.CompletedProcess:
    args = ["link", "-o", str(output), "-I", str(android_jar), "--manifest", str(manifest)]
    if java_dir is not None:
        args += ["--java", str(java_dir)]
    args += [str(path) for path in inputs]
    args += extra or []
    return run(args, check=True)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("version", "check", "aapt2"))
    parser.add_argument("args", nargs=argparse.REMAINDER)
    ns = parser.parse_args(argv)
    if ns.mode == "version":
        print(version())
        return 0
    if ns.mode == "check":
        hashes = verify_vendor()
        for rel, value in hashes.items():
            print(f"{value}  {rel}")
        print(version())
        return 0
    result = run(ns.args)
    sys.stdout.write(result.stdout)
    sys.stderr.write(result.stderr)
    return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
