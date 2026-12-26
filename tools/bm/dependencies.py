"""Resolve versioned Maven artifacts without Gradle state or third-party packages."""

from collections import deque
from dataclasses import dataclass
import hashlib
import http.client
import json
import os
from pathlib import Path, PurePosixPath
import posixpath
import re
import shutil
import stat
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile


_LOCK_FORMAT = 2
_DEFAULT_REPOSITORY = "https://repo.maven.apache.org/maven2"
_TYPES = {"jar", "aar", "pom", "test-jar", "maven-plugin"}
_PROPERTY = re.compile(r"\$\{([^}]+)\}")
_SHA256 = re.compile(r"^[0-9a-f]{64}$")


class ResolverError(ValueError):
    """A Maven model or artifact could not be resolved without ambiguity."""


@dataclass(frozen=True)
class Coordinate:
    group: str
    artifact: str
    version: str
    type: str = ""
    classifier: str = ""

    @classmethod
    def parse(cls, value):
        if isinstance(value, cls):
            result = value
        elif isinstance(value, dict):
            result = cls(
                str(value.get("group", value.get("groupId", ""))),
                str(value.get("artifact", value.get("artifactId", ""))),
                str(value.get("version", "")),
                str(value.get("type", value.get("packaging", ""))),
                str(value.get("classifier", "")),
            )
        elif isinstance(value, str):
            parts = value.strip().split(":")
            if len(parts) == 3:
                result = cls(parts[0], parts[1], parts[2])
            elif len(parts) == 4:
                if parts[2] in _TYPES:
                    result = cls(parts[0], parts[1], parts[3], parts[2])
                else:
                    result = cls(parts[0], parts[1], parts[2], "", parts[3])
            elif len(parts) == 5:
                result = cls(parts[0], parts[1], parts[3], parts[2], parts[4])
            else:
                raise ResolverError(f"Maven 坐标必须为 g:a:v、g:a:v:classifier 或 g:a:type:v[:classifier]：{value!r}")
        else:
            raise ResolverError(f"不支持的 Maven 坐标输入类型：{type(value).__name__}")
        _validate_part("groupId", result.group, allow_dots=True)
        _validate_part("artifactId", result.artifact)
        _validate_version(result.version)
        if result.type:
            _validate_part("type", result.type)
            if result.type not in _TYPES:
                raise ResolverError(f"不支持 Maven artifact type：{result.type}")
        if result.classifier:
            _validate_part("classifier", result.classifier)
        return result

    def with_type(self, artifact_type):
        return Coordinate(self.group, self.artifact, self.version, artifact_type, self.classifier)

    @property
    def notation(self):
        if self.type in ("", "jar"):
            suffix = f":{self.classifier}" if self.classifier else ""
            return f"{self.group}:{self.artifact}:{self.version}{suffix}"
        suffix = f":{self.classifier}" if self.classifier else ""
        return f"{self.group}:{self.artifact}:{self.type}:{self.version}{suffix}"

    @property
    def pom_notation(self):
        return f"{self.group}:{self.artifact}:{self.version}"

    @property
    def artifact_key(self):
        artifact_type = "jar" if self.type in ("", "test-jar", "maven-plugin") else self.type
        classifier = self.classifier or ("tests" if self.type == "test-jar" else "")
        return self.group, self.artifact, artifact_type, classifier

    @property
    def extension(self):
        if self.type == "aar":
            return "aar"
        if self.type in ("", "jar", "test-jar", "maven-plugin"):
            return "jar"
        raise ResolverError(f"不支持解析该 Maven artifact type：{self.type}")

    def artifact_path(self):
        classifier = self.classifier or ("tests" if self.type == "test-jar" else "")
        name = f"{self.artifact}-{self.version}"
        if classifier:
            name += f"-{classifier}"
        return f"{self.group.replace('.', '/')}/{self.artifact}/{self.version}/{name}.{self.extension}"

    def pom_path(self):
        return f"{self.group.replace('.', '/')}/{self.artifact}/{self.version}/{self.artifact}-{self.version}.pom"


def _version_sort_key(value):
    parts = re.split(r"([0-9]+)", value.lower())
    return tuple((1, int(part)) if part.isdigit() else (0, part) for part in parts)


def _validate_part(label, value, allow_dots=False):
    pattern = r"[A-Za-z0-9_.-]+" if allow_dots else r"[A-Za-z0-9_.+-]+"
    if not value or not re.fullmatch(pattern, value) or value in (".", ".."):
        raise ResolverError(f"无效 Maven {label}：{value!r}")
    if "/" in value or "\\" in value:
        raise ResolverError(f"Maven {label} 不能包含路径分隔符：{value!r}")


def _normalize_exact_version(version):
    match = re.fullmatch(r"\[([^\[\]\(\)\,]+)\]", version)
    return match.group(1) if match else version


def _validate_version(version):
    version = _normalize_exact_version(version)
    if any(mark in version for mark in ("[", "]", "(", ")", ",")) or version.upper() in ("LATEST", "RELEASE") or "SNAPSHOT" in version.upper():
        raise ResolverError(f"不支持动态版本、版本范围或 SNAPSHOT：{version}")
    _validate_part("version", version)
    return version


@dataclass(frozen=True)
class Artifact:
    coordinate: Coordinate
    path: Path
    sha256: str
    repository: str
    scope: str = "compile"
    class_jars: tuple = ()
    resource_paths: tuple = ()
    metadata_paths: tuple = ()
    aar_root: Path = None
    module_coordinate: str = ""
    variant_name: str = ""
    variant_attributes: dict = None
    module_sha256: str = ""
    artifact_file: str = ""

    def to_dict(self):
        return {
            "coordinate": self.coordinate.notation,
            "path": str(self.path),
            "sha256": self.sha256,
            "repository": self.repository,
            "scope": self.scope,
            "class_jars": [str(path) for path in self.class_jars],
            "resource_paths": [str(path) for path in self.resource_paths],
            "metadata_paths": [str(path) for path in self.metadata_paths],
            "aar_root": str(self.aar_root) if self.aar_root else None,
            "module_coordinate": self.module_coordinate,
            "variant_name": self.variant_name,
            "variant_attributes": self.variant_attributes or {},
            "module_sha256": self.module_sha256,
            "artifact_file": self.artifact_file,
        }


@dataclass(frozen=True)
class Resolution:
    artifacts: tuple
    lock_file: Path

    def to_dict(self):
        return {"artifacts": [artifact.to_dict() for artifact in self.artifacts], "lock_file": str(self.lock_file)}


@dataclass(frozen=True)
class _Dependency:
    coordinate: Coordinate
    scope: str = ""
    optional: object = None
    exclusions: tuple = ()
    variant_attributes: tuple = ()
    platform_category: str = ""


@dataclass(frozen=True)
class _GradleConstraint:
    group: str
    artifact: str
    version: str
    enforced: bool = False


@dataclass(frozen=True)
class _ModuleVariant:
    name: str
    attributes: dict
    artifact_file: str = ""
    artifact_sha256: str = ""
    artifact_size: object = None
    module_coordinate: str = ""
    module_repository: str = ""
    module_sha256: str = ""


@dataclass(frozen=True)
class _Model:
    coordinate: Coordinate
    packaging: str
    properties: dict
    dependencies: tuple
    dependency_management: dict
    constraints: tuple = ()
    module_variant: object = None
    module_repository: str = ""
    module_sha256: str = ""


class _NotFound(Exception):
    pass


class _NetworkFailure(Exception):
    pass


class Resolver:
    """Maven POM resolver with an isolated, content-verified cache."""

    def __init__(self, cache, repositories, offline=False, *, timeout=20, max_artifacts=10000,
                 usage="java-api", library_elements="", platform_type="androidJvm", build_type="release",
                 pom_policy="strict", prefer_cache=False, allow_capabilities=False):
        if pom_policy not in ("strict", "gradle"):
            raise ResolverError("pom_policy 必须是 strict 或 gradle")
        self.pom_policy = pom_policy
        self.prefer_cache = bool(prefer_cache)
        self.allow_capabilities = bool(allow_capabilities)
        self.repositories = _normalize_repositories(repositories)
        self.cache_dir = Path(cache).expanduser().resolve()
        self.offline = bool(offline)
        self.timeout = timeout
        self.max_artifacts = max_artifacts
        if usage not in ("java-api", "java-runtime"):
            raise ResolverError("Gradle usage 必须是 java-api 或 java-runtime")
        if library_elements not in ("", "jar", "aar"):
            raise ResolverError("Gradle library_elements 必须是 jar 或 aar")
        if platform_type not in ("androidJvm", "jvm"):
            raise ResolverError("Gradle platform_type 必须是 androidJvm 或 jvm")
        if build_type not in ("release", "debug"):
            raise ResolverError("Gradle build_type 必须是 release 或 debug")
        self.usage = usage
        self.library_elements = library_elements
        self.platform_type = platform_type
        self.build_type = build_type
        self.request_attributes = {
            "org.gradle.category": "library",
            "org.gradle.usage": usage,
            "org.jetbrains.kotlin.platform.type": platform_type,
            "com.android.build.api.attributes.BuildTypeAttr": build_type,
        }
        if library_elements:
            self.request_attributes["org.gradle.libraryelements"] = library_elements

    def resolve(self, coordinates, *, lock_path, expected_sha256=None, refresh_lock=False,
                platform_coordinates=(), enforced_platform_coordinates=()):
        self.lock_file = Path(lock_path).expanduser().resolve()
        if self.offline and refresh_lock:
            raise ResolverError("offline=True 时不能刷新 lock JSON")
        self.expected_sha256 = _normalize_expected(expected_sha256 or {})
        self._models = {}
        self._pom_records = {}
        self._module_records = {}
        self._artifact_records = []
        self._gradle_constraints = {}
        self._prior_lock = self._read_lock()
        self._offline_records = {"poms": {}, "modules": {}, "artifacts": {}}
        roots = [Coordinate.parse(item) for item in coordinates]
        platform_roots = [Coordinate.parse(item) for item in platform_coordinates]
        enforced_platform_roots = [Coordinate.parse(item) for item in enforced_platform_coordinates]
        if not roots and not platform_roots and not enforced_platform_roots:
            raise ResolverError("至少需要一个 Maven 根坐标或 platform BOM 坐标")
        for coordinate in platform_roots + enforced_platform_roots:
            if coordinate.type not in ("", "pom") or coordinate.classifier:
                raise ResolverError(f"Gradle platform 根坐标必须是无 classifier 的 POM/BOM：{coordinate.notation}")
        root_names = [coordinate.notation for coordinate in roots]
        platform_names = [coordinate.pom_notation for coordinate in platform_roots]
        enforced_platform_names = [coordinate.pom_notation for coordinate in enforced_platform_roots]
        self._lock_header = {
            "format": _LOCK_FORMAT,
            "requested": root_names,
            "repositories": self.repositories,
            "expected_sha256": dict(sorted(self.expected_sha256.items())),
            "gradle_attributes": dict(sorted(self.request_attributes.items())),
            "platform_coordinates": platform_names,
            "enforced_platform_coordinates": enforced_platform_names,
        }
        prior_compatible = self._prior_lock is not None and all(
            self._prior_lock.get(key) == value for key, value in self._lock_header.items()
        )
        if prior_compatible:
            self._offline_records = self._index_lock_records(self._prior_lock)
        elif self.offline:
            raise ResolverError("离线解析需要与当前坐标、仓库和校验 hash 完全匹配的 BM lock JSON")
        self._allow_cache_fallback = prior_compatible and not refresh_lock

        module_aliases = {}

        def selection_key(coordinate, model):
            variant = model.module_variant
            outer_ga = (coordinate.group, coordinate.artifact)
            candidate_ga = None
            if variant is not None and variant.module_coordinate:
                actual = Coordinate.parse(variant.module_coordinate)
                candidate_ga = (actual.group, actual.artifact)
            previous = module_aliases.get(outer_ga)
            if previous is not None and (candidate_ga is None or candidate_ga == outer_ga):
                actual_ga = previous
            else:
                actual_ga = candidate_ga
                if candidate_ga is not None and candidate_ga != outer_ga:
                    previous = module_aliases.setdefault(outer_ga, candidate_ga)
                    if previous != candidate_ga:
                        raise ResolverError(
                            f"Gradle available-at 目标不一致：{coordinate.group}:{coordinate.artifact} -> "
                            f"{previous[0]}:{previous[1]} / {candidate_ga[0]}:{candidate_ga[1]}")
            if actual_ga is not None:
                coordinate = Coordinate(actual_ga[0], actual_ga[1], coordinate.version,
                                        coordinate.type, coordinate.classifier)
            return coordinate.artifact_key

        def resolve_versions(pins):
            selected = {}
            selected_scopes = {}
            requested_versions = {}

            def record_request(coordinate):
                key = (coordinate.group, coordinate.artifact)
                current = requested_versions.get(key)
                if current is None or _version_sort_key(coordinate.version) > _version_sort_key(current):
                    requested_versions[key] = coordinate.version

            def settle(coordinate):
                resolved = self._resolve_gradle_version(coordinate)
                if resolved.version:
                    record_request(resolved)
                pinned = pins.get((resolved.group, resolved.artifact))
                if pinned is not None:
                    constraints = self._gradle_constraints.get((resolved.group, resolved.artifact), ())
                    if (not any(item.enforced for item in constraints)
                            and _version_sort_key(pinned) > _version_sort_key(resolved.version)):
                        resolved = Coordinate(resolved.group, resolved.artifact, pinned,
                                              resolved.type, resolved.classifier)
                return resolved

            root_models = []
            for coordinates_to_load, category in ((platform_roots, "platform"),
                                                  (enforced_platform_roots, "enforced-platform")):
                for coordinate in coordinates_to_load:
                    coordinate = settle(coordinate)
                    model = self._load_model(coordinate.group, coordinate.artifact, coordinate.version, (),
                                             platform_category=category)
                    if model.packaging != "pom":
                        raise ResolverError(f"Gradle platform 根必须解析到 Maven packaging=pom：{coordinate.pom_notation}")
                    self._add_gradle_constraints(model, enforced=(category == "enforced-platform"))
            for root in roots:
                root = settle(root)
                model = self._load_model(root.group, root.artifact, root.version, (), preferred_type=root.type)
                resolved_root = root.with_type(root.type or self._model_artifact_type(model))
                if resolved_root.type == "pom":
                    raise ResolverError(f"根坐标不是可下载的 JAR/AAR：{resolved_root.notation}")
                key = selection_key(resolved_root, model)
                if key not in selected:
                    selected[key] = (resolved_root, model)
                    selected_scopes[key] = "compile"
                    root_models.append((resolved_root, model))
                self._add_gradle_constraints(model)

            queue = deque()
            for coordinate, model in root_models:
                for dependency in model.dependencies:
                    queue.append((dependency, (), "compile", 1, True))

            expanded = set()
            unresolved = []
            while queue or unresolved:
                if not queue:
                    dependency, inherited_exclusions, parent_scope, depth, direct = unresolved.pop(0)
                else:
                    dependency, inherited_exclusions, parent_scope, depth, direct = queue.popleft()
                if depth > self.max_artifacts:
                    raise ResolverError(f"Maven 依赖深度超过限制 {self.max_artifacts}")
                if dependency.scope == "test" or (dependency.scope == "provided" and not direct) or (dependency.optional and not direct):
                    continue
                if dependency.scope == "system":
                    raise ResolverError(f"不支持 system scope：{dependency.coordinate.notation}")
                if dependency.scope == "import":
                    raise ResolverError(f"scope=import 只能出现在 dependencyManagement：{dependency.coordinate.notation}")
                if dependency.scope not in ("", "compile", "runtime", "provided"):
                    raise ResolverError(f"不支持 Maven scope {dependency.scope!r}：{dependency.coordinate.notation}")
                coordinate = dependency.coordinate
                if self._is_excluded(coordinate, inherited_exclusions):
                    continue
                if not coordinate.version and not self._gradle_constraints.get((coordinate.group, coordinate.artifact)):
                    if queue:
                        unresolved.append((dependency, inherited_exclusions, parent_scope, depth, direct))
                        if len(unresolved) > self.max_artifacts:
                            raise ResolverError("Gradle dependency constraints 无法闭合未定版本依赖")
                        continue
                    raise ResolverError(f"Gradle module dependency 未声明版本且无 BOM/constraint：{coordinate.group}:{coordinate.artifact}")
                coordinate = settle(coordinate)
                if dependency.platform_category:
                    category = dependency.platform_category
                    if category not in ("platform", "enforced-platform"):
                        raise ResolverError(f"不支持 Gradle platform category {category!r}：{coordinate.pom_notation}")
                    model = self._load_model(coordinate.group, coordinate.artifact, coordinate.version, (),
                                             dependency.variant_attributes, category)
                    self._add_gradle_constraints(model, enforced=(category == "enforced-platform"))
                    path_exclusions = tuple(sorted(set(inherited_exclusions).union(dependency.exclusions)))
                    state = (coordinate.pom_notation, category, path_exclusions)
                    if state not in expanded:
                        expanded.add(state)
                        for child in model.dependencies:
                            queue.append((child, path_exclusions, parent_scope, depth + 1, False))
                    continue
                if coordinate.type == "pom":
                    raise ResolverError(f"POM dependency 只能作 BOM import，不能當作二进位依赖：{coordinate.notation}")
                scope = dependency.scope if direct and dependency.scope == "provided" else (
                    "runtime" if parent_scope == "runtime" or dependency.scope == "runtime" else "compile")
                if dependency.scope == "provided":
                    coordinate = coordinate.with_type(coordinate.type or "jar")
                path_exclusions = tuple(sorted(set(inherited_exclusions).union(dependency.exclusions)))
                model = self._load_model(coordinate.group, coordinate.artifact, coordinate.version, (),
                                         dict(dependency.variant_attributes), preferred_type=coordinate.type)
                coordinate = coordinate.with_type(coordinate.type or self._model_artifact_type(model))
                key = selection_key(coordinate, model)
                selected_entry = selected.get(key)
                selected_coordinate = selected_entry[0] if selected_entry else None
                if selected_coordinate is not None and selected_coordinate.version != coordinate.version:
                    continue
                if selected_scopes.get(key) == "runtime" and scope == "compile":
                    selected_scopes[key] = "compile"
                elif key not in selected_scopes:
                    selected_scopes[key] = scope
                state = (coordinate.notation, scope, path_exclusions)
                if state in expanded:
                    continue
                expanded.add(state)
                if len(expanded) > self.max_artifacts:
                    raise ResolverError(f"Maven 依赖节点超过限制 {self.max_artifacts}")
                self._add_gradle_constraints(model)
                if selected_entry is None:
                    selected[key] = (coordinate, model)
                for child in model.dependencies:
                    queue.append((child, path_exclusions, scope, depth + 1, False))
            return selected, selected_scopes, requested_versions

        pins = {}
        while True:
            module_aliases.clear()
            self._gradle_constraints = {}
            selected, selected_scopes, requested_versions = resolve_versions(pins)
            updated_pins = dict(pins)
            for (group, artifact), version in requested_versions.items():
                constraints = self._gradle_constraints.get((group, artifact), ())
                if any(item.enforced for item in constraints):
                    continue
                current = updated_pins.get((group, artifact))
                if current is None or _version_sort_key(version) > _version_sort_key(current):
                    updated_pins[(group, artifact)] = version
            for (group, artifact), constraints in self._gradle_constraints.items():
                if any(item.enforced for item in constraints):
                    continue
                for item in constraints:
                    current = updated_pins.get((group, artifact))
                    if current is None or _version_sort_key(item.version) > _version_sort_key(current):
                        updated_pins[(group, artifact)] = item.version
            if updated_pins == pins:
                break
            pins = updated_pins

        resolved = []
        for coordinate, model in selected.values():
            variant = model.module_variant
            if variant is not None and not variant.artifact_file:
                continue
            artifact_file = variant.artifact_file if variant else coordinate.artifact_path()
            artifact_repository = variant.module_repository if variant else ""
            relative_path = self._artifact_relative_path(coordinate, artifact_file, bool(variant))
            expected = self._expected_for("artifact", coordinate)
            if variant and variant.artifact_sha256:
                if expected and expected != variant.artifact_sha256:
                    raise ResolverError(f"Gradle module artifact hash 与 expected_sha256 不一致：{coordinate.notation}")
                expected = variant.artifact_sha256
            size, repository, digest = self._fetch("artifact", coordinate, relative_path, expected,
                                                   artifact_file=artifact_file if variant else "")
            if artifact_repository and repository != artifact_repository:
                raise ResolverError(f"Gradle module 与 artifact repository 不一致：{coordinate.notation}")
            path = self._cache_path(repository, relative_path)
            if variant and variant.artifact_size is not None and size != variant.artifact_size:
                raise ResolverError(f"Gradle module artifact size 不匹配：{coordinate.notation}，"
                                    f"期望 {variant.artifact_size}，实际 {size}")
            class_jars, resource_paths, metadata_paths, aar_root, aar_entries = self._materialize(coordinate, path, digest)
            scope_key = selection_key(coordinate, model)
            resolved.append(Artifact(coordinate, path, digest, repository, selected_scopes[scope_key],
                                    class_jars, resource_paths, metadata_paths, aar_root,
                                    variant.module_coordinate if variant else "",
                                    variant.name if variant else "", variant.attributes if variant else {},
                                    variant.module_sha256 if variant else "", artifact_file))
            self._artifact_records.append({
                "coordinate": coordinate.notation,
                "repository": repository,
                "sha256": digest,
                "type": coordinate.type,
                "classifier": coordinate.classifier,
                "scope": selected_scopes[scope_key],
                "file": artifact_file,
                "path": relative_path,
                "module_coordinate": variant.module_coordinate if variant else "",
                "variant_name": variant.name if variant else "",
                "variant_attributes": variant.attributes if variant else {},
                "module_sha256": variant.module_sha256 if variant else "",
                "aar_entries": aar_entries,
            })

        payload = dict(self._lock_header)
        payload["poms"] = sorted(self._pom_records.values(), key=lambda item: item["coordinate"])
        payload["modules"] = sorted(self._module_records.values(), key=lambda item: item["coordinate"])
        payload["artifacts"] = sorted(self._artifact_records, key=lambda item: item["coordinate"])
        if self.offline:
            if payload != self._prior_lock:
                raise ResolverError("离线缓存内容与 BM lock JSON 不一致，拒绝返回不精确的依赖结果")
            return Resolution(tuple(resolved), self.lock_file)
        if prior_compatible and not refresh_lock:
            for field in ("poms", "modules", "artifacts"):
                if payload[field] != self._prior_lock[field]:
                    raise ResolverError(f"Maven {field} 与现有 lock JSON 不一致；内容或依赖图已变化，请显式 refresh_lock=True 更新")
        self._write_lock(payload)
        return Resolution(tuple(resolved), self.lock_file)

    def _packaging_type(self, packaging):
        packaging = (packaging or "jar").strip()
        if packaging == "aar":
            return "aar"
        if packaging in ("jar", "bundle", "maven-plugin"):
            return "jar"
        if packaging == "pom":
            return "pom"
        raise ResolverError(f"不支持按 Maven packaging 推断 artifact type：{packaging!r}")

    def _load_model(self, group, artifact, version, stack, variant_attributes=None,
                    platform_category="", preferred_type=""):
        identity = (group, artifact, version)
        variant_attributes = dict(variant_attributes or {})
        model_key = (identity, tuple(sorted(variant_attributes.items())), platform_category, preferred_type)
        if identity in stack:
            chain = " -> ".join(f"{g}:{a}:{v}" for g, a, v in stack + (identity,))
            raise ResolverError(f"Maven parent/BOM 循环引用：{chain}")
        if model_key in self._models:
            return self._models[model_key]
        request_coordinate = Coordinate(group, artifact, version, "pom")
        expected = self._expected_for("pom", request_coordinate)
        data, repository, digest = self._fetch("pom", request_coordinate, request_coordinate.pom_path(), expected)
        self._pom_records[request_coordinate.pom_notation] = {
            "coordinate": request_coordinate.pom_notation,
            "repository": repository,
            "sha256": digest,
        }
        try:
            root = ET.fromstring(data)
        except ET.ParseError as exc:
            raise ResolverError(f"POM XML 无法解析 {request_coordinate.pom_notation}: {exc}") from exc

        if self.pom_policy == "strict" and _children(root, "profiles"):
            raise ResolverError(f"POM 含 profile；当前 resolver 不猜测 Maven profile 激活结果：{request_coordinate.pom_notation}")
        repositories_node = _child(root, "repositories")
        if self.pom_policy == "strict" and repositories_node is not None and _children(repositories_node, "repository"):
            raise ResolverError(f"POM 声明了额外 repositories；请显式传入仓库列表：{request_coordinate.pom_notation}")
        relocation = _child(_child(root, "distributionManagement"), "relocation")
        if relocation is not None:
            raise ResolverError(f"不支持 Maven relocation：{request_coordinate.pom_notation}")

        parent_node = _child(root, "parent")
        raw_properties = {}
        properties_node = _child(root, "properties")
        if properties_node is not None:
            raw_properties = {_local_name(item.tag): (item.text or "").strip() for item in list(properties_node)}

        parent_model = None
        parent_identity = None
        if parent_node is not None:
            parent_group = _text(parent_node, "groupId")
            parent_artifact = _text(parent_node, "artifactId")
            parent_version = _text(parent_node, "version")
            interim_builtins = {
                "project.groupId": group,
                "pom.groupId": group,
                "project.artifactId": artifact,
                "pom.artifactId": artifact,
                "project.version": version,
                "pom.version": version,
            }
            parent_group = self._expand(parent_group, raw_properties, interim_builtins, request_coordinate.pom_notation)
            parent_artifact = self._expand(parent_artifact, raw_properties, interim_builtins, request_coordinate.pom_notation)
            parent_version = self._expand(parent_version, raw_properties, interim_builtins, request_coordinate.pom_notation)
            _validate_part("parent.groupId", parent_group, allow_dots=True)
            _validate_part("parent.artifactId", parent_artifact)
            _validate_version(parent_version)
            parent_identity = (parent_group, parent_artifact, parent_version)
            relative_path = _text(parent_node, "relativePath")
            if self.pom_policy == "strict" and relative_path:
                raise ResolverError(f"不支持 parent.relativePath={relative_path!r}；仅从显式 Maven 仓库解析父 POM：{request_coordinate.pom_notation}")
            parent_model = self._load_model(*parent_identity, stack + (identity,))

        inherited_properties = dict(parent_model.properties) if parent_model else {}
        inherited_properties.update(raw_properties)
        builtins = {}
        if parent_model:
            builtins.update({
                "project.parent.groupId": parent_model.coordinate.group,
                "pom.parent.groupId": parent_model.coordinate.group,
                "project.parent.artifactId": parent_model.coordinate.artifact,
                "pom.parent.artifactId": parent_model.coordinate.artifact,
                "project.parent.version": parent_model.coordinate.version,
                "pom.parent.version": parent_model.coordinate.version,
            })

        artifact_text = _text(root, "artifactId") or artifact
        effective_artifact = self._expand(artifact_text, inherited_properties, builtins, request_coordinate.pom_notation)
        group_text = _text(root, "groupId") or (parent_model.coordinate.group if parent_model else group)
        effective_group = self._expand(group_text, inherited_properties,
                                       dict(builtins, **{"project.artifactId": effective_artifact,
                                                        "pom.artifactId": effective_artifact}),
                                       request_coordinate.pom_notation)
        version_text = _text(root, "version") or (parent_model.coordinate.version if parent_model else version)
        partial = dict(builtins)
        partial.update({"project.groupId": effective_group, "pom.groupId": effective_group,
                        "project.artifactId": effective_artifact, "pom.artifactId": effective_artifact})
        effective_version = self._expand(version_text, inherited_properties, partial, request_coordinate.pom_notation)
        _validate_part("effective.groupId", effective_group, allow_dots=True)
        _validate_part("effective.artifactId", effective_artifact)
        _validate_version(effective_version)
        builtins.update({
            "project.groupId": effective_group,
            "pom.groupId": effective_group,
            "project.artifactId": effective_artifact,
            "pom.artifactId": effective_artifact,
            "project.version": effective_version,
            "pom.version": effective_version,
        })
        properties = {}
        for key, value in inherited_properties.items():
            try:
                properties[key] = self._expand(value, inherited_properties, builtins,
                                               request_coordinate.pom_notation, (key,))
            except ResolverError:
                properties[key] = value

        packaging = self._expand(_text(root, "packaging") or "jar", properties, builtins,
                                 request_coordinate.pom_notation)
        if self.prefer_cache and b"published-with-gradle-metadata" not in data:
            module_result = None
            module_key = request_coordinate.pom_notation
            self._module_records[module_key] = {
                "coordinate": module_key, "present": False,
                "repositories": list(self.repositories), "selected": {},
            }
        else:
            module_result = self._check_module_metadata(request_coordinate)
        module_variant = None
        module_repository = ""
        module_digest = ""
        module_constraints = ()
        if module_result is not None:
            module_data, module_repository, module_digest = module_result
            module_variant, module_dependencies, module_constraints = self._select_module_variant(
                module_data, request_coordinate, packaging, variant_attributes or {}, platform_category,
                preferred_type)
        if parent_model:
            management = dict(parent_model.dependency_management)
            inherited_dependencies = list(parent_model.dependencies)
        else:
            management = {}
            inherited_dependencies = []

        management_node = _child(_child(root, "dependencyManagement"), "dependencies")
        imported = {}
        local_management = []
        for node in _children(management_node, "dependency"):
            entry = self._parse_dependency(node, properties, builtins, request_coordinate.pom_notation,
                                           management=True)
            if entry.scope == "import":
                if entry.coordinate.type != "pom":
                    raise ResolverError(f"BOM import 必须显式 type=pom：{entry.coordinate.notation}")
                if not entry.coordinate.version:
                    raise ResolverError(f"BOM import 缺少 version：{entry.coordinate.notation}")
                bom = self._load_model(entry.coordinate.group, entry.coordinate.artifact,
                                       entry.coordinate.version, stack + (identity,),
                                       platform_category="platform")
                if bom.packaging != "pom":
                    raise ResolverError(f"BOM packaging 必须是 pom：{entry.coordinate.notation} 实际为 {bom.packaging}")
                for key, value in bom.dependency_management.items():
                    imported.setdefault(key, value)
            else:
                local_management.append(entry)
        management.update(imported)
        for entry in local_management:
            key = entry.coordinate.artifact_key
            management[key] = self._merge_managed(entry, management.get(key))

        local_dependencies = []
        dependencies_node = _child(root, "dependencies")
        for node in _children(dependencies_node, "dependency"):
            entry = self._parse_dependency(node, properties, builtins, request_coordinate.pom_notation)
            if entry.scope == "import":
                raise ResolverError(f"scope=import 出现在非 dependencyManagement 中：{entry.coordinate.notation}")
            managed = management.get(entry.coordinate.artifact_key)
            effective = self._apply_management(entry, managed, request_coordinate.pom_notation)
            key = effective.coordinate.artifact_key
            for index, previous in enumerate(inherited_dependencies):
                if previous.coordinate.artifact_key == key:
                    inherited_dependencies[index] = effective
                    break
            else:
                inherited_dependencies.append(effective)
            local_dependencies.append(effective)

        model_coordinate = Coordinate(effective_group, effective_artifact, effective_version, "pom")
        if (effective_group, effective_artifact, effective_version) != identity:
            raise ResolverError(f"POM effective coordinates {model_coordinate.pom_notation} 不匹配请求 {request_coordinate.pom_notation}")
        if module_variant is not None:
            inherited_dependencies = list(module_dependencies)
        model = _Model(model_coordinate, packaging, properties, tuple(inherited_dependencies), management,
                       tuple(module_constraints), module_variant, module_repository, module_digest)
        self._models[model_key] = model
        return model

    def _parse_dependency(self, node, properties, builtins, context, management=False):
        def value(name, default=""):
            text = _text(node, name)
            return self._expand(text, properties, builtins, context) if text else default

        group = value("groupId")
        artifact = value("artifactId")
        version = _normalize_exact_version(value("version"))
        artifact_type = value("type")
        if artifact_type == "bundle":
            artifact_type = "jar"
        classifier = value("classifier")
        scope = value("scope")
        optional_text = value("optional")
        if not group or not artifact:
            raise ResolverError(f"POM dependency 缺少 groupId/artifactId：{context}")
        _validate_part("dependency.groupId", group, allow_dots=True)
        _validate_part("dependency.artifactId", artifact)
        if version:
            _validate_version(version)
        if artifact_type and artifact_type not in _TYPES:
            raise ResolverError(f"不支持 Maven dependency type {artifact_type!r}：{group}:{artifact}:{version}")
        if artifact_type == "test-jar" and not classifier:
            classifier = "tests"
        if classifier:
            _validate_part("dependency.classifier", classifier)
        if scope and scope not in ("compile", "runtime", "provided", "test", "system", "import"):
            raise ResolverError(f"不支持 Maven scope {scope!r}：{group}:{artifact}:{version}")
        if scope == "system":
            raise ResolverError(f"不支持 system scope/systemPath：{group}:{artifact}:{version}")
        if optional_text and optional_text.lower() not in ("true", "false"):
            raise ResolverError(f"无效 Maven optional 值 {optional_text!r}：{group}:{artifact}:{version}")
        optional = optional_text.lower() == "true" if optional_text else None
        exclusions = []
        exclusions_node = _child(node, "exclusions")
        for exclusion in _children(exclusions_node, "exclusion"):
            excluded_group = self._expand(_text(exclusion, "groupId"), properties, builtins, context)
            excluded_artifact = self._expand(_text(exclusion, "artifactId"), properties, builtins, context)
            if not excluded_group or not excluded_artifact:
                raise ResolverError(f"Maven exclusion 缺少 groupId/artifactId：{context}")
            if excluded_group != "*":
                _validate_part("exclusion.groupId", excluded_group, allow_dots=True)
            if excluded_artifact != "*":
                _validate_part("exclusion.artifactId", excluded_artifact)
            exclusions.append((excluded_group, excluded_artifact))
        return _Dependency(Coordinate(group, artifact, version, artifact_type, classifier), scope, optional,
                           tuple(dict.fromkeys(exclusions)))

    def _merge_managed(self, entry, inherited):
        if inherited is None:
            return entry
        coordinate = Coordinate(entry.coordinate.group, entry.coordinate.artifact,
                                entry.coordinate.version or inherited.coordinate.version,
                                entry.coordinate.type or inherited.coordinate.type,
                                entry.coordinate.classifier or inherited.coordinate.classifier)
        return _Dependency(
            coordinate,
            entry.scope or inherited.scope,
            entry.optional if entry.optional is not None else inherited.optional,
            tuple(dict.fromkeys(inherited.exclusions + entry.exclusions)),
        )

    def _apply_management(self, dependency, managed, context):
        coordinate = dependency.coordinate
        version = coordinate.version or (managed.coordinate.version if managed else "")
        if not version:
            raise ResolverError(f"dependency 未声明 version，dependencyManagement 也无匹配项：{coordinate.group}:{coordinate.artifact}")
        _validate_version(version)
        scope = dependency.scope or (managed.scope if managed else "") or "compile"
        optional = dependency.optional if dependency.optional is not None else (managed.optional if managed else None)
        exclusions = tuple(dict.fromkeys((managed.exclusions if managed else ()) + dependency.exclusions))
        return _Dependency(Coordinate(coordinate.group, coordinate.artifact, version, coordinate.type,
                                      coordinate.classifier), scope, bool(optional), exclusions)

    def _expand(self, text, properties, builtins, context, stack=()):
        if text is None:
            return ""
        def replace(match):
            key = match.group(1)
            if key in builtins:
                return str(builtins[key])
            if key not in properties:
                raise ResolverError(f"POM 含无法解析的属性 ${{{key}}}：{context}")
            if key in stack:
                raise ResolverError(f"POM 属性循环引用 {' -> '.join(stack + (key,))}：{context}")
            return self._expand(properties[key], properties, builtins, context, stack + (key,))
        result = text
        for _ in range(32):
            updated = _PROPERTY.sub(replace, result)
            if updated == result:
                return result
            result = updated
        raise ResolverError(f"POM 属性展开超过 32 层：{context}")

    def _is_excluded(self, coordinate, exclusions):
        return any((group == "*" or group == coordinate.group) and
                   (artifact == "*" or artifact == coordinate.artifact)
                   for group, artifact in exclusions)

    def _expected_for(self, kind, coordinate):
        if kind == "pom":
            return self.expected_sha256.get(f"pom:{coordinate.pom_notation}")
        return self.expected_sha256.get(coordinate.notation) or self.expected_sha256.get(coordinate.pom_notation)

    def _fetch(self, kind, coordinate, relative_path, expected, *, artifact_file=""):
        """Return POM bytes or verified artifact length, repository and SHA-256."""
        artifact = kind == "artifact"
        if self.offline:
            records = self._offline_records["poms" if kind == "pom" else "artifacts"]
            key = coordinate.pom_notation if kind == "pom" else coordinate.notation
            record = records.get(key)
            if record is None:
                raise ResolverError(f"BM lock JSON 缺少离线 {kind} 记录：{key}")
            repository = record.get("repository")
            digest = record.get("sha256")
            if repository not in self.repositories or not _SHA256.fullmatch(str(digest or "")):
                raise ResolverError(f"BM lock JSON 的离线记录无效：{key}")
            if kind == "artifact" and record.get("path") != relative_path:
                raise ResolverError(f"BM lock JSON 的 artifact path 与 metadata 不一致：{key}")
            if kind == "artifact" and artifact_file and record.get("file") != artifact_file:
                raise ResolverError(f"BM lock JSON 的 artifact file 与 metadata 不一致：{key}")
            path = self._cache_path(repository, relative_path)
            cached = self._read_cache(path, digest, size_only=artifact)
            if cached is None:
                raise ResolverError(f"BM cache 离线精确命中失败（缺失或 hash 不符）：{key} @ {repository}")
            if expected and digest != expected:
                raise ResolverError(f"SHA-256 校验失败：{key}，期望 {expected}，实际 {digest}")
            return cached[0], repository, digest

        if self.prefer_cache:
            for repository in self.repositories:
                cached = self._read_cache(self._cache_path(repository, relative_path), expected, size_only=artifact)
                if cached is not None:
                    return cached[0], repository, cached[1]
        network_failures = []
        for repository in self.repositories:
            try:
                data = self._download(repository, relative_path)
            except _NotFound:
                continue
            except _NetworkFailure as exc:
                network_failures.append((repository, str(exc)))
                continue
            digest = hashlib.sha256(data).hexdigest()
            if expected and digest != expected:
                raise ResolverError(f"SHA-256 校验失败：{coordinate.notation}，期望 {expected}，实际 {digest}")
            if self._allow_cache_fallback:
                records = self._offline_records["poms" if kind == "pom" else "artifacts"]
                key = coordinate.pom_notation if kind == "pom" else coordinate.notation
                locked = records.get(key)
                if locked and locked.get("sha256") != digest:
                    raise ResolverError(f"Maven 内容与现有 lock hash 不一致：{key}；请显式 refresh_lock=True 更新")
            if artifact_file:
                locked = self._offline_records["artifacts"].get(coordinate.notation)
                if self._allow_cache_fallback and locked and locked.get("path") != relative_path:
                    raise ResolverError(f"Gradle module artifact URL 与现有 lock 不一致：{coordinate.notation}")
            self._write_cache(repository, relative_path, data, digest)
            return len(data) if artifact else data, repository, digest

        if network_failures:
            if self._allow_cache_fallback:
                lock_records = self._offline_records["poms" if kind == "pom" else "artifacts"]
                lock_key = coordinate.pom_notation if kind == "pom" else coordinate.notation
                lock_record = lock_records.get(lock_key)
                for repository, _ in network_failures:
                    if not lock_record or lock_record.get("repository") != repository:
                        continue
                    if kind == "artifact" and lock_record.get("path") != relative_path:
                        continue
                    if kind == "artifact" and artifact_file and lock_record.get("file") != artifact_file:
                        continue
                    locked_hash = lock_record.get("sha256")
                    if not _SHA256.fullmatch(str(locked_hash or "")) or (expected and expected != locked_hash):
                        continue
                    path = self._cache_path(repository, relative_path)
                    cached = self._read_cache(path, locked_hash, size_only=artifact)
                    if cached is not None:
                        return cached[0], repository, locked_hash
        attempted = ", ".join(self.repositories)
        if network_failures:
            detail = "; ".join(f"{repo}: {message}" for repo, message in network_failures)
            raise ResolverError(f"Maven 下载失败且 BM cache 无精确可用副本：{coordinate.notation} ({relative_path})；{detail}")
        raise ResolverError(f"所有 Maven 仓库均未找到 {coordinate.notation} ({relative_path})：{attempted}")

    def _download(self, repository, relative_path):
        if repository.startswith("file://"):
            parsed = urllib.parse.urlsplit(repository)
            path = Path(urllib.request.url2pathname(parsed.path)) / Path(*PurePosixPath(relative_path).parts)
            try:
                return path.read_bytes()
            except FileNotFoundError as exc:
                raise _NotFound() from exc
            except OSError as exc:
                raise _NetworkFailure(str(exc)) from exc
        url = repository.rstrip("/") + "/" + urllib.parse.quote(relative_path, safe="/-._")
        request = urllib.request.Request(url, headers={"User-Agent": "BM-Maven-Resolver/1"})
        for attempt in range(3):
            try:
                with urllib.request.urlopen(request, timeout=self.timeout) as response:
                    return response.read()
            except urllib.error.HTTPError as exc:
                if exc.code in (404, 410):
                    raise _NotFound() from exc
                if attempt == 2:
                    raise _NetworkFailure(f"HTTP {exc.code}") from exc
            except (http.client.HTTPException, urllib.error.URLError, TimeoutError, OSError) as exc:
                if attempt == 2:
                    raise _NetworkFailure(str(exc)) from exc

    def _cache_path(self, repository, relative_path):
        repository_id = hashlib.sha256(repository.encode("utf-8")).hexdigest()
        return self.cache_dir / "repositories" / repository_id / Path(*PurePosixPath(relative_path).parts)

    def _read_cache(self, path, expected=None, *, size_only=False):
        marker = Path(str(path) + ".bm-sha256")
        try:
            digest = marker.read_text(encoding="ascii").strip().lower()
            if not _SHA256.fullmatch(digest) or (expected and digest != expected):
                return None
            if size_only:
                result = 0
                actual = hashlib.sha256()
                with path.open("rb") as stream:
                    while block := stream.read(256 * 1024):
                        actual.update(block)
                        result += len(block)
            else:
                result = path.read_bytes()
                actual = hashlib.sha256(result)
        except OSError:
            return None
        return (result, digest) if actual.hexdigest() == digest else None

    def _write_cache(self, repository, relative_path, data, digest):
        path = self._cache_path(repository, relative_path)
        path.parent.mkdir(parents=True, exist_ok=True)
        self._atomic_write(path, data)
        self._atomic_write(Path(str(path) + ".bm-sha256"), (digest + "\n").encode("ascii"))

    @staticmethod
    def _expanded_outputs(target, entries):
        class_jars = []
        classes = target / "classes.jar"
        if classes.is_file():
            class_jars.append(classes)
        libs = target / "libs"
        if libs.is_dir():
            class_jars.extend(sorted(item for item in libs.rglob("*.jar") if item.is_file()))
        resource_paths = []
        metadata_paths = []
        metadata_names = {"AndroidManifest.xml", "R.txt", "public.txt", "proguard.txt",
                          "consumer-rules.pro", "lint.jar", "annotations.zip"}
        for name in entries:
            source_path = target.joinpath(*PurePosixPath(name).parts)
            if name.startswith(("res/", "assets/", "jni/")):
                resource_paths.append(source_path)
            if name in metadata_names:
                metadata_paths.append(source_path)
        return tuple(class_jars), tuple(resource_paths), tuple(metadata_paths), target, list(entries)

    def _expanded_reuse(self, target, coordinate, digest):
        manifest_path = target / ".bm-aar.json"
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return None
        if (manifest.get("schema") != 1 or manifest.get("coordinate") != coordinate.notation or
                manifest.get("sha256") != digest):
            return None
        entries = manifest.get("entries")
        files = manifest.get("files")
        if (not isinstance(entries, list) or not isinstance(files, dict) or
                entries != sorted(entries) or set(entries) != set(files)):
            return None
        for name in entries:
            path = target.joinpath(*PurePosixPath(name).parts)
            meta = files[name]
            try:
                if path.is_symlink() or not path.is_file() or path.stat().st_size != meta["size"]:
                    return None
                actual = hashlib.sha256(path.read_bytes()).hexdigest()
            except (OSError, KeyError, TypeError):
                return None
            if actual != meta.get("sha256"):
                return None
        return self._expanded_outputs(target, entries)

    def _materialize(self, coordinate, path, digest):
        if coordinate.type != "aar":
            return (path,), (), (), None, []
        key = hashlib.sha256((str(path) + "\0" + digest).encode("utf-8")).hexdigest()
        target = self.cache_dir / "expanded" / key
        reused = self._expanded_reuse(target, coordinate, digest)
        if reused is not None:
            return reused
        temporary = Path(tempfile.mkdtemp(prefix="aar-", dir=self.cache_dir))
        entries = []
        try:
            with zipfile.ZipFile(path) as archive:
                seen = set()
                for info in archive.infolist():
                    name = info.filename
                    if name.endswith("/"):
                        continue
                    pure = PurePosixPath(name)
                    if pure.is_absolute() or ".." in pure.parts or "\\" in name or not pure.parts:
                        raise ResolverError(f"AAR 含不安全 ZIP 路径：{name!r} ({coordinate.notation})")
                    mode = info.external_attr >> 16
                    if stat.S_ISLNK(mode):
                        raise ResolverError(f"AAR 含符号链接：{name!r} ({coordinate.notation})")
                    normalized = pure.as_posix()
                    if normalized in seen:
                        raise ResolverError(f"AAR ZIP 含重复文件：{normalized} ({coordinate.notation})")
                    seen.add(normalized)
                    destination = temporary.joinpath(*pure.parts)
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    with archive.open(info) as source, destination.open("wb") as output:
                        shutil.copyfileobj(source, output)
                    entries.append(normalized)
        except ResolverError:
            shutil.rmtree(temporary, ignore_errors=True)
            raise
        except (zipfile.BadZipFile, OSError, RuntimeError) as exc:
            shutil.rmtree(temporary, ignore_errors=True)
            raise ResolverError(f"AAR 无法安全展开：{coordinate.notation}: {exc}") from exc
        entries.sort()
        files = {}
        for name in entries:
            item = temporary.joinpath(*PurePosixPath(name).parts)
            files[name] = {"size": item.stat().st_size,
                           "sha256": hashlib.sha256(item.read_bytes()).hexdigest()}
        self._atomic_write(temporary / ".bm-aar.json", json.dumps({
            "schema": 1, "coordinate": coordinate.notation, "sha256": digest,
            "entries": entries, "files": files,
        }, sort_keys=True, separators=(",", ":")).encode("utf-8"))
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.exists():
            shutil.rmtree(target)
        os.replace(temporary, target)
        return self._expanded_outputs(target, entries)

    def _module_selection_key(self, category, edge_attributes, desired_elements):
        attributes = dict(self.request_attributes)
        attributes.update(edge_attributes or {})
        if category == "library":
            attributes["org.gradle.libraryelements"] = desired_elements
        return json.dumps({"attributes": attributes, "category": category},
                          sort_keys=True, separators=(",", ":"))

    def _select_module_variant(self, data, coordinate, packaging, edge_attributes,
                               platform_category, preferred_type):
        try:
            module = json.loads(data)
        except (json.JSONDecodeError, UnicodeDecodeError) as exc:
            raise ResolverError(f"Gradle module metadata JSON 无法解析：{coordinate.pom_notation}: {exc}") from exc
        if not isinstance(module, dict) or module.get("formatVersion") not in ("1.1", "1.2"):
            raise ResolverError(f"不支持 Gradle module metadata 格式：{coordinate.pom_notation}")
        if "available-at" in module:
            raise ResolverError(f"不支持 Gradle module available-at 重定向：{coordinate.pom_notation}")
        component = module.get("component", {})
        if component and (component.get("group"), component.get("module"), str(component.get("version"))) != (
                coordinate.group, coordinate.artifact, coordinate.version):
            outer = getattr(self, "_redirect_components", {}).get(coordinate.pom_notation)
            allowed = False
            if outer and isinstance(component, dict) and str(component.get("version")) == coordinate.version:
                outer_group, outer_artifact, outer_version = outer.split(":")
                component_url = component.get("url", "")
                parsed = urllib.parse.urlsplit(component_url) if isinstance(component_url, str) else None
                if (parsed and component_url and not parsed.scheme and not parsed.netloc and
                        not parsed.query and not parsed.fragment and not component_url.startswith("/")):
                    base = f"{coordinate.group.replace('.', '/')}/{coordinate.artifact}/{coordinate.version}"
                    resolved = posixpath.normpath(posixpath.join(base, urllib.parse.unquote(parsed.path)))
                    expected = (f"{outer_group.replace('.', '/')}/{outer_artifact}/{outer_version}/"
                                f"{outer_artifact}-{outer_version}.module")
                    allowed = (
                        (component.get("group"), component.get("module")) == (outer_group, outer_artifact)
                        and resolved == expected and not resolved.startswith("../"))
            if not allowed and isinstance(component, dict) and str(component.get("version")) == coordinate.version:
                component_url = component.get("url", "")
                parsed = urllib.parse.urlsplit(component_url) if isinstance(component_url, str) else None
                cg, cm = component.get("group"), component.get("module")
                if (parsed and component_url and not parsed.scheme and not parsed.netloc and
                        not parsed.query and not parsed.fragment and not component_url.startswith("/") and
                        isinstance(cg, str) and isinstance(cm, str) and cg and cm):
                    base = f"{coordinate.group.replace('.', '/')}/{coordinate.artifact}/{coordinate.version}"
                    resolved = posixpath.normpath(posixpath.join(base, urllib.parse.unquote(parsed.path)))
                    expected = (f"{cg.replace('.', '/')}/{cm}/{coordinate.version}/"
                                f"{cm}-{coordinate.version}.module")
                    allowed = resolved == expected and not resolved.startswith("../")
            if not allowed:
                raise ResolverError(f"Gradle module component 与 POM 坐标不一致：{coordinate.pom_notation}")
        variants = module.get("variants")
        if not isinstance(variants, list) or not variants:
            raise ResolverError(f"Gradle module metadata 缺少 variants：{coordinate.pom_notation}")

        required = dict(self.request_attributes)
        required.update(edge_attributes or {})
        category = "platform" if platform_category in ("platform", "regular-platform", "enforced-platform") else "library"
        required["org.gradle.category"] = (
            "enforced-platform" if platform_category == "enforced-platform" else
            "platform" if category == "platform" else "library")
        if category == "platform":
            required.pop("org.gradle.libraryelements", None)
        desired_elements = self.library_elements or preferred_type
        if not desired_elements and packaging in ("jar", "bundle", "maven-plugin", "aar"):
            desired_elements = "aar" if packaging == "aar" else "jar"
        if category == "library":
            if desired_elements not in ("", "jar", "aar"):
                raise ResolverError(f"无法推断 Gradle variant 的 JAR/AAR 类型：{coordinate.pom_notation}")
            if desired_elements:
                required["org.gradle.libraryelements"] = desired_elements

        compatible = []
        common_names = []
        target_platform = required.get("org.jetbrains.kotlin.platform.type", self.platform_type)
        typed_platforms = {variant.get("attributes", {}).get("org.jetbrains.kotlin.platform.type")
                           for variant in variants if isinstance(variant, dict)}
        typed_platforms.discard(None)
        for variant in variants:
            if not isinstance(variant, dict) or not isinstance(variant.get("attributes", {}), dict):
                raise ResolverError(f"Gradle module variant 格式无效：{coordinate.pom_notation}")
            attrs = variant.get("attributes", {})
            metadata_only = (attrs.get("org.gradle.category") == "library" and
                             not variant.get("files") and "available-at" not in variant)
            variant_category = attrs.get("org.gradle.category")
            if variant_category == "common" or attrs.get("org.jetbrains.kotlin.platform.type") == "common":
                common_names.append(str(variant.get("name", "<unnamed>")))
            category_match = (variant_category == "library" if category == "library" else
                              variant_category in ("platform", "regular-platform", "enforced-platform"))
            if not category_match:
                continue
            if attrs.get("org.gradle.usage") != required["org.gradle.usage"] and not metadata_only:
                continue
            platform = attrs.get("org.jetbrains.kotlin.platform.type")
            platform_compatible = platform == target_platform or (
                target_platform == "androidJvm" and platform == "jvm")
            if not platform_compatible and (platform is not None or typed_platforms):
                continue
            if platform == "common":
                common_names.append(str(variant.get("name", "<unnamed>")))
                continue
            build_type = attrs.get("com.android.build.api.attributes.BuildTypeAttr")
            if build_type not in (None, self.build_type):
                continue
            if category == "library":
                elements = attrs.get("org.gradle.libraryelements")
                if desired_elements and elements not in (None, desired_elements):
                    continue
                files = variant.get("files", [])
                if not isinstance(files, list):
                    raise ResolverError(f"Gradle module variant files 格式无效：{coordinate.pom_notation}")
                suffixes = (desired_elements,) if desired_elements else ("jar", "aar")
                extension_candidates = [file for file in files if isinstance(file, dict) and
                                        str(file.get("name", file.get("url", ""))).lower().endswith(
                                            tuple("." + suffix for suffix in suffixes))]
                if "available-at" not in variant and elements is None and not extension_candidates and not metadata_only:
                    continue
            compatible.append(variant)

        if not compatible:
            if common_names:
                raise ResolverError(f"Gradle module 仅有 KMP common metadata，无法用于 {self.platform_type}："
                                    f"{coordinate.pom_notation} variants={','.join(common_names)}")
            raise ResolverError(f"Gradle module 无匹配 variant：{coordinate.pom_notation}，请求属性={required}")

        if compatible:
            def match_score(variant):
                attrs = variant.get("attributes", {})
                score = sum(attrs.get(key) == value for key, value in required.items())
                if target_platform == "androidJvm":
                    if attrs.get("org.jetbrains.kotlin.platform.type") == "androidJvm":
                        score += 2
                    if attrs.get("org.gradle.jvm.environment") == "android":
                        score += 1
                elif target_platform == "jvm":
                    if attrs.get("org.gradle.jvm.environment") == "standard-jvm":
                        score += 2
                return score
            best_score = max(match_score(variant) for variant in compatible)
            compatible = [variant for variant in compatible if match_score(variant) == best_score]

        checked = []
        for variant in compatible:
            attrs = variant.get("attributes", {})
            if variant.get("excludes"):
                raise ResolverError(f"不支持 Gradle variant exclusions：{coordinate.pom_notation}/{variant.get('name')}")
            unsupported = set(attrs) - {
                "org.gradle.category", "org.gradle.usage", "org.gradle.libraryelements",
                "org.jetbrains.kotlin.platform.type", "com.android.build.api.attributes.BuildTypeAttr",
                "org.gradle.jvm.version", "org.gradle.status", "org.gradle.dependency.bundling",
                "org.gradle.jvm.environment", "org.jetbrains.kotlin.localToProject",
            }
            if unsupported:
                raise ResolverError(f"Gradle variant 含不支持的属性 {sorted(unsupported)}："
                                    f"{coordinate.pom_notation}/{variant.get('name')}")
            if attrs.get("org.gradle.dependency.bundling", "external") != "external":
                raise ResolverError(f"不支持非 external Gradle variant：{coordinate.pom_notation}/{variant.get('name')}")
            if "org.gradle.jvm.version" in attrs:
                try:
                    jvm_version = int(attrs["org.gradle.jvm.version"])
                except (TypeError, ValueError) as exc:
                    raise ResolverError(f"Gradle variant 的 JVM 版本属性无效：{coordinate.pom_notation}") from exc
                if jvm_version > 21:
                    raise ResolverError(f"Gradle variant 要求高于 BM 支持范围的 JVM {jvm_version}：{coordinate.pom_notation}")
            capabilities = variant.get("capabilities", [])
            if capabilities:
                if not self.allow_capabilities:
                    raise ResolverError(f"不支持 Gradle variant capabilities：{coordinate.pom_notation}/{variant.get('name')}")
                if not isinstance(capabilities, list) or not any(
                        isinstance(item, dict) and item.get("group") == coordinate.group and
                        item.get("name") == coordinate.artifact for item in capabilities):
                    raise ResolverError(f"Gradle variant capabilities 缺少自身能力：{coordinate.pom_notation}/{variant.get('name')}")
            checked.append(variant)
        if len(checked) != 1:
            names = ", ".join(str(variant.get("name", "<unnamed>")) for variant in checked)
            raise ResolverError(f"Gradle variant 无法唯一选定：{coordinate.pom_notation}: {names}")

        variant = checked[0]
        name = variant.get("name")
        if not isinstance(name, str) or not name:
            raise ResolverError(f"Gradle variant 缺少名称：{coordinate.pom_notation}")
        if "available-at" in variant:
            return self._follow_module_redirect(variant, coordinate, packaging, edge_attributes,
                                                platform_category, preferred_type, name, attrs)
        dependency_nodes = variant.get("dependencies", [])
        constraint_nodes = variant.get("dependencyConstraints", [])
        if not isinstance(dependency_nodes, list) or not isinstance(constraint_nodes, list):
            raise ResolverError(f"Gradle variant dependencies/constraints 格式无效：{coordinate.pom_notation}/{name}")
        dependencies = tuple(self._parse_module_dependency(node, coordinate, name) for node in dependency_nodes)
        constraints = tuple(self._parse_module_constraint(node, coordinate, name) for node in constraint_nodes)
        artifact_file = ""
        artifact_sha256 = ""
        artifact_size = None
        if category == "library":
            files = variant.get("files", [])
            if files:
                candidates = [file for file in files if isinstance(file, dict) and
                              str(file.get("name", file.get("url", ""))).lower().endswith("." + desired_elements)]
                if coordinate.classifier:
                    candidates = [file for file in candidates if
                                  PurePosixPath(str(file.get("name", file.get("url", "")))).stem.endswith(
                                      "-" + coordinate.classifier)]
                if len(candidates) != 1:
                    raise ResolverError(f"Gradle variant artifact 无法唯一选定（需要一个 .{desired_elements}）："
                                        f"{coordinate.pom_notation}/{name}")
                file_record = candidates[0]
                artifact_file = self._module_file_url(coordinate, file_record.get("url", file_record.get("name", "")))
                artifact_sha256 = str(file_record.get("sha256", "")).lower()
                if artifact_sha256 and not _SHA256.fullmatch(artifact_sha256):
                    raise ResolverError(f"Gradle module artifact 的 SHA-256 格式无效：{coordinate.pom_notation}/{name}")
                artifact_size = file_record.get("size")
                if artifact_size is not None and (not isinstance(artifact_size, int) or artifact_size < 0):
                    raise ResolverError(f"Gradle module artifact 的 size 无效：{coordinate.pom_notation}/{name}")
        selection_key = self._module_selection_key(platform_category, edge_attributes, desired_elements)
        record = self._module_records.get(coordinate.pom_notation)
        if record is None:
            record = dict(self._offline_records.get("modules", {}).get(coordinate.pom_notation, {}))
        selected_record = {"variant": name, "attributes": attrs, "file": artifact_file,
                           "sha256": artifact_sha256, "size": artifact_size}
        locked_selected = record.get("selected", {}).get(selection_key)
        if self.offline and locked_selected != selected_record:
            raise ResolverError(f"BM lock JSON 的 Gradle variant 选择与当前请求不一致：{coordinate.pom_notation}")
        record.setdefault("selected", {})[selection_key] = selected_record
        self._module_records[coordinate.pom_notation] = record
        module_record = self._module_records[coordinate.pom_notation]
        return _ModuleVariant(name, dict(attrs), artifact_file, artifact_sha256, artifact_size,
                              coordinate.pom_notation, module_record["repository"],
                              module_record["sha256"]), dependencies, constraints

    def _follow_module_redirect(self, variant, coordinate, packaging, edge_attributes,
                                platform_category, preferred_type, name, attrs):
        redirect = variant.get("available-at")
        if not isinstance(redirect, dict):
            raise ResolverError(f"Gradle available-at 格式无效：{coordinate.pom_notation}/{name}")
        group, artifact, version = redirect.get("group"), redirect.get("module"), redirect.get("version")
        if not all(isinstance(value, str) and value for value in (group, artifact, version)):
            raise ResolverError(f"Gradle available-at 缺少完整坐标：{coordinate.pom_notation}/{name}")
        target = Coordinate(group, artifact, version, "pom")
        redirect_url = redirect.get("url", "")
        parsed = urllib.parse.urlsplit(redirect_url)
        if not redirect_url or parsed.scheme or parsed.netloc or parsed.query or parsed.fragment or redirect_url.startswith("/"):
            raise ResolverError(f"Gradle available-at URL 格式无效：{coordinate.pom_notation}/{name}")
        base = f"{coordinate.group.replace('.', '/')}/{coordinate.artifact}/{coordinate.version}"
        resolved_path = posixpath.normpath(posixpath.join(base, urllib.parse.unquote(parsed.path)))
        expected_path = f"{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.module"
        if resolved_path != expected_path or resolved_path.startswith("../"):
            raise ResolverError(f"Gradle available-at URL 与目标坐标不一致：{coordinate.pom_notation}/{name}")
        if target.pom_notation == coordinate.pom_notation:
            raise ResolverError(f"Gradle available-at 自引用：{coordinate.pom_notation}/{name}")
        redirects = getattr(self, "_module_redirects", set())
        if target.pom_notation in redirects:
            raise ResolverError(f"Gradle available-at 循环引用：{coordinate.pom_notation} -> {target.pom_notation}")
        self._module_redirects = redirects | {coordinate.pom_notation}
        redirect_components = dict(getattr(self, "_redirect_components", {}))
        redirect_components[target.pom_notation] = coordinate.pom_notation
        self._redirect_components = redirect_components
        try:
            target_model = self._load_model(target.group, target.artifact, target.version, (),
                                            dict(edge_attributes), platform_category, preferred_type)
        finally:
            self._module_redirects = redirects
            self._redirect_components = {key: value for key, value in redirect_components.items()
                                         if key != target.pom_notation}
        if target_model.module_variant is None:
            raise ResolverError(f"Gradle available-at 目标未选择 module variant：{target.pom_notation}")
        selected_variant = target_model.module_variant
        if selected_variant.module_repository != self._module_records[target.pom_notation]["repository"]:
            raise ResolverError(f"Gradle available-at 元数据仓库不一致：{target.pom_notation}")
        selection_key = self._module_selection_key(
            platform_category, edge_attributes,
            PurePosixPath(selected_variant.artifact_file).suffix.lstrip("."))
        outer = self._module_records.get(coordinate.pom_notation)
        if outer is None:
            outer = dict(self._offline_records.get("modules", {}).get(coordinate.pom_notation, {}))
        selection = {"variant": name, "attributes": attrs, "available_at": target.pom_notation,
                     "module_sha256": selected_variant.module_sha256}
        if self.offline and outer.get("selected", {}).get(selection_key) != selection:
            raise ResolverError(f"BM lock JSON 的 available-at 选择与当前请求不一致：{coordinate.pom_notation}")
        outer["selected"] = dict(outer.get("selected", {}))
        outer["selected"][selection_key] = selection
        self._module_records[coordinate.pom_notation] = outer
        return _ModuleVariant(name, dict(attrs), selected_variant.artifact_file,
                              selected_variant.artifact_sha256, selected_variant.artifact_size,
                              target.pom_notation, selected_variant.module_repository,
                              selected_variant.module_sha256), target_model.dependencies, target_model.constraints

    def _module_file_url(self, coordinate, value):
        if not isinstance(value, str) or not value:
            raise ResolverError(f"Gradle module artifact 缺少 URL：{coordinate.pom_notation}")
        parsed = urllib.parse.urlsplit(value)
        if parsed.scheme or parsed.netloc or parsed.query or parsed.fragment or value.startswith("/"):
            raise ResolverError(f"不支持绝对/带参数 Gradle module artifact URL：{coordinate.pom_notation}")
        decoded = urllib.parse.unquote(parsed.path)
        if "\\" in decoded:
            raise ResolverError(f"Gradle module artifact URL 含不安全路径：{coordinate.pom_notation}")
        prefix = f"{coordinate.group.replace('.', '/')}/{coordinate.artifact}/{coordinate.version}"
        module_root = f"{coordinate.group.replace('.', '/')}/{coordinate.artifact}/"
        resolved = posixpath.normpath(posixpath.join(prefix, decoded))
        if not resolved.startswith(module_root) or resolved == module_root.rstrip("/"):
            raise ResolverError(f"Gradle module artifact URL 含不安全路径：{coordinate.pom_notation}")
        return resolved

    def _parse_module_dependency(self, node, coordinate, variant_name):
        if not isinstance(node, dict):
            raise ResolverError(f"Gradle module dependency 格式无效：{coordinate.pom_notation}/{variant_name}")
        group, artifact = node.get("group"), node.get("module")
        if not isinstance(group, str) or not isinstance(artifact, str):
            raise ResolverError(f"Gradle module dependency 缺少 group/module：{coordinate.pom_notation}/{variant_name}")
        _validate_part("module dependency.group", group, allow_dots=True)
        _validate_part("module dependency.module", artifact)
        exclusions = []
        for exclusion in node.get("excludes") or ():
            if not isinstance(exclusion, dict):
                raise ResolverError(f"Gradle module dependency exclusion 格式无效：{coordinate.pom_notation}/{variant_name}")
            excluded_group, excluded_module = exclusion.get("group"), exclusion.get("module")
            if not isinstance(excluded_group, str) or not isinstance(excluded_module, str):
                raise ResolverError(f"Gradle module dependency exclusion 缺少 group/module：{coordinate.pom_notation}/{variant_name}")
            if excluded_group != "*":
                _validate_part("module exclusion.group", excluded_group, allow_dots=True)
            if excluded_module != "*":
                _validate_part("module exclusion.module", excluded_module)
            exclusions.append((excluded_group, excluded_module))
        if node.get("requestedCapabilities"):
            raise ResolverError(f"不支持 variant dependency requestedCapabilities：{coordinate.pom_notation}/{variant_name}")
        attrs = node.get("attributes", {})
        if not isinstance(attrs, dict):
            raise ResolverError(f"Gradle dependency attributes 格式无效：{coordinate.pom_notation}/{variant_name}")
        allowed_edge_attributes = {"org.gradle.category", "org.gradle.usage", "org.gradle.libraryelements",
                                   "org.jetbrains.kotlin.platform.type", "com.android.build.api.attributes.BuildTypeAttr"}
        if set(attrs) - allowed_edge_attributes:
            raise ResolverError(f"Gradle dependency 含无法处理的 variant attributes：{coordinate.pom_notation}/{variant_name}")
        version = self._module_version(node.get("version", {}), coordinate, variant_name, allow_missing=True)
        module_category = attrs.get("org.gradle.category", "")
        if module_category not in ("", "library", "platform", "regular-platform", "enforced-platform"):
            raise ResolverError(f"不支持 Gradle dependency category {module_category!r}：{coordinate.pom_notation}/{variant_name}")
        if node.get("endorseStrictVersions") is True and module_category in ("platform", "regular-platform"):
            module_category = "enforced-platform"
        artifact_type = node.get("type", "")
        classifier = node.get("classifier", "")
        if artifact_type and artifact_type not in ("jar", "aar"):
            raise ResolverError(f"不支持 Gradle dependency artifact type {artifact_type!r}：{coordinate.pom_notation}/{variant_name}")
        if classifier:
            raise ResolverError(f"不支持 Gradle module classifier dependency：{coordinate.pom_notation}/{variant_name}")
        child = Coordinate(group, artifact, version, artifact_type, classifier)
        return _Dependency(child, "compile", False, tuple(dict.fromkeys(exclusions)),
                           tuple(sorted(attrs.items())), module_category)

    def _parse_module_constraint(self, node, coordinate, variant_name):
        if not isinstance(node, dict):
            raise ResolverError(f"Gradle module dependency constraint 格式无效：{coordinate.pom_notation}/{variant_name}")
        group, artifact = node.get("group"), node.get("module")
        if not isinstance(group, str) or not isinstance(artifact, str):
            raise ResolverError(f"Gradle module constraint 缺少 group/module：{coordinate.pom_notation}/{variant_name}")
        _validate_part("module constraint.group", group, allow_dots=True)
        _validate_part("module constraint.module", artifact)
        version_record = node.get("version", {})
        version = self._module_version(version_record, coordinate, variant_name, allow_missing=False)
        attrs = node.get("attributes", {})
        if attrs:
            raise ResolverError(f"不支持带 variant attributes 的 Gradle dependency constraint：{coordinate.pom_notation}/{variant_name}")
        return _GradleConstraint(group, artifact, version, bool(version_record.get("strictly")))

    def _module_version(self, value, coordinate, variant_name, allow_missing):
        if not isinstance(value, dict):
            raise ResolverError(f"Gradle dependency version 格式无效：{coordinate.pom_notation}/{variant_name}")
        if value.get("rejects"):
            raise ResolverError(f"不支持 Gradle version rejects：{coordinate.pom_notation}/{variant_name}")
        strict = value.get("strictly", "")
        required = value.get("requires", "")
        preferred = value.get("prefers", "")
        candidate = strict or required or preferred
        if not candidate:
            if allow_missing:
                return ""
            raise ResolverError(f"Gradle dependency constraint 缺少版本：{coordinate.pom_notation}/{variant_name}")
        if not isinstance(candidate, str):
            raise ResolverError(f"Gradle dependency version 必须为精确字符串：{coordinate.pom_notation}/{variant_name}")
        candidate = _validate_version(candidate)
        if any(mark in candidate for mark in ("[", "]", "(", ")", ",", "+", "*")):
            raise ResolverError(f"不支持 Gradle version range/dynamic selector {candidate!r}：{coordinate.pom_notation}/{variant_name}")
        declared = {item for item in (strict, required, preferred) if item}
        if len(declared) > 1:
            raise ResolverError(f"不支持不同 requires/strictly/prefers Gradle 版本语义：{coordinate.pom_notation}/{variant_name}")
        return candidate

    def _add_gradle_constraints(self, model, enforced=False):
        constraints = list(model.constraints)
        if model.packaging == "pom":
            constraints.extend(_GradleConstraint(item.coordinate.group, item.coordinate.artifact,
                                                 item.coordinate.version, enforced)
                              for item in model.dependency_management.values()
                              if item.coordinate.version)
        for item in constraints:
            key = (item.group, item.artifact)
            values = self._gradle_constraints.setdefault(key, [])
            incoming = _GradleConstraint(item.group, item.artifact, item.version,
                                         enforced or item.enforced)
            if incoming not in values:
                values.append(incoming)

    def _resolve_gradle_version(self, coordinate):
        constraints = self._gradle_constraints.get((coordinate.group, coordinate.artifact), ())
        if not constraints:
            if coordinate.version:
                return coordinate
            raise ResolverError(f"Gradle module dependency 未声明版本且无 BOM/constraint：{coordinate.group}:{coordinate.artifact}")
        enforced = {item.version for item in constraints if item.enforced}
        if len(enforced) > 1:
            raise ResolverError(f"Gradle enforcedPlatform 版本冲突：{coordinate.group}:{coordinate.artifact} {sorted(enforced)}")
        strict = {item.version for item in constraints if item.enforced}
        if len(strict) > 1:
            raise ResolverError(f"Gradle strict constraint 版本冲突：{coordinate.group}:{coordinate.artifact} {sorted(strict)}")
        if strict:
            version = next(iter(strict))
        elif coordinate.version:
            version = max([coordinate.version] + [item.version for item in constraints], key=_version_sort_key)
        else:
            version = max((item.version for item in constraints), key=_version_sort_key)
        return Coordinate(coordinate.group, coordinate.artifact, version, coordinate.type, coordinate.classifier)

    def _model_artifact_type(self, model):
        if model.module_variant and model.module_variant.artifact_file:
            suffix = PurePosixPath(model.module_variant.artifact_file).suffix.lstrip(".")
            if suffix in ("jar", "aar"):
                return suffix
            raise ResolverError(f"Gradle module variant artifact 不是 JAR/AAR：{model.coordinate.pom_notation}")
        return self._packaging_type(model.packaging)

    def _artifact_relative_path(self, coordinate, artifact_file, module_file):
        if module_file:
            return artifact_file
        return coordinate.artifact_path()

    def _check_module_metadata(self, coordinate):
        relative_path = (f"{coordinate.group.replace('.', '/')}/{coordinate.artifact}/{coordinate.version}/"
                         f"{coordinate.artifact}-{coordinate.version}.module")
        key = coordinate.pom_notation
        if self.offline:
            record = self._offline_records.get("modules", {}).get(key)
            if record is None:
                raise ResolverError(f"BM lock JSON 缺少 Gradle module metadata 状态：{key}")
            if record.get("present") is False and record.get("repositories") == self.repositories:
                self._module_records[key] = record
                return None
            repository = record.get("repository")
            if repository not in self.repositories:
                raise ResolverError(f"BM lock JSON module metadata 仓库无效：{key}")
            digest = record.get("sha256")
            cached = self._read_cache(self._cache_path(repository, relative_path), digest)
            if not _SHA256.fullmatch(str(digest or "")) or cached is None:
                raise ResolverError(f"BM cache 缺少或损坏的 Gradle module metadata：{key}")
            return cached[0], repository, digest

        if self.prefer_cache:
            absent_marker = False
            for repository in self.repositories:
                path = self._cache_path(repository, relative_path)
                cached = self._read_cache(path)
                if cached is not None:
                    data, digest = cached
                    previous = self._module_records.get(key, {})
                    selected = previous.get("selected", {})
                    if not selected and key in self._offline_records.get("modules", {}):
                        selected = self._offline_records["modules"][key].get("selected", {})
                    self._module_records[key] = {
                        "coordinate": key, "present": True, "repository": repository,
                        "sha256": digest, "selected": dict(selected),
                    }
                    return data, repository, digest
                if Path(str(path) + ".bm-absent").is_file():
                    absent_marker = True
            if absent_marker:
                self._module_records[key] = {
                    "coordinate": key, "present": False,
                    "repositories": list(self.repositories), "selected": {},
                }
                return None
        network_failures = []
        for repository in self.repositories:
            try:
                data = self._download(repository, relative_path)
            except _NotFound:
                if self.prefer_cache:
                    path = self._cache_path(repository, relative_path)
                    path.parent.mkdir(parents=True, exist_ok=True)
                    Path(str(path) + ".bm-absent").write_text("absent\n", encoding="ascii")
                continue
            except _NetworkFailure as exc:
                network_failures.append((repository, str(exc)))
                continue
            digest = hashlib.sha256(data).hexdigest()
            if self._allow_cache_fallback:
                old = self._offline_records.get("modules", {}).get(key)
                if old and old.get("present") is not False and old.get("sha256") != digest:
                    raise ResolverError(f"Gradle module metadata 与现有 lock hash 不一致：{key}；请显式 refresh_lock=True 更新")
            self._write_cache(repository, relative_path, data, digest)
            previous = self._module_records.get(key, {})
            selected = previous.get("selected", {})
            if not selected and key in self._offline_records.get("modules", {}):
                selected = self._offline_records["modules"][key].get("selected", {})
            self._module_records[key] = {
                "coordinate": key, "present": True, "repository": repository,
                "sha256": digest, "selected": dict(selected),
            }
            return data, repository, digest
        if network_failures:
            old = self._offline_records.get("modules", {}).get(key)
            if self._allow_cache_fallback and old:
                if old.get("present") is False and old.get("repositories") == self.repositories:
                    self._module_records[key] = old
                    return None
                repository = old.get("repository")
                if repository in self.repositories:
                    digest = old.get("sha256")
                    cached = self._read_cache(self._cache_path(repository, relative_path), digest)
                    if _SHA256.fullmatch(str(digest or "")) and cached is not None:
                        self._module_records[key] = old
                        return cached[0], repository, digest
            detail = "; ".join(f"{repo}: {message}" for repo, message in network_failures)
            raise ResolverError(f"无法确认 Gradle module metadata 是否存在：{key}: {detail}")
        record = {"coordinate": key, "present": False, "repositories": list(self.repositories), "selected": {}}
        self._module_records[key] = record
        return None

    def _read_lock(self):
        try:
            value = json.loads(self.lock_file.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return None
        if not isinstance(value, dict) or value.get("format") != _LOCK_FORMAT:
            return None
        if not all(isinstance(value.get(field), list) for field in ("poms", "modules", "artifacts")):
            return None
        return value

    def _index_lock_records(self, lock):
        result = {"poms": {}, "modules": {}, "artifacts": {}}
        for field, key_name in (("poms", "coordinate"), ("modules", "coordinate"), ("artifacts", "coordinate")):
            for record in lock.get(field, []):
                key = record.get(key_name)
                if not isinstance(key, str) or key in result[field]:
                    raise ResolverError(f"BM lock JSON 含重复或无效坐标：{key!r}")
                result[field][key] = record
        return result

    def _write_lock(self, payload):
        self.lock_file.parent.mkdir(parents=True, exist_ok=True)
        encoded = (json.dumps(payload, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode("utf-8")
        self._atomic_write(self.lock_file, encoded)

    def _atomic_write(self, path, data):
        path.parent.mkdir(parents=True, exist_ok=True)
        fd, temporary = tempfile.mkstemp(prefix=path.name + ".", dir=path.parent)
        try:
            with os.fdopen(fd, "wb") as output:
                output.write(data)
                output.flush()
                os.fsync(output.fileno())
            os.replace(temporary, path)
        except BaseException:
            try:
                os.unlink(temporary)
            except OSError:
                pass
            raise


def _normalize_repositories(repositories):
    if repositories is None:
        values = []
    elif isinstance(repositories, (str, Path)):
        values = [repositories]
    else:
        values = list(repositories)
    if not values:
        values = [_DEFAULT_REPOSITORY]
    normalized = []
    for value in values:
        text = str(value).strip()
        parsed = urllib.parse.urlsplit(text)
        if parsed.scheme in ("http", "https"):
            if parsed.username or parsed.password or parsed.query or parsed.fragment:
                raise ResolverError("仓库 URL 不得包含凭据、query 或 fragment；认证仓库需由调用方提供安全适配")
            canonical = urllib.parse.urlunsplit((parsed.scheme.lower(), parsed.netloc.lower(),
                                                 parsed.path.rstrip("/"), "", ""))
        elif parsed.scheme == "file":
            if parsed.query or parsed.fragment or parsed.netloc not in ("", "localhost"):
                raise ResolverError(f"无效 file Maven repository：{text}")
            local = Path(urllib.request.url2pathname(parsed.path)).expanduser().resolve()
            canonical = local.as_uri()
        elif parsed.scheme:
            raise ResolverError(f"不支持的 Maven repository 协议：{parsed.scheme}")
        else:
            canonical = Path(text).expanduser().resolve().as_uri()
        if canonical not in normalized:
            normalized.append(canonical)
    return normalized


def _normalize_expected(values):
    if not isinstance(values, dict):
        raise ResolverError("expected_sha256 必须是 coordinate → SHA-256 的映射")
    result = {}
    for key, digest in values.items():
        prefix = "pom:" if str(key).startswith("pom:") else ""
        coordinate_text = str(key)[len(prefix):]
        coordinate = Coordinate.parse(coordinate_text)
        notation = prefix + (coordinate.pom_notation if prefix else coordinate.notation)
        normalized_digest = str(digest).lower()
        if not _SHA256.fullmatch(normalized_digest):
            raise ResolverError(f"expected_sha256 不是 64 位 SHA-256：{key!r}")
        if notation in result and result[notation] != normalized_digest:
            raise ResolverError(f"expected_sha256 中坐标重复且 hash 冲突：{notation}")
        result[notation] = normalized_digest
    return result


def _local_name(tag):
    return tag.rsplit("}", 1)[-1]


def _child(node, name):
    if node is None:
        return None
    for item in list(node):
        if _local_name(item.tag) == name:
            return item
    return None


def _children(node, name):
    if node is None:
        return []
    return [item for item in list(node) if _local_name(item.tag) == name]


def _text(node, name):
    item = _child(node, name)
    return (item.text or "").strip() if item is not None else ""


def resolve_dependencies(coordinates, repositories, cache_dir, lock_file, *, offline=False,
                         expected_sha256=None, refresh_lock=False, timeout=20, max_artifacts=10000,
                         usage="java-api", library_elements="", platform_type="androidJvm", build_type="release",
                         platform_coordinates=(), enforced_platform_coordinates=(),
                         pom_policy="strict", prefer_cache=False, allow_capabilities=False):
    """Resolve roots to JAR/AAR files and persist a deterministic caller-owned lock JSON.

    Coordinates accept ``g:a:v``, ``g:a:v:classifier``, ``g:a:type:v`` or
    ``g:a:type:v:classifier``. Empty repositories select Maven Central.
    ``expected_sha256`` keys are artifact coordinates; prefix a POM key with
    ``pom:``. Root BOMs may be declared through ``platform_coordinates`` or
    ``enforced_platform_coordinates``. The offline path requires an exact lock
    and BM cache hit. ``pom_policy='gradle'`` ignores published POM profiles,
    POM repositories and parent relativePath like Gradle does; ``strict``
    rejects them. ``prefer_cache=True`` accepts an exact content-addressed
    cache entry before contacting a repository.
    """
    resolver = Resolver(cache_dir, repositories, offline=offline, timeout=timeout,
                        max_artifacts=max_artifacts, usage=usage, library_elements=library_elements,
                        platform_type=platform_type, build_type=build_type,
                        pom_policy=pom_policy, prefer_cache=prefer_cache,
                        allow_capabilities=allow_capabilities)
    return resolver.resolve(coordinates, lock_path=lock_file, expected_sha256=expected_sha256,
                            refresh_lock=refresh_lock, platform_coordinates=platform_coordinates,
                            enforced_platform_coordinates=enforced_platform_coordinates)


def source_dependency_groups(config):
    """Extract runtime, KSP processor/runtime and desugaring roots from a source config."""
    overrides = config.get("dependency_version_overrides", {})
    runtime = {overrides.get(item, item) for item in config.get("runtime_dependencies", [])}
    modules = config.get("modules", [])
    ksp_processors = {processors for module in modules for processors in module.get("ksp_processors", [])}
    processors = sorted(ksp_processors | set(config.get("hilt", {}).get("processors", [])))
    desugaring = config.get("desugaring", {})
    desugar = [desugaring["dependency"]] if desugaring.get("dependency") else []
    if desugaring.get("configuration_dependency"):
        desugar.append(desugaring["configuration_dependency"])
    return {
        "platforms": sorted(set(config.get("platforms", []))),
        "runtime": sorted(runtime),
        "ksp_processors": processors,
        "ksp_runtime": sorted(set(config.get("ksp_runtime", []))),
        "desugaring": sorted(set(desugar)),
    }


def source_dependency_roots(config):
    groups = source_dependency_groups(config)
    return sorted(set(groups["runtime"] + groups["ksp_processors"] + groups["ksp_runtime"]
                      + groups["desugaring"]))


def source_expected_sha256(config):
    desugaring = config.get("desugaring", {})
    expected = {}
    if desugaring.get("dependency") and desugaring.get("library_sha256"):
        expected[desugaring["dependency"]] = desugaring["library_sha256"]
    if desugaring.get("configuration_dependency") and desugaring.get("configuration_sha256"):
        expected[desugaring["configuration_dependency"]] = desugaring["configuration_sha256"]
    return expected


def resolve_source_dependencies(config, repositories, cache_dir, lock_file, *, offline=False,
                               refresh_lock=False, timeout=20, max_artifacts=10000, prefer_cache=False):
    """Resolve every runtime/KSP/processor/desugaring root of an AiCode source config."""
    groups = source_dependency_groups(config)
    return resolve_dependencies(
        source_dependency_roots(config), repositories, cache_dir, lock_file, offline=offline,
        expected_sha256=source_expected_sha256(config), refresh_lock=refresh_lock,
        timeout=timeout, max_artifacts=max_artifacts, usage="java-runtime",
        platform_coordinates=groups["platforms"], pom_policy="gradle", prefer_cache=prefer_cache,
        allow_capabilities=True)


__all__ = ["Artifact", "Coordinate", "Resolution", "Resolver", "ResolverError",
           "resolve_dependencies", "resolve_source_dependencies", "source_dependency_groups",
           "source_dependency_roots", "source_expected_sha256"]
