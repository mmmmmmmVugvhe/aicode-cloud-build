"""Run the guarded AiCode source build entry; no Gradle baseline fallback exists."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import traceback

from tools.aicode_source_config import (
    SourceConfigError,
    compute_sources_sha256,
    load_source_config,
    require_implementation_markers,
    resolve_source_version,
    validate_source_inputs,
)


def _write_json(path: Path, value: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    pending = path.with_suffix(path.suffix + ".pending")
    pending.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    pending.replace(path)


def _execute_source_build(root: Path, output: Path, config: dict, plan: dict, *,
                          full: bool, offline: bool, refresh_dependencies: bool,
                          verify_art: bool) -> dict:
    from bmsign import align_zip, load_key, sign_apk, sign_v1
    from tools.android_source_inputs import collect_android_source_inputs
    from tools.hilt_transform import aggregate_variant, transform_entry_points
    from tools.java_resources import merge_java_resources
    from tools.package_agent import package_source
    from tools.r8_release import ReleaseRequest, _hash_file, release
    from tools.source_dependencies import resolve_locked_dependencies
    from tools.source_stages import (
        build_source_resources,
        compile_hilt_aggregate_sources,
        compile_source_module,
        jar_source_classes,
        run_app_ksp,
    )
    from tools.source_toolchain import resolve_source_toolchain
    from tools.verify_classes_art import verify

    def stage(name, action):
        started = time.monotonic()
        result = action()
        plan["stages"].append({"name": name, "seconds": round(time.monotonic() - started, 3)})
        _write_json(output / "source-build-report.json", plan)
        return result

    dependencies = stage("dependencies", lambda: resolve_locked_dependencies(
        root, config, offline=offline, refresh=refresh_dependencies, _for_source_build=True))
    toolchain = stage("toolchain", lambda: resolve_source_toolchain(
        config, dependencies.cache_dir, offline=offline, refresh=refresh_dependencies))
    resources = stage("resources", lambda: build_source_resources(
        root, output / "resources", config,
        aar_roots=dependencies.aar_roots,
        version_code=plan["version_code"], version_name=plan["version_name"],
        java=toolchain.java,
        manifest_merger_classpath=dependencies.manifest_merger_classpath,
    ))
    plan["dependency_counts"] = {
        "runtime": len(dependencies.runtime.artifacts),
        "processor": len(toolchain.processor_classpath if dependencies.processor is None
                         else dependencies.processor.artifacts),
        "desugar": len(dependencies.desugar.artifacts),
        "aar": len(dependencies.aar_roots),
    }

    runtime_classpath = dependencies.runtime_classpath
    module_outputs = []
    app_classes = None
    ksp_outputs = None
    for module in config["modules"]:
        if module["name"] == "app" and module.get("ksp_processors"):
            ksp_outputs = stage("ksp", lambda module=module: run_app_ksp(
                root, module, output=output, config=config,
                runtime_classpath=runtime_classpath,
                prior_outputs=module_outputs, toolchain=toolchain,
            ))
        result = stage(f"compile-{module['name']}", lambda module=module: compile_source_module(
            root, module, output=output, config=config,
            runtime_classpath=runtime_classpath,
            prior_outputs=module_outputs, resource_java=Path(resources["java_dir"]),
            toolchain=toolchain, force=full, ksp_outputs=ksp_outputs,
        ))
        classes = Path(result["classes"])
        module_outputs.append(classes)
        if module["name"] == "app":
            app_classes = classes
    plan["module_outputs"] = [str(path) for path in module_outputs]

    aggregate = stage("hilt-aggregate", lambda: aggregate_variant(
        [app_classes], output / "hilt-aggregate"))
    hilt_classes = stage("hilt-compile", lambda: compile_hilt_aggregate_sources(
        app_classes, aggregate, output=output, generated_only=True,
        runtime_classpath=runtime_classpath, javac=toolchain.javac,
    ))
    transformed = stage("hilt-transform", lambda: transform_entry_points(
        [app_classes, hilt_classes], output / "hilt-transformed"))
    program_jars = stage("program-jars", lambda: [
        jar_source_classes(transformed.output_dir, output / "program-jars/app.jar"),
        *[jar_source_classes(classes, output / "program-jars" / f"{classes.name}.jar", exclude_r=True)
          for classes in module_outputs[:-1]],
    ])
    release_output = output / "release"
    release_report = stage("r8-release", lambda: release(ReleaseRequest(
        program_inputs=[*program_jars, *runtime_classpath],
        output_dir=release_output,
        config_path=config["_config_path"],
        project_root=root,
        extra_rules=dependencies.consumer_proguard_rules,
        resources_apk=resources["linked_apk"],
        force=full,
        jdk_home=toolchain.jdk_home,
        r8_jar=dependencies.r8_jar,
        desugar_library_jar=dependencies.desugar_coordinate(config["desugaring"]["dependency"]),
        desugar_configuration_jar=dependencies.desugar_coordinate(
            config["desugaring"]["configuration_dependency"]),
    )))
    plan["release_report"] = str(release_output / "release-report.json")
    if release_report.get("fallback_used"):
        raise SourceConfigError("R8 release reported a fallback")

    java_resources = stage("java-resources", lambda: merge_java_resources(
        dependencies.runtime.artifacts, output / "java-resources/base.jar",
        config["package_inputs"]["resource_excludes"],
    ))
    package_inputs = stage("package-inputs", lambda: collect_android_source_inputs(
        root, output / "package-inputs", variant=config["variant"], abi=config["abi"],
        aars=dependencies.aar_roots,
    ))
    unsigned = output / "packages" / f"aicode-{plan['version_name']}-bm-unsigned.apk"
    package = stage("package", lambda: package_source(
        root, config["variant"], release_output, unsigned,
        resources_apk=release_output / "resources-shrunk.apk",
        java_resources=java_resources["base_jar"],
        assets_dir=package_inputs["assets"], native_dir=package_inputs["jni_libs"],
        desugar_dir=release_output / "desugar-lib",
        resource_excludes=config["package_inputs"]["resource_excludes"], prepare_v1=True,
    ))
    plan["package"] = package

    signing = root / "app/keystore.properties"
    properties = {}
    for line in signing.read_text().splitlines():
        if line.strip() and not line.lstrip().startswith(("#", "!")) and "=" in line:
            key, value = line.split("=", 1)
            properties[key.strip()] = value.strip()
    if properties.get("keyPassword", properties["storePassword"]) != properties["storePassword"]:
        raise SourceConfigError("PKCS#12 signing requires matching key and store passwords")
    key, certificate = load_key(root / "app" / properties["storeFile"],
                                properties["storePassword"], properties["keyAlias"])
    stage("sign", lambda: (
        sign_v1(unsigned, key, certificate, prepared=True),
        align_zip(unsigned, unsigned),
        sign_apk(unsigned, key, certificate, min_sdk=config["min_sdk"]),
    ))
    signed = unsigned.with_name(unsigned.name.replace("-unsigned.apk", ".apk"))
    unsigned.replace(signed)
    plan["apk"] = str(signed)
    plan["certificate_sha256"] = hashlib.sha256(certificate).hexdigest()
    plan["apk_sha256"] = _hash_file(signed)

    verification = subprocess.run([
        sys.executable, str(Path(__file__).resolve().parents[1] / "verify_sig.py"), str(signed)],
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if verification.returncode:
        raise SourceConfigError(f"Independent APK signature verification failed:\n{verification.stdout}")
    plan["signature_verification"] = verification.stdout.strip().splitlines()[-1]

    art_output = output / "art.json"
    if verify_art:
        art_adb = os.environ.get("BM_ART_ADB", "/root/adb5555")
        art_root_text = os.environ.get("BM_ART_ROOT", "true").strip().lower()
        if art_root_text not in {"true", "false"}:
            raise SourceConfigError("BM_ART_ROOT must be true or false")
        try:
            art_timeout = int(os.environ.get("BM_ART_TIMEOUT", "900"))
        except ValueError as error:
            raise SourceConfigError("BM_ART_TIMEOUT must be a positive integer") from error
        if art_timeout < 1:
            raise SourceConfigError("BM_ART_TIMEOUT must be a positive integer")
        summary, _ = verify(
            [str(path) for path in sorted(release_output.glob("classes*.dex"))] +
            [str(path) for path in sorted((release_output / "desugar-lib").glob("classes*.dex"))],
            adb=art_adb, timeout=art_timeout, out=str(art_output), quiet=True,
            init=True, root=art_root, fonts=True,
            resource_paths=[java_resources["base_jar"]],
            library_dirs=[str(Path(package_inputs["jni_libs"]) / config["abi"])],
        )
        if summary["fail"] or summary["blocked"]:
            raise SourceConfigError(
                f"ART verification failed: fail={summary['fail']} blocked={summary['blocked']}; see {art_output}"
            )
    else:
        summary = {"status": "deferred", "fail": None, "blocked": None}
        _write_json(art_output, summary)
    plan["art"] = summary
    if compute_sources_sha256(root, config) != plan["sources_sha256"]:
        raise SourceConfigError("AiCode source inputs changed during the build")
    plan["source_freshness"] = "verified"
    return plan


def build_aicode_source(root: str | Path, output: str | Path, *, config_path: str | Path,
                        full: bool = False, offline: bool = False,
                        refresh_dependencies: bool = False, verify_art: bool = True) -> int:
    root = Path(root).resolve()
    if offline and refresh_dependencies:
        raise SourceConfigError("offline and refresh_dependencies cannot be used together")
    config = load_source_config(config_path)
    plan = validate_source_inputs(root, config)
    plan.update({
        "variant": config["variant"],
        "application_id": config["application_id"],
        "compile_sdk": config["compile_sdk"],
        "min_sdk": config["min_sdk"],
        "target_sdk": config["target_sdk"],
        "abi": config["abi"],
        "build_mode": "full" if full else "incremental",
        "install": False,
        "fallback_to_gradle": False,
        "ready": False,
        "status": "blocked",
        "offline": offline,
        "sources_sha256": compute_sources_sha256(root, config),
        "stages": [],
    })
    if plan["sources_sha256"] != config["sources_sha256"]:
        raise SourceConfigError(
            "AiCode sources changed; refresh and revalidate sources_sha256: "
            f"expected={config['sources_sha256']} actual={plan['sources_sha256']}")
    try:
        require_implementation_markers(config)
    except SourceConfigError as error:
        plan["blocker"] = str(error)
        _write_json(Path(output).resolve() / "source-build-blocked.json", plan)
        raise SourceConfigError(str(error)) from error

    plan.update(resolve_source_version(root))
    plan["status"] = "running"
    report = Path(output).resolve() / "source-build-report.json"
    _write_json(report, plan)
    try:
        result = _execute_source_build(
            root, Path(output).resolve(), config, plan,
            full=full, offline=offline, refresh_dependencies=refresh_dependencies,
            verify_art=verify_art,
        )
    except BaseException:
        plan["status"] = "failed"
        plan["error"] = traceback.format_exc()
        _write_json(report, plan)
        raise
    result["ready"] = True
    result["status"] = "passed"
    _write_json(report, result)
    return 0
