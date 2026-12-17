"""Concrete stages for the guarded AiCode source build."""

import shutil
from pathlib import Path

from resource_toolchain import android36_aapt2 as resource_tool
from tools.agent_resources import build_resources
from tools.android_source_compile import _compile_java, compile_android_module
from tools.ksp_runner import KspRequest, run_ksp
from tools.r8_release import ANDROID_JAR_CANDIDATES, _jar_class_files


def android_jar() -> Path:
    for candidate in ANDROID_JAR_CANDIDATES:
        if candidate.is_file() and not candidate.is_symlink():
            return candidate.resolve()
    raise RuntimeError("Android 36 android.jar is unavailable")


def build_source_resources(root: str | Path, output: str | Path, config: dict, *,
                           aar_roots, version_code: int, version_name: str,
                           java: str | Path, manifest_merger_classpath) -> dict:
    root = Path(root).resolve()
    output = Path(output).resolve()
    return build_resources(
        root, output,
        aapt2=resource_tool.launcher(),
        android_jar=android_jar(),
        aars=list(aar_roots),
        manifest_merger_classpath=manifest_merger_classpath,
        java=java,
        version_code=version_code,
        version_name=version_name,
        application_id=config["application_id"],
        variant=config["variant"],
        namespace=config["namespace"],
        min_sdk=config["min_sdk"],
        target_sdk=config["target_sdk"],
        generated_res_values=(),
        manifest_libraries=(),
    )


def _generated_root(java_dir: Path, module: str, output: Path) -> Path:
    if output.exists():
        shutil.rmtree(output)
    output.mkdir(parents=True)
    if module == "app":
        shutil.copytree(java_dir, output, dirs_exist_ok=True)
        return output
    packages = {"terminal-emulator": ("com/termux/terminal",),
                "terminal-view": ("com/termux/terminal", "com/termux/view")}[module]
    for package in packages:
        source = java_dir / package / "R.java"
        if source.is_file():
            target = output / package / "R.java"
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
    return output


def compile_source_module(root: Path, module: dict, *, output: Path, config: dict,
                          runtime_classpath, prior_outputs, resource_java: Path,
                          toolchain, force: bool = False, ksp_outputs=None) -> dict:
    generated = _generated_root(resource_java, module["name"], output / "generated" / module["name"])
    generated_java = [generated]
    generated_kotlin = []
    if ksp_outputs is not None:
        generated_java.append(ksp_outputs.java_output_dir)
        generated_kotlin.append(ksp_outputs.kotlin_output_dir)
    return compile_android_module(
        name=module["name"],
        kotlin_roots=[root / path for path in module["source_roots"]],
        java_roots=[root / path for path in module["java_source_roots"]],
        generated_java_roots=generated_java,
        generated_kotlin_roots=generated_kotlin,
        classpath=[*runtime_classpath, *prior_outputs, android_jar()],
        kotlin_command=toolchain.kotlin_command,
        javac=toolchain.javac,
        output=output / "classes" / module["name"],
        compose_plugin=toolchain.compose_plugin if module.get("compose") else None,
        serialization_plugin=toolchain.serialization_plugin if module.get("serialization") else None,
        compiler_inputs=toolchain.compiler_inputs,
        jvm_target=module["jvm_target"],
        force=force,
    )


def run_app_ksp(root: Path, module: dict, *, output: Path, config: dict,
                runtime_classpath, prior_outputs, toolchain) -> object:
    options = dict(config["hilt"].get("processor_options", {}))
    options.update(module.get("ksp_options", {}))
    return run_ksp(KspRequest(
        project_base=root,
        output_dir=output / "ksp" / module["name"],
        ksp_classpath=toolchain.ksp_classpath,
        processor_classpath=toolchain.processor_classpath,
        source_roots=[root / path for path in module["source_roots"]],
        java_source_roots=[root / path for path in module["java_source_roots"]],
        libraries=[*runtime_classpath, *prior_outputs, android_jar()],
        jdk_home=toolchain.jdk_home,
        module_name=module["name"],
        language_version="2.2",
        api_version="2.2",
        jvm_target=module["jvm_target"],
        processor_options=options,
        timeout=1800,
    ))


def jar_source_classes(source: Path, destination: Path, *, exclude_r: bool = False) -> Path:
    destination.parent.mkdir(parents=True, exist_ok=True)
    if exclude_r:
        staging = destination.parent / (destination.stem + "-classes")
        if staging.exists():
            shutil.rmtree(staging)
        staging.mkdir()
        for class_file in source.rglob("*.class"):
            if class_file.name == "R.class" or class_file.name.startswith("R$"):
                continue
            target = staging / class_file.relative_to(source)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(class_file, target)
        _jar_class_files(staging, destination)
        shutil.rmtree(staging)
    else:
        _jar_class_files(source, destination)
    return destination


def compile_hilt_aggregate_sources(app_classes: Path, aggregate, *, output: Path,
                                   runtime_classpath, javac: Path) -> Path:
    staging = output / "hilt-classes-staging"
    if staging.exists():
        shutil.rmtree(staging)
    shutil.copytree(app_classes, staging)
    _compile_java([str(javac)], list(aggregate.sources), [*runtime_classpath, staging, android_jar()],
                  staging, label="Hilt variant aggregation")
    backup = output / "hilt-classes-previous"
    if backup.exists():
        shutil.rmtree(backup)
    app_classes.replace(backup)
    try:
        staging.replace(app_classes)
    except BaseException:
        if backup.exists() and not app_classes.exists():
            backup.replace(app_classes)
        raise
    shutil.rmtree(backup)
    return app_classes
