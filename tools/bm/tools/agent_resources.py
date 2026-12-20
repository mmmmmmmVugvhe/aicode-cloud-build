"""使用源码资源与 Android 工具生成独立的 app resources.ap_。"""

from __future__ import annotations

import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from typing import Sequence
import xml.etree.ElementTree as ET


class ResourceBuildError(RuntimeError):
    """资源输入不合法，或 Android 工具未能生成资源产物。"""


def _regular_file(path: Path, label: str) -> Path:
    if path.is_symlink() or not path.is_file():
        raise ResourceBuildError(f"{label} 必须是普通文件：{path}")
    return path.resolve()


def _source_tree(path: Path, label: str, *, inspect_children: bool = False) -> Path:
    if path.is_symlink() or not path.is_dir():
        raise ResourceBuildError(f"{label} 必须是普通目录：{path}")
    if inspect_children:
        for current, dirs, files in os.walk(path, followlinks=False):
            base = Path(current)
            for name in (*dirs, *files):
                item = base / name
                if item.is_symlink():
                    raise ResourceBuildError(f"{label} 不允许符号链接：{item}")
    return path.resolve()


def _executable(path: str | Path, label: str) -> Path:
    resolved = Path(path).resolve()
    if not resolved.is_file() or not os.access(resolved, os.X_OK):
        raise ResourceBuildError(f"{label} 必须可执行：{path}")
    return resolved


def _manifest_contributes(path: Path) -> bool:
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as error:
        raise ResourceBuildError(f"无法解析清单：{path}: {error}") from error
    return bool(root.get("package") or len(root) or set(root.attrib) - {"xmlns:android"})


def _use_legacy_packaging(root: Path) -> bool:
    build = next((path for path in (root / "app/build.gradle.kts", root / "app/build.gradle")
                  if path.is_file()), None)
    if build is None:
        return False
    return bool(re.search(r"\buseLegacyPackaging\s*=\s*true\b", build.read_text(encoding="utf-8")))


def _inject_extract_native_libs(manifest: Path) -> None:
    text = manifest.read_text(encoding="utf-8")
    if "android:extractNativeLibs" in text:
        return
    match = re.search(r"<application\b", text)
    if match is None:
        return
    end = text.find(">", match.end())
    if end == -1:
        return
    insertion = '\n        android:extractNativeLibs="true"'
    if text[end - 1] == "/":
        text = text[:end - 1] + insertion + text[end - 1:]
    else:
        text = text[:end] + insertion + text[end:]
    manifest.write_text(text, encoding="utf-8")


def _namespace(root: Path, explicit: str | None) -> str:
    if explicit:
        value = explicit
    else:
        build_file = next((path for path in (root / "app/build.gradle.kts", root / "app/build.gradle")
                           if path.is_file()), None)
        if build_file is None:
            raise ResourceBuildError("必须显式配置 namespace；未找到 app/build.gradle[.kts]")
        match = re.search(r"\bnamespace\s*=\s*[\"']([^\"']+)[\"']",
                          build_file.read_text(encoding="utf-8"))
        if not match:
            raise ResourceBuildError("无法从 Android 配置源码解析 namespace")
        value = match.group(1)
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)*", value):
        raise ResourceBuildError(f"namespace 不合法：{value!r}")
    return value


def _merge_manifests(root: Path, out: Path, *, application_id: str, namespace: str,
                     version_code: int, version_name: str, min_sdk: int, target_sdk: int,
                     variant: str, aars: Sequence[Path], manifest_merger_classpath: Sequence[Path],
                     java: str | Path, manifest_libraries: Sequence[str | Path] = ()) -> Path:
    main = root / "app/src/main/AndroidManifest.xml"
    _regular_file(main, "主清单")
    if not manifest_merger_classpath:
        raise ResourceBuildError("必须提供固定版本的 Android Manifest Merger 及其运行时依赖")
    jars = [_regular_file(Path(path), "Manifest Merger classpath JAR")
            for path in manifest_merger_classpath]
    java = _executable(java, "Java 可执行文件")

    libraries: list[Path] = []
    if manifest_libraries:
        for item in manifest_libraries:
            manifest = Path(item)
            if manifest.is_file():
                checked = _regular_file(manifest, "依赖库 manifest")
                if _manifest_contributes(checked):
                    libraries.append(checked)
    else:
        for aar in aars:
            _source_tree(aar, "AAR 解压目录", inspect_children=True)
            manifest = aar / "AndroidManifest.xml"
            if manifest.is_file():
                checked = _regular_file(manifest, "AAR manifest")
                if _manifest_contributes(checked):
                    libraries.append(checked)
        for module in ("terminal-emulator", "terminal-view"):
            manifest = root / module / "src/main/AndroidManifest.xml"
            if manifest.is_file():
                checked = _regular_file(manifest, "Android library manifest")
                if _manifest_contributes(checked):
                    libraries.append(checked)

    java_root = out / "manifest-merger"
    classes = java_root / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    bridge = Path(__file__).with_name("BmManifestMerger.java").resolve()
    _regular_file(bridge, "bm Manifest Merger bridge")
    source_digest = hashlib.sha256(bridge.read_bytes()).hexdigest()
    stamp = classes / "source.sha256"
    class_file = classes / "BmManifestMerger.class"
    if not class_file.is_file() or not stamp.is_file() or stamp.read_text() != source_digest:
        classpath = os.pathsep.join(str(path) for path in jars)
        result = subprocess.run(
            [str(java.with_name("javac")), "-encoding", "UTF-8", "-classpath", classpath,
             "-d", str(classes), str(bridge)],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
        if result.returncode:
            raise ResourceBuildError(f"Manifest Merger bridge 编译失败：\n{result.stdout[-5000:]}")
        stamp.write_text(source_digest, encoding="ascii")

    merged = out / "AndroidManifest.xml"
    report = out / "manifest-merger-report.txt"
    properties = {
        "main": main,
        "namespace": namespace,
        "applicationId": application_id,
        "buildType": "release" if variant.lower().endswith(("release", "beta")) else "debug",
        "flavor": variant[:-(len("release") if variant.lower().endswith("release") else len("debug"))],
        "versionCode": str(int(version_code)),
        "versionName": version_name,
        "minSdk": str(int(min_sdk)),
        "targetSdk": str(int(target_sdk)),
        "output": merged,
        "report": report,
    }
    properties.update({f"library.{index}": path for index, path in enumerate(libraries)})
    overlays = []
    variant_lower = variant.lower()
    if "beta" in variant_lower:
        overlay = root / "app/src/beta/AndroidManifest.xml"
        if overlay.is_file():
            overlays.append(_regular_file(overlay, "Beta manifest overlay"))
    for index, path in enumerate(overlays):
        properties[f"overlay.{index}"] = path

    merged.unlink(missing_ok=True)
    report.unlink(missing_ok=True)
    config = java_root / "merge.properties"
    with config.open("w", encoding="ascii", newline="\n") as stream:
        for key, raw in properties.items():
            value = str(raw).encode("unicode_escape").decode("ascii")
            value = value.replace(" ", "\\ ")
            value = value.replace(":", "\\:").replace("=", "\\=").replace("#", "\\#").replace("!", "\\!")
            stream.write(f"{key}={value}\n")
    classpath = os.pathsep.join([str(classes), *(str(path) for path in jars)])
    try:
        result = subprocess.run(
            [str(java), "-cp", classpath, "BmManifestMerger", str(config)],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
    finally:
        config.unlink(missing_ok=True)
    if result.returncode:
        raise ResourceBuildError(f"Android Manifest Merger 失败：\n{result.stdout[-7000:]}")
    if not merged.is_file() or not report.is_file():
        raise ResourceBuildError("Android Manifest Merger 未生成清单与合并报告")
    if _use_legacy_packaging(root):
        _inject_extract_native_libs(merged)
    return merged


def _resource_roots(root: Path, variant: str,
                    generated_res_values: Sequence[str | Path] = ()) -> list[tuple[str, Path]]:
    modules = (
        ("terminal-emulator", root / "terminal-emulator/src/main/res"),
        ("terminal-view", root / "terminal-view/src/main/res"),
        ("app-main", root / "app/src/main/res"),
    )
    result = [(name, path) for name, path in modules if path.is_dir()]
    lower = variant.lower()
    if "beta" in lower:
        overlays = root / "app/src/beta/res"
        if overlays.is_dir():
            result.append(("app-beta", overlays))
    elif "release" not in lower:
        match = re.search(r"(debug|release)$", lower)
        if match and match.group(1) == "debug":
            debug = root / "app/src/debug/res"
            if debug.is_dir():
                result.append(("app-debug", debug))
    for index, extra in enumerate(generated_res_values):
        path = Path(extra)
        if path.is_dir():
            result.append((f"generated-{index}", path))
    return result


def _copy_library_r_classes(java_dir: Path, namespace: str, packages: Sequence[str]) -> list[Path]:
    source = java_dir / namespace.replace(".", "/") / "R.java"
    if not source.is_file():
        raise ResourceBuildError(f"aapt2 未生成主包 R.java：{source}")
    body = source.read_text(encoding="utf-8")
    marker = f"package {namespace};"
    if marker not in body:
        raise ResourceBuildError(f"aapt2 生成的 R.java package 与 namespace 不一致：{source}")
    result = [source]
    for package in sorted(set(packages) - {namespace}):
        destination = java_dir / package.replace(".", "/") / "R.java"
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(body.replace(marker, f"package {package};", 1), encoding="utf-8")
        result.append(destination)
    return result


def _write_build_config(java_dir: Path, namespace: str, application_id: str,
                        version_code: int, version_name: str, variant: str) -> Path:
    if any(char in version_name for char in '\"\\\\'):
        raise ResourceBuildError("versionName 含有不支持的 BuildConfig 字符")
    debug = "debug" in variant.lower()
    newline = chr(10)
    body = newline.join((
        f"package {namespace};",
        "",
        "public final class BuildConfig {",
        f"  public static final boolean DEBUG = {str(debug).lower()};",
        f'  public static final String APPLICATION_ID = "{application_id}";',
        f'  public static final String BUILD_TYPE = "{"debug" if debug else "release"}";',
        '  public static final String FLAVOR = "armsolo";',
        f"  public static final int VERSION_CODE = {int(version_code)};",
        f'  public static final String VERSION_NAME = "{version_name}";',
        "}",
        "",
    ))
    output = java_dir / namespace.replace(".", "/") / "BuildConfig.java"
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(body, encoding="utf-8")
    return output


def _compile(aapt2: Path, source: Path, archive: Path, label: str) -> None:
    archive.unlink(missing_ok=True)
    result = subprocess.run(
        [str(aapt2), "compile", "-o", str(archive), "--dir", str(source)],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    if result.returncode:
        raise ResourceBuildError(f"aapt2 compile ({label}) 失败：\n{result.stdout[-5000:]}")
    if not archive.is_file():
        raise ResourceBuildError(f"aapt2 compile ({label}) 没有生成 archive")


def build_resources(root: str | Path, out: str | Path, *, aapt2: str | Path,
                    android_jar: str | Path, aars: Sequence[str | Path],
                    manifest_merger_classpath: Sequence[str | Path],
                    java: str | Path,
                    version_code: int, version_name: str, application_id: str,
                    variant: str = "armsoloBeta", namespace: str | None = None,
                    min_sdk: int = 26, target_sdk: int = 28,
                    generated_res_values: Sequence[str | Path] = (),
                    manifest_libraries: Sequence[str | Path] = ()) -> dict[str, object]:
    """从源码清单和资源目录产出 linked.ap_ 与 aapt2 生成的全部 R.java 类。

    ``aars`` 按低到高优先级传入，且必须已由调用方安全解压。SDK 与工具版本由 BM
    配置锁定；本函数不访问 Gradle 缓存、build/、APK 或旧资源中间文件。
    """
    root = _source_tree(Path(root), "工程根目录")
    out = Path(out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    aapt2 = _executable(aapt2, "aapt2")
    android_jar = _regular_file(Path(android_jar), "android.jar").resolve()
    aars = tuple(Path(path) for path in aars)
    application_id = str(application_id)
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)*", application_id):
        raise ResourceBuildError(f"applicationId 不合法：{application_id!r}")
    if not version_name or any(ord(char) < 0x20 or char in '\"\\' for char in version_name):
        raise ResourceBuildError("versionName 含有非法 Manifest 字符")
    namespace = _namespace(root, namespace)

    merged_manifest = _merge_manifests(
        root, out, application_id=application_id, namespace=namespace,
        version_code=version_code, version_name=version_name,
        min_sdk=min_sdk, target_sdk=target_sdk, variant=variant, aars=aars,
        manifest_merger_classpath=tuple(Path(path) for path in manifest_merger_classpath), java=java,
        manifest_libraries=tuple(manifest_libraries),
    )
    flat_dir = out / "flat"
    if flat_dir.exists():
        shutil.rmtree(flat_dir)
    flat_dir.mkdir(parents=True)
    archives: list[Path] = []
    for index, aar in enumerate(aars):
        _source_tree(aar, "AAR 解压目录", inspect_children=True)
        resources = aar / "res"
        if resources.is_dir() and any(resources.iterdir()):
            _source_tree(resources, "AAR res", inspect_children=True)
            archive = flat_dir / f"aar-{index:04d}.zip"
            _compile(aapt2, resources, archive, f"AAR {aar}")
            archives.append(archive)
    for label, resources in _resource_roots(root, variant, generated_res_values):
        _source_tree(resources, f"资源目录 {label}", inspect_children=True)
        if not any(resources.iterdir()):
            continue
        archive = flat_dir / f"source-{len(archives):04d}-{label}.zip"
        _compile(aapt2, resources, archive, label)
        archives.append(archive)

    linked = out / "linked.ap_"
    linked.unlink(missing_ok=True)
    java_dir = out / "java"
    if java_dir.exists():
        shutil.rmtree(java_dir)
    java_dir.mkdir(parents=True)
    packages = {"com.termux.terminal", "com.termux.view"}
    for aar in aars:
        manifest = aar / "AndroidManifest.xml"
        if manifest.is_file():
            try:
                package = ET.parse(manifest).getroot().get("package")
            except (OSError, ET.ParseError) as error:
                raise ResourceBuildError(f"无法解析 AAR 清单：{manifest}: {error}") from error
            if package:
                packages.add(package)
    packages.discard(namespace)
    command = [
        str(aapt2), "link", "-o", str(linked), "-I", str(android_jar),
        "--manifest", str(merged_manifest), "--java", str(java_dir),
        "--custom-package", namespace,
        "--auto-add-overlay", "--replace-version",
        "--min-sdk-version", str(int(min_sdk)), "--target-sdk-version", str(int(target_sdk)),
        "--version-code", str(int(version_code)), "--version-name", version_name,
    ]
    if archives:
        command.append(str(archives[0]))
        for archive in archives[1:]:
            command.extend(("-R", str(archive)))
    result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if result.returncode:
        raise ResourceBuildError(f"aapt2 link 失败：\n{result.stdout[-7000:]}")
    if not linked.is_file():
        raise ResourceBuildError("aapt2 link 未生成 linked.ap_")
    r_classes = _copy_library_r_classes(java_dir, namespace, packages)
    build_config = _write_build_config(java_dir, namespace, application_id,
                                       int(version_code), version_name, variant)
    return {
        "linked_apk": str(linked),
        "manifest": str(merged_manifest),
        "manifest_report": str(out / "manifest-merger-report.txt"),
        "java_dir": str(java_dir),
        "flat_dir": str(flat_dir),
        "namespace": namespace,
        "application_id": application_id,
        "variant": variant,
        "resource_archives": [str(path) for path in archives],
        "r_java": [str(path) for path in r_classes],
        "build_config": str(build_config),
    }
