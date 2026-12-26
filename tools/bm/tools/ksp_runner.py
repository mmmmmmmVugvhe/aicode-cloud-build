#!/usr/bin/env python3
"""Run the KSP JVM CLI in an isolated Java process."""
from contextlib import contextmanager
from dataclasses import dataclass, field
import fcntl
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from typing import Mapping, Sequence

from tools.android_source_compile import compiler_jvm_args


KSP_MAIN_CLASS = "com.google.devtools.ksp.cmdline.KSPJvmMain"
_GENERATED_SOURCE_PARTS = {"build", ".gradle", "generated", "generated-sources", "ksp", "kapt"}


class KspRunnerError(RuntimeError):
    def __init__(self, message, *, command=(), returncode=None, stdout="", stderr=""):
        self.command = tuple(command)
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr
        self.diagnostics = "\n".join(part for part in (stdout, stderr) if part)
        detail = f"{message} (exit {returncode})" if returncode is not None else message
        if self.diagnostics:
            detail += "\n" + self.diagnostics
        super().__init__(detail)


class KspLockError(KspRunnerError):
    pass


@dataclass(frozen=True)
class KspRequest:
    project_base: Path
    output_dir: Path
    ksp_classpath: Sequence[Path]
    processor_classpath: Sequence[Path]
    source_roots: Sequence[Path]
    java_source_roots: Sequence[Path]
    libraries: Sequence[Path]
    jdk_home: Path
    module_name: str
    language_version: str
    api_version: str
    jvm_target: str
    processor_options: Mapping[str, str] = field(default_factory=dict)
    timeout: float | None = None


@dataclass(frozen=True)
class KspResult:
    output_dir: Path
    ksp_output_dir: Path
    caches_dir: Path
    class_output_dir: Path
    kotlin_output_dir: Path
    java_output_dir: Path
    resource_output_dir: Path
    command: tuple[str, ...]
    stdout: str
    stderr: str
    returncode: int


def _absolute(path: Path, label: str, *, strict: bool = True) -> Path:
    try:
        return Path(path).resolve(strict=strict)
    except (OSError, RuntimeError) as exc:
        raise KspRunnerError(f"{label} 路径无效: {path}") from exc


def _path_entries(values: Sequence[Path], label: str, *, allow_directories: bool) -> tuple[Path, ...]:
    if isinstance(values, (str, bytes, os.PathLike)):
        raise KspRunnerError(f"{label} 必须是路径序列")
    entries = tuple(_absolute(value, label) for value in values)
    for entry in entries:
        if not entry.is_file() and not (allow_directories and entry.is_dir()):
            raise KspRunnerError(f"{label} 必须是文件" if not allow_directories else f"{label} 必须是文件或目录: {entry}")
    return entries


def _source_roots(values: Sequence[Path], label: str, project_base: Path) -> tuple[Path, ...]:
    roots = _path_entries(values, label, allow_directories=True)
    for root in roots:
        if not root.is_dir():
            raise KspRunnerError(f"{label} 必须是目录: {root}")
        try:
            relative = root.relative_to(project_base)
        except ValueError as exc:
            raise KspRunnerError(f"{label} 必须位于 project_base 内: {root}") from exc
        if not relative.parts:
            raise KspRunnerError(f"{label} 不能是 project_base 本身: {root}")
        if any(part.lower() in _GENERATED_SOURCE_PARTS for part in relative.parts):
            raise KspRunnerError(f"{label} 不接受构建或预生成源码目录: {root}")
    return roots


def _validate_request(request: KspRequest):
    project_base = _absolute(request.project_base, "project_base")
    if not project_base.is_dir():
        raise KspRunnerError(f"project_base 必须是目录: {project_base}")

    jdk_home = _absolute(request.jdk_home, "jdk_home")
    if not jdk_home.is_dir():
        raise KspRunnerError(f"jdk_home 必须是目录: {jdk_home}")
    java = jdk_home / "bin" / "java"
    if not java.is_file() or not os.access(java, os.X_OK):
        java = jdk_home / "bin" / "java.exe"
    if not java.is_file() or not os.access(java, os.X_OK):
        raise KspRunnerError(f"jdk_home 中找不到可执行的 bin/java: {jdk_home}")

    ksp_classpath = _path_entries(request.ksp_classpath, "KSP runtime classpath", allow_directories=False)
    if not ksp_classpath:
        raise KspRunnerError("KSP runtime classpath 不能为空")
    processor_classpath = _path_entries(
        request.processor_classpath, "processor classpath", allow_directories=True)
    libraries = _path_entries(request.libraries, "compile classpath libraries", allow_directories=True)
    source_roots = _source_roots(request.source_roots, "source_roots", project_base)
    java_source_roots = _source_roots(request.java_source_roots, "java_source_roots", project_base)

    raw_output_dir = Path(os.path.abspath(os.fspath(request.output_dir)))
    if raw_output_dir.is_symlink():
        raise KspRunnerError(f"output_dir 不能是符号链接: {raw_output_dir}")
    output_dir = _absolute(raw_output_dir, "output_dir", strict=False)
    if output_dir == project_base or project_base in output_dir.parents:
        try:
            relative_output = output_dir.relative_to(project_base)
        except ValueError:
            relative_output = None
        allowed = relative_output is not None and relative_output.parts[:2] in {
            ("build", "bm"), ("build", "bm-source"),
        }
        if not allowed:
            raise KspRunnerError("output_dir 不能是 project_base 或其父目录")
    if output_dir.exists() and not output_dir.is_dir():
        raise KspRunnerError(f"output_dir 必须是普通目录: {output_dir}")
    input_paths = (
        *source_roots,
        *java_source_roots,
        *ksp_classpath,
        *processor_classpath,
        *libraries,
        jdk_home,
    )
    for path in input_paths:
        if path == output_dir or path in output_dir.parents or output_dir in path.parents:
            raise KspRunnerError(f"output_dir 与输入路径不能重叠: {path}")

    for label, value in (
        ("module_name", request.module_name),
        ("language_version", request.language_version),
        ("api_version", request.api_version),
        ("jvm_target", request.jvm_target),
    ):
        if not isinstance(value, str) or not value or "\0" in value:
            raise KspRunnerError(f"{label} 必须是非空字符串")

    if request.timeout is not None and request.timeout <= 0:
        raise KspRunnerError("timeout 必须大于 0")

    options = dict(request.processor_options)
    for key, value in options.items():
        if not isinstance(key, str) or not isinstance(value, str) or not key:
            raise KspRunnerError("processor option 的 key/value 必须是字符串，且 key 不能为空")
        if any(ch in key for ch in ("=", os.pathsep, "\0")):
            raise KspRunnerError(f"processor option key 含 CLI 不支持的分隔符: {key!r}")
        if any(ch in value for ch in (os.pathsep, "\0")) or "=" in value:
            raise KspRunnerError(f"processor option value 含 CLI 不支持的分隔符: {key!r}")

    for label, paths in (
        ("KSP runtime classpath", ksp_classpath),
        ("processor classpath", processor_classpath),
        ("compile classpath libraries", libraries),
        ("source_roots", source_roots),
        ("java_source_roots", java_source_roots),
    ):
        for path in paths:
            if os.pathsep in str(path):
                raise KspRunnerError(f"{label} 路径含 CLI 列表分隔符 {os.pathsep!r}: {path}")

    return {
        "project_base": project_base,
        "output_dir": output_dir,
        "ksp_classpath": ksp_classpath,
        "processor_classpath": processor_classpath,
        "source_roots": source_roots,
        "java_source_roots": java_source_roots,
        "libraries": libraries,
        "jdk_home": jdk_home,
        "java": java,
        "options": options,
    }


def _outputs(root: Path) -> dict[str, Path]:
    return {
        "output_dir": root,
        "ksp_output_dir": root / "ksp",
        "caches_dir": root / "caches",
        "class_output_dir": root / "classes",
        "kotlin_output_dir": root / "kotlin",
        "java_output_dir": root / "java",
        "resource_output_dir": root / "resources",
    }


def _build_command(request: KspRequest, validated: dict, output_root: Path) -> list[str]:
    outputs = _outputs(output_root)
    args = [
        str(validated["java"]),
        *compiler_jvm_args(),
        "-cp",
        os.pathsep.join(str(path) for path in validated["ksp_classpath"]),
        KSP_MAIN_CLASS,
    ]
    options = [
        ("java-source-roots", validated["java_source_roots"]),
        ("jdk-home", (validated["jdk_home"],)),
        ("jvm-target", (request.jvm_target,)),
        ("module-name", (request.module_name,)),
        ("source-roots", validated["source_roots"]),
        ("libraries", validated["libraries"]),
        ("project-base-dir", (validated["project_base"],)),
        ("output-base-dir", (outputs["ksp_output_dir"],)),
        ("caches-dir", (outputs["caches_dir"],)),
        ("class-output-dir", (outputs["class_output_dir"],)),
        ("kotlin-output-dir", (outputs["kotlin_output_dir"],)),
        ("java-output-dir", (outputs["java_output_dir"],)),
        ("resource-output-dir", (outputs["resource_output_dir"],)),
        ("language-version", (request.language_version,)),
        ("api-version", (request.api_version,)),
    ]
    for name, values in options:
        if values or name == "source-roots":
            args.append(f"-{name}=" + os.pathsep.join(str(value) for value in values))
    if validated["options"]:
        encoded = os.pathsep.join(
            f"{key}={value}" for key, value in sorted(validated["options"].items()))
        args.append(f"-processor-options={encoded}")
    if validated["processor_classpath"]:
        args.append(os.pathsep.join(str(path) for path in validated["processor_classpath"]))
    return args


def _output_lock_path(output_dir: Path) -> Path:
    key = hashlib.sha256(os.fsencode(output_dir)).hexdigest()
    return Path(tempfile.gettempdir()) / "bm-ksp-locks" / f"{key}.lock"


@contextmanager
def _output_lock(output_dir: Path):
    lock_path = _output_lock_path(output_dir)
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o666)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise KspLockError(f"该 KSP 输出目录已有任务运行: {output_dir}") from exc
        yield
    finally:
        try:
            fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)


def _publish(stage: Path, output_dir: Path) -> None:
    backup = None
    if output_dir.exists():
        backup = Path(tempfile.mkdtemp(prefix=f".{output_dir.name}.previous-", dir=output_dir.parent))
        backup.rmdir()
        os.replace(output_dir, backup)
    try:
        os.replace(stage, output_dir)
    except OSError:
        if backup is not None:
            os.replace(backup, output_dir)
        raise
    if backup is not None:
        shutil.rmtree(backup)


def _as_text(value) -> str:
    if isinstance(value, bytes):
        return value.decode("utf-8", errors="replace")
    return value or ""


def run_ksp(request: KspRequest) -> KspResult:
    """Run processors and atomically publish their isolated output tree.

    Source roots are project source directories only. Generated KSP sources are
    returned separately for the later Kotlin/Java compiler step.
    """
    validated = _validate_request(request)
    output_dir = validated["output_dir"]
    output_dir.parent.mkdir(parents=True, exist_ok=True)

    with _output_lock(output_dir):
        stage = Path(tempfile.mkdtemp(prefix=f".{output_dir.name}.stage-", dir=output_dir.parent))
        try:
            staged_outputs = _outputs(stage)
            for path in staged_outputs.values():
                path.mkdir(parents=True, exist_ok=True)
            command = _build_command(request, validated, stage)
            try:
                completed = subprocess.run(
                    command,
                    cwd=str(validated["project_base"]),
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=request.timeout,
                )
            except subprocess.TimeoutExpired as exc:
                raise KspRunnerError(
                    "KSP CLI 超时",
                    command=command,
                    stdout=_as_text(exc.stdout),
                    stderr=_as_text(exc.stderr),
                ) from exc
            except OSError as exc:
                raise KspRunnerError(
                    f"无法启动 KSP CLI: {exc}", command=command) from exc

            stdout = _as_text(completed.stdout)
            stderr = _as_text(completed.stderr)
            if completed.returncode != 0:
                raise KspRunnerError(
                    "KSP CLI 失败",
                    command=command,
                    returncode=completed.returncode,
                    stdout=stdout,
                    stderr=stderr,
                )

            _publish(stage, output_dir)
            published = _outputs(output_dir)
            return KspResult(
                **published,
                command=tuple(command),
                stdout=stdout,
                stderr=stderr,
                returncode=completed.returncode,
            )
        finally:
            if stage.exists():
                shutil.rmtree(stage)
