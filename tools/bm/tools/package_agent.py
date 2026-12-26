"""Stream an existing Agent baseline into an isolated, unsigned APK."""

from contextlib import ExitStack
import copy
import hashlib
import os
from pathlib import Path
import re
import stat
import tempfile
import zipfile


_CHUNK = 1024 * 1024
_ABI = "arm64-v8a"
_DEX = re.compile(r"classes(?:([0-9]+))?\.dex\Z")


class AgentPackageError(ValueError):
    pass


class _Entry:
    def __init__(self, info, origin, archive=None, path=None):
        self.info = info
        self.origin = origin
        self.archive = archive
        self.path = path
        self.sha256 = None

    def open(self):
        return self.archive.open(self.info) if self.archive is not None else self.path.open("rb")


def _output_path(root, variant, output, *, source=False):
    allowed = root / ("build/bm-source" if source else "build/bm-agent") / variant
    candidate = Path(output)
    if not candidate.is_absolute():
        candidate = root / candidate
    resolved = candidate.resolve()
    if (candidate == allowed or not candidate.is_relative_to(allowed) or
            not resolved.is_relative_to(allowed) or resolved == allowed):
        raise AgentPackageError(f"APK output must be inside {allowed}")
    if any(path.is_symlink() for path in (candidate, *candidate.parents)):
        raise AgentPackageError("APK output must not traverse a symbolic link")
    if resolved.suffix.lower() != ".apk":
        raise AgentPackageError("APK output must have an .apk suffix")
    if resolved.exists() and not resolved.is_file():
        raise AgentPackageError("APK output is not a regular file")
    return resolved


def _required(path, directory=False):
    if path.is_symlink() or not (path.is_dir() if directory else path.is_file()):
        raise AgentPackageError(f"Missing or non-regular package input: {path}")
    return path


def _safe_name(info):
    name = info.filename
    parts = name.rstrip("/").split("/")
    if (not name or name != info.orig_filename or "\0" in name or "\\" in name or
            name.startswith("/") or any(part in ("", ".", "..") for part in parts) or
            ":" in parts[0]):
        raise AgentPackageError(f"Unsafe ZIP entry name: {name!r}")
    if stat.S_ISLNK(info.external_attr >> 16):
        raise AgentPackageError(f"Symbolic-link ZIP entry is not supported: {name}")
    if info.flag_bits & 1:
        raise AgentPackageError(f"Encrypted ZIP entry is not supported: {name}")
    if info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
        raise AgentPackageError(f"Unsupported APK compression type: {name}")
    return name


def _excluded(name):
    if name.startswith("lib/") and name != "lib/" and name.split("/")[1] != _ABI:
        return True
    if re.fullmatch(r"classes[^/]*\.dex", name, re.IGNORECASE):
        return True
    upper = name.upper()
    if not upper.startswith("META-INF/"):
        return False
    leaf = upper[len("META-INF/"):]
    return (leaf in ("MANIFEST.MF", "INDEX.LIST") or
            "/" not in leaf and (leaf.startswith("SIG-") or
                                  leaf.endswith((".SF", ".RSA", ".DSA", ".EC"))))


def _same_content(left, right):
    if left.info.file_size != right.info.file_size:
        return False
    with left.open() as first, right.open() as second:
        while True:
            block = first.read(_CHUNK)
            if block != second.read(_CHUNK):
                return False
            if not block:
                return True


def _add(entries, entry, *, supplied_dex=False):
    name = _safe_name(entry.info)
    if not supplied_dex and _excluded(name):
        return
    previous = entries.get(name)
    if previous is not None:
        if not _same_content(previous, entry):
            raise AgentPackageError(
                f"Conflicting APK entry {name}: {previous.origin} and {entry.origin}")
        return
    entries[name] = entry


def _tree_entries(directory, prefix):
    def unreadable(error):
        raise AgentPackageError(f"Cannot enumerate package input: {error}") from error

    for current, dirs, files in os.walk(directory, onerror=unreadable):
        dirs.sort()
        for name in dirs:
            if (Path(current) / name).is_symlink():
                raise AgentPackageError(f"Symbolic-link package input: {Path(current) / name}")
        for name in sorted(files):
            path = _required(Path(current) / name)
            info = zipfile.ZipInfo.from_file(path, prefix + path.relative_to(directory).as_posix())
            info.compress_type = zipfile.ZIP_STORED if prefix.startswith("lib/") else zipfile.ZIP_DEFLATED
            yield _Entry(info, str(path), path=path)


def _dex_entries(directory):
    found = {}
    for path in directory.iterdir():
        if path.suffix != ".dex":
            continue
        match = _DEX.fullmatch(path.name)
        number = 1 if match and match.group(1) is None else int(match.group(1)) if match else 0
        if number < 1 or path.name != ("classes.dex" if number == 1 else f"classes{number}.dex"):
            raise AgentPackageError(f"Invalid numbered DEX input: {path.name}")
        _required(path)
        found[number] = path
    if not found or sorted(found) != list(range(1, len(found) + 1)):
        raise AgentPackageError("DEX inputs must be consecutive classes.dex, classes2.dex, ...")
    entries = []
    for number in sorted(found):
        path = found[number]
        if path.stat().st_size == 0:
            raise AgentPackageError(f"Empty DEX input: {path}")
        info = zipfile.ZipInfo.from_file(path, path.name)
        info.compress_type = zipfile.ZIP_DEFLATED
        entries.append(_Entry(info, str(path), path=path))
    return entries


def _check_paths(entries):
    occupied = {name.rstrip("/"): entry for name, entry in entries.items()}
    if len(occupied) != len(entries):
        raise AgentPackageError("APK contains a file/directory name conflict")
    for name in occupied:
        parts = name.split("/")
        for index in range(1, len(parts)):
            parent = occupied.get("/".join(parts[:index]))
            if parent is not None and not parent.info.is_dir():
                raise AgentPackageError(f"APK file shadows a directory: {parent.info.filename}")


def _verify_package(path, entries):
    with zipfile.ZipFile(path) as archive:
        infos = archive.infolist()
        if len(infos) != len(entries) or [info.filename for info in infos] != list(entries):
            raise AgentPackageError("Packaged APK entry set disagrees with its inputs")
        for info in infos:
            entry = entries[info.filename]
            if info.file_size != entry.info.file_size or info.compress_type != entry.info.compress_type:
                raise AgentPackageError(f"Packaged APK entry metadata disagrees: {info.filename}")
            digest = hashlib.sha256()
            with archive.open(info) as source:
                while block := source.read(_CHUNK):
                    digest.update(block)
            if digest.hexdigest() != entry.sha256:
                raise AgentPackageError(f"Packaged APK content disagrees: {info.filename}")


def package_agent(root, variant, dex_dir, output):
    """Return unsigned_apk, entries, dex_files and dex_info for an isolated APK.

    Relative output and dex_dir paths are interpreted from root. Only armsoloBeta
    is supported by the current compiled baseline. ZIP metadata and compression
    are retained; identical duplicate entries keep the first source's metadata.
    Assets are deflated, arm64-v8a libraries and supplied DEX files are stored.
    This function neither signs, aligns nor validates DEX bytecode.
    """
    root = Path(root).resolve(strict=True)
    if not root.is_dir():
        raise AgentPackageError("Agent root is not a directory")
    if variant != "armsoloBeta":
        raise AgentPackageError("The compiled Agent package baseline supports armsoloBeta")
    output = _output_path(root, variant, output)
    dex_dir = Path(dex_dir)
    if not dex_dir.is_absolute():
        dex_dir = root / dex_dir
    _required(dex_dir, directory=True)
    if output.is_relative_to(dex_dir.resolve()):
        raise AgentPackageError("APK output must not be inside the DEX input directory")
    base = root / "app/build/intermediates"
    resources = _required(base / (
        f"linked_resources_binary_format/{variant}/processArmsoloBetaResources/"
        f"linked-resources-binary-format-{variant}.ap_"))
    java = _required(base / f"merged_java_res/{variant}/mergeArmsoloBetaJavaResource/base.jar")
    assets = _required(base / f"assets/{variant}/mergeArmsoloBetaAssets", directory=True)
    native = _required(base / f"merged_native_libs/{variant}/mergeArmsoloBetaNativeLibs/out/lib" / _ABI,
                       directory=True)
    dex_entries = _dex_entries(dex_dir)
    entries = {}
    with ExitStack() as stack:
        archives = [stack.enter_context(zipfile.ZipFile(path)) for path in (resources, java)]
        for archive, path in zip(archives, (resources, java)):
            for info in archive.infolist():
                _add(entries, _Entry(info, f"{path}!{info.filename}", archive=archive))
        for directory, prefix in ((assets, "assets/"), (native, f"lib/{_ABI}/")):
            for entry in _tree_entries(directory, prefix):
                _add(entries, entry)
        for entry in dex_entries:
            _add(entries, entry, supplied_dex=True)
        if not {"AndroidManifest.xml", "resources.arsc"}.issubset(entries):
            raise AgentPackageError("Resource baseline must contain AndroidManifest.xml and resources.arsc")
        _check_paths(entries)
        input_files = [resources, java, *(entry.path for entry in entries.values() if entry.path)]
        if output.exists() and any(os.path.samefile(output, path) for path in input_files):
            raise AgentPackageError("APK output aliases a package input")
        output.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix=".package-agent-", dir=output.parent) as temporary:
            staged = Path(temporary) / "unsigned.apk"
            with zipfile.ZipFile(staged, "w", allowZip64=True) as target:
                target.comment = archives[0].comment
                for entry in entries.values():
                    digest = hashlib.sha256()
                    with entry.open() as source, target.open(copy.copy(entry.info), "w") as destination:
                        while block := source.read(_CHUNK):
                            destination.write(block)
                            digest.update(block)
                    entry.sha256 = digest.hexdigest()
            _verify_package(staged, entries)
            os.replace(staged, output)
    return {"unsigned_apk": str(output), "variant": variant, "signed": False,
            "entries": len(entries), "dex_files": [entry.info.filename for entry in dex_entries],
            "dex_info": [{"name": entry.info.filename, "size": entry.info.file_size,
                          "sha256": entry.sha256} for entry in dex_entries]}


def _source_dex_entries(app_dir, desugar_dir=None):
    entries = _dex_entries(app_dir)
    if desugar_dir is not None:
        for entry in _dex_entries(desugar_dir):
            number = len(entries) + 1
            name = f"classes{number}.dex"
            info = zipfile.ZipInfo.from_file(entry.path, name)
            info.compress_type = zipfile.ZIP_DEFLATED
            entries.append(_Entry(info, str(entry.path), path=entry.path))
    return entries


def _source_input_path(root, value, *, directory=False):
    path = Path(value)
    if not path.is_absolute():
        path = root / path
    _required(path, directory=directory)
    return path.resolve()


def package_source(root, variant, dex_dir, output, *, resources_apk, java_resources,
                   assets_dir, native_dir, desugar_dir=None, resource_excludes=(), prepare_v1=False):
    root = Path(root).resolve(strict=True)
    if variant != "armsoloBeta":
        raise AgentPackageError("The source package contract supports armsoloBeta")
    output = _output_path(root, variant, output, source=True)
    dex_dir = _source_input_path(root, dex_dir, directory=True)
    desugar_dir = (_source_input_path(root, desugar_dir, directory=True)
                   if desugar_dir is not None else None)
    resources = _source_input_path(root, resources_apk)
    java = _source_input_path(root, java_resources)
    assets = _source_input_path(root, assets_dir, directory=True)
    native = _source_input_path(root, native_dir, directory=True)
    input_directories = [dex_dir, assets, native]
    if desugar_dir is not None:
        if desugar_dir == dex_dir:
            raise AgentPackageError("App and desugar DEX directories must differ")
        input_directories.append(desugar_dir)
    if any(output.is_relative_to(directory) for directory in input_directories):
        raise AgentPackageError("APK output must not be inside a source input directory")
    excluded = set(resource_excludes)
    dex_entries = _source_dex_entries(dex_dir, desugar_dir)
    entries = {}
    with ExitStack() as stack:
        archives = [stack.enter_context(zipfile.ZipFile(path)) for path in (resources, java)]
        for archive, path in zip(archives, (resources, java)):
            for info in archive.infolist():
                if info.filename not in excluded:
                    _add(entries, _Entry(info, f"{path}!{info.filename}", archive=archive))
        for entry in _tree_entries(assets, "assets/"):
            _add(entries, entry)
        arm64_found = False
        for entry in _tree_entries(native, "lib/"):
            parts = entry.info.filename.split("/")
            if len(parts) < 3 or parts[1] != _ABI:
                raise AgentPackageError(f"Non-arm64 native input in source package: {entry.info.filename}")
            if entry.info.filename.endswith(".so"):
                arm64_found = True
            _add(entries, entry)
        if not arm64_found:
            raise AgentPackageError("Source package requires an arm64-v8a native library")
        for entry in dex_entries:
            _add(entries, entry, supplied_dex=True)
        if not {"AndroidManifest.xml", "resources.arsc"}.issubset(entries):
            raise AgentPackageError("Source resources must contain AndroidManifest.xml and resources.arsc")
        _check_paths(entries)
        input_files = [resources, java, *(entry.path for entry in entries.values() if entry.path)]
        if output.exists() and any(os.path.samefile(output, path) for path in input_files):
            raise AgentPackageError("APK output aliases a package input")
        output.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix=".package-source-", dir=output.parent) as temporary:
            staged = Path(temporary) / "unsigned.apk"
            with zipfile.ZipFile(staged, "w", allowZip64=True) as target:
                if not prepare_v1:
                    target.comment = archives[0].comment
                for entry in entries.values():
                    if prepare_v1:
                        # Match bmsign's v1 ZIP headers on the first compression pass.
                        info = zipfile.ZipInfo(entry.info.filename, entry.info.date_time)
                        info.compress_type = entry.info.compress_type
                        info.external_attr = entry.info.external_attr
                        info.file_size = entry.info.file_size
                    else:
                        info = copy.copy(entry.info)
                    digest = hashlib.sha256()
                    with entry.open() as source, target.open(info, "w") as destination:
                        while block := source.read(_CHUNK):
                            destination.write(block)
                            digest.update(block)
                    entry.sha256 = digest.hexdigest()
            _verify_package(staged, entries)
            os.replace(staged, output)
    return {"unsigned_apk": str(output), "variant": variant, "signed": False,
            "source_mode": "source", "entries": len(entries),
            "dex_files": [entry.info.filename for entry in dex_entries],
            "dex_info": [{"name": entry.info.filename, "size": entry.info.file_size,
                          "sha256": entry.sha256} for entry in dex_entries]}
