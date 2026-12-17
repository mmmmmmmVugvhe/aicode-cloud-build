"""Import the Agent's compiled baseline and measure the self-hosted DEX stage."""
import hashlib
import json
from pathlib import Path
import os
import re
import resource
import time
import traceback
import zipfile

from bmdex.incremental import build_cached, _source_hash
from phone_limits import apply, lock


_COORD = re.compile(r"([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+):([A-Za-z0-9_.+-]+)/[A-Za-z0-9_.-]+\.jar\Z")


def runtime_dependencies(state, cache):
    data = Path(state).read_bytes()
    if not data.startswith(b"\xac\xed\x00\x05"):
        raise ValueError("依赖状态不是 Java 序列化流")
    coordinates = set()
    for i, tag in enumerate(data[:-3]):
        if tag != 0x74:
            continue
        length = int.from_bytes(data[i + 1:i + 3], "big")
        value = data[i + 3:i + 3 + length]
        if len(value) != length:
            continue
        match = _COORD.fullmatch(value.decode("ascii", "ignore"))
        if match:
            coordinates.add(match.groups())
    if not coordinates:
        raise ValueError("编译基线缺少运行时依赖清单")
    paths = []
    for group, artifact, version in sorted(coordinates):
        directory = Path(cache) / group / artifact / version
        found = [p for p in directory.glob("*/*")
                 if p.suffix in (".jar", ".aar") and
                 not p.name.endswith(("-sources.jar", "-javadoc.jar"))]
        if len(found) != 1:
            raise ValueError(f"依赖缺失或不唯一：{group}:{artifact}:{version}")
        paths.append(found[0])
    return paths


def discover(root, variant):
    if variant != "armsoloBeta":
        raise ValueError("当前 Agent 基线入口支持 armsoloBeta")
    root = Path(root)
    intermediate = root / "app/build/intermediates"
    classes = intermediate / f"classes/{variant}/transformArmsoloBetaClassesWithAsm"
    if not (classes / "dirs/com/aicode/AIEditorApp.class").is_file():
        raise ValueError("缺少 Agent Hilt 变换后的编译基线")
    metadata_path = root / "app/build/outputs/apk/armsolo/beta/output-metadata.json"
    metadata = json.loads(metadata_path.read_text())
    if metadata["variantName"] != variant or metadata["applicationId"] != "com.aicode.beta":
        raise ValueError("Agent 基线元数据与目标变体不一致")
    manifest = intermediate / f"incremental/{variant}-mergeJavaRes/merge-state"
    dependencies = runtime_dependencies(manifest, Path.home() / ".gradle/caches/modules-2/files-2.1")
    r_jar = intermediate / f"compile_and_runtime_not_namespaced_r_class_jar/{variant}/processArmsoloBetaResources/R.jar"
    modules = []
    for module in ("terminal-view", "terminal-emulator"):
        base = root / module / "build/intermediates"
        modules.append(base / "runtime_library_classes_jar/release/bundleLibRuntimeToJarRelease/classes.jar")
    for path in [r_jar, *modules]:
        if not path.is_file():
            raise ValueError(f"缺少编译基线输入：{path}")
    return classes, [r_jar, *modules, *dependencies], metadata


def baseline_fingerprint(root, variant):
    root = Path(root)
    classes, dependencies, _ = discover(root, variant)
    base = root / "app/build/intermediates"
    paths = [classes, *dependencies,
             root / "app/build/outputs/apk/armsolo/beta/output-metadata.json",
             base / f"incremental/{variant}-mergeJavaRes/merge-state",
             base / (f"linked_resources_binary_format/{variant}/processArmsoloBetaResources/"
                     f"linked-resources-binary-format-{variant}.ap_"),
             base / f"merged_java_res/{variant}/mergeArmsoloBetaJavaResource/base.jar",
             base / f"assets/{variant}/mergeArmsoloBetaAssets",
             base / f"merged_native_libs/{variant}/mergeArmsoloBetaNativeLibs/out/lib"]
    digest = hashlib.sha256()
    for path in sorted(set(paths)):
        digest.update(str(path).encode() + b"\0")
        if path.is_dir():
            files = []
            for current, directories, names in os.walk(path):
                directories.sort()
                files.extend(Path(current) / name for name in sorted(names))
        elif path.is_file():
            files = [path]
        else:
            raise ValueError(f"缺少封装基线输入：{path}")
        for file in files:
            digest.update(str(file).encode() + b"\0")
            content = hashlib.sha256()
            with file.open("rb") as source:
                while block := source.read(1024 * 1024):
                    content.update(block)
            digest.update(content.digest())
    return digest.hexdigest()


def extract_aar(path, destination):
    jars = []
    with zipfile.ZipFile(path) as archive:
        for info in sorted(archive.infolist(), key=lambda entry: entry.filename):
            if info.filename != "classes.jar" and not (info.filename.startswith("libs/") and info.filename.endswith(".jar")):
                continue
            data = archive.read(info)
            target = destination / (hashlib.sha256(data).hexdigest() + ".jar")
            if not target.exists() or hashlib.sha256(target.read_bytes()).digest() != hashlib.sha256(data).digest():
                pending = target.with_suffix(".pending")
                pending.write_bytes(data)
                pending.replace(target)
            jars.append(target)
    return jars


def build_agent(root, variant="armsoloBeta", dry_run=False, classes_only=False):
    start = time.monotonic()
    classes, dependencies, metadata = discover(root, variant)
    output = Path(root) / "build/bm-agent" / variant
    plan = {"mode": "compiled-baseline", "variant": variant,
            "version": metadata["elements"][0]["versionName"],
            "applicationId": metadata["applicationId"],
            "classes": str(classes), "dependencies": len(dependencies),
            "classes_only": classes_only, "output": str(output),
            "stages": {"source": "existing Kotlin/Compose/KSP/Hilt output",
                       "dex": "bmdex", "resources": "existing aapt2 output"},
            "source_freshness": "unverified", "install": False}
    print(json.dumps(plan, ensure_ascii=False, indent=2), flush=True)
    if dry_run:
        return 0
    limits = apply()
    with lock(output):
        plan["backend_sha256"] = _source_hash()

        def report(status):
            plan.update(status=status, limits=limits, elapsed_total=time.monotonic() - start,
                        peak_rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss)
            pending = output / "report.pending"
            pending.write_text(json.dumps(plan, ensure_ascii=False, indent=2))
            pending.replace(output / "report.json")

        report("running")
        try:
            plan["baseline_sha256"] = baseline_fingerprint(root, variant)
            classes, dependencies, metadata = discover(root, variant)
            if baseline_fingerprint(root, variant) != plan["baseline_sha256"]:
                raise RuntimeError("Agent 编译或资源基线在构建期间发生变化")
            plan.update(version=metadata["elements"][0]["versionName"],
                        applicationId=metadata["applicationId"],
                        classes=str(classes), dependencies=len(dependencies))
            report("running")
            imports = output / "inputs"
            imports.mkdir(exist_ok=True)
            inputs = [classes]
            if not classes_only:
                for path in dependencies:
                    inputs.extend(extract_aar(path, imports) if path.suffix == ".aar" else [path])
            plan["result"] = build_cached(inputs, output / "cache", output / ("app-dex" if classes_only else "dex"),
                                          min_sdk=metadata["minSdkVersionForDexing"],
                                          workers=limits.get("workers", 1))
            if _source_hash() != plan["backend_sha256"]:
                raise RuntimeError("DEX 后端源码在构建期间发生变化，请使用稳定版本重新验证")
            if baseline_fingerprint(root, variant) != plan["baseline_sha256"]:
                raise RuntimeError("Agent 编译或资源基线在构建期间发生变化")
        except BaseException:
            plan["error"] = traceback.format_exc()
            report("failed")
            raise
        report("passed")
        print(json.dumps(plan, ensure_ascii=False, indent=2), flush=True)
    return 0
