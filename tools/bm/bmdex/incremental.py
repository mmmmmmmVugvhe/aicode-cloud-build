"""Content-addressed DEX shards built entirely by bmdex.

build_cached(inputs, cache_dir, out_dir, *, min_sdk=26, buckets=32, workers=1) accepts
class directories, .class files and jars. Its result has schema=1, engine="bmdex",
integer classes_input/classes_output/shards/reused/built, elapsed in seconds,
min_sdk, buckets, ordered dex_files and per-shard shard_details. classes_input
counts unique input definitions; classes_output also counts synthesized classes.
Translation, verification and duplicate-definition errors are hard failures.
min_sdk participates in cache identity; assemble currently emits DEX 035.
"""

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import tempfile
import time
import zipfile

from . import assemble, classfile, jvm2dalvik, veridex


_SCHEMA = 1
_VERIFICATION_SCHEMA = 1
_MAX_SHARD_BYTES = 2 * 1024 * 1024
_MAX_SHARD_CLASSES = 512
_DEX_NAME = re.compile(r"classes(?:[1-9][0-9]*)?\.dex\Z")
_ID_LIMIT = re.compile(
    r"单个 dex 超出 (type_ids|proto_ids|field_ids|method_ids|string_ids) "
    r"上限：([0-9]+) > 65535（请拆分出包）\Z")


class IncrementalError(assemble.AsmError):
    pass


class _RollbackError(IncrementalError):
    pass


def _json_bytes(value):
    return json.dumps(value, sort_keys=True, ensure_ascii=True,
                      separators=(",", ":")).encode("utf-8")


def _source_hash():
    digest = hashlib.sha256()
    root = Path(__file__).resolve().parent
    for path in sorted(root.rglob("*.py")):
        name = path.relative_to(root).as_posix().encode("utf-8")
        data = path.read_bytes()
        digest.update(len(name).to_bytes(8, "big"))
        digest.update(name)
        digest.update(len(data).to_bytes(8, "big"))
        digest.update(data)
    return digest.hexdigest()


def _file_blobs(item):
    if item.suffix == ".class":
        if item.name != "module-info.class":
            yield str(item), item.read_bytes()
    elif item.suffix == ".jar":
        with zipfile.ZipFile(item) as jar:
            for entry in sorted(jar.infolist(), key=lambda e: e.filename):
                if (not entry.is_dir() and entry.filename.endswith(".class") and
                        not entry.filename.startswith("META-INF/versions/") and
                        entry.filename.rsplit("/", 1)[-1] != "module-info.class"):
                    yield f"{item}!{entry.filename}", jar.read(entry)
    else:
        raise IncrementalError(f"Expected a directory, .class or .jar: {item}")


def _input_blobs(inputs):
    if isinstance(inputs, (str, os.PathLike)):
        inputs = [inputs]
    for item in sorted((Path(p) for p in inputs), key=os.fspath):
        if item.is_dir():
            for root, dirs, files in os.walk(item):
                dirs.sort()
                for name in sorted(files):
                    path = Path(root) / name
                    relative = path.relative_to(item).parts
                    if relative[:2] == ("META-INF", "versions"):
                        continue
                    if name.endswith((".class", ".jar")) and name != "module-info.class":
                        yield from _file_blobs(path)
        elif not item.is_file():
            raise IncrementalError(f"Input does not exist or is not a file: {item}")
        else:
            yield from _file_blobs(item)


def _read_blobs(inputs):
    blobs = {}
    for origin, data in _input_blobs(inputs):
        digest = hashlib.sha256(data).hexdigest()
        previous = blobs.get(digest)
        if previous is not None:
            if previous["data"] != data:
                raise IncrementalError("Different class bytes have the same SHA-256")
            continue
        blobs[digest] = {"data": data, "origin": origin, "sha256": digest}
    if not blobs:
        raise IncrementalError("No .class definitions found in inputs")
    return blobs


def _access_summary(obj):
    cp = obj.cp
    keep = {obj.this_class, cp.entries[obj.this_class][1]}
    for index, entry in enumerate(cp.entries):
        if entry and entry[0] in (9, 10, 11):
            keep.update((index, entry[1], entry[2], cp.entries[entry[1]][1],
                         cp.entries[entry[2]][1], cp.entries[entry[2]][2]))
    indices = {old: new for new, old in enumerate(sorted(keep), 1)}
    entries = [None]
    for index in sorted(keep):
        entry = cp.entries[index]
        if entry[0] == 7:
            entry = (7, indices[entry[1]])
        elif entry[0] in (9, 10, 11, 12):
            entry = (entry[0], indices[entry[1]], indices[entry[2]])
        entries.append(entry)
    cp.entries = entries
    obj.this_class = indices[obj.this_class]
    for member in obj.fields + obj.methods:
        member.attributes = []
    obj.attributes = []
    obj.bootstrap_methods = []
    return obj


def _read_classes(blobs):
    records, objects = {}, []
    for record in blobs.values():
        obj = classfile.parse(record["data"])
        name = obj.name
        previous = records.get(name)
        if previous is not None:
            raise IncrementalError(
                f"Conflicting class definition {name}: "
                f"{previous['origin']} and {record['origin']}")
        records[name] = record
        objects.append(_access_summary(obj))
    return records, objects


def _family(name):
    return name.split("$", 1)[0]


def _bucket(family, buckets):
    digest = hashlib.sha256(family.encode("utf-8", "surrogatepass")).digest()
    return int.from_bytes(digest[:8], "big") % buckets


def _groups(records, objects, buckets):
    parents = {_family(name): _family(name) for name in records}

    def find(name):
        while parents[name] != name:
            parents[name] = parents[parents[name]]
            name = parents[name]
        return name

    def union(a, b):
        a, b = sorted((find(a), find(b)))
        parents[b] = a

    members = {}
    originals = []
    for obj in objects:
        for kind, items in (("f", obj.fields), ("m", obj.methods)):
            for member in items:
                key = (obj.name, member.name, member.descriptor, kind)
                members[key] = member.access
                originals.append((member, member.access))
    relaxed_expected = set()
    for obj in objects:
        for entry in obj.cp.entries:
            if not entry or entry[0] not in (9, 10, 11):
                continue
            tag, owner = entry[0], obj.cp.class_name(entry[1])
            name, desc = obj.cp.nat(entry[2])
            kind = "f" if tag == 9 else "m"
            access = members.get((owner, name, desc, kind), 0)
            if owner != obj.name and access & 0x0002:
                union(_family(obj.name), _family(owner))
                if kind == "m" and not access & 0x0008 and name != "<init>":
                    relaxed_expected.add((owner, name, desc))
    try:
        relaxed = assemble._relax_nest_access(objects)
        if relaxed != relaxed_expected:
            raise IncrementalError("Unsupported nest-access relaxation; cannot shard safely")
    finally:
        for member, access in originals:
            member.access = access

    components = {}
    for name in sorted(records):
        components.setdefault(find(_family(name)), []).append(name)
    by_bucket = {}
    for representative, names in sorted(components.items()):
        by_bucket.setdefault(_bucket(representative, buckets), []).append(names)
    plan = []
    for bucket, components in sorted(by_bucket.items()):
        chunk, size, count = [], 0, 0
        for component in components:
            component_size = sum(len(records[n]["data"]) for n in component)
            if chunk and (size + component_size > _MAX_SHARD_BYTES or
                          count + len(component) > _MAX_SHARD_CLASSES):
                plan.append((bucket, chunk))
                chunk, size, count = [], 0, 0
            chunk.append(component)
            size += component_size
            count += len(component)
        if chunk:
            plan.append((bucket, chunk))
    return plan


def _plan(blobs, options, root):
    key = hashlib.sha256(_json_bytes({
        "options": options, "blobs": sorted(blobs),
    })).hexdigest()
    plan_path = root / ("plan-" + key + ".json")
    try:
        saved = json.loads(plan_path.read_bytes())
        payload = saved["payload"]
        valid = hashlib.sha256(_json_bytes(payload)).hexdigest() == saved["sha256"]
        records = {name: blobs[digest] for name, digest in payload["classes"]}
        groups = payload["groups"]
        planned = [name for _, chunks in groups for chunk in chunks for name in chunk]
        valid = (valid and payload["key"] == key and
                 len(records) == len(blobs) == len(planned) and
                 len(set(planned)) == len(planned) and set(planned) == set(records) and
                 all(isinstance(name, str) for name in records) and
                 all(type(bucket) is int and 0 <= bucket < options["buckets"]
                     and chunks and all(chunk for chunk in chunks)
                     for bucket, chunks in groups))
    except (OSError, ValueError, KeyError, TypeError):
        valid = False
    if valid:
        return records, groups
    records, objects = _read_classes(blobs)
    groups = _groups(records, objects, options["buckets"])
    payload = {"key": key, "classes": sorted((n, r["sha256"]) for n, r in records.items()),
               "groups": groups}
    with tempfile.TemporaryDirectory(prefix=".plan-", dir=root) as work:
        _write_metadata(plan_path, {
            "payload": payload, "sha256": hashlib.sha256(_json_bytes(payload)).hexdigest(),
        }, Path(work))
    return records, groups


def _clean_stats(stats):
    if not isinstance(stats, dict) or any(
            field not in stats for field in ("missing", "excluded", "methods_failed")):
        raise IncrementalError("Assembler omitted translation failure statistics")
    if stats["missing"] or stats["excluded"] or stats["methods_failed"] != 0:
        raise IncrementalError(
            f"Incomplete translation: missing={stats['missing']!r}, "
            f"excluded={stats['excluded']!r}, methods_failed={stats['methods_failed']!r}")


def _verify(data, expected):
    dex, errors = veridex.verify(data)
    if errors:
        raise IncrementalError("DEX verification failed: " + "; ".join(errors[:8]))
    names = set()
    for definition in dex.class_defs:
        raw = dex.strs[dex.type_str[definition["class_idx"]]]
        descriptor = raw.replace(b"\xc0\x80", b"\0").decode("utf-8", "surrogatepass")
        if not descriptor.startswith("L") or not descriptor.endswith(";"):
            raise IncrementalError(f"Invalid class descriptor: {descriptor!r}")
        name = descriptor[1:-1]
        if name in names:
            raise IncrementalError(f"Duplicate class definition in DEX: {name}")
        if name not in expected and not definition["access"] & 0x1000:
            raise IncrementalError(f"Unexpected non-synthetic class definition: {name}")
        names.add(name)
    missing = set(expected) - names
    if missing:
        raise IncrementalError(f"DEX class_defs missing input classes: {sorted(missing)!r}")
    return names


def _overflow(error):
    if not isinstance(error, assemble.AsmError):
        return False
    match = _ID_LIMIT.fullmatch(str(error))
    return match is not None and int(match.group(2)) > 65535


def _assemble(records, names, path):
    parsed = [classfile.parse(records[name]["data"]) for name in names]
    access_cache = jvm2dalvik._METHOD_ACCESS_BY_POOL
    previous = set(access_cache)
    try:
        stats = assemble.build([], str(path), parsed=parsed, class_budget=None)
    finally:
        for key in set(access_cache) - previous:
            del access_cache[key]
    _clean_stats(stats)
    return stats


def _read_metadata(path, key, names):
    try:
        meta = json.loads(path.read_bytes())
    except (OSError, ValueError):
        return None
    if not isinstance(meta, dict) or meta.get("schema") != _SCHEMA or \
            meta.get("key") != key or meta.get("input_classes") != names:
        return None
    return meta


def _metadata_hash(value):
    return hashlib.sha256(_json_bytes({key: data for key, data in value.items()
                                      if key != "verification_sha256"})).hexdigest()


def _write_metadata(path, value, work):
    staged = work / (path.name + ".tmp")
    staged.write_bytes(_json_bytes(value))
    os.replace(staged, path)


def _shards(records, groups, bucket, options, root, work):
    names = sorted(name for component in groups for name in component)
    key = hashlib.sha256(_json_bytes({
        "options": options, "bucket": bucket, "groups": groups,
        "classes": [(n, records[n]["sha256"]) for n in names],
    })).hexdigest()
    dex_path, meta_path = root / (key + ".dex"), root / (key + ".json")
    meta = _read_metadata(meta_path, key, names)
    common = {"schema": _SCHEMA, "key": key, "input_classes": names}
    if meta is not None and meta.get("kind") == "split" and len(groups) > 1:
        mid = len(groups) // 2
        yield from _shards(records, groups[:mid], bucket, options, root, work)
        yield from _shards(records, groups[mid:], bucket, options, root, work)
        return
    if meta is not None and meta.get("kind") == "dex":
        try:
            _clean_stats(meta.get("stats"))
            data = dex_path.read_bytes()
            if hashlib.sha256(data).hexdigest() != meta.get("sha256"):
                raise IncrementalError("Cached DEX hash mismatch")
            if (meta.get("verification_schema") != _VERIFICATION_SCHEMA or
                    meta.get("verification_sha256") != _metadata_hash(meta)):
                raise IncrementalError("Cached DEX verification record mismatch")
            definitions = meta.get("emitted_classes")
            if (not isinstance(definitions, list) or
                    any(not isinstance(name, str) for name in definitions)):
                raise IncrementalError("Cached DEX class manifest is invalid")
            emitted = set(definitions)
            if sorted(emitted) != definitions or not set(names) <= emitted:
                raise IncrementalError("Cached DEX class manifest mismatch")
            if meta["stats"].get("classes") != len(emitted):
                raise IncrementalError("Cached DEX class count mismatch")
        except (OSError, ValueError, IncrementalError):
            pass
        else:
            yield {"path": dex_path, "names": names, "emitted": emitted,
                   "sha256": meta["sha256"], "key": key, "bucket": bucket,
                   "reused": True}
            return
    staged = work / (key + ".dex")
    try:
        stats = _assemble(records, names, staged)
    except Exception as error:
        if not _overflow(error) or len(groups) < 2:
            raise
        mid = len(groups) // 2
        _write_metadata(meta_path, dict(common, kind="split"), work)
        yield from _shards(records, groups[:mid], bucket, options, root, work)
        yield from _shards(records, groups[mid:], bucket, options, root, work)
        return
    data = staged.read_bytes()
    emitted = _verify(data, set(names))
    if stats.get("classes") != len(emitted):
        raise IncrementalError("Assembler class count disagrees with DEX class_defs")
    digest = hashlib.sha256(data).hexdigest()
    os.replace(staged, dex_path)
    metadata = dict(common, kind="dex", sha256=digest, stats=stats,
                    emitted_classes=sorted(emitted), verification_schema=_VERIFICATION_SCHEMA)
    metadata["verification_sha256"] = _metadata_hash(metadata)
    _write_metadata(meta_path, metadata, work)
    yield {"path": dex_path, "names": names, "emitted": emitted,
           "sha256": digest, "key": key, "bucket": bucket, "reused": False}


def _parallel_shards(records, groups, options, root, work, workers):
    import pickle
    import resource
    import signal
    import traceback

    results = [None] * len(groups)
    active = {}
    next_index = 0

    def launch(index):
        result_path = work / f"worker-{index}.pickle"
        pid = os.fork()
        if pid == 0:
            try:
                bucket, components = groups[index]
                payload = {"result": list(_shards(
                    records, components, bucket, options, root, work))}
            except BaseException as error:
                payload = {"error": error, "traceback": traceback.format_exc()}
            payload["worker_rss_kib"] = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
            try:
                with result_path.open("xb") as stream:
                    pickle.dump(payload, stream, protocol=pickle.HIGHEST_PROTOCOL)
            except BaseException:
                os._exit(1)
            os._exit(0)
        active[pid] = (index, result_path)

    try:
        while next_index < len(groups) or active:
            while next_index < len(groups) and len(active) < workers:
                launch(next_index)
                next_index += 1
            finished = None
            for pid in list(active):
                try:
                    waited, status = os.waitpid(pid, os.WNOHANG)
                except ChildProcessError:
                    raise IncrementalError(f"DEX worker {pid} status is unavailable")
                if waited == pid:
                    finished = (pid, status)
                    break
            if finished is None:
                time.sleep(0.01)
                continue
            pid, status = finished
            index, result_path = active.pop(pid)
            if status != 0:
                raise IncrementalError(
                    f"DEX worker {pid} exited with status {os.waitstatus_to_exitcode(status)}")
            try:
                with result_path.open("rb") as stream:
                    payload = pickle.load(stream)
            finally:
                result_path.unlink(missing_ok=True)
            if "error" in payload:
                error = payload["error"]
                if isinstance(error, BaseException):
                    error.add_note("Parallel DEX worker traceback:\n" + payload["traceback"])
                    raise error
                raise IncrementalError(str(error))
            for shard in payload["result"]:
                shard["worker_rss_kib"] = payload["worker_rss_kib"]
            results[index] = payload["result"]
    finally:
        for pid in active:
            try:
                os.kill(pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
        for pid in active:
            try:
                os.waitpid(pid, 0)
            except ChildProcessError:
                pass
    return [shard for result in results for shard in result]


def _dex_name(index):
    return "classes.dex" if index == 1 else f"classes{index}.dex"


def _commit_outputs(stage, out_dir, names):
    old = sorted(p for p in out_dir.iterdir() if _DEX_NAME.fullmatch(p.name))
    for path in old:
        if path.is_symlink() or not path.is_file():
            raise IncrementalError(f"Refusing to replace non-regular DEX output: {path}")
    backup = stage / "previous"
    backup.mkdir()
    saved, installed = [], []
    try:
        for path in old:
            os.replace(path, backup / path.name)
            saved.append(path.name)
        for name in names:
            os.replace(stage / name, out_dir / name)
            installed.append(name)
    except BaseException as error:
        failures = []
        for name in reversed(installed):
            try:
                os.replace(out_dir / name, stage / name)
            except OSError as rollback:
                failures.append(str(rollback))
        for name in saved:
            try:
                os.replace(backup / name, out_dir / name)
            except OSError as rollback:
                failures.append(str(rollback))
        if failures:
            raise _RollbackError(
                f"Output rollback incomplete; originals retained at {backup}: {failures}") from error
        raise


def build_cached(inputs, cache_dir, out_dir, *, min_sdk=26, buckets=32, workers=1):
    """Build and verify all inputs before replacing numbered DEX outputs.

    Cache entries live in cache_dir/bmdex-incremental-v1. Successful shards survive
    later failures. Existing numbered outputs survive any pre-commit failure;
    commit I/O failures restore previous outputs, retaining backups if restoration
    itself fails. Other files in out_dir are preserved. Calls must be serialized.
    """
    started = time.perf_counter()
    if type(min_sdk) is not int or min_sdk < 1:
        raise ValueError("min_sdk must be a positive integer")
    if type(buckets) is not int or buckets < 1:
        raise ValueError("buckets must be a positive integer")
    if type(workers) is not int or workers < 1:
        raise ValueError("workers must be a positive integer")
    blobs = _read_blobs(inputs)
    options = {"schema": _SCHEMA, "source_sha256": _source_hash(),
               "min_sdk": min_sdk, "buckets": buckets,
               "max_shard_bytes": _MAX_SHARD_BYTES,
               "max_shard_classes": _MAX_SHARD_CLASSES,
               "partition": "outer-family-private-components-bisect-v1"}
    root = Path(cache_dir) / "bmdex-incremental-v1"
    out_dir = Path(out_dir)
    root.mkdir(parents=True, exist_ok=True)
    out_dir.mkdir(parents=True, exist_ok=True)
    records, groups = _plan(blobs, options, root)
    with tempfile.TemporaryDirectory(prefix=".work-", dir=root) as work:
        if workers == 1 or len(groups) < 2:
            shards = []
            for bucket, components in groups:
                shards.extend(_shards(records, components, bucket, options, root, Path(work)))
        else:
            shards = _parallel_shards(records, groups, options, root, Path(work),
                                      min(workers, len(groups)))
    stage = Path(tempfile.mkdtemp(prefix=".bmdex-stage-", dir=out_dir))
    try:
        emitted, output_names = set(), []
        for index, shard in enumerate(shards, 1):
            name = _dex_name(index)
            output_names.append(name)
            target = stage / name
            shutil.copyfile(shard["path"], target)
            data = target.read_bytes()
            if hashlib.sha256(data).hexdigest() != shard["sha256"]:
                raise IncrementalError(f"DEX content changed before output commit: {name}")
            # The staged hash matches the bytes already verified for this shard.
            definitions = shard["emitted"]
            duplicate = emitted & definitions
            if duplicate:
                raise IncrementalError(f"Duplicate class definitions across shards: {sorted(duplicate)!r}")
            emitted.update(definitions)
        if not set(records).issubset(emitted):
            raise IncrementalError(f"Output missing input classes: {sorted(set(records) - emitted)!r}")
        _commit_outputs(stage, out_dir, output_names)
    except _RollbackError:
        stage = None
        raise
    finally:
        if stage is not None:
            shutil.rmtree(stage)
    return {
        "schema": _SCHEMA, "engine": "bmdex", "classes_input": len(records),
        "classes_output": len(emitted), "shards": len(shards),
        "reused": sum(s["reused"] for s in shards),
        "built": sum(not s["reused"] for s in shards),
        "elapsed": time.perf_counter() - started, "min_sdk": min_sdk, "buckets": buckets,
        "workers": workers, "dex_files": [str(out_dir / name) for name in output_names],
        "worker_peak_rss_kib": [s["worker_rss_kib"] for s in shards if "worker_rss_kib" in s],
        "shard_details": [
            {"bucket": s["bucket"], "cache_key": s["key"], "reused": s["reused"],
             "classes_input": len(s["names"]), "classes_output": len(s["emitted"]),
             "sha256": s["sha256"]} for s in shards],
    }
