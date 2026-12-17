"""Compile Android Kotlin/Java modules from source into isolated class directories."""

from __future__ import annotations

import atexit
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from typing import Sequence


class SourceCompileError(RuntimeError):
    """A source module failed validation or compilation."""


_DAEMON_CLIENTS = {}


def _detach_daemon_handles():
    for _, client in _DAEMON_CLIENTS.values():
        if client.proc is not None and client.proc.returncode is None:
            client.proc.returncode = 0
        client.proc = None
        client.sock = None


# daemon 必须跨构建存活；退出时只释放本地句柄，不终止实际编译服务。
atexit.register(_detach_daemon_handles)


def _source_files(roots: Sequence[str | Path], suffixes: set[str]) -> list[Path]:
    files = []
    for value in roots:
        root = Path(value)
        if root.is_symlink() or not root.is_dir():
            raise SourceCompileError(f"Source root must be a regular directory: {root}")
        for current, dirs, names in os.walk(root, followlinks=False):
            dirs.sort()
            base = Path(current)
            for name in list(dirs) + names:
                candidate = base / name
                if candidate.is_symlink():
                    raise SourceCompileError(f"Symbolic links are not supported in source roots: {candidate}")
            files.extend((base / name).resolve() for name in names if Path(name).suffix.lower() in suffixes)
    return sorted(set(files))


def _input_digest(files: Sequence[Path], dependencies: Sequence[Path], *, command: Sequence[str],
                  options: dict[str, object]) -> str:
    digest = hashlib.sha256(json.dumps({"command": list(map(str, command)), "options": options},
                                       sort_keys=True, separators=(",", ":")).encode())
    for path in sorted(set(files) | set(dependencies)):
        if path.is_dir():
            for current, dirs, names in os.walk(path, followlinks=False):
                dirs.sort()
                for name in sorted(names):
                    file = Path(current) / name
                    if file.is_symlink():
                        raise SourceCompileError(f"Symbolic-link classpath input: {file}")
                    _hash_file(digest, file, path)
        elif path.is_file() and not path.is_symlink():
            _hash_file(digest, path, path.parent)
        else:
            raise SourceCompileError(f"Missing classpath input: {path}")
    return digest.hexdigest()


def _hash_file(digest, file: Path, root: Path) -> None:
    digest.update(str(root.resolve()).encode() + b"\0")
    digest.update(file.relative_to(root).as_posix().encode() + b"\0")
    with file.open("rb") as source:
        while block := source.read(1024 * 1024):
            digest.update(block)


def _directory_has_classes(path: Path) -> bool:
    return any(path.rglob("*.class"))


def _compile_java(command: Sequence[str], files: Sequence[Path], classpath: Sequence[Path],
                  output: Path, *, label: str) -> None:
    if not files:
        return
    cp = os.pathsep.join(map(str, classpath))
    argv = [*map(str, command), "-encoding", "UTF-8", "-source", "17", "-target", "17",
            "-classpath", cp, "-d", str(output), *map(str, files)]
    result = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if result.returncode:
        raise SourceCompileError(f"{label} failed (exit {result.returncode})\n{result.stdout[-12000:]}")


def _digest(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while block := stream.read(1024 * 1024):
            digest.update(block)
    return digest.hexdigest()


def _file_manifest(files: Sequence[Path]) -> dict[str, str]:
    return {str(path.resolve()): _digest(path) for path in files}


def _tree_manifest(root: Path) -> dict[str, str]:
    if root.is_symlink() or not root.is_dir():
        return {}
    result = {}
    for current, dirs, files in os.walk(root, followlinks=False):
        dirs.sort()
        base = Path(current)
        for name in (*dirs, *files):
            if (base / name).is_symlink():
                raise SourceCompileError(f"Symbolic links are not supported in class output: {base / name}")
        for name in sorted(files):
            path = base / name
            if path.is_file():
                result[path.relative_to(root).as_posix()] = _digest(path)
    return result


def _kotlin_backend_threads() -> str:
    override = os.environ.get("BM_COMPILER_THREADS")
    if override is not None:
        if not override.isdigit() or int(override) < 1:
            raise SourceCompileError("BM_COMPILER_THREADS must be a positive integer")
        return override
    return str(max(1, min(8, os.cpu_count() or 1)))


def _invoke_kotlin(command: Sequence[str], args: Sequence[str], *, cwd: Path,
                   daemon_workdir: Path, use_daemon: bool) -> tuple[int, str, str]:
    entries = list(map(str, command))
    classpath_index = next((index for index, value in enumerate(entries)
                            if value in {"-cp", "-classpath"}), -1)
    compiler_classpath = (entries[classpath_index + 1].split(os.pathsep)
                          if classpath_index >= 0 else [])
    can_use_daemon = (use_daemon and compiler_classpath and
                      entries[-1:] == ["org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"])
    if can_use_daemon:
        from bm import KotlinDaemon
        daemon_workdir.mkdir(parents=True, exist_ok=True)
        signature = (entries[0], tuple(compiler_classpath), tuple(entries[1:classpath_index]))
        key = str(daemon_workdir.resolve())
        cached = _DAEMON_CLIENTS.get(key)
        if cached is not None and cached[0] != signature:
            cached[1].stop()
            cached = None
        if cached is None:
            client = KotlinDaemon({
                "java": entries[0],
                "classpath": compiler_classpath,
                "jvm_args": entries[1:classpath_index],
            }, workdir=daemon_workdir)
            # 进程要在多次源码构建间常驻，客户端句柄也必须存活，避免 Popen 被回收。
            _DAEMON_CLIENTS[key] = (signature, client)
        else:
            client = cached[1]
        try:
            client.ensure()
            code, output = client.compile(args, cwd)
            return code, output, "daemon"
        except Exception:
            pass
    result = subprocess.run([*entries, *args], cwd=cwd, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True)
    return result.returncode, result.stdout or "", "process"


def compile_android_module(*, name: str, kotlin_roots: Sequence[str | Path],
                           java_roots: Sequence[str | Path], generated_java_roots: Sequence[str | Path] = (),
                           generated_kotlin_roots: Sequence[str | Path] = (),
                           classpath: Sequence[str | Path], kotlin_command: Sequence[str],
                           javac: str | Path, output: str | Path, compose_plugin: str | Path | None = None,
                           serialization_plugin: str | Path | None = None,
                           compiler_inputs: Sequence[str | Path] = (), jvm_target: str = "17",
                           force: bool = False, use_daemon: bool = True) -> dict[str, object]:
    """Compile source roots, using KSP-generated roots as source only, never as a cache input.

    Kotlin receives Java source roots for symbol resolution; javac then compiles those Java
    files against the newly-produced Kotlin output. Work is staged and an existing module
    output is replaced only after both compiler stages succeed.
    """
    if not name or any(char in name for char in ("/", "\\", "\0")):
        raise SourceCompileError(f"Invalid module name: {name!r}")
    source_roots = [Path(path).resolve() for path in
                    [*kotlin_roots, *java_roots, *generated_java_roots, *generated_kotlin_roots]]
    if jvm_target != "17":
        raise SourceCompileError(f"Only the locked AiCode JVM target 17 is supported: {jvm_target}")
    kotlin_sources = _source_files([*kotlin_roots, *generated_kotlin_roots], {".kt"})
    java_sources = _source_files(java_roots, {".java"})
    generated_java_sources = _source_files(generated_java_roots, {".java"}) if generated_java_roots else []
    for source_root in [*generated_java_roots, *generated_kotlin_roots]:
        parts = Path(source_root).parts
        if "build" in parts:
            index = parts.index("build")
            if index + 1 >= len(parts) or parts[index + 1] not in {"bm", "bm-source"}:
                raise SourceCompileError(f"Generated sources under Gradle build outputs are forbidden: {source_root}")
    if not kotlin_sources and not java_sources and not generated_java_sources:
        raise SourceCompileError(f"Module {name} has no Kotlin or Java source inputs")
    dependencies = tuple(Path(path).resolve() for path in classpath)
    for dependency in dependencies:
        if not dependency.exists():
            raise SourceCompileError(f"Module {name} has missing classpath input: {dependency}")
    compiler = tuple(map(str, kotlin_command))
    if not compiler:
        raise SourceCompileError("Kotlin compiler command must not be empty")
    java = Path(javac).resolve()
    if not java.is_file() or not os.access(java, os.X_OK):
        raise SourceCompileError(f"javac is not executable: {javac}")
    compiler_entries = list(compiler)
    compiler_classpath = []
    for flag in ("-cp", "-classpath"):
        if flag in compiler_entries:
            index = compiler_entries.index(flag)
            if index + 1 < len(compiler_entries):
                compiler_classpath.extend(compiler_entries[index + 1].split(os.pathsep))
                break
    compiler_paths = []
    compiler_binaries = []
    if Path(compiler_entries[0]).is_file():
        compiler_binaries.append(Path(compiler_entries[0]).resolve())
    if java not in compiler_binaries:
        compiler_binaries.append(java)
    for value in [*compiler_entries, *compiler_classpath, *compiler_inputs]:
        path = Path(value)
        if path.is_file() and path.suffix.lower() == ".jar":
            compiler_paths.append(path.resolve())
        elif value in compiler_inputs:
            raise SourceCompileError(f"Missing Kotlin compiler input: {value}")
    compiler_paths = list(dict.fromkeys(compiler_paths))
    compiler_binaries = list(dict.fromkeys(compiler_binaries))
    compiler_jars = [path for path in compiler_paths if path.name.startswith("kotlin-compiler-embeddable-")]
    if len(compiler_jars) != 1 or not compiler_jars[0].name.endswith("2.2.21.jar"):
        raise SourceCompileError("AiCode source build requires exactly Kotlin compiler 2.2.21")
    plugins = []
    plugin_inputs = []
    for label, value in (("Compose", compose_plugin), ("Serialization", serialization_plugin)):
        if value is None:
            continue
        plugin = Path(value).resolve()
        if not plugin.is_file() or plugin.is_symlink():
            raise SourceCompileError(f"{label} compiler plugin is missing: {value}")
        plugins.extend(("-Xplugin=" + str(plugin),))
        plugin_inputs.append(plugin)

    raw_output = Path(os.path.abspath(os.fspath(output)))
    if raw_output.is_symlink():
        raise SourceCompileError(f"Module output must not be a symbolic link: {raw_output}")
    output = raw_output.resolve()
    protected_inputs = [*source_roots, *dependencies, *compiler_paths,
                        *compiler_binaries, *plugin_inputs]
    if any(output == path or output.is_relative_to(path) or path.is_relative_to(output)
           for path in protected_inputs):
        raise SourceCompileError(f"Module output overlaps a source or toolchain input: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    state_file = output.parent / (output.name + ".source-state.json")
    try:
        previous = json.loads(state_file.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        previous = {}

    kotlin_manifest = _file_manifest(kotlin_sources)
    java_manifest = _file_manifest([*java_sources, *generated_java_sources])
    backend_threads = _kotlin_backend_threads() if kotlin_sources else ""
    environment_options = {
        "module": name,
        "jvm_target": jvm_target,
        "backend_threads": backend_threads,
        "plugins": plugins,
        "compiler_inputs": [str(path) for path in compiler_paths],
        "compiler_binaries": [str(path) for path in compiler_binaries],
    }
    environment = _input_digest(
        [*plugin_inputs, *compiler_paths, *compiler_binaries], dependencies,
        command=compiler, options=environment_options,
    )
    fingerprint_payload = json.dumps({
        "environment": environment,
        "kotlin_files": kotlin_manifest,
        "java_files": java_manifest,
    }, sort_keys=True, separators=(",", ":")).encode()
    fingerprint = hashlib.sha256(fingerprint_payload).hexdigest()
    expected_outputs = previous.get("outputs") or {}
    cached = (not force and previous.get("schema") == 3 and
              previous.get("fingerprint") == fingerprint and expected_outputs and
              _tree_manifest(output) == expected_outputs)
    if cached:
        return {
            "name": name, "classes": str(output), "fingerprint": fingerprint,
            "compiled": False, "kotlin_mode": "unchanged", "kotlin_compiled": 0,
            "kotlin_total": len(kotlin_sources), "java_compiled": 0,
            "kotlin_sources": len(kotlin_sources), "java_sources": len(java_sources),
            "generated_java_sources": len(generated_java_sources),
        }

    daemon_workdir = output.parent / (output.name + "-daemon")
    java_inputs = [*java_sources, *generated_java_sources]
    with tempfile.TemporaryDirectory(prefix=f".{name}-compile-", dir=output.parent) as temporary:
        staging = Path(temporary) / "classes"
        staging.mkdir()
        backend = "not-required"
        if kotlin_sources:
            args = [
                "-classpath", os.pathsep.join(map(str, [*dependencies, staging])),
                "-d", str(staging),
                "-jvm-target", jvm_target,
                "-Xbackend-threads=" + backend_threads,
                "-no-stdlib", "-no-reflect",
                *plugins,
            ]
            resolved_java_roots = [Path(path).resolve() for path in [*java_roots, *generated_java_roots]
                                   if Path(path).is_dir()]
            args.extend("-Xjava-source-roots=" + str(path) for path in resolved_java_roots)
            code, diagnostics, backend = _invoke_kotlin(
                compiler, [*args, *map(str, kotlin_sources)], cwd=output.parent,
                daemon_workdir=daemon_workdir, use_daemon=use_daemon,
            )
            if code:
                raise SourceCompileError(
                    f"Kotlin compilation failed for {name} (exit {code})\n{diagnostics[-16000:]}"
                )

        _compile_java([str(java)], java_inputs, [*dependencies, staging], staging,
                      label=f"Java compilation for {name}")
        if not _directory_has_classes(staging):
            raise SourceCompileError(f"Module {name} generated no class files")
        verified_kotlin = _source_files([*kotlin_roots, *generated_kotlin_roots], {".kt"})
        verified_java = _source_files(java_roots, {".java"})
        verified_generated_java = (_source_files(generated_java_roots, {".java"})
                                   if generated_java_roots else [])
        verified_java_inputs = [*verified_java, *verified_generated_java]
        if (verified_kotlin != kotlin_sources or verified_java_inputs != java_inputs or
                _file_manifest(verified_kotlin) != kotlin_manifest or
                _file_manifest(verified_java_inputs) != java_manifest):
            raise SourceCompileError(f"Module {name} source files changed during compilation")
        verified_environment = _input_digest(
            [*plugin_inputs, *compiler_paths, *compiler_binaries], dependencies,
            command=compiler, options=environment_options,
        )
        if verified_environment != environment:
            raise SourceCompileError(f"Module {name} compiler or classpath changed during compilation")
        state = {
            "schema": 3,
            "fingerprint": fingerprint,
            "environment": environment,
            "name": name,
            "kotlin_files": kotlin_manifest,
            "java_files": java_manifest,
            "outputs": _tree_manifest(staging),
        }
        pending_state = state_file.with_suffix(state_file.suffix + ".pending")
        pending_state.write_text(json.dumps(state, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        backup = output.parent / (output.name + ".previous")
        if backup.exists():
            shutil.rmtree(backup)
        if output.exists():
            output.replace(backup)
        try:
            staging.replace(output)
            pending_state.replace(state_file)
        except BaseException:
            if output.exists():
                shutil.rmtree(output)
            if backup.exists():
                backup.replace(output)
            pending_state.unlink(missing_ok=True)
            raise
        if backup.exists():
            shutil.rmtree(backup)
    return {
        "name": name, "classes": str(output), "fingerprint": fingerprint,
        "compiled": True, "kotlin_mode": "full",
        "kotlin_compiled": len(kotlin_sources), "kotlin_total": len(kotlin_sources),
        "java_compiled": len(java_inputs), "kotlin_backend": backend,
        "kotlin_sources": len(kotlin_sources), "java_sources": len(java_sources),
        "generated_java_sources": len(generated_java_sources),
    }
