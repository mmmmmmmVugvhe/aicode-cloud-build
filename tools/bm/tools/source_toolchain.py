"""Pinned, offline-replayable Kotlin, KSP and JDK 17 tools for AiCode source builds."""

from __future__ import annotations

from dataclasses import dataclass
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

import dependencies


KOTLIN_VERSION = "2.2.21"
KSP_VERSION = "2.2.21-2.0.5"
KOTLIN_MAIN_CLASS = "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"
_PROJECT_ROOT = Path(__file__).resolve().parents[1]
_COMPILER_ARTIFACTS = {
    "kotlin_compiler": "org.jetbrains.kotlin:kotlin-compiler-embeddable",
    "compose_compiler": "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable",
    "serialization_compiler": "org.jetbrains.kotlin:kotlin-serialization-compiler-plugin-embeddable",
}
_KSP_ARTIFACTS = {
    "com.google.devtools.ksp:symbol-processing-aa-embeddable",
    "com.google.devtools.ksp:symbol-processing-common-deps",
    "com.google.devtools.ksp:symbol-processing-api",
}


class SourceToolchainError(dependencies.ResolverError):
    """The pinned source toolchain cannot be reproduced exactly."""


@dataclass(frozen=True)
class Jdk17:
    home: Path
    java: Path
    javac: Path


@dataclass(frozen=True)
class SourceToolchain:
    jdk_home: Path
    java: Path
    javac: Path
    kotlin_command: tuple[str, ...]
    compiler_classpath: tuple[Path, ...]
    compose_plugin: Path
    serialization_plugin: Path
    ksp_classpath: tuple[Path, ...]
    processor_classpath: tuple[Path, ...]

    @property
    def ksp_runtime_classpath(self) -> tuple[Path, ...]:
        return self.ksp_classpath

    @property
    def compiler_inputs(self) -> tuple[Path, ...]:
        return (*self.compiler_classpath, self.compose_plugin, self.serialization_plugin)


def _version_major(value: str) -> int | None:
    match = re.match(r"(\d+)(?:\.(\d+))?", value)
    if not match:
        return None
    if match.group(1) == "1" and match.group(2):
        return int(match.group(2))
    return int(match.group(1))


def _tool_major(executable: Path) -> int:
    try:
        completed = subprocess.run(
            [str(executable), "-version"], stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True, timeout=15,
        )
    except (OSError, subprocess.SubprocessError) as error:
        raise SourceToolchainError(f"Cannot execute {executable}: {error}") from error
    output = completed.stdout or ""
    if completed.returncode:
        raise SourceToolchainError(f"{executable} -version failed: {output.strip()}")
    match = re.search(r'version\s+"([^"]+)"', output)
    if match is None:
        match = re.search(r"\bjavac\s+([^\s]+)", output)
    major = _version_major(match.group(1)) if match else None
    if major != 17:
        detail = output.strip().splitlines()[0] if output.strip() else "unrecognized version output"
        raise SourceToolchainError(f"JDK 17 is required; {executable} reports: {detail}")
    return major


def _validate_jdk17(home: Path) -> Jdk17:
    try:
        home = home.expanduser().resolve(strict=True)
    except (OSError, RuntimeError) as error:
        raise SourceToolchainError(f"JDK home does not exist: {home}") from error
    if not home.is_dir():
        raise SourceToolchainError(f"JDK home is not a directory: {home}")
    java = home / "bin" / ("java.exe" if os.name == "nt" else "java")
    javac = home / "bin" / ("javac.exe" if os.name == "nt" else "javac")
    for executable in (java, javac):
        if not executable.is_file() or not os.access(executable, os.X_OK):
            raise SourceToolchainError(f"JDK 17 executable is missing: {executable}")
    _tool_major(java)
    _tool_major(javac)
    return Jdk17(home, java, javac)


def find_jdk17(jdk_home: str | Path | None = None, *, environ=None) -> Jdk17:
    """Locate JDK 17 without accidentally accepting the host's default Java version."""
    environment = os.environ if environ is None else environ
    explicit = jdk_home if jdk_home is not None else environment.get("JAVA_HOME")
    if explicit:
        return _validate_jdk17(Path(explicit))

    candidates = []
    jvm_root = Path("/usr/lib/jvm")
    if jvm_root.is_dir():
        candidates.extend(sorted(jvm_root.glob("java-17-openjdk-*")))
        candidates.extend(sorted(jvm_root.glob("java-1.17.0-openjdk-*")))
        candidates.append(jvm_root / "openjdk-17")
    javac = shutil.which("javac", path=environment.get("PATH"))
    if javac:
        candidates.append(Path(javac).resolve().parent.parent)
    candidates.extend(sorted(Path("/Library/Java/JavaVirtualMachines").glob("*/Contents/Home")))

    errors = []
    seen = set()
    for candidate in candidates:
        try:
            resolved = candidate.resolve(strict=True)
        except (OSError, RuntimeError):
            continue
        if resolved in seen:
            continue
        seen.add(resolved)
        try:
            return _validate_jdk17(resolved)
        except SourceToolchainError as error:
            errors.append(str(error))
    detail = f": {'; '.join(errors)}" if errors else ""
    raise SourceToolchainError(f"Cannot locate a JDK 17 with java and javac{detail}")


def _lock_directory(config: dict, lock_dir: str | Path | None) -> Path:
    if lock_dir is not None:
        return Path(lock_dir).expanduser().resolve()
    config_path = config.get("_config_path")
    return Path(config_path).resolve().parent if config_path else _PROJECT_ROOT


def _resolve(lock_path: Path, roots, repositories, cache_dir: Path, *, offline: bool,
             refresh: bool, expected_sha256=None, platform_type: str) -> dependencies.Resolution:
    options = {
        "coordinates": roots,
        "repositories": repositories,
        "cache_dir": cache_dir,
        "offline": offline,
        "expected_sha256": expected_sha256 or {},
        "refresh_lock": refresh,
        "usage": "java-runtime",
        "platform_type": platform_type,
        "pom_policy": "gradle",
        "prefer_cache": True,
        "allow_capabilities": True,
    }
    if not offline:
        return dependencies.resolve_dependencies(lock_file=lock_path, **options)
    try:
        with tempfile.TemporaryDirectory(prefix="bm-source-toolchain-lock-") as temporary:
            replay_lock = Path(temporary) / lock_path.name
            shutil.copyfile(lock_path, replay_lock)
            return dependencies.resolve_dependencies(lock_file=replay_lock, **options)
    except OSError as error:
        raise SourceToolchainError(f"Cannot replay lock {lock_path}: {error}") from error


def _one_artifact(resolution: dependencies.Resolution, coordinate: str) -> dependencies.Artifact:
    matches = [artifact for artifact in resolution.artifacts
               if artifact.coordinate.notation == coordinate]
    if len(matches) != 1:
        raise SourceToolchainError(f"Compiler lock must contain exactly one {coordinate}")
    artifact = matches[0]
    if artifact.coordinate.type not in ("", "jar") or not artifact.path.is_file():
        raise SourceToolchainError(f"Compiler artifact is not an available JAR: {coordinate}")
    return artifact


def _validate_config(config: dict) -> tuple[list[str], list[str], list[str], dict[str, str], list[str]]:
    if not isinstance(config, dict):
        raise SourceToolchainError("AiCode source config must be an object")
    if config.get("kotlin_version") != KOTLIN_VERSION or config.get("ksp_version") != KSP_VERSION:
        raise SourceToolchainError(
            f"AiCode source toolchain requires Kotlin {KOTLIN_VERSION} and KSP {KSP_VERSION}")
    if config.get("jvm_target") != "17":
        raise SourceToolchainError("AiCode source toolchain requires JVM target 17")
    toolchain = config.get("toolchain")
    if not isinstance(toolchain, dict) or toolchain.get("jdk_major") != 17:
        raise SourceToolchainError("AiCode source toolchain requires JDK 17")

    expected = {}
    compiler_roots = []
    for field, group_artifact in _COMPILER_ARTIFACTS.items():
        specification = toolchain.get(field)
        if not isinstance(specification, dict):
            raise SourceToolchainError(f"Missing toolchain.{field}")
        coordinate = f"{group_artifact}:{KOTLIN_VERSION}"
        if specification.get("coordinate") != coordinate:
            raise SourceToolchainError(
                f"toolchain.{field} must be pinned to {coordinate}, got {specification.get('coordinate')!r}")
        compiler_roots.append(coordinate)
        expected[coordinate] = specification.get("sha256", "")

    ksp_roots = config.get("ksp_runtime")
    if not isinstance(ksp_roots, list) or len(ksp_roots) != len(_KSP_ARTIFACTS):
        raise SourceToolchainError("KSP runtime must contain the three pinned artifacts")
    expected_ksp = sorted(f"{group_artifact}:{KSP_VERSION}" for group_artifact in _KSP_ARTIFACTS)
    if sorted(ksp_roots) != expected_ksp:
        raise SourceToolchainError(f"KSP runtime must be exactly {expected_ksp}")
    repositories = config.get("repositories")
    if not isinstance(repositories, list) or not repositories:
        raise SourceToolchainError("AiCode source config must declare Maven repositories")
    groups = dependencies.source_dependency_groups(config)
    processor_roots = sorted(set(groups["ksp_processors"] + groups["ksp_runtime"]))
    return repositories, compiler_roots, sorted(ksp_roots), expected, processor_roots


def resolve_processor_classpath(config: dict, cache_dir: str | Path, *,
                                processor_lock: str | Path | None = None,
                                lock_dir: str | Path | None = None) -> tuple[Path, ...]:
    """Read the existing processor lock through a temporary, strictly offline replay."""
    repositories, _, _, _, roots = _validate_config(config)
    directory = _lock_directory(config, lock_dir)
    lock_path = (Path(processor_lock).expanduser().resolve() if processor_lock is not None
                 else directory / "aicode_beta_processor.lock.json")
    resolution = _resolve(
        lock_path, roots, repositories, Path(cache_dir).expanduser().resolve(),
        offline=True, refresh=False, platform_type="jvm",
    )
    return tuple(artifact.path for artifact in resolution.artifacts)


def resolve_source_toolchain(config: dict, cache_dir: str | Path, *,
                             jdk_home: str | Path | None = None,
                             lock_dir: str | Path | None = None,
                             processor_lock: str | Path | None = None,
                             offline: bool = True, refresh: bool = False) -> SourceToolchain:
    """Replay compiler/KSP locks and return arguments accepted by the existing compile stages.

    ``offline=True`` never contacts a repository or rewrites any project lock. Set
    ``offline=False, refresh=True`` only when deliberately regenerating compiler and
    KSP runtime locks; the existing processor lock is still replayed read-only.
    """
    if offline and refresh:
        raise SourceToolchainError("Cannot refresh source toolchain locks in offline mode")
    repositories, compiler_roots, ksp_roots, expected, processor_roots = _validate_config(config)
    jdk = find_jdk17(jdk_home)
    cache = Path(cache_dir).expanduser().resolve()
    directory = _lock_directory(config, lock_dir)
    compiler_lock = directory / "aicode_beta_compiler.lock.json"
    ksp_lock = directory / "aicode_beta_ksp_runtime.lock.json"
    processor_path = (Path(processor_lock).expanduser().resolve() if processor_lock is not None
                      else directory / "aicode_beta_processor.lock.json")

    compiler = _resolve(
        compiler_lock, compiler_roots, repositories, cache, offline=offline,
        refresh=refresh, expected_sha256=expected, platform_type="jvm",
    )
    ksp = _resolve(
        ksp_lock, ksp_roots, repositories, cache, offline=offline,
        refresh=refresh, platform_type="androidJvm",
    )
    processor = _resolve(
        processor_path, processor_roots, repositories, cache,
        offline=True, refresh=False, platform_type="jvm",
    )
    artifacts = {
        field: _one_artifact(compiler, f"{group_artifact}:{KOTLIN_VERSION}")
        for field, group_artifact in _COMPILER_ARTIFACTS.items()
    }
    compiler_classpath = tuple(artifact.path for artifact in compiler.artifacts)
    ksp_classpath = tuple(artifact.path for artifact in ksp.artifacts)
    processor_classpath = tuple(artifact.path for artifact in processor.artifacts)
    for path in (*compiler_classpath, *ksp_classpath, *processor_classpath):
        if not path.is_file():
            raise SourceToolchainError(f"Toolchain classpath JAR is missing: {path}")
    command = (
        str(jdk.java), "-cp", os.pathsep.join(map(str, compiler_classpath)), KOTLIN_MAIN_CLASS,
    )
    return SourceToolchain(
        jdk_home=jdk.home,
        java=jdk.java,
        javac=jdk.javac,
        kotlin_command=command,
        compiler_classpath=compiler_classpath,
        compose_plugin=artifacts["compose_compiler"].path,
        serialization_plugin=artifacts["serialization_compiler"].path,
        ksp_classpath=ksp_classpath,
        processor_classpath=processor_classpath,
    )


__all__ = [
    "Jdk17",
    "KOTLIN_MAIN_CLASS",
    "KOTLIN_VERSION",
    "KSP_VERSION",
    "SourceToolchain",
    "SourceToolchainError",
    "find_jdk17",
    "resolve_processor_classpath",
    "resolve_source_toolchain",
]
