"""Standalone R8/D8/core-library-desugaring release stage.

The stage is locked to the toolchain in ``aicode_beta_sources.json``:
R8 8.13.19, build-tools 35.0.0 D8, desugar_jdk_libs 2.1.5, minSdk 26 and the
arm64-v8a APK input contract.  It runs three explicit official tools, never
falls back to another tool, publishes atomically and keeps failed evidence.
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile
import zlib

_PROJECT = Path(__file__).resolve().parents[1]
if str(_PROJECT) not in sys.path:
    sys.path.insert(0, str(_PROJECT))

from tools.aicode_source_config import SourceConfigError, load_source_config  # noqa: E402
from tools.android_source_compile import compiler_jvm_args  # noqa: E402

SCHEMA_VERSION = 1
FINGERPRINT_SCHEMA_VERSION = 1
DEFAULT_CONFIG = _PROJECT / "aicode_beta_sources.json"
DEFAULT_PROJECT_ROOT = Path("/root/workspace/aicode-src-tmp/AiCode-main")
DEFAULT_JDK_HOMES = (Path("/usr/lib/jvm/java-17-openjdk-arm64"),)


def _sdk_candidates(relative: Path) -> tuple[Path, ...]:
    roots = []
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(name)
        if value:
            roots.append(Path(value).expanduser())
    return tuple(root / relative for root in dict.fromkeys(roots))


ANDROID_JAR_CANDIDATES = (
    *_sdk_candidates(Path("platforms/android-36/android.jar")),
    Path("/root/workspace/aicode-src-tmp/android-sdk/platforms/android-36/android.jar"),
    Path("/opt/wbsdk/platforms/android-36/android.jar"),
    Path("/usr/lib/android-sdk/platforms/android-36/android.jar"),
)
D8_CANDIDATES = (
    *_sdk_candidates(Path("build-tools/35.0.0/lib/d8.jar")),
    Path("/opt/wbsdk/build-tools/35.0.0/lib/d8.jar"),
    Path("/usr/lib/android-sdk/build-tools/35.0.0/lib/d8.jar"),
)
GRADLE_CACHE = Path("/root/.gradle/caches/modules-2/files-2.1")
RELEASE_TIMEOUT = 1800


class ReleaseError(RuntimeError):
    """A locked release stage failed; no fallback is attempted."""

    def __init__(self, message: str, *, stage: str | None = None, failure_dir: str | None = None,
                 report: dict | None = None):
        super().__init__(message)
        self.stage = stage
        self.failure_dir = failure_dir
        self.report = report


class Toolchain:
    def __init__(self, *, config_path: Path, config: dict, jdk_home: Path, java: Path, javac: Path,
                 r8_jar: Path, d8_jar: Path, android_jar: Path, desugar_library_jar: Path,
                 desugar_configuration_jar: Path, tool_hashes: dict[str, str], java_version_line: str):
        self.config_path = config_path
        self.config = config
        self.jdk_home = jdk_home
        self.java = java
        self.javac = javac
        self.r8_jar = r8_jar
        self.d8_jar = d8_jar
        self.android_jar = android_jar
        self.desugar_library_jar = desugar_library_jar
        self.desugar_configuration_jar = desugar_configuration_jar
        self.tool_hashes = tool_hashes
        self.java_version_line = java_version_line


class ReleaseRequest:
    def __init__(self, *, program_inputs, output_dir, rules=(), extra_rules=(), config_path=DEFAULT_CONFIG,
                 project_root=DEFAULT_PROJECT_ROOT, android_jar=None, jdk_home=None, r8_jar=None,
                 d8_jar=None, desugar_library_jar=None, desugar_configuration_jar=None,
                 resources_apk=None, force: bool = False, failure_dir=None):
        self.program_inputs = tuple(program_inputs)
        self.output_dir = Path(output_dir)
        self.rules = tuple(rules)
        self.extra_rules = tuple(extra_rules)
        self.config_path = Path(config_path)
        self.project_root = Path(project_root)
        self.android_jar = android_jar
        self.jdk_home = jdk_home
        self.r8_jar = r8_jar
        self.d8_jar = d8_jar
        self.desugar_library_jar = desugar_library_jar
        self.desugar_configuration_jar = desugar_configuration_jar
        self.resources_apk = resources_apk
        self.force = bool(force)
        self.failure_dir = failure_dir


def _elapsed_ms(start: float) -> int:
    return int(round((time.monotonic() - start) * 1000))


def _hash_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def _hash_tree(path: Path) -> str:
    digest = hashlib.sha256()
    for current, directories, names in os.walk(path, followlinks=False):
        directories.sort()
        base = Path(current)
        for name in list(directories) + sorted(names):
            candidate = base / name
            if candidate.is_symlink():
                raise ReleaseError(f"symbolic link in program input: {candidate}", stage="input")
        for name in sorted(names):
            candidate = base / name
            relative = candidate.relative_to(path).as_posix()
            digest.update(b"F\0" + relative.encode("utf-8") + b"\0")
            digest.update(_hash_file(candidate).encode("ascii") + b"\0")
    return digest.hexdigest()


def _describe_input(path: Path) -> dict:
    if path.is_dir():
        return {"kind": "dir", "name": path.name, "sha256": _hash_tree(path)}
    return {"kind": "file", "name": path.name, "sha256": _hash_file(path),
            "size": path.stat().st_size}


def _cached_artifacts(group: str, artifact: str, version: str, filename: str) -> list[Path]:
    base = GRADLE_CACHE / group / artifact / version
    if not base.is_dir():
        return []
    return [item.resolve() for item in sorted(base.glob(f"*/{filename}")) if item.is_file()]


def _require_regular_file(path: Path, label: str) -> Path:
    if path.is_symlink() or not path.is_file():
        raise ReleaseError(f"{label} must be a regular file: {path}", stage="input")
    return path.resolve()


def _resolve_path(explicit, candidates, label: str) -> Path:
    if explicit is not None:
        path = Path(explicit)
        if not path.is_file():
            raise ReleaseError(f"{label} not found: {path}", stage="toolchain")
        return path.resolve()
    if callable(candidates):
        candidates = candidates()
    for candidate in candidates:
        if candidate is not None and Path(candidate).is_file():
            return Path(candidate).resolve()
    raise ReleaseError(f"cannot locate {label}; tried {len(candidates)} candidate paths", stage="toolchain")


def validate_contract(config: dict) -> dict:
    """Reject any drift from the locked R8/D8/desugaring or arm64 APK contract."""
    if not isinstance(config, dict):
        raise ReleaseError("release config must be an object", stage="config")
    if config.get("abi") != "arm64-v8a":
        raise ReleaseError(f"arm64-v8a APK contract required, got abi={config.get('abi')!r}", stage="config")
    if config.get("min_sdk") != 26:
        raise ReleaseError(f"minSdk 26 required, got {config.get('min_sdk')!r}", stage="config")
    if config.get("target_sdk") != 28 or config.get("compile_sdk") != 36:
        raise ReleaseError("targetSdk 28 / compileSdk 36 contract required", stage="config")
    r8 = config.get("r8") or {}
    if r8.get("enabled") is not True or r8.get("version") != "8.13.19":
        raise ReleaseError("R8 8.13.19 must be enabled", stage="config")
    if r8.get("mapping_required") is not True or not r8.get("rules"):
        raise ReleaseError("R8 mapping and ProGuard rules are required", stage="config")
    if r8.get("resource_shrinking") is not True:
        raise ReleaseError("R8 resource shrinking must be enabled", stage="config")
    dex = config.get("dex") or {}
    if dex.get("mode") != "d8" or dex.get("silent_fallback") is not False:
        raise ReleaseError("explicit D8 without silent fallback is required", stage="config")
    desugaring = config.get("desugaring") or {}
    if desugaring.get("enabled") is not True:
        raise ReleaseError("core library desugaring must be enabled", stage="config")
    for field in ("library_sha256", "configuration_sha256"):
        if not re.fullmatch(r"[0-9a-f]{64}", str(desugaring.get(field, ""))):
            raise ReleaseError(f"desugaring {field} is not pinned", stage="config")
    dependency = str(desugaring.get("dependency", ""))
    if not dependency.endswith(":2.1.5"):
        raise ReleaseError(f"desugar_jdk_libs 2.1.5 required, got {dependency!r}", stage="config")
    apk_inputs = config.get("package_inputs") or {}
    if apk_inputs.get("native_libraries_are_opaque_inputs") is not True:
        raise ReleaseError("arm64 native libraries must remain opaque APK inputs", stage="config")
    if apk_inputs.get("jni_roots") != ["app/src/_armJniLibs/arm64-v8a"]:
        raise ReleaseError("arm64-v8a JNI input root contract changed", stage="config")
    return config


def _verify_sha256(path: Path, expected: str, label: str) -> str:
    actual = _hash_file(path)
    if actual != expected:
        raise ReleaseError(f"{label} SHA-256 mismatch: expected {expected}, got {actual} ({path})",
                           stage="toolchain")
    return actual


def load_toolchain(config_path=DEFAULT_CONFIG, *, jdk_home=None, r8_jar=None, d8_jar=None,
                   android_jar=None, desugar_library_jar=None, desugar_configuration_jar=None) -> Toolchain:
    try:
        config = load_source_config(config_path)
    except SourceConfigError as error:
        raise ReleaseError(f"locked release config rejected: {error}", stage="config") from error
    validate_contract(config)
    config_path = Path(config_path).resolve()

    jdk_candidates = [Path(jdk_home)] if jdk_home is not None else list(DEFAULT_JDK_HOMES)
    jdk: Path | None = None
    for candidate in jdk_candidates:
        if (candidate / "bin/java").is_file() and (candidate / "bin/javac").is_file():
            jdk = candidate.resolve()
            break
    if jdk is None:
        raise ReleaseError(f"JDK 17 not found under {[str(c) for c in jdk_candidates]}", stage="toolchain")
    java = jdk / "bin/java"
    javac = jdk / "bin/javac"
    result = subprocess.run([str(java), "-version"], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            text=True, timeout=120)
    combined = result.stdout + result.stderr
    match = re.search(r'version "(\d+)', combined)
    if result.returncode != 0 or not match or int(match.group(1)) != 17:
        raise ReleaseError(f"JDK 17 required, got: {combined.strip()[:300]}", stage="toolchain")
    java_version_line = combined.strip().splitlines()[0]

    r8_path = _resolve_path(r8_jar, lambda: _cached_artifacts("com.android.tools", "r8",
                                                              config["r8"]["version"],
                                                              f"r8-{config['r8']['version']}.jar"), "R8 jar")
    d8_path = _resolve_path(d8_jar, list(D8_CANDIDATES), "D8 jar")
    android_path = _resolve_path(android_jar, list(ANDROID_JAR_CANDIDATES), "android-36 android.jar")
    lib_path = _resolve_path(desugar_library_jar,
                             lambda: _cached_artifacts("com.android.tools", "desugar_jdk_libs", "2.1.5",
                                                       "desugar_jdk_libs-2.1.5.jar"), "desugar_jdk_libs jar")
    cfg_path = _resolve_path(desugar_configuration_jar,
                             lambda: _cached_artifacts("com.android.tools", "desugar_jdk_libs_configuration", "2.1.5",
                                                       "desugar_jdk_libs_configuration-2.1.5.jar"),
                             "desugar_jdk_libs_configuration jar")

    hashes = {
        "r8": _verify_sha256(r8_path, config["r8"]["sha256"], "R8"),
        "d8": _verify_sha256(d8_path, config["dex"]["sha256"], "D8"),
        "desugar_library": _verify_sha256(lib_path, config["desugaring"]["library_sha256"],
                                          "desugar_jdk_libs"),
        "desugar_configuration": _verify_sha256(cfg_path, config["desugaring"]["configuration_sha256"],
                                                "desugar_jdk_libs_configuration"),
        "android_jar": _hash_file(android_path),
    }
    return Toolchain(config_path=config_path, config=config, jdk_home=jdk, java=java, javac=javac,
                     r8_jar=r8_path, d8_jar=d8_path, android_jar=android_path,
                     desugar_library_jar=lib_path, desugar_configuration_jar=cfg_path,
                     tool_hashes=hashes, java_version_line=java_version_line)


def probe_tool_versions(toolchain: Toolchain) -> dict:
    config = toolchain.config
    expected_r8 = config["r8"]["version"]
    result = subprocess.run([str(toolchain.java), "-cp", str(toolchain.r8_jar),
                             "com.android.tools.r8.R8", "--version"],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=300)
    r8_text = (result.stdout + result.stderr).strip()
    if result.returncode != 0 or f"R8 {expected_r8}" not in r8_text:
        raise ReleaseError(f"R8 version probe failed: {r8_text[-500:]}", stage="tool_version")
    result = subprocess.run([str(toolchain.java), "-cp", str(toolchain.d8_jar),
                             "com.android.tools.r8.D8", "--version"],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=300)
    d8_text = (result.stdout + result.stderr).strip()
    if result.returncode != 0 or not d8_text.startswith("D8 "):
        raise ReleaseError(f"D8 version probe failed: {d8_text[-500:]}", stage="tool_version")
    entry = config["desugaring"]["configuration_entry"]
    with zipfile.ZipFile(toolchain.desugar_configuration_jar) as archive:
        try:
            payload = archive.read(entry)
        except KeyError as error:
            raise ReleaseError(f"missing desugar entry {entry}", stage="toolchain") from error
    desugar_info = json.loads(payload.decode("utf-8"))
    identifier = str(desugar_info.get("identifier", ""))
    if not identifier.endswith(":2.1.5"):
        raise ReleaseError(f"unexpected desugar_jdk_libs identifier: {identifier!r}", stage="toolchain")
    return {
        "java": toolchain.java_version_line,
        "r8": r8_text.splitlines()[0],
        "d8": d8_text.splitlines()[0],
        "d8_build_tools_version": config["toolchain"]["d8"]["sdk_version"],
        "desugar_configuration_identifier": identifier,
        "desugar_jdk_libs_version": "2.1.5",
        "desugar_json_sha256": hashlib.sha256(payload).hexdigest(),
    }


def _compiler_thread_count() -> str:
    override = os.environ.get("BM_COMPILER_THREADS")
    if override is not None:
        if not override.isdigit() or int(override) < 1:
            raise ReleaseError("BM_COMPILER_THREADS must be a positive integer", stage="config")
        return override
    return str(max(1, min(8, len(os.sched_getaffinity(0)))))


def resolve_rules(config: dict, project_root=DEFAULT_PROJECT_ROOT, rules=None) -> list[Path]:
    if rules:
        paths = [Path(item) for item in rules]
    else:
        paths = [Path(project_root) / item for item in config["r8"]["rules"]]
    if not paths:
        raise ReleaseError("R8 release requires ProGuard rules", stage="rules")
    resolved = []
    for path in paths:
        resolved.append(_require_regular_file(path, "ProGuard rules"))
    return resolved


def validate_program_inputs(program_inputs) -> list[Path]:
    if not program_inputs:
        raise ReleaseError("at least one program jar or class directory is required", stage="input")
    resolved = []
    for raw in program_inputs:
        path = Path(raw)
        if path.is_symlink():
            raise ReleaseError(f"program input must not be a symlink: {path}", stage="input")
        if not path.exists() or (not path.is_file() and not path.is_dir()):
            raise ReleaseError(f"program input missing: {path}", stage="input")
        resolved.append(path.resolve())
    return resolved


def _aapt2_convert_argv(output_format: str, source: Path, target: Path) -> list[str]:
    from resource_toolchain import android36_aapt2

    try:
        android36_aapt2.verify_vendor()
    except RuntimeError as error:
        raise ReleaseError(f"aapt2 resource toolchain invalid: {error}", stage="toolchain") from error
    return android36_aapt2.command([
        "convert", "--output-format", output_format, "-o", str(target), str(source),
    ])


def _inspect_shrunk_resources(original: Path, shrunk: Path) -> dict:
    try:
        with zipfile.ZipFile(original) as archive:
            original_names = set(archive.namelist())
        with zipfile.ZipFile(shrunk) as archive:
            shrunk_names = set(archive.namelist())
            manifest = archive.read("AndroidManifest.xml")
            arsc = archive.read("resources.arsc")
    except (OSError, KeyError, zipfile.BadZipFile) as error:
        raise ReleaseError(f"invalid shrunk resources APK: {error}", stage="resources") from error
    missing = {"AndroidManifest.xml", "resources.arsc"} - shrunk_names
    if missing:
        raise ReleaseError(f"shrunk resources APK missing entries: {sorted(missing)}",
                           stage="resources")
    added = sorted(shrunk_names - original_names)
    if added:
        raise ReleaseError(f"shrunk resources APK has new entries: {added[:5]}", stage="resources")
    original_res = {name for name in original_names if name.startswith("res/")}
    shrunk_res = {name for name in shrunk_names if name.startswith("res/")}
    added_res = sorted(shrunk_res - original_res)
    if added_res:
        raise ReleaseError(f"shrunk resources APK has new res entries: {added_res[:5]}",
                           stage="resources")
    removed = sorted(original_res - shrunk_res)
    return {
        "input_apk": str(original),
        "output_apk": str(shrunk),
        "sha256": _hash_file(shrunk),
        "size": shrunk.stat().st_size,
        "input_entry_count": len(original_names),
        "output_entry_count": len(shrunk_names),
        "input_res_entry_count": len(original_res),
        "output_res_entry_count": len(shrunk_res),
        "removed_res_entry_count": len(removed),
        "kept_res_entries": sorted(shrunk_res),
        "removed_res_entries_sample": removed[:20],
        "android_manifest_sha256": hashlib.sha256(manifest).hexdigest(),
        "resources_arsc_sha256": hashlib.sha256(arsc).hexdigest(),
        "resources_arsc_size": len(arsc),
    }


def validate_arm64_apk_input(path) -> dict:
    """Validate the arm64-v8a APK input convention for an optional resource APK."""
    apk = Path(path)
    if apk.is_symlink() or not apk.is_file():
        raise ReleaseError(f"resources APK must be a regular file: {apk}", stage="input")
    try:
        with zipfile.ZipFile(apk) as archive:
            names = archive.namelist()
    except (OSError, zipfile.BadZipFile) as error:
        raise ReleaseError(f"invalid resources APK: {error}", stage="input") from error
    if "AndroidManifest.xml" not in names:
        raise ReleaseError("resources APK is missing AndroidManifest.xml", stage="input")
    native = [name for name in names if name.startswith("lib/")]
    foreign = [name for name in native if not name.startswith("lib/arm64-v8a/")]
    if foreign:
        raise ReleaseError(f"resources APK contains non-arm64-v8a native entries: {foreign[:5]}",
                           stage="input")
    for name in names:
        if name.startswith("/") or ".." in Path(name).parts:
            raise ReleaseError(f"resources APK contains unsafe entry: {name}", stage="input")
    return {"path": str(apk.resolve()), "sha256": _hash_file(apk), "size": apk.stat().st_size,
            "native_entries": len(native), "abi": "arm64-v8a"}


def compute_fingerprint(toolchain: Toolchain, program_inputs, rules, resources_apk=None):
    rule_entries = []
    for index, path in enumerate(rules):
        rule_entries.append({"index": index, "name": path.name, "sha256": _hash_file(path),
                             "size": path.stat().st_size})
    program_entries = []
    for index, path in enumerate(program_inputs):
        entry = _describe_input(path)
        entry["index"] = index
        program_entries.append(entry)
    apk_entry = None
    if resources_apk is not None:
        apk_info = validate_arm64_apk_input(resources_apk)
        apk_entry = {"name": Path(resources_apk).name, "sha256": apk_info["sha256"],
                     "size": apk_info["size"]}
    payload = {
        "fingerprint_schema": FINGERPRINT_SCHEMA_VERSION,
        "config": toolchain.config,
        "tools": dict(toolchain.tool_hashes),
        "java": toolchain.java_version_line,
        "min_api": toolchain.config["min_sdk"],
        "rules": rule_entries,
        "program": program_entries,
        "resources_apk": apk_entry,
        "pipeline": ["r8-classfile", "d8-dex-desugar", "l8-desugar-lib", "dex-verify"],
    }
    fingerprint = hashlib.sha256(json.dumps(payload, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest()
    inputs = {
        "config": {"path": str(toolchain.config_path), "sha256": _hash_file(toolchain.config_path)},
        "program": program_entries,
        "rules": rule_entries,
        "android_jar": {"path": str(toolchain.android_jar), "sha256": toolchain.tool_hashes["android_jar"]},
        "desugar_library_jar": {"path": str(toolchain.desugar_library_jar),
                                "sha256": toolchain.tool_hashes["desugar_library"]},
        "desugar_configuration_jar": {"path": str(toolchain.desugar_configuration_jar),
                                      "sha256": toolchain.tool_hashes["desugar_configuration"]},
        "resources_apk": apk_entry,
    }
    return fingerprint, inputs


def _write_json_atomic(path: Path, payload: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(f".{path.name}.{os.getpid()}.{uuid.uuid4().hex[:8]}.tmp")
    data = json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    with temporary.open("w", encoding="utf-8") as handle:
        handle.write(data)
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(temporary, path)


def _fsync_dir(path: Path) -> None:
    try:
        descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
    except OSError:
        return
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def _safe_relative(relative: str) -> Path:
    candidate = Path(relative)
    if candidate.is_absolute() or ".." in candidate.parts:
        raise ReleaseError(f"unsafe relative output path in manifest: {relative}", stage="cache")
    return candidate


def _check_cache(output_dir: Path, fingerprint: str, force: bool) -> dict:
    if force:
        return {"hit": False, "reason": "forced-rebuild"}
    manifest_path = output_dir / "release-manifest.json"
    if not manifest_path.is_file():
        return {"hit": False, "reason": "no-manifest"}
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        return {"hit": False, "reason": f"invalid-manifest: {error}"}
    if manifest.get("schema_version") != SCHEMA_VERSION:
        return {"hit": False, "reason": "manifest-schema-changed"}
    if manifest.get("fingerprint") != fingerprint:
        return {"hit": False, "reason": "fingerprint-changed",
                "previous_fingerprint": manifest.get("fingerprint")}
    outputs = manifest.get("outputs")
    if not isinstance(outputs, dict) or not outputs:
        return {"hit": False, "reason": "manifest-outputs-missing"}
    for relative, meta in outputs.items():
        path = output_dir / _safe_relative(relative)
        if not path.is_file():
            return {"hit": False, "reason": f"missing-output: {relative}"}
        if path.stat().st_size != meta.get("size"):
            return {"hit": False, "reason": f"size-mismatch: {relative}"}
        if _hash_file(path) != meta.get("sha256"):
            return {"hit": False, "reason": f"hash-mismatch: {relative}"}
    return {"hit": True, "reason": "fingerprint-and-output-hashes-verified", "manifest": manifest}


def _desugar_fingerprint(toolchain: Toolchain, desugar_info: dict) -> str:
    payload = {
        "schema": 1,
        "min_sdk": toolchain.config["min_sdk"],
        "java": toolchain.java_version_line,
        "r8": toolchain.tool_hashes["r8"],
        "android_jar": toolchain.tool_hashes["android_jar"],
        "desugar_library": toolchain.tool_hashes["desugar_library"],
        "desugar_configuration": toolchain.tool_hashes["desugar_configuration"],
        "desugar_json": desugar_info["sha256"],
    }
    return hashlib.sha256(json.dumps(payload, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def _check_desugar_cache(cache_dir: Path, fingerprint: str) -> dict:
    manifest_path = cache_dir / "desugar-manifest.json"
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        return {"hit": False, "reason": f"invalid-or-missing-manifest: {error}"}
    if manifest.get("schema") != 1 or manifest.get("fingerprint") != fingerprint:
        return {"hit": False, "reason": "fingerprint-changed"}
    files = []
    for relative, meta in (manifest.get("outputs") or {}).items():
        path = cache_dir / _safe_relative(relative)
        if not path.is_file() or path.stat().st_size != meta.get("size"):
            return {"hit": False, "reason": f"missing-or-size-mismatch: {relative}"}
        if _hash_file(path) != meta.get("sha256"):
            return {"hit": False, "reason": f"hash-mismatch: {relative}"}
        files.append(path)
    if not files:
        return {"hit": False, "reason": "empty-cache"}
    return {"hit": True, "reason": "verified", "files": files}


def _publish_desugar_cache(source_dir: Path, cache_dir: Path, fingerprint: str) -> None:
    cache_dir.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=".desugar-cache-", dir=cache_dir.parent))
    try:
        outputs = {}
        for source in sorted(source_dir.iterdir()):
            if not source.is_file():
                continue
            target = staging / source.name
            shutil.copy2(source, target)
            outputs[source.name] = {"sha256": _hash_file(target), "size": target.stat().st_size}
        if not outputs:
            raise ReleaseError("refusing to publish an empty desugar cache", stage="desugar_cache")
        _write_json_atomic(staging / "desugar-manifest.json",
                           {"schema": 1, "fingerprint": fingerprint, "outputs": outputs})
        _publish_staging(staging, cache_dir)
    finally:
        if staging.exists():
            shutil.rmtree(staging, ignore_errors=True)


def _run_command(argv, timeout: float = RELEASE_TIMEOUT) -> dict:
    start = time.monotonic()
    arguments = [str(item) for item in argv]
    try:
        result = subprocess.run(arguments, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                text=True, timeout=timeout)
    except subprocess.TimeoutExpired as error:
        raise ReleaseError(f"command timed out after {timeout}s: {arguments[0]}", stage="timeout") from error
    return {"argv": arguments, "returncode": result.returncode, "stdout": result.stdout,
            "stderr": result.stderr, "duration_ms": _elapsed_ms(start)}


def _dex_number(name: str) -> int:
    match = re.fullmatch(r"classes(\d*)\.dex", name)
    if not match:
        return 0
    return int(match.group(1)) if match.group(1) else 1


def _dex_files(directory: Path, stage: str) -> list[Path]:
    if not directory.is_dir():
        raise ReleaseError(f"{stage} did not create output directory {directory}", stage=stage)
    files = [item for item in directory.glob("*.dex") if item.is_file() and not item.is_symlink()]
    files.sort(key=lambda item: _dex_number(item.name))
    if not files:
        raise ReleaseError(f"{stage} produced no DEX files", stage=stage)
    return files


def _jar_class_files(source: Path, destination: Path, *, exclude_r: bool = False) -> int:
    class_files = sorted(item for item in source.rglob("*.class")
                         if not (exclude_r and (item.name == "R.class" or item.name.startswith("R$")))
                         and item.is_file() and not item.is_symlink())
    if not class_files:
        raise ReleaseError(f"R8 produced no class files under {source}", stage="r8")
    with zipfile.ZipFile(destination, "w", zipfile.ZIP_DEFLATED) as archive:
        for class_file in class_files:
            relative = class_file.relative_to(source).as_posix()
            info = zipfile.ZipInfo(relative, date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, class_file.read_bytes())
    return len(class_files)


def _u32(data: bytes, offset: int) -> int:
    return struct.unpack_from("<I", data, offset)[0]


def _read_uleb128(data: bytes, offset: int, limit: int) -> tuple[int, int]:
    value = 0
    shift = 0
    for _ in range(5):
        if offset >= limit:
            raise ReleaseError("truncated uleb128 in DEX", stage="dex_verify")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, offset
        shift += 7
    raise ReleaseError("invalid uleb128 in DEX", stage="dex_verify")


def _dex_string(data: bytes, string_ids_off: int, string_count: int, index: int) -> str:
    if index < 0 or index >= string_count:
        raise ReleaseError(f"DEX string index out of range: {index}", stage="dex_verify")
    entry = string_ids_off + 4 * index
    if entry + 4 > len(data):
        raise ReleaseError("DEX string_ids out of bounds", stage="dex_verify")
    offset = _u32(data, entry)
    _, start = _read_uleb128(data, offset, len(data))
    end = data.find(b"\x00", start)
    if end < 0:
        raise ReleaseError("unterminated DEX string", stage="dex_verify")
    return data[start:end].decode("utf-8", errors="replace")


def _inspect_dex(data: bytes, label: str) -> dict:
    if len(data) < 112:
        raise ReleaseError(f"DEX too small ({len(data)} bytes): {label}", stage="dex_verify")
    magic = data[:8]
    if not magic.startswith(b"dex\n") or magic[7:8] != b"\x00":
        raise ReleaseError(f"bad DEX magic {magic!r}: {label}", stage="dex_verify")
    version = magic[4:7].decode("ascii", errors="replace")
    if version not in {"035", "037", "038", "039", "040"}:
        raise ReleaseError(f"unsupported DEX version {version}: {label}", stage="dex_verify")
    if _u32(data, 32) != len(data):
        raise ReleaseError(f"DEX file_size mismatch: {label}", stage="dex_verify")
    if _u32(data, 36) != 0x70:
        raise ReleaseError(f"DEX header_size must be 0x70: {label}", stage="dex_verify")
    if _u32(data, 40) != 0x12345678:
        raise ReleaseError(f"DEX endian_tag mismatch: {label}", stage="dex_verify")
    if _u32(data, 8) != (zlib.adler32(data[12:]) & 0xFFFFFFFF):
        raise ReleaseError(f"DEX checksum mismatch: {label}", stage="dex_verify")
    if data[12:32] != hashlib.sha1(data[32:]).digest():
        raise ReleaseError(f"DEX SHA-1 signature mismatch: {label}", stage="dex_verify")
    string_count = _u32(data, 0x38)
    string_ids_off = _u32(data, 0x3C)
    type_count = _u32(data, 0x40)
    type_ids_off = _u32(data, 0x44)
    class_count = _u32(data, 0x60)
    class_defs_off = _u32(data, 0x64)
    if class_count == 0:
        raise ReleaseError(f"DEX defines no classes: {label}", stage="dex_verify")
    if string_ids_off + 4 * string_count > len(data) or type_ids_off + 4 * type_count > len(data):
        raise ReleaseError(f"DEX ids table out of bounds: {label}", stage="dex_verify")
    if class_defs_off + 32 * class_count > len(data):
        raise ReleaseError(f"DEX class_defs out of bounds: {label}", stage="dex_verify")
    classes = []
    for index in range(class_count):
        class_index = _u32(data, class_defs_off + 32 * index)
        if class_index >= type_count:
            raise ReleaseError(f"DEX class type index out of range: {label}", stage="dex_verify")
        descriptor_index = _u32(data, type_ids_off + 4 * class_index)
        descriptor = _dex_string(data, string_ids_off, string_count, descriptor_index)
        if not (descriptor.startswith("L") and descriptor.endswith(";") and len(descriptor) > 2):
            raise ReleaseError(f"invalid DEX class descriptor {descriptor!r}: {label}", stage="dex_verify")
        classes.append(descriptor)
    if len(set(classes)) != len(classes):
        raise ReleaseError(f"duplicate class definitions inside DEX: {label}", stage="dex_verify")
    return {
        "path": label,
        "version": version,
        "size": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
        "checksum_ok": True,
        "signature_ok": True,
        "file_size_ok": True,
        "class_count": class_count,
        "classes": classes,
        "has_j_dollar_refs": b"Lj$/" in data,
    }


def _dex_summary(info: dict) -> dict:
    classes = info["classes"]
    return {
        "path": info["path"],
        "version": info["version"],
        "size": info["size"],
        "sha256": info["sha256"],
        "checksum_ok": info["checksum_ok"],
        "signature_ok": info["signature_ok"],
        "file_size_ok": info["file_size_ok"],
        "class_count": info["class_count"],
        "j_dollar_defined": sum(1 for item in classes if item.startswith("Lj$/")),
        "has_j_dollar_refs": info["has_j_dollar_refs"],
        "class_descriptors_sha256": hashlib.sha256("\n".join(classes).encode("utf-8")).hexdigest(),
        "class_descriptors_sample": classes[:40],
    }


def _mapping_blocks(source: str | Path):
    if isinstance(source, str):
        if source:
            yield source
        return
    with source.open(encoding="utf-8") as stream:
        while block := stream.read(1024 * 1024):
            if not block.endswith("\n"):
                block += stream.readline()
            yield block


def _inspect_mapping(text: str | Path, config: dict) -> dict:
    digest = hashlib.sha256()
    compiler = version = None
    classes = {}
    line_count = member_count = 0
    records = re.compile(r"\n([^ \n][^\n]*)")
    for block in _mapping_blocks(text):
        digest.update(block.encode("utf-8"))
        # Count indented members without creating strings for them. For other
        # line separators retain the exact splitlines() contract.
        if any(sep in block for sep in "\r\v\f\x1c\x1d\x1e\x85\u2028\u2029"):
            lines = block.splitlines()
            line_count += len(lines)
            member_count += sum(line.startswith(" ") for line in lines)
            candidates = (line for line in lines if line and line[0] != " ")
        else:
            line_count += block.count("\n") + int(not block.endswith("\n"))
            prefixed = "\n" + block
            member_count += prefixed.count("\n ")
            candidates = (m[1] for m in records.finditer(prefixed))
        for line in candidates:
            if line.startswith("#"):
                if compiler is None and line.startswith("# compiler:"):
                    compiler = line.split(":", 1)[1].strip()
                if version is None and line.startswith("# compiler_version:"):
                    version = line.split(":", 1)[1].strip()
                continue
            match = re.fullmatch(r"(\S+) -> (\S+):", line)
            if match and not re.fullmatch(r"R8\$\$REMOVED\$\$CLASS\$\$\d+", match[2]):
                classes[match[1]] = match[2]
    if compiler != "R8":
        raise ReleaseError("mapping.txt is not an R8 mapping", stage="mapping")
    if version != config["r8"]["version"]:
        raise ReleaseError("mapping.txt compiler_version does not match locked R8", stage="mapping")
    if not classes:
        raise ReleaseError("mapping.txt contains no class mappings", stage="mapping")
    ordered = sorted(classes)
    return {
        "sha256": digest.hexdigest(),
        "line_count": line_count,
        "class_count": len(classes),
        "member_count": member_count,
        "compiler": "R8",
        "compiler_version": config["r8"]["version"],
        "classes": classes,
        "class_mappings_sha256": hashlib.sha256(
            "\n".join(f"{key}->{classes[key]}" for key in ordered).encode("utf-8")).hexdigest(),
        "sample": [[key, classes[key]] for key in ordered[:10]],
    }


def _extract_desugar_json(toolchain: Toolchain, destination: Path) -> dict:
    entry = toolchain.config["desugaring"]["configuration_entry"]
    with zipfile.ZipFile(toolchain.desugar_configuration_jar) as archive:
        try:
            payload = archive.read(entry)
        except KeyError as error:
            raise ReleaseError(f"desugar configuration jar lacks {entry}", stage="desugar") from error
    try:
        document = json.loads(payload.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise ReleaseError(f"invalid desugar.json: {error}", stage="desugar") from error
    identifier = str(document.get("identifier", ""))
    if not identifier.endswith(":2.1.5"):
        raise ReleaseError(f"desugar.json identifier is not 2.1.5: {identifier!r}", stage="desugar")
    destination.write_bytes(payload)
    return {"entry": entry, "sha256": hashlib.sha256(payload).hexdigest(),
            "bytes": len(payload), "identifier": identifier}


def _publish_staging(staging: Path, output_dir: Path) -> None:
    output_dir.parent.mkdir(parents=True, exist_ok=True)
    if output_dir.exists():
        if not output_dir.is_dir():
            raise ReleaseError(f"output path exists and is not a directory: {output_dir}", stage="publish")
        backup = output_dir.parent / f".{output_dir.name}.backup-{os.getpid()}-{uuid.uuid4().hex[:8]}"
        os.replace(output_dir, backup)
        try:
            os.replace(staging, output_dir)
        except BaseException:
            if not output_dir.exists() and backup.exists():
                os.replace(backup, output_dir)
            raise
        shutil.rmtree(backup, ignore_errors=True)
    else:
        os.replace(staging, output_dir)
    _fsync_dir(output_dir.parent)


def _retain_failure(output_dir: Path, fingerprint: str | None, staging: Path | None,
                    error: BaseException, report: dict, timings: dict, failure_dir=None) -> Path:
    parent = output_dir.parent if output_dir.parent != Path("") else Path(".")
    root = Path(failure_dir) if failure_dir is not None else parent / f"{output_dir.name}.failures"
    stamp = time.strftime("%Y%m%dT%H%M%S", time.gmtime()) + f"-{os.getpid()}"
    token = (fingerprint or "nofingerprint")[:12]
    target = root / f"{stamp}-{token}"
    suffix = 1
    while target.exists():
        suffix += 1
        target = root / f"{stamp}-{token}-{suffix}"
    target.mkdir(parents=True, exist_ok=False)
    if staging is not None and staging.exists():
        try:
            os.replace(staging, target / "staging")
        except OSError:
            shutil.move(str(staging), str(target / "staging"))
    payload = {
        "schema_version": SCHEMA_VERSION,
        "stage": getattr(error, "stage", None),
        "error": str(error),
        "fingerprint": fingerprint,
        "fallback_used": False,
        "timings_ms": dict(timings),
        "report": report,
    }
    _write_json_atomic(target / "failure.json", payload)
    return target


def release(request: ReleaseRequest) -> dict:
    total_start = time.monotonic()
    timings: dict[str, int] = {}
    output_dir = Path(request.output_dir)
    staging: Path | None = None
    fingerprint: str | None = None
    report: dict = {"schema_version": SCHEMA_VERSION, "cache_hit": False, "fallback_used": False,
                    "stages": [], "outputs": {}}
    try:
        start = time.monotonic()
        toolchain = load_toolchain(request.config_path, jdk_home=request.jdk_home,
                                   r8_jar=request.r8_jar, d8_jar=request.d8_jar,
                                   android_jar=request.android_jar,
                                   desugar_library_jar=request.desugar_library_jar,
                                   desugar_configuration_jar=request.desugar_configuration_jar)
        config = toolchain.config
        rules = resolve_rules(config, request.project_root, request.rules)
        for raw in request.extra_rules:
            path = _require_regular_file(Path(raw), "ProGuard rules")
            if path not in rules:
                rules.append(path)
        program_inputs = validate_program_inputs(request.program_inputs)
        resources_info = None
        if request.resources_apk is not None:
            resources_info = validate_arm64_apk_input(request.resources_apk)
        timings["config_and_toolchain_ms"] = _elapsed_ms(start)

        start = time.monotonic()
        fingerprint, input_manifest = compute_fingerprint(toolchain, program_inputs, rules,
                                                          request.resources_apk)
        timings["fingerprint_ms"] = _elapsed_ms(start)

        report.update({
            "fingerprint": fingerprint,
            "inputs": input_manifest,
            "fallback_used": False,
            "contract": {
                "abi": config["abi"],
                "min_sdk": config["min_sdk"],
                "target_sdk": config["target_sdk"],
                "compile_sdk": config["compile_sdk"],
                "r8_version": config["r8"]["version"],
                "d8_build_tools_version": config["toolchain"]["d8"]["sdk_version"],
                "desugar_jdk_libs_version": "2.1.5",
                "mapping_required": config["r8"]["mapping_required"],
                "resource_shrinking": bool(config["r8"].get("resource_shrinking")),
                "proguard_rules": [{"path": str(path), "sha256": _hash_file(path)} for path in rules],
                "native_libraries_are_opaque_inputs": True,
                "use_legacy_native_packaging": bool(
                    (config.get("package_inputs") or {}).get("use_legacy_native_packaging")),
                "resources_apk": resources_info,
            },
            "toolchain": {
                "jdk_home": str(toolchain.jdk_home),
                "java": toolchain.java_version_line,
                "r8_jar": str(toolchain.r8_jar),
                "d8_jar": str(toolchain.d8_jar),
                "android_jar": str(toolchain.android_jar),
                "desugar_library_jar": str(toolchain.desugar_library_jar),
                "desugar_configuration_jar": str(toolchain.desugar_configuration_jar),
                "hashes": dict(toolchain.tool_hashes),
            },
        })

        start = time.monotonic()
        cache = _check_cache(output_dir, fingerprint, request.force)
        timings["cache_check_ms"] = _elapsed_ms(start)
        report["cache"] = {"hit": bool(cache.get("hit")), "reason": cache.get("reason")}
        if cache.get("hit"):
            manifest = cache["manifest"]
            cached_report = copy.deepcopy(manifest["build_report"])
            previous_stages = cached_report.get("stages", [])
            previous_timings = cached_report.get("timings_ms", {})
            cached_report["cache_hit"] = True
            cached_report["cache"] = {"hit": True, "reason": cache["reason"]}
            cached_report["stages"] = []
            cached_report["previous_build"] = {
                "stages": previous_stages,
                "timings_ms": previous_timings,
            }
            cached_report["outputs"] = manifest["outputs"]
            timings["total_ms"] = _elapsed_ms(total_start)
            cached_report["timings_ms"] = timings
            cached_report["previous_build_timings_ms"] = previous_timings
            _write_json_atomic(output_dir / "release-report.json", cached_report)
            return cached_report

        commands: list[dict] = []
        probe_start = time.monotonic()
        versions = probe_tool_versions(toolchain)
        timings["tool_versions_ms"] = _elapsed_ms(probe_start)
        report["toolchain"]["versions"] = versions

        output_dir.parent.mkdir(parents=True, exist_ok=True)
        staging = Path(tempfile.mkdtemp(prefix=f".{output_dir.name}.staging-", dir=output_dir.parent))
        work = staging / ".work"
        work.mkdir()

        def run_stage(stage: str, argv: list[str]) -> dict:
            start = time.monotonic()
            entry = _run_command(argv)
            duration = int(entry.get("duration_ms", _elapsed_ms(start)))
            record = {
                "stage": stage,
                "argv": [str(item) for item in argv],
                "returncode": int(entry.get("returncode", -1)),
                "duration_ms": duration,
                "stdout_tail": str(entry.get("stdout", ""))[-4000:],
                "stderr_tail": str(entry.get("stderr", ""))[-4000:],
            }
            commands.append(record)
            report["stages"].append(record)
            timings[f"{stage}_ms"] = duration
            if record["returncode"] != 0:
                detail = record["stderr_tail"] or record["stdout_tail"]
                raise ReleaseError(f"{stage} failed with exit {record['returncode']}\n{detail}".strip(),
                                   stage=stage, report=report)
            return record

        start = time.monotonic()
        desugar_info = _extract_desugar_json(toolchain, work / "desugar.json")
        report["desugar"] = desugar_info
        rules_file = work / "release-rules.pro"
        rules_file.write_text("\n\n".join(path.read_text(encoding="utf-8") for path in rules) + "\n",
                              encoding="utf-8")
        timings["prepare_ms"] = _elapsed_ms(start)

        r8_out = work / "r8-classes"
        r8_out.mkdir()
        mapping_work = work / "mapping.txt"
        threads = _compiler_thread_count()
        r8_argv = [
            str(toolchain.java), *compiler_jvm_args(), "-cp", str(toolchain.r8_jar), "com.android.tools.r8.R8",
            "--release", "--classfile", "--thread-count", threads,
            "--lib", str(toolchain.android_jar),
            "--lib", str(toolchain.jdk_home),
            "--pg-conf", str(rules_file),
            "--pg-map-output", str(mapping_work),
        ]
        resources_output = None
        resources_proto_output = None
        if request.resources_apk is not None:
            resources_proto_input = work / "resources-input-proto.apk"
            run_stage("resources-to-proto", _aapt2_convert_argv(
                "proto", Path(request.resources_apk).resolve(), resources_proto_input))
            resources_proto_output = work / "resources-shrunk-proto.apk"
            r8_argv += ["--android-resources", str(resources_proto_input),
                        str(resources_proto_output)]
        r8_argv += ["--output", str(r8_out)] + [str(path) for path in program_inputs]
        run_stage("r8", r8_argv)
        if not mapping_work.is_file() or mapping_work.stat().st_size == 0:
            raise ReleaseError("R8 did not produce mapping.txt", stage="mapping", report=report)
        if resources_proto_output is not None:
            if not resources_proto_output.is_file():
                raise ReleaseError("R8 did not produce the shrunk proto resources APK",
                                   stage="r8", report=report)
            resources_output = work / "resources-shrunk.apk"
            run_stage("resources-to-binary", _aapt2_convert_argv(
                "binary", resources_proto_output, resources_output))
            report["resource_shrinking"] = _inspect_shrunk_resources(
                Path(request.resources_apk).resolve(), resources_output)
        start = time.monotonic()
        shrunk_jar = work / "r8-shrunk.jar"
        shrunk_classes = _jar_class_files(r8_out, shrunk_jar)
        report["r8_class_count"] = shrunk_classes
        timings["r8_jar_ms"] = _elapsed_ms(start)

        dex_work = work / "dex"
        dex_work.mkdir()
        d8_argv = [
            str(toolchain.java), *compiler_jvm_args(), "-cp", str(toolchain.d8_jar), "com.android.tools.r8.D8",
            "--release", "--thread-count", threads, "--min-api", str(config["min_sdk"]),
            "--lib", str(toolchain.android_jar),
            "--classpath", str(toolchain.desugar_library_jar),
            "--desugared-lib", str(work / "desugar.json"),
            "--output", str(dex_work), str(shrunk_jar),
        ]
        run_stage("d8", d8_argv)

        desugar_dex_work = work / "desugar-lib-dex"
        desugar_dex_work.mkdir()
        l8_argv = [
            str(toolchain.java), *compiler_jvm_args(), "-cp", str(toolchain.r8_jar), "com.android.tools.r8.L8",
            "--release", "--thread-count", threads, "--min-api", str(config["min_sdk"]),
            "--lib", str(toolchain.android_jar),
            "--desugared-lib", str(work / "desugar.json"),
            "--output", str(desugar_dex_work), str(toolchain.desugar_library_jar),
        ]
        desugar_fingerprint = _desugar_fingerprint(toolchain, desugar_info)
        desugar_cache_dir = output_dir.parent / "desugar-lib-cache" / desugar_fingerprint
        desugar_cache = _check_desugar_cache(desugar_cache_dir, desugar_fingerprint)
        report["desugar_cache"] = {
            "hit": bool(desugar_cache.get("hit")),
            "reason": desugar_cache.get("reason"),
            "fingerprint": desugar_fingerprint,
            "path": str(desugar_cache_dir),
        }
        if not desugar_cache.get("hit"):
            run_stage("l8", l8_argv)

        start = time.monotonic()
        app_dexes = _dex_files(dex_work, "d8")
        if resources_output is not None and not resources_output.is_file():
            raise ReleaseError("R8 did not produce the shrunk resources APK", stage="r8", report=report)
        for dex in app_dexes:
            shutil.copy2(dex, staging / dex.name)
        (staging / "desugar-lib").mkdir()
        desugar_sources = desugar_cache.get("files") if desugar_cache.get("hit") else list(desugar_dex_work.iterdir())
        for source in desugar_sources:
            shutil.copy2(source, staging / "desugar-lib" / source.name)
        desugar_dexes = _dex_files(staging / "desugar-lib", "l8")
        mapping_work.replace(staging / "mapping.txt")
        if resources_output is not None:
            shutil.copy2(resources_output, staging / "resources-shrunk.apk")
        timings["stage_outputs_ms"] = _elapsed_ms(start)

        start = time.monotonic()
        mapping = _inspect_mapping(staging / "mapping.txt", config)
        app_infos = []
        app_classes: set[str] = set()
        for dex in app_dexes:
            info = _inspect_dex((staging / dex.name).read_bytes(), dex.name)
            overlap = app_classes & set(info["classes"])
            if overlap:
                raise ReleaseError(f"duplicate classes across app DEX: {sorted(overlap)[:5]}",
                                   stage="dex_verify")
            app_classes.update(info["classes"])
            app_infos.append(info)
        lib_infos = []
        lib_classes: set[str] = set()
        for dex in desugar_dexes:
            info = _inspect_dex((staging / "desugar-lib" / dex.name).read_bytes(),
                                f"desugar-lib/{dex.name}")
            overlap = lib_classes & set(info["classes"])
            if overlap:
                raise ReleaseError(f"duplicate classes across desugar-lib DEX: {sorted(overlap)[:5]}",
                                   stage="dex_verify")
            lib_classes.update(info["classes"])
            lib_infos.append(info)
        if not any(descriptor.startswith("Lj$/") for descriptor in lib_classes):
            raise ReleaseError("L8 desugar library DEX defines no j$ classes", stage="dex_verify")
        missing_targets = [
            (original, obfuscated) for original, obfuscated in mapping["classes"].items()
            if "L" + obfuscated.replace(".", "/") + ";" not in app_classes
        ]
        if missing_targets:
            raise ReleaseError(f"mapping targets missing from app DEX: {missing_targets[:5]}",
                               stage="dex_verify")
        if not desugar_cache.get("hit"):
            _publish_desugar_cache(staging / "desugar-lib", desugar_cache_dir, desugar_fingerprint)
        report["mapping"] = {key: value for key, value in mapping.items() if key != "classes"}
        report["dex_checks"] = {
            "app": [_dex_summary(info) for info in app_infos],
            "desugar_lib": [_dex_summary(info) for info in lib_infos],
            "app_class_count": len(app_classes),
            "desugar_lib_class_count": len(lib_classes),
            "desugar_lib_j_dollar_classes": sum(1 for item in lib_classes if item.startswith("Lj$/")),
            "app_has_j_dollar_refs": any(info["has_j_dollar_refs"] for info in app_infos),
            "duplicate_classes": False,
            "mapping_targets_present": True,
        }
        timings["dex_verify_ms"] = _elapsed_ms(start)

        shutil.rmtree(work)
        outputs = {}
        for item in sorted(staging.rglob("*")):
            if item.is_file():
                relative = item.relative_to(staging).as_posix()
                outputs[relative] = {"sha256": _hash_file(item), "size": item.stat().st_size}
        report["outputs"] = outputs
        timings["total_ms"] = _elapsed_ms(total_start)
        report["timings_ms"] = dict(timings)
        _write_json_atomic(staging / "release-report.json", report)
        manifest = {
            "schema_version": SCHEMA_VERSION,
            "fingerprint": fingerprint,
            "outputs": outputs,
            "build_report": report,
        }
        _write_json_atomic(staging / "release-manifest.json", manifest)

        start = time.monotonic()
        _publish_staging(staging, output_dir)
        timings["publish_ms"] = _elapsed_ms(start)
        staging = None
        timings["total_ms"] = _elapsed_ms(total_start)
        report["timings_ms"] = dict(timings)
        _write_json_atomic(output_dir / "release-report.json", report)
        manifest["build_report"] = report
        _write_json_atomic(output_dir / "release-manifest.json", manifest)
        return report
    except BaseException as error:
        failure_path = _retain_failure(output_dir, fingerprint, staging, error, report, timings,
                                       request.failure_dir)
        if isinstance(error, ReleaseError):
            error.failure_dir = str(failure_path)
            error.report = report
            raise
        if isinstance(error, (KeyboardInterrupt, SystemExit)):
            raise
        raise ReleaseError(f"release stage failed: {error}", stage="internal",
                           failure_dir=str(failure_path), report=report) from error


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Locked R8/D8/desugaring release stage")
    parser.add_argument("--config", default=str(DEFAULT_CONFIG))
    parser.add_argument("--project-root", default=str(DEFAULT_PROJECT_ROOT))
    parser.add_argument("--program", action="append", required=True,
                        help="program jar or class directory (repeatable)")
    parser.add_argument("--rules", action="append", default=[],
                        help="ProGuard rules file (defaults to config r8.rules)")
    parser.add_argument("--output", required=True)
    parser.add_argument("--android-jar")
    parser.add_argument("--jdk-home")
    parser.add_argument("--r8-jar")
    parser.add_argument("--d8-jar")
    parser.add_argument("--desugar-library-jar")
    parser.add_argument("--desugar-configuration-jar")
    parser.add_argument("--resources-apk")
    parser.add_argument("--failure-dir")
    parser.add_argument("--force", action="store_true")
    args = parser.parse_args(argv)
    request = ReleaseRequest(program_inputs=[Path(item) for item in args.program],
                             output_dir=Path(args.output),
                             rules=[Path(item) for item in args.rules],
                             config_path=Path(args.config),
                             project_root=Path(args.project_root),
                             android_jar=args.android_jar, jdk_home=args.jdk_home,
                             r8_jar=args.r8_jar, d8_jar=args.d8_jar,
                             desugar_library_jar=args.desugar_library_jar,
                             desugar_configuration_jar=args.desugar_configuration_jar,
                             resources_apk=args.resources_apk, force=args.force,
                             failure_dir=args.failure_dir)
    try:
        report = release(request)
    except ReleaseError as error:
        print(f"ERROR: {error}", file=sys.stderr)
        if error.failure_dir:
            print(f"failure evidence: {error.failure_dir}", file=sys.stderr)
        return 1
    print(json.dumps({
        "fingerprint": report.get("fingerprint"),
        "cache_hit": report.get("cache_hit"),
        "fallback_used": report.get("fallback_used"),
        "timings_ms": report.get("timings_ms"),
        "outputs": report.get("outputs"),
    }, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
