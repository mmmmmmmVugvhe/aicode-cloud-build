"""Merge non-class resources from resolved runtime artifacts into a base JAR."""

from __future__ import annotations

import fnmatch
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import stat
import tempfile
import zipfile
import zlib
from collections.abc import Iterable
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from dependencies import Artifact


__all__ = ["JavaResourceError", "merge_java_resources"]

_FORMAT = "bm-java-resources"
_SCHEMA = 1
_TIMESTAMP = (1980, 1, 1, 0, 0, 0)
_SIGNATURE_SUFFIXES = (".SF", ".RSA", ".DSA", ".EC", ".MF")


class JavaResourceError(RuntimeError):
    """Java resource inputs are unsafe, ambiguous, unreadable, or unpublishable."""


def _artifact_label(artifact) -> str:
    coordinate = getattr(artifact, "coordinate", None)
    notation = getattr(coordinate, "notation", None)
    return str(notation or coordinate or "runtime artifact")


def _read_regular_file(path: Path, label: str) -> tuple[Path, bytes]:
    if path.is_symlink() or not path.is_file():
        raise JavaResourceError(f"{label} must be a regular file: {path}")
    resolved = path.resolve()
    try:
        return resolved, resolved.read_bytes()
    except OSError as error:
        raise JavaResourceError(f"Cannot read {label}: {path}: {error}") from error


def _safe_zip_name(name: str, origin: str, *, directory: bool = False) -> str:
    candidate = name[:-1] if directory and name.endswith("/") else name
    invalid = (
        not candidate
        or "\x00" in candidate
        or "\\" in candidate
        or candidate.startswith("/")
        or PurePosixPath(candidate).is_absolute()
    )
    parts = candidate.split("/") if candidate else []
    if (invalid or any(part in ("", ".", "..") for part in parts)
            or (parts and len(parts[0]) >= 2 and parts[0][0].isalpha() and parts[0][1] == ":")):
        raise JavaResourceError(f"Unsafe ZIP path {name!r} in {origin}")
    return "/".join(parts)


def _excludes(resource_excludes) -> tuple[str, ...]:
    if isinstance(resource_excludes, (str, bytes)):
        raise JavaResourceError("resource_excludes must be a sequence of glob strings")
    try:
        values = tuple(resource_excludes)
    except TypeError as error:
        raise JavaResourceError("resource_excludes must be a sequence of glob strings") from error
    result = set()
    for value in values:
        if not isinstance(value, str):
            raise JavaResourceError(f"resource exclusion must be a string: {value!r}")
        pattern = value[1:] if value.startswith("/") else value
        if not pattern or "\x00" in pattern or "\\" in pattern:
            raise JavaResourceError(f"Invalid resource exclusion: {value!r}")
        result.add(pattern)
    return tuple(sorted(result))


def _matches_exclude(name: str, patterns: tuple[str, ...]) -> bool:
    for pattern in patterns:
        if fnmatch.fnmatchcase(name, pattern):
            return True
        if pattern.startswith("**/") and fnmatch.fnmatchcase(name, pattern[3:]):
            return True
    return False


def _old_signature(name: str) -> bool:
    parts = PurePosixPath(name).parts
    if len(parts) != 2 or parts[0].upper() != "META-INF":
        return False
    basename = parts[1].upper()
    return basename.endswith(_SIGNATURE_SUFFIXES) or basename.startswith("SIG-")


def _skip(name: str, patterns: tuple[str, ...]) -> bool:
    upper = name.upper()
    return (name.lower().endswith((".class", ".kotlin_module")) or name.lower() == "about.html" or
            upper in {"LICENSE", ".API_DESCRIPTION"} or _old_signature(name) or
            upper.startswith(("META-INF/COM.ANDROID.TOOLS/", "META-INF/PROGUARD/", "META-INF/R8/",
                              "META-INF/MAVEN/", "OSGI-OPT/", "ORG/OSGI/", "ORG/SPRINGFRAMEWORK/",
                              "WIN/", "DARWIN/", "FREEBSD/", "LINUX/")) or
            _matches_exclude(name, patterns))


def _add(entries: dict[str, tuple[bytes, str]], name: str, data: bytes, origin: str,
         on_conflict: str) -> None:
    previous = entries.get(name)
    if previous is not None:
        if previous[0] != data and on_conflict == "fail":
            raise JavaResourceError(
                f"Conflicting Java resource {name!r}: {previous[1]} vs {origin}"
            )
        return
    entries[name] = (data, origin)


def _record(records: list[tuple[str, str, str, str]], artifact: str, kind: str,
            logical_name: str, data: bytes) -> None:
    records.append((artifact, kind, logical_name, hashlib.sha256(data).hexdigest()))


def _read_archive(path: Path, artifact: str, patterns: tuple[str, ...],
                  entries: dict[str, tuple[bytes, str]],
                  records: list[tuple[str, str, str, str]], protected: set[Path],
                  on_conflict: str) -> None:
    resolved, archive_bytes = _read_regular_file(path, f"Class JAR for {artifact}")
    protected.add(resolved)
    _record(records, artifact, "class-jar", "", archive_bytes)
    try:
        with zipfile.ZipFile(io.BytesIO(archive_bytes), "r") as archive:
            for index, info in enumerate(archive.infolist()):
                origin = f"{resolved}!entry-{index}:{info.filename}"
                name = _safe_zip_name(info.filename, origin, directory=info.is_dir())
                mode = info.external_attr >> 16
                if stat.S_ISLNK(mode):
                    raise JavaResourceError(f"Symbolic link ZIP entry is not allowed: {origin}")
                if info.is_dir() or _skip(name, patterns):
                    continue
                with archive.open(info, "r") as source:
                    data = source.read()
                _add(entries, name, data, origin, on_conflict)
    except JavaResourceError:
        raise
    except (OSError, EOFError, RuntimeError, NotImplementedError, zipfile.BadZipFile,
            zlib.error) as error:
        raise JavaResourceError(f"Cannot safely read class JAR {resolved}: {error}") from error


def _aar_root(artifact) -> Path:
    value = getattr(artifact, "aar_root", None)
    if value is None:
        raise JavaResourceError("AAR resource_paths require aar_root")
    root = Path(value)
    if root.is_symlink() or not root.is_dir():
        raise JavaResourceError(f"AAR root must be a regular directory: {root}")
    return root.resolve()


def _read_aar_resource(root: Path, value, artifact: str, patterns: tuple[str, ...],
                       entries: dict[str, tuple[bytes, str]],
                       records: list[tuple[str, str, str, str]], protected: set[Path],
                       on_conflict: str) -> None:
    candidate = Path(value)
    if not candidate.is_absolute():
        candidate = root / candidate
    if candidate.is_symlink() or not candidate.is_file():
        raise JavaResourceError(f"AAR resource must be a regular file: {candidate}")
    resolved = candidate.resolve()
    try:
        relative = resolved.relative_to(root)
    except ValueError as error:
        raise JavaResourceError(f"AAR resource escapes aar_root: {candidate}") from error
    if relative.parts and relative.parts[0] in {"res", "assets", "jni"}:
        return
    name = _safe_zip_name(relative.as_posix(), str(resolved))
    resolved, data = _read_regular_file(resolved, f"AAR resource for {artifact}")
    protected.add(resolved)
    _record(records, artifact, "aar-resource", name, data)
    if not _skip(name, patterns):
        _add(entries, name, data, str(resolved))


def _collect(artifacts, patterns: tuple[str, ...], on_conflict: str):
    entries: dict[str, tuple[bytes, str]] = {}
    records: list[tuple[str, str, str, str]] = []
    protected: set[Path] = set()
    for artifact in artifacts:
        label = _artifact_label(artifact)
        original_path = getattr(artifact, "path", None)
        if original_path is not None:
            protected.add(Path(original_path).resolve())
        class_jars = tuple(getattr(artifact, "class_jars", ()) or ())
        coordinate = getattr(artifact, "coordinate", None)
        artifact_type = getattr(coordinate, "type", "")
        if not class_jars and artifact_type != "aar":
            if original_path is None:
                raise JavaResourceError(f"Runtime artifact has no input JAR: {label}")
            class_jars = (original_path,)
        for value in class_jars:
            _read_archive(Path(value), label, patterns, entries, records, protected, on_conflict)
        resource_paths = tuple(getattr(artifact, "resource_paths", ()) or ())
        if resource_paths:
            root = _aar_root(artifact)
            for value in resource_paths:
                _read_aar_resource(root, value, label, patterns, entries, records, protected,
                                   on_conflict)
    fingerprint_payload = {
        "format": _FORMAT,
        "schema": _SCHEMA,
        "resource_excludes": list(patterns),
        "inputs": sorted(records),
    }
    encoded = json.dumps(fingerprint_payload, ensure_ascii=False, sort_keys=True,
                         separators=(",", ":")).encode("utf-8")
    return entries, hashlib.sha256(encoded).hexdigest(), protected


def _archive_bytes(entries: dict[str, tuple[bytes, str]], fingerprint: str) -> bytes:
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w", compression=zipfile.ZIP_DEFLATED,
                         compresslevel=9, allowZip64=True) as archive:
        for name in sorted(entries):
            info = zipfile.ZipInfo(name, date_time=_TIMESTAMP)
            info.create_system = 3
            info.external_attr = (stat.S_IFREG | 0o644) << 16
            info.internal_attr = 0
            info.extra = b""
            info.comment = b""
            archive.writestr(info, entries[name][0], compress_type=zipfile.ZIP_DEFLATED,
                             compresslevel=9)
        archive.comment = json.dumps({
            "format": _FORMAT,
            "schema": _SCHEMA,
            "input_sha256": fingerprint,
        }, sort_keys=True, separators=(",", ":")).encode("ascii")
    return stream.getvalue()


def _atomic_write(output: Path, data: bytes) -> None:
    temporary = None
    try:
        output.parent.mkdir(parents=True, exist_ok=True)
        descriptor, temporary_name = tempfile.mkstemp(prefix=f".{output.name}.",
                                                       suffix=".tmp", dir=output.parent)
        temporary = Path(temporary_name)
        with os.fdopen(descriptor, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, 0o644)
        if temporary.read_bytes() != data:
            raise JavaResourceError(f"Staged base JAR failed verification: {temporary}")
        os.replace(temporary, output)
    except JavaResourceError:
        raise
    except OSError as error:
        raise JavaResourceError(f"Cannot atomically publish base JAR {output}: {error}") from error
    finally:
        if temporary is not None:
            try:
                temporary.unlink(missing_ok=True)
            except OSError:
                pass


def merge_java_resources(artifacts: Iterable[Artifact], base_jar: str | Path,
                         resource_excludes: Iterable[str] = (), on_conflict: str = "first") -> dict[str, object]:
    """Merge runtime ``dependencies.Artifact`` resources into ``base_jar``.

    Ordinary JARs come from ``class_jars`` (or ``path`` as a compatibility fallback).
    AAR class JARs and other files in ``resource_paths`` are consumed directly; AAR
    ``res/``, ``assets/`` and ``jni/`` trees are left to their dedicated Android stages.
    Resource names are relative to ``aar_root``. Class files, module descriptors, old JAR
    signatures and configured glob exclusions are omitted. Exclusion globs use
    ``fnmatchcase`` semantics, match the normalized ZIP path, and may start with ``/``.

    Identical duplicate bytes coalesce. A same-name entry with different bytes raises
    ``JavaResourceError``. The returned dictionary contains ``base_jar``, ``entries``,
    ``entry_count``, ``fingerprint`` and ``reused``. No Gradle output is read.
    """
    if on_conflict not in {"first", "fail"}:
        raise JavaResourceError(f"Unsupported duplicate resource policy: {on_conflict!r}")
    patterns = _excludes(resource_excludes)
    output = Path(base_jar)
    if output.is_symlink():
        raise JavaResourceError(f"Base JAR must not be a symbolic link: {output}")
    if output.exists() and not output.is_file():
        raise JavaResourceError(f"Base JAR output must be a regular file: {output}")
    output_absolute = output.resolve()
    entries, fingerprint, protected = _collect(artifacts, patterns, on_conflict)
    if output_absolute in protected:
        raise JavaResourceError(f"Base JAR output overlaps an input artifact: {output}")
    expected = _archive_bytes(entries, fingerprint)
    try:
        current = output.read_bytes() if output.is_file() else None
    except OSError as error:
        raise JavaResourceError(f"Cannot inspect existing base JAR {output}: {error}") from error
    reused = current == expected
    if not reused:
        _atomic_write(output, expected)
    return {
        "base_jar": str(output),
        "entries": sorted(entries),
        "entry_count": len(entries),
        "fingerprint": fingerprint,
        "reused": reused,
        "on_conflict": on_conflict,
    }
