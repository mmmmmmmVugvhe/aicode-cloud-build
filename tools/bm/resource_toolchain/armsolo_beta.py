"""Collect AiCode armsoloBeta resource sources and run the full compile/merge/link."""

from __future__ import annotations

import os
from pathlib import Path
import re
import time
import zipfile
import xml.etree.ElementTree as ET

from tools.agent_resources import build_resources

from . import android36_aapt2 as rt

PROJECT_ROOT = Path(__file__).resolve().parents[1]
AICODE_DEFAULT = Path("/root/workspace/aicode-src-tmp/AiCode-main")
ANDROID_JAR_DEFAULT = Path(
    "/root/workspace/aicode-src-tmp/android-sdk/platforms/android-36/android.jar"
)
DOCUMENTED_MAIN_R_FIELDS = (
    "class string", "class styleable", "class attr", "class id", "class drawable",
    "app_name", "Widget",
)

_MODULE_SOURCES = {
    ":terminal-emulator": "terminal-emulator/src/main/res",
    ":terminal-view": "terminal-view/src/main/res",
    "main": "app/src/main/res",
    "armsolo": "app/src/armsolo/res",
    "beta": "app/src/beta/res",
    "variant": "app/src/armsoloBeta/res",
    "generated": "app/build/generated/res/resValues/armsolo/beta",
}

_MERGER_JARS = (
    ("com.android.tools.build", "manifest-merger", "31.9.3"),
    ("com.android.tools", "common", "31.9.3"),
    ("com.android.tools", "sdk-common", "31.9.3"),
    ("com.android.tools", "sdklib", "31.9.3"),
    ("com.android.tools", "annotations", "31.9.3"),
    ("com.google.guava", "guava", "32.0.1-jre"),
    ("org.jetbrains", "annotations", "23.0.0"),
    ("org.jetbrains.kotlin", "kotlin-stdlib-jdk8", "2.1.0"),
    ("org.jetbrains.kotlin", "kotlin-stdlib-jdk7", "2.1.0"),
    ("org.jetbrains.kotlin", "kotlin-stdlib", "2.2.10"),
    ("org.jetbrains.kotlin", "kotlin-reflect", "2.2.21"),
    ("com.google.code.gson", "gson", "2.11.0"),
    ("com.google.protobuf", "protobuf-java", "3.24.4"),
    ("javax.inject", "javax.inject", "1"),
    ("net.sf.kxml", "kxml2", "2.3.0"),
    ("org.bouncycastle", "bcprov-jdk18on", "1.79"),
    ("org.bouncycastle", "bcpkix-jdk18on", "1.79"),
    ("org.bouncycastle", "bcutil-jdk18on", "1.79"),
    ("org.glassfish.jaxb", "jaxb-runtime", "2.3.2"),
    ("com.google.guava", "failureaccess", "1.0.1"),
    ("com.google.guava", "listenablefuture", "9999.0-empty-to-avoid-conflict-with-guava"),
    ("org.checkerframework", "checker-qual", "3.43.0"),
    ("com.google.errorprone", "error_prone_annotations", "2.36.0"),
    ("com.google.j2objc", "j2objc-annotations", "3.0.0"),
    ("org.apache.httpcomponents", "httpmime", "4.5.6"),
    ("org.apache.httpcomponents", "httpclient", "4.5.14"),
    ("org.apache.httpcomponents", "httpcore", "4.4.16"),
    ("org.apache.commons", "commons-compress", "1.21"),
    ("com.android.tools.layoutlib", "layoutlib-api", "31.9.3"),
    ("net.java.dev.jna", "jna-platform", "5.6.0"),
    ("net.java.dev.jna", "jna", "5.6.0"),
    ("com.android.tools", "dvlib", "31.9.3"),
    ("com.android.tools", "repository", "31.9.3"),
    ("com.android.tools.analytics-library", "shared", "31.9.3"),
    ("com.android.tools.analytics-library", "protos", "31.9.3"),
    ("com.android.tools.ddms", "ddmlib", "31.9.3"),
    ("com.android.tools.build", "aapt2-proto", "8.9.3-12782657"),
)


def merger_classpath(cache: Path | None = None) -> list[Path]:
    cache = cache or (Path.home() / ".gradle/caches/modules-2/files-2.1")
    paths = []
    for group, artifact, version in _MERGER_JARS:
        matches = list((cache / group / artifact / version).rglob(f"{artifact}-{version}.jar"))
        if len(matches) != 1:
            raise RuntimeError(f"cached jar unavailable: {group}:{artifact}:{version}")
        paths.append(matches[0])
    return paths


def collect_armsolo_beta_inputs(
    aicode_root: str | Path = AICODE_DEFAULT,
    *,
    variant: str = "armsoloBeta",
    merger_xml: str | Path | None = None,
) -> dict[str, object]:
    """Discover AAR res, module res and generated resValues using only source paths.

    The Gradle resource-merger metadata is read for the dependency source list;
    official merged .flat files and linked .ap_ are never used as inputs.
    """
    root = Path(aicode_root)
    if merger_xml is None:
        merger_xml = (
            root / "app/build/intermediates/incremental"
            / f"{variant}/merge{variant[0].upper()}{variant[1:]}Resources/merger.xml"
        )
    merger_path = Path(merger_xml)
    tree = ET.parse(merger_path).getroot()
    aars: list[dict[str, object]] = []
    modules: list[dict[str, object]] = []
    seen: set[Path] = set()
    for dataset in tree.findall("dataSet"):
        config = dataset.get("config", "")
        if dataset.get("generated") == "true" or config.endswith("$Generated"):
            continue
        source = dataset.find("source")
        if source is None:
            continue
        path = Path(source.get("path", ""))
        kind = "aar"
        if config in _MODULE_SOURCES:
            path = root / _MODULE_SOURCES[config]
            kind = "generated" if config == "generated" else "module"
        elif path.name == "res":
            path = path.parent
        if path in seen:
            continue
        seen.add(path)
        if path.is_symlink() or not path.is_dir():
            continue
        if not any(path.rglob("*")):
            if kind == "generated":
                modules.append({"config": config, "kind": kind, "dir": str(path), "empty": True})
            continue
        if kind == "aar":
            aar_res = path / "res"
            if not aar_res.is_dir() or not any(aar_res.rglob("*")):
                continue
            aars.append({"config": config, "dir": str(path), "res": str(aar_res)})
        else:
            res = path / "res" if (path / "res").is_dir() else path
            modules.append({"config": config, "kind": kind, "dir": str(res), "empty": False})
    report_variant = re.sub(r"(?<!^)(?=[A-Z])", "-", variant).lower()
    manifest_report = root / "app/build/outputs/logs" / f"manifest-merger-{report_variant}-report.txt"
    manifest_libraries: list[str] = []
    if manifest_report.is_file():
        report_text = manifest_report.read_text(encoding="utf-8", errors="replace")
        for match in re.finditer(r"MERGED from \[[^\]]+\] (\S+AndroidManifest\.xml):", report_text):
            path = match.group(1)
            if path not in manifest_libraries:
                manifest_libraries.append(path)
    return {
        "merger_xml": str(merger_path), "aars": aars, "modules": modules,
        "manifest_report": str(manifest_report), "manifest_libraries": manifest_libraries,
    }


def dump_badging(path: Path) -> list[str]:
    result = rt.run(["dump", "badging", str(path)], timeout=180, check=True)
    return (result.stdout + result.stderr).splitlines()


def dump_resource_names(path: Path) -> list[str]:
    result = rt.run(["dump", "resources", str(path)], timeout=180, check=True)
    names = []
    for line in (result.stdout + result.stderr).splitlines():
        match = re.match(r"\s*resource 0x[0-9a-f]+ (\S+)", line)
        if match:
            names.append(match.group(1))
    return names


def dump_resource_blocks(path: Path) -> dict[str, list[str]]:
    result = rt.run(["dump", "resources", str(path)], timeout=240, check=True)
    blocks: dict[str, list[str]] = {}
    current: str | None = None
    for line in (result.stdout + result.stderr).splitlines():
        match = re.match(r"\s*resource 0x[0-9a-f]+ (\S+)", line)
        if match:
            current = match.group(1)
            blocks[current] = []
            continue
        stripped = line.strip()
        if current is not None and stripped and not stripped.startswith("type "):
            blocks[current].append(stripped)
    return blocks


def run_armsolo_beta_link(
    aicode_root: str | Path = AICODE_DEFAULT,
    out: str | Path | None = None,
    *,
    version_code: int,
    version_name: str,
    android_jar: str | Path = ANDROID_JAR_DEFAULT,
    aapt2: str | Path | None = None,
    java: str | Path | None = None,
    cache: str | Path | None = None,
) -> dict[str, object]:
    root = Path(aicode_root)
    out_dir = Path(out) if out is not None else rt.RT / "evidence/armsolo_beta_full_link"
    out_dir.mkdir(parents=True, exist_ok=True)
    inputs = collect_armsolo_beta_inputs(root)
    aar_dirs = [Path(item["dir"]) for item in inputs["aars"]]
    generated = [Path(item["dir"]) for item in inputs["modules"] if item["kind"] == "generated"]
    module_dirs = [Path(item["dir"]) for item in inputs["modules"] if item["kind"] == "module"]
    if java is None:
        java = Path(os.environ.get("JAVA_HOME", "/usr")).resolve() / "bin/java"
        if not Path(java).is_file():
            java = Path("/usr/bin/java")
    launcher = Path(aapt2) if aapt2 is not None else rt.launcher()
    started = time.monotonic()
    result = build_resources(
        root, out_dir, aapt2=launcher, android_jar=Path(android_jar),
        aars=aar_dirs, manifest_merger_classpath=merger_classpath(Path(cache) if cache else None),
        java=java, version_code=version_code, version_name=version_name,
        application_id="com.aicode.beta", variant="armsoloBeta",
        namespace="com.aicode", min_sdk=26, target_sdk=28,
        generated_res_values=generated,
        manifest_libraries=[Path(path) for path in inputs["manifest_libraries"]],
    )
    result["elapsed_seconds"] = round(time.monotonic() - started, 3)
    result["aar_count"] = len(aar_dirs)
    result["module_res_dirs"] = [str(path) for path in module_dirs]
    result["generated_res_values"] = [str(path) for path in generated]
    result["input_summary"] = inputs
    result["commands"] = {
        "aapt2_launcher": str(launcher),
        "compile": f"{launcher} compile -o <flat>/<label>.zip --dir <res> (one per resource archive)",
        "link": (
            f"{launcher} link -o {result['linked_apk']} -I {android_jar} "
            f"--manifest {result['manifest']} --java {result['java_dir']} "
            "--custom-package com.aicode --auto-add-overlay --replace-version "
            f"--min-sdk-version 26 --target-sdk-version 28 "
            f"--version-code {version_code} --version-name {version_name} "
            "<first archive> -R <archive> ..."
        ),
    }
    return result


def compare_with_official(
    linked_ap: str | Path,
    java_dir: str | Path,
    official_ap: str | Path,
) -> dict[str, object]:
    linked = Path(linked_ap)
    official = Path(official_ap)
    ours_badging = dump_badging(linked)
    official_badging = dump_badging(official)
    ours_blocks = dump_resource_blocks(linked)
    official_blocks = dump_resource_blocks(official)
    ours_set, official_set = set(ours_blocks), set(official_blocks)
    value_diffs = {
        name: {"ours": sorted(ours_blocks[name]), "official": sorted(official_blocks[name])}
        for name in sorted(ours_set & official_set)
        if sorted(ours_blocks[name]) != sorted(official_blocks[name])
    }
    ours_badging_sorted = sorted(ours_badging)
    official_badging_sorted = sorted(official_badging)
    with zipfile.ZipFile(linked) as archive:
        ours_entries = sorted(archive.namelist())
        ours_arsc = archive.getinfo("resources.arsc").file_size
    with zipfile.ZipFile(official) as archive:
        official_entries = sorted(archive.namelist())
        official_arsc = archive.getinfo("resources.arsc").file_size
    r_java = Path(java_dir) / "com/aicode/R.java"
    r_text = r_java.read_text(encoding="utf-8") if r_java.is_file() else ""
    report = {
        "package": next((line for line in ours_badging if line.startswith("package:")), ""),
        "official_package": next((line for line in official_badging if line.startswith("package:")), ""),
        "badging_identical": ours_badging == official_badging,
        "badging_multiset_identical": ours_badging_sorted == official_badging_sorted,
        "badging_only_in_official": sorted(set(official_badging) - set(ours_badging)),
        "badging_only_in_ours": sorted(set(ours_badging) - set(official_badging)),
        "badging_lines": [len(ours_badging), len(official_badging)],
        "entries": [len(ours_entries), len(official_entries)],
        "entries_identical": ours_entries == official_entries,
        "resource_entries": [sum(1 for n in ours_entries if n.startswith("res/")),
                             sum(1 for n in official_entries if n.startswith("res/"))],
        "resources_arsc_size": [ours_arsc, official_arsc],
        "resource_count": [len(ours_blocks), len(official_blocks)],
        "resources_missing_vs_official": sorted(official_set - ours_set),
        "resources_extra_vs_official": sorted(ours_set - official_set),
        "resource_value_differences": value_diffs,
        "r_java": str(r_java),
        "r_java_fields": {field: (field in r_text) for field in DOCUMENTED_MAIN_R_FIELDS},
    }
    failure_reasons = []
    if not report["entries_identical"]:
        failure_reasons.append("zip entries differ from official")
    if report["resources_missing_vs_official"]:
        failure_reasons.append("resources missing vs official")
    if report["resources_extra_vs_official"]:
        failure_reasons.append("resources extra vs official: " + ", ".join(report["resources_extra_vs_official"]))
    if value_diffs:
        failure_reasons.append("resource values differ from official: " + ", ".join(sorted(value_diffs)))
    if not report["badging_identical"]:
        failure_reasons.append("dump badging differs from official")
    if not all(report["r_java_fields"].values()):
        failure_reasons.append("R.java fields missing")
    report["failure_reasons"] = failure_reasons
    report["accepted"] = not failure_reasons
    return report


__all__ = [
    "ANDROID_JAR_DEFAULT", "AICODE_DEFAULT", "collect_armsolo_beta_inputs",
    "compare_with_official", "dump_badging", "dump_resource_blocks", "dump_resource_names",
    "merger_classpath", "run_armsolo_beta_link",
]
