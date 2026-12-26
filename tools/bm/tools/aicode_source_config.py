"""Validate the explicit, source-only AiCode build contract."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess


class SourceConfigError(RuntimeError):
    """The AiCode source build description is incomplete or unsafe."""


_REQUIRED_TOP = {
    "schema_version", "variant", "application_id", "namespace", "compile_sdk",
    "build_tools", "min_sdk", "target_sdk", "abi", "jvm_target", "kotlin_version",
    "ksp_version", "ksp_runtime", "toolchain", "modules", "platforms", "runtime_dependencies", "package_inputs",
    "resources", "repositories", "hilt", "r8", "dex", "desugaring", "ksp", "sources_sha256",
    "dependency_cache", "dependency_locks",
}
_REQUIRED_MODULE = {"name", "namespace", "kind", "source_roots", "java_source_roots",
                    "dependencies", "jvm_target"}


def load_source_config(path: str | Path) -> dict:
    config_path = Path(path).resolve(strict=True)
    if not config_path.is_file() or config_path.is_symlink():
        raise SourceConfigError(f"AiCode source config must be a regular JSON file: {path}")
    try:
        config = json.loads(config_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise SourceConfigError(f"Cannot parse AiCode source config: {error}") from error
    if not isinstance(config, dict):
        raise SourceConfigError("AiCode source config root must be an object")
    missing = sorted(_REQUIRED_TOP - config.keys())
    if missing:
        raise SourceConfigError(f"AiCode source config is missing required fields: {', '.join(missing)}")
    if config["schema_version"] != 1:
        raise SourceConfigError(f"Unsupported AiCode source config version: {config['schema_version']}")
    if config["variant"] != "armsoloBeta" or config["application_id"] != "com.aicode.beta":
        raise SourceConfigError("This source config only supports the com.aicode.beta armsoloBeta output")
    if config["namespace"] != "com.aicode" or config["compile_sdk"] != 36 or config["min_sdk"] != 26 or config["target_sdk"] != 28:
        raise SourceConfigError("AiCode SDK or namespace contract changed; update and revalidate the source build config")
    if config["abi"] != "arm64-v8a" or config["jvm_target"] != "17":
        raise SourceConfigError("AiCode source build only supports the locked arm64-v8a / JVM 17 contract")
    if config["kotlin_version"] != "2.2.21" or config["ksp_version"] != "2.2.21-2.0.5":
        raise SourceConfigError("AiCode Kotlin/KSP tool versions changed; refresh and revalidate the source build config")
    if config["toolchain"].get("jdk_major") != 17 or len(config["ksp_runtime"]) != 3:
        raise SourceConfigError("AiCode requires the pinned JDK 17 and complete KSP runtime")
    if any(not coordinate.endswith(":2.2.21-2.0.5") for coordinate in config["ksp_runtime"]):
        raise SourceConfigError("KSP runtime coordinates must be pinned to 2.2.21-2.0.5")
    if config["r8"].get("enabled") is not True or config["r8"].get("version") != "8.13.19":
        raise SourceConfigError("AiCode Beta must execute its explicitly pinned R8 release configuration")
    if config["r8"].get("mapping_required") is not True or not config["r8"].get("rules"):
        raise SourceConfigError("AiCode Beta requires R8 rules and a mapping artifact")
    r8_hash = config["toolchain"].get("r8", {}).get("sha256", "")
    if config["r8"].get("sha256") != r8_hash or not re.fullmatch(r"[0-9a-f]{64}", r8_hash):
        raise SourceConfigError("R8 hash is missing or differs from the pinned toolchain artifact")
    if config["dex"].get("mode") != "d8" or config["dex"].get("silent_fallback") is not False:
        raise SourceConfigError("AiCode source builds must use explicit D8 and fail instead of silently falling back")
    d8_hash = config["toolchain"].get("d8", {}).get("sha256", "")
    if config["dex"].get("sha256") != d8_hash or not re.fullmatch(r"[0-9a-f]{64}", d8_hash):
        raise SourceConfigError("D8 hash is missing or differs from the pinned toolchain artifact")
    if not config["ksp"].get("enabled") or config["ksp"].get("runner") != "ksp_runner":
        raise SourceConfigError("AiCode source build must use the validated KSP runner")
    if config["hilt"].get("required") is not True or config["hilt"].get("aggregation") is not True or config["hilt"].get("asm_transform") is not True:
        raise SourceConfigError("AiCode requires the validated Hilt variant aggregation and ASM transform")
    if config["desugaring"].get("enabled") is not True:
        raise SourceConfigError("AiCode core library desugaring is required")
    for field in ("library_sha256", "configuration_sha256"):
        if not re.fullmatch(r"[0-9a-f]{64}", config["desugaring"].get(field, "")):
            raise SourceConfigError(f"Desugaring {field} is not pinned")
    modules = config["modules"]
    if not isinstance(modules, list) or [module.get("name") for module in modules] != ["terminal-emulator", "terminal-view", "app"]:
        raise SourceConfigError("AiCode module order must be terminal-emulator -> terminal-view -> app")
    for module in modules:
        if not isinstance(module, dict):
            raise SourceConfigError("Each module config must be an object")
        missing_module = sorted(_REQUIRED_MODULE - module.keys())
        if missing_module:
            raise SourceConfigError(f"Module {module.get('name')} is missing fields: {', '.join(missing_module)}")
    module_names = {module["name"] for module in modules}
    if any(dependency not in module_names for module in modules[1:] for dependency in module["dependencies"]):
        raise SourceConfigError("A module dependency refers to an unknown module")
    for coordinate in [*config["platforms"], *config["runtime_dependencies"], *config["ksp_runtime"],
                       *config["hilt"]["processors"], config["desugaring"]["dependency"],
                       config["desugaring"]["configuration_dependency"]]:
        if not isinstance(coordinate, str) or not re.fullmatch(r"[^:]+:[^:]+:[^:]+", coordinate):
            raise SourceConfigError(f"Source dependency must use an explicit group:artifact:version: {coordinate!r}")
    overrides = config.get("dependency_version_overrides", {})
    if not isinstance(overrides, dict):
        raise SourceConfigError("dependency_version_overrides must be an object")
    declared_runtime = set(config["runtime_dependencies"])
    for source, target in overrides.items():
        if source not in declared_runtime:
            raise SourceConfigError(f"Dependency override source is not a declared runtime root: {source}")
        if source == target or not isinstance(target, str) or not re.fullmatch(r"[^:]+:[^:]+:[^:]+", target):
            raise SourceConfigError(f"Dependency override must map to a different explicit coordinate: {source}")
    if len(config["repositories"]) < 2:
        raise SourceConfigError("AiCode dependency repositories must explicitly include Google Maven and Maven Central")
    if not config.get("ksp", {}).get("enabled") or config["ksp"].get("runner") != "ksp_runner":
        raise SourceConfigError("AiCode source contract must specify the KSP runner stage")
    if set(config["dependency_locks"]) != {"runtime", "processor", "desugar", "r8", "manifest_merger"}:
        raise SourceConfigError("dependency_locks must contain runtime, processor, desugar, R8 and manifest-merger")
    config["_config_path"] = str(config_path)
    return config


def compute_sources_sha256(root: str | Path, config: dict) -> str:
    import hashlib
    root = Path(root).resolve(strict=True)
    fixed = [
        "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
        "gradle/wrapper/gradle-wrapper.properties", "scripts/check_migrations.py",
        "app/proguard-rules.pro", "app/src/main/assets/migrations", "docs-site/docs",
    ]
    declared = list(fixed)
    for module in config["modules"]:
        for key in ("source_roots", "java_source_roots", "resource_roots", "java_resource_roots"):
            declared.extend(module.get(key, []))
        if module.get("manifest"):
            declared.append(module["manifest"])
    package_inputs = config.get("package_inputs", {})
    declared.extend(package_inputs.get("asset_roots", []))
    declared.extend(package_inputs.get("jni_roots", []))
    import stat
    files = set()
    pending = []
    scanned = set()
    for relative in dict.fromkeys(declared):
        path = root / relative
        try:
            mode = path.lstat().st_mode
        except (FileNotFoundError, NotADirectoryError):
            continue
        name = path.relative_to(root).as_posix()
        if stat.S_ISREG(mode):
            files.add(name)
        elif stat.S_ISDIR(mode):
            pending.append('' if name == '.' else name + '/')
    base = os.path.join(str(root), '')
    while pending:
        prefix = pending.pop()
        if prefix in scanned:
            continue
        scanned.add(prefix)
        with os.scandir(base + prefix) as entries:
            for entry in entries:
                if entry.is_dir(follow_symlinks=False):
                    pending.append(prefix + entry.name + '/')
                elif entry.is_file(follow_symlinks=False):
                    files.add(prefix + entry.name)
    digest = hashlib.sha256()
    buffer = memoryview(bytearray(128 * 1024))
    for name in sorted(files):
        digest.update(name.encode('utf-8') + b'\0')
        content = hashlib.sha256()
        with open(base + name, 'rb', buffering=0) as source:
            while count := source.readinto(buffer):
                content.update(buffer[:count])
        digest.update(content.digest())
    return digest.hexdigest()


def resolve_source_version(root: str | Path, *, environ=None) -> dict[str, object]:
    root = Path(root).resolve(strict=True)
    environment = os.environ if environ is None else environ
    override_name = environment.get("AICODE_VERSION_NAME")
    override_code = environment.get("AICODE_VERSION_CODE")
    override_count = None
    if override_code:
        try:
            override_count = int(override_code)
        except ValueError as error:
            raise SourceConfigError(f"Invalid AICODE_VERSION_CODE: {override_code!r}") from error
        if override_count < 1:
            raise SourceConfigError(f"Invalid AICODE_VERSION_CODE: {override_count}")
    if override_name and override_count is not None:
        if any(ord(char) < 32 for char in override_name):
            raise SourceConfigError("AiCode version name contains control characters")
        return {"version_code": override_count, "version_name": override_name,
                "git_describe": "", "version_override": True}

    def git_output(*args) -> str:
        result = subprocess.run(["git", "-C", str(root), *args], stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, text=True, timeout=30)
        if result.returncode:
            raise SourceConfigError(f"Cannot resolve AiCode version from Git: {result.stderr.strip()}")
        return result.stdout.strip()

    try:
        describe = git_output("describe", "--tags", "--always", "--dirty")
        count = int(git_output("rev-list", "--count", "HEAD"))
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        raise SourceConfigError(f"Cannot resolve AiCode version from Git: {error}") from error
    if count < 1:
        raise SourceConfigError(f"Invalid AiCode Git commit count: {count}")
    if describe.startswith("v"):
        version_name = describe[1:]
        match = re.fullmatch(r"(\d+\.\d+\.\d+(?:-[a-zA-Z0-9]+)?)-(\d+)-g([0-9a-f]+)(.*)", version_name)
        if match:
            base, distance, commit, dirty = match.groups()
            version_name = f"{base}-dev.{distance}+{commit}{dirty}"
    elif describe:
        version_name = f"1.7.0-dev+{describe}"
    else:
        raise SourceConfigError("Git returned an empty AiCode version name")

    if override_name:
        version_name = override_name
    if override_count is not None:
        count = override_count
    if not version_name or any(ord(char) < 32 for char in version_name):
        raise SourceConfigError("AiCode version name is empty or contains control characters")
    return {
        "version_code": count,
        "version_name": version_name,
        "git_describe": describe,
        "version_override": bool(override_name or override_code),
    }


def validate_source_inputs(root: str | Path, config: dict) -> dict[str, object]:
    root = Path(root).resolve(strict=True)
    if not root.is_dir():
        raise SourceConfigError(f"AiCode project root must be a directory: {root}")
    expected_files = [
        "app/src/main/AndroidManifest.xml",
        "app/src/main/res",
        "app/src/beta/res",
        "app/src/main/assets",
        "app/src/_armAssets",
        "app/src/_armJniLibs/arm64-v8a",
        "app/src/main/java",
        "app/src/main/assets/migrations",
        "app/schemas",
        "docs-site/docs",
        "scripts/check_migrations.py",
        "app/proguard-rules.pro",
        "gradle/wrapper/gradle-wrapper.properties",
        "tools/bm/tools/BmManifestMerger.java",
    ]
    paths = []
    for relative in expected_files:
        path = root / relative
        if not path.exists() or (relative.endswith(".py") and not path.is_file()):
            raise SourceConfigError(f"Missing declared AiCode source input: {relative}")
        if path.is_symlink():
            raise SourceConfigError(f"AiCode source input must not be a symlink: {relative}")
        paths.append(str(path))
    for module in config["modules"]:
        for source in module["source_roots"]:
            path = root / source
            if path.is_symlink() or not path.is_dir():
                raise SourceConfigError(f"Missing module source root: {source}")
        for dependency in module["dependencies"]:
            if dependency not in {item["name"] for item in config["modules"]}:
                raise SourceConfigError(f"Unknown module dependency: {module['name']} -> {dependency}")
    if config["resources"].get("manifest_merger") != "com.android.tools.build:manifest-merger:31.9.3":
        raise SourceConfigError("Manifest merger coordinate is not locked to 31.9.3")
    return {"root": str(root), "source_inputs": paths, "source_mode": "source", "install": False}


def require_implementation_markers(config: dict) -> None:
    """Fail closed until all transformations are implemented and independently validated."""
    tool_hashes = (
        config["toolchain"]["aapt2"].get("executable_sha256", ""),
        config["toolchain"]["d8"].get("sha256", ""),
        config["toolchain"]["zipalign"].get("sha256", ""),
        config["toolchain"]["apksigner"].get("sha256", ""),
        config["toolchain"]["r8"].get("sha256", ""),
        config.get("sources_sha256", ""),
    )
    hashes_pinned = all(re.fullmatch(r"[0-9a-f]{64}", value) for value in tool_hashes)
    desugar_hashes = all(re.fullmatch(r"[0-9a-f]{64}", config["desugaring"].get(key, ""))
                         for key in ("library_sha256", "configuration_sha256"))
    required = {
        "tool_hash_manifest": hashes_pinned,
        "desugaring_hashes": desugar_hashes,
        "ksp_runner": config["ksp"].get("validated") is True,
        "hilt_aggregation": config["hilt"].get("validated") is True,
        "hilt_asm_transform": config["hilt"].get("asm_validated") is True,
        "aapt2_runtime": config["toolchain"]["aapt2"].get("runtime_validated") is True,
        "d8_toolchain": config["dex"].get("toolchain_validated") is True,
        "desugaring": config["desugaring"].get("validated") is True,
        "r8": config["r8"].get("validated") is True,
        "source_hash_manifest": config.get("sources_sha256_validated") is True,
        "apk_packaging": config.get("apk_packaging_validated") is True,
        "art_runner": config.get("art_runner_validated") is True,
        "dependency_lock": config.get("dependency_lock", {}).get("offline_replay_verified") is True,
    }
    missing = [name for name, ready in required.items() if not ready]
    if missing:
        raise SourceConfigError("AiCode BM source build is not ready; fail-closed gates missing: " + ", ".join(missing))
