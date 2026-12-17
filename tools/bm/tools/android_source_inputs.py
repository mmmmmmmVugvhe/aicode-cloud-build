"""Collect package assets and JNI libraries from Android source trees."""

from __future__ import annotations

import hashlib
import os
from pathlib import Path
import json
import shutil
import tempfile


class SourceInputError(RuntimeError):
    """Android source packaging inputs are ambiguous or unsafe."""


def _tree(path: Path, label: str) -> Path:
    if path.is_symlink() or not path.is_dir():
        raise SourceInputError(f"{label} must be a regular directory: {path}")
    return path.resolve()


def _files(root: Path):
    for current, dirs, files in os.walk(root, followlinks=False):
        dirs.sort()
        base = Path(current)
        for name in (*dirs, *files):
            if (base / name).is_symlink():
                raise SourceInputError(f"Symbolic links are not supported in source inputs: {base / name}")
        for name in sorted(files):
            path = base / name
            if path.is_file():
                yield path


def _digest(path: Path) -> str:
    value = hashlib.sha256()
    with path.open("rb") as stream:
        while block := stream.read(1024 * 1024):
            value.update(block)
    return value.hexdigest()


def _overlay(source: Path, prefix: Path, origins: dict[str, tuple[str, str]],
             label: str, *, allow_override: bool = False) -> None:
    for item in _files(source):
        relative = (prefix / item.relative_to(source)).as_posix()
        digest = _digest(item)
        previous = origins.get(relative)
        if previous:
            if previous[1] == digest:
                continue
            if not allow_override:
                raise SourceInputError(
                    f"Conflicting package input {relative}: {previous[0]} vs {item}"
                )
        origins[relative] = (str(item), digest)


def _write_tree(target: Path, origins: dict[str, tuple[str, str]]) -> None:
    target.mkdir(parents=True)
    for relative, (source, _) in sorted(origins.items()):
        destination = target / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)


def _tree_matches(target: Path, expected: dict[str, str]) -> bool:
    if target.is_symlink() or not target.is_dir():
        return False
    actual = set()
    for current, dirs, files in os.walk(target, followlinks=False):
        base = Path(current)
        for name in (*dirs, *files):
            if (base / name).is_symlink():
                return False
        for name in files:
            path = base / name
            if path.is_file():
                actual.add(path.relative_to(target).as_posix())
    if actual != set(expected):
        return False
    return all(_digest(target / relative) == digest for relative, digest in expected.items())


def collect_android_source_inputs(root: str | Path, out: str | Path, *, variant: str,
                                  abi: str = "arm64-v8a", aars=()) -> dict[str, object]:
    """Stage assets and native libraries without reading build/intermediates.

    Input priority follows the project layout: dependency-free module assets, app main
    assets, selected container flavor assets and docs-site Markdown. Repeated identical
    paths are coalesced; conflicting bytes fail instead of depending on traversal order.
    """
    root = Path(root)
    if root.is_symlink() or not root.is_dir():
        raise SourceInputError(f"Android project root must be a regular directory: {root}")
    root = root.resolve()
    output = Path(out)
    if output.is_symlink():
        raise SourceInputError(f"Staged BM package input directory must not be a symbolic link: {output}")
    if output.exists() and not output.is_dir():
        raise SourceInputError(f"Staged BM package input path must be a directory: {output}")
    output = output.resolve()
    aar_roots = [Path(path).resolve() for path in aars]
    source_roots = [root / relative for relative in (
        "terminal-emulator/src/main/assets", "terminal-view/src/main/assets",
        "app/src/main/assets", "app/src/beta/assets", "app/src/_armAssets",
        "docs-site/docs", "terminal-emulator/src/main/jniLibs", "terminal-view/src/main/jniLibs",
        "app/src/main/jniLibs", "app/src/_armJniLibs",
    )] + aar_roots
    if any(output == source or output.is_relative_to(source) or source.is_relative_to(output)
           for source in source_roots):
        raise SourceInputError("Staged BM package input directory overlaps a source directory")
    assets = output / "assets"
    jni = output / "jniLibs"
    asset_origins: dict[str, tuple[str, str]] = {}
    for aar in aar_roots:
        directory = aar / "assets"
        if directory.is_dir():
            directory = _tree(directory, f"AAR assets: {aar}")
            _overlay(directory, Path(), asset_origins, f"AAR assets: {aar}")
    for relative, label in (
        ("terminal-emulator/src/main/assets", "terminal-emulator assets"),
        ("terminal-view/src/main/assets", "terminal-view assets"),
        ("app/src/main/assets", "app main assets"),
        ("app/src/beta/assets", "app beta assets"),
        ("app/src/_armAssets", "arm container assets"),
    ):
        directory = root / relative
        if directory.is_dir():
            directory = _tree(directory, label)
            _overlay(directory, Path(), asset_origins, label,
                     allow_override=label in {"app main assets", "app beta assets", "arm container assets"})

    docs = root / "docs-site/docs"
    if docs.is_dir():
        docs = _tree(docs, "AI documentation source")
        # The documentation tree preserves relative folders; its root is `assets/docs/`.
        for path in _files(docs):
            if path.suffix.lower() != ".md" or path.relative_to(docs).as_posix() == "index.md":
                continue
            relative = (Path("docs") / path.relative_to(docs)).as_posix()
            digest = _digest(path)
            previous = asset_origins.get(relative)
            if previous and previous[1] != digest:
                raise SourceInputError(f"Conflicting package input {relative}: {previous[0]} vs {path}")
            if not previous:
                asset_origins[relative] = (str(path), digest)

    native_origins: dict[str, tuple[str, str]] = {}
    for aar in aar_roots:
        selected = aar / "jni" / abi
        if selected.is_dir():
            selected = _tree(selected, f"AAR JNI: {aar}")
            _overlay(selected, Path(abi), native_origins, f"AAR JNI: {aar}")
    abi_roots = (
        ("terminal-emulator/src/main/jniLibs", "terminal-emulator JNI"),
        ("terminal-view/src/main/jniLibs", "terminal-view JNI"),
        ("app/src/main/jniLibs", "app main JNI"),
        ("app/src/_armJniLibs", "arm container JNI"),
    )
    for relative, label in abi_roots:
        directory = root / relative
        if not directory.is_dir():
            continue
        directory = _tree(directory, label)
        selected = directory / abi
        if not selected.is_dir():
            continue
        selected = _tree(selected, label)
        _overlay(selected, Path(abi), native_origins, label)

    manifest = {
        "schema": 2,
        "variant": variant,
        "abi": abi,
        "assets": {relative: value[1] for relative, value in sorted(asset_origins.items())},
        "jni": {relative: value[1] for relative, value in sorted(native_origins.items())},
    }
    state_file = output / "source-inputs.json"
    try:
        previous_state = json.loads(state_file.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        previous_state = {}
    reused = (previous_state == manifest and
              _tree_matches(assets, manifest["assets"]) and
              _tree_matches(jni, manifest["jni"]))
    if not reused:
        output.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix=f".{output.name}-inputs-", dir=output.parent) as temporary:
            staging = Path(temporary) / "staged"
            staging.mkdir()
            _write_tree(staging / "assets", asset_origins)
            _write_tree(staging / "jniLibs", native_origins)
            if (not _tree_matches(staging / "assets", manifest["assets"]) or
                    not _tree_matches(staging / "jniLibs", manifest["jni"])):
                raise SourceInputError("Source inputs changed while the staging tree was being written")
            (staging / "source-inputs.json").write_text(
                json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8")
            backup = output.parent / (output.name + ".previous")
            if backup.exists():
                shutil.rmtree(backup)
            if output.exists():
                output.replace(backup)
            try:
                staging.replace(output)
            except BaseException:
                if backup.exists() and not output.exists():
                    backup.replace(output)
                raise
            if backup.exists():
                shutil.rmtree(backup)

    return {
        "assets": str(assets),
        "jni_libs": str(jni),
        "asset_files": sorted(asset_origins),
        "jni_files": sorted(native_origins),
        "abi": abi,
        "variant": variant,
        "reused": reused,
        "aar_count": len(aar_roots),
    }
