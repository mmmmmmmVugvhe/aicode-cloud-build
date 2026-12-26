"""Resolve the independent runtime, compiler and release-tool dependency groups."""

from dataclasses import dataclass
import os
from pathlib import Path

import dependencies


@dataclass(frozen=True)
class LockedDependencies:
    runtime: dependencies.Resolution
    processor: dependencies.Resolution | None
    desugar: dependencies.Resolution
    cache_dir: Path
    r8: dependencies.Resolution | None = None
    manifest_merger: dependencies.Resolution | None = None
    r8_coordinate: str = ""

    @property
    def runtime_classpath(self) -> list[Path]:
        paths = []
        seen = set()
        for artifact in self.runtime.artifacts:
            candidates = artifact.class_jars if artifact.coordinate.type == "aar" else (artifact.path,)
            for path in candidates:
                resolved = Path(path).resolve()
                if resolved in seen:
                    continue
                seen.add(resolved)
                paths.append(resolved)
        return paths

    @property
    def aar_roots(self) -> list[Path]:
        return [artifact.aar_root for artifact in self.runtime.artifacts
                if artifact.coordinate.type == "aar" and artifact.aar_root is not None]

    @property
    def consumer_proguard_rules(self) -> list[Path]:
        paths = []
        seen = set()
        for artifact in self.runtime.artifacts:
            if artifact.coordinate.type != "aar":
                continue
            for raw in getattr(artifact, "metadata_paths", ()):
                path = Path(raw)
                if path.name not in {"proguard.txt", "consumer-rules.pro"}:
                    continue
                resolved = path.resolve()
                if resolved in seen:
                    continue
                seen.add(resolved)
                paths.append(resolved)
        return paths

    @property
    def processor_classpath(self) -> list[Path]:
        if self.processor is None:
            raise dependencies.ResolverError("Processor classpath is owned by the source toolchain")
        return [artifact.path for artifact in self.processor.artifacts]

    def desugar_coordinate(self, notation: str) -> Path:
        for artifact in self.desugar.artifacts:
            if artifact.coordinate.notation == notation:
                return artifact.path
        raise dependencies.ResolverError(f"desugar lock is missing {notation}")

    @property
    def r8_jar(self) -> Path:
        if self.r8 is None:
            raise dependencies.ResolverError("R8 lock was not resolved")
        matches = [artifact.path for artifact in self.r8.artifacts
                   if artifact.coordinate.notation == self.r8_coordinate]
        if len(matches) != 1:
            raise dependencies.ResolverError(f"R8 lock must contain exactly one {self.r8_coordinate}")
        return matches[0]

    @property
    def manifest_merger_classpath(self) -> list[Path]:
        if self.manifest_merger is None:
            raise dependencies.ResolverError("manifest-merger lock was not resolved")
        from resource_toolchain.armsolo_beta import _MERGER_JARS
        artifacts = {(artifact.coordinate.group, artifact.coordinate.artifact): artifact.path
                     for artifact in self.manifest_merger.artifacts}
        coordinates = [(group, artifact) for group, artifact, _ in _MERGER_JARS]
        missing = [f"{group}:{artifact}" for group, artifact in coordinates
                   if (group, artifact) not in artifacts]
        if missing:
            raise dependencies.ResolverError(f"manifest-merger lock is missing {missing}")
        return [artifacts[coordinate] for coordinate in coordinates]


def dependency_cache(root: str | Path, config: dict) -> Path:
    override = os.environ.get("BM_DEPS_CACHE")
    if override:
        return Path(override).resolve()
    configured = config.get("dependency_cache", "build/bm-source/dependency-cache")
    path = Path(configured)
    return path.resolve() if path.is_absolute() else (Path(root) / path).resolve()


def resolve_locked_dependencies(root: str | Path, config: dict, *, offline: bool,
                                refresh: bool = False, _for_source_build: bool = False) -> LockedDependencies:
    root = Path(root).resolve()
    cache = dependency_cache(root, config)
    groups = dependencies.source_dependency_groups(config)
    lock_names = config.get("dependency_locks") or {}
    if not lock_names:
        raise dependencies.ResolverError("source config is missing dependency_locks")
    common = {
        "repositories": config["repositories"],
        "cache_dir": cache,
        "offline": offline,
        "usage": "java-runtime",
        "pom_policy": "gradle",
        "allow_capabilities": True,
        "prefer_cache": True,
    }

    def lock_path(name):
        lock_name = lock_names.get(name)
        if not lock_name:
            raise dependencies.ResolverError(f"source config dependency_locks is missing {name}")
        path = Path(lock_name)
        return path if path.is_absolute() else Path(config["_config_path"]).parent / path

    def resolve(name, roots, platforms=(), expected=None):
        return dependencies.resolve_dependencies(
            roots, common["repositories"], common["cache_dir"], lock_path(name),
            offline=common["offline"], refresh_lock=refresh,
            expected_sha256=expected or {}, usage=common["usage"],
            platform_coordinates=platforms, pom_policy=common["pom_policy"],
            platform_type="jvm" if name in {"processor", "r8", "manifest_merger"} else "androidJvm",
            allow_capabilities=common["allow_capabilities"], prefer_cache=common["prefer_cache"],
        )

    runtime = resolve("runtime", groups["runtime"], groups["platforms"])
    roots = groups["ksp_processors"] + groups["ksp_runtime"]
    # The source toolchain verifies this exact offline request after resolving Kotlin and KSP.
    share = (_for_source_build and offline and not refresh and roots == sorted(set(roots))
             and lock_path("processor") == Path(config["_config_path"]).resolve().with_name(
                 "aicode_beta_processor.lock.json"))
    processor = None if share else resolve("processor", roots)
    desugar = resolve("desugar", groups["desugaring"],
                      expected=dependencies.source_expected_sha256(config))
    r8_coordinate = config["toolchain"]["r8"]["coordinate"]
    r8 = resolve("r8", [r8_coordinate],
                 expected={r8_coordinate: config["toolchain"]["r8"]["sha256"]})
    from resource_toolchain.armsolo_beta import _MERGER_JARS
    manifest_roots = [f"{group}:{artifact}:{version}" for group, artifact, version in _MERGER_JARS]
    manifest_merger = resolve("manifest_merger", manifest_roots)
    return LockedDependencies(runtime, processor, desugar, cache, r8=r8,
                              manifest_merger=manifest_merger, r8_coordinate=r8_coordinate)
