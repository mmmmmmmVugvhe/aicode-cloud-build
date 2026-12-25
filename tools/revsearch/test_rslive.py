#!/usr/bin/env python3
"""无索引 RevSearch 的 CLI 回归：python3 test_rslive.py RSLIVE [RS]。

仅使用 Python 标准库。每个入口执行同一套契约测试；字面匹配与计数由
Python 按原始 UTF-8 字节独立计算，ERE 用例对照等价的 Python 表达式。
夹具在本项目的 测试/ 下创建，每个隔离根目录用 serve/status/stop 管理
内存服务。文件更新最多等待 2 秒，并输出实际重试时延；finally 精确清理。
设置 RSLIVE_TEST_KEEP_FAILURES=1 时，仅失败运行保留夹具及服务日志用于定位。
"""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import errno
import hashlib
import io
from itertools import permutations
import json
import os
from pathlib import Path
import random
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import unittest


ASCII_LOWER = bytes.maketrans(b"ABCDEFGHIJKLMNOPQRSTUVWXYZ", b"abcdefghijklmnopqrstuvwxyz")
ANSI = re.compile(r"\x1b\[[0-9;]*m")
INVOCATIONS = 0
ACTIVE_SERVICES = []
STARTUP_TIMES = []
RESULT_TIMES = []
UPDATE_RETRIES = []


def invoke(binary, arguments, *, env, cwd, timeout=30):
    global INVOCATIONS
    INVOCATIONS += 1
    started = time.monotonic()
    process = subprocess.run(
        [str(binary), *map(str, arguments)], cwd=str(cwd), env=env,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        text=True, encoding="utf-8", errors="strict", timeout=timeout,
    )
    process.test_started = started
    process.test_env = env
    process.test_cwd = cwd
    return process


class MemoryService:
    def __init__(self, binary, env, cwd):
        self.binary = binary
        self.env = env
        self.cwd = cwd
        self.process = None
        self.ready = False
        self.log_on_close = False

    def start(self, timeout=30):
        if self.process is not None:
            raise RuntimeError("服务已经启动")
        started = time.monotonic()
        self.process = subprocess.Popen(
            [str(self.binary), "serve"], cwd=str(self.cwd), env=self.env,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, encoding="utf-8", errors="replace",
        )
        ACTIVE_SERVICES.append(self)
        deadline = started + timeout
        last_status = None
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                output, error = self.process.communicate()
                raise AssertionError(
                    f"serve 提前退出 rc={self.process.returncode}\n"
                    f"RS_ROOT={self.env['RS_ROOT']}\nout={brief(output)}\nerr={brief(error)}"
                )
            try:
                last_status = invoke(
                    self.binary, ("status",), env=self.env, cwd=self.cwd, timeout=min(timeout, 30),
                )
            except subprocess.TimeoutExpired:
                last_status = None
            if last_status is not None and last_status.returncode == 0:
                self.ready = True
                STARTUP_TIMES.append(time.monotonic() - started)
                return
            time.sleep(0.02)
        detail = "" if last_status is None else last_status.stdout + last_status.stderr
        raise AssertionError(f"内存服务 {timeout} 秒内未 ready：{self.env['RS_ROOT']}\n{detail}")

    def close(self):
        process, self.process = self.process, None
        if process is None:
            return
        failure = None
        try:
            if process.poll() is None:
                try:
                    stopped = invoke(
                        self.binary, ("stop",), env=self.env, cwd=self.cwd, timeout=5,
                    )
                    if self.ready and stopped.returncode != 0:
                        failure = f"stop rc={stopped.returncode}: {brief(stopped.stderr)}"
                except subprocess.TimeoutExpired:
                    failure = "stop 命令超时"
            try:
                output, error = process.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                failure = failure or "stop 后 serve 仍未退出，已终止测试子进程"
                process.terminate()
                try:
                    output, error = process.communicate(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    output, error = process.communicate(timeout=3)
            if self.ready and process.returncode != 0:
                failure = failure or (
                    f"serve 退出码 {process.returncode}\nout={brief(output)}\nerr={brief(error)}"
                )
            if self.log_on_close:
                if self.env.get("RSLIVE_TEST_KEEP_FAILURES") == "1":
                    (Path(self.cwd) / "service.stdout.log").write_text(output, encoding="utf-8")
                    (Path(self.cwd) / "service.stderr.log").write_text(error, encoding="utf-8")
                print(
                    f"\n  failed-service RS_ROOT={self.env['RS_ROOT']} rc={process.returncode}\n"
                    f"stdout={brief(output, 12000)}\nstderr={brief(error, 12000)}",
                    flush=True,
                )
        finally:
            self.ready = False
            if self in ACTIVE_SERVICES:
                ACTIVE_SERVICES.remove(self)
        if failure:
            raise AssertionError(f"RS_ROOT={self.env['RS_ROOT']}\n{failure}")


def byte_lines(data):
    if not data:
        return []
    lines = data.split(b"\n")
    if lines[-1] == b"":
        lines.pop()
    return lines


def literal_records(root, paths, word, *, case=False, and_words=(), or_words=()):
    encode = lambda value: value.encode("utf-8")
    fold = (lambda value: value) if case else (lambda value: value.translate(ASCII_LOWER))
    alternatives = [fold(encode(value)) for value in (word, *or_words)]
    required = [fold(encode(value)) for value in and_words]
    result = []
    for relative in sorted(paths):
        for number, line in enumerate(byte_lines((root / relative).read_bytes()), 1):
            candidate = fold(line)
            if any(term in candidate for term in alternatives) and all(
                term in candidate for term in required
            ):
                result.append((relative, number, line.decode("utf-8")))
    return result


def regex_records(root, paths, python_pattern, *, case=False):
    flags = re.ASCII | (0 if case else re.IGNORECASE)
    expression = re.compile(python_pattern.encode("utf-8"), flags)
    result = []
    for relative in sorted(paths):
        for number, line in enumerate(byte_lines((root / relative).read_bytes()), 1):
            if expression.search(line):
                result.append((relative, number, line.decode("utf-8")))
    return result


def text_output(records):
    return "".join(f"{path}:{line}:{text}\n" for path, line, text in records)


def brief(value, size=2500):
    return repr(value if len(value) <= size else value[:size] + "\n... [truncated]")


class LiveSearchContract(unittest.TestCase):
    maxDiff = 3000

    def setUp(self):
        self.work = self.sandbox / self._testMethodName
        self.root = self.work / "workspace with spaces"
        self.home = self.work / "home"
        self.root.mkdir(parents=True)
        self.home.mkdir()
        self.paths = set()
        self.index_dir = self.work / "absent index directory"
        self.env = os.environ.copy()
        for name in (
            "RSXBI_STOP_AFTER_FIRST", "RSXBI_NO_CACHE", "RSLIVE_NO_CACHE",
            "RS_CORE", "RS_SCOPE", "RS_NAMESPACE",
        ):
            self.env.pop(name, None)
        self.env.update({
            "RS_ROOT": str(self.root),
            "RSLIVE": str(self.engine),
            "RSXBI": str(self.work / "unavailable-rsxbi"),
            "RSXBI_DIR": str(self.index_dir),
            "RSXBI_IDX": str(self.index_dir / "missing.rbi"),
            "HOME": str(self.home),
            "XDG_CACHE_HOME": str(self.home / "cache"),
            "LC_ALL": "C",
            "LANG": "C",
            "NO_COLOR": "1",
        })
        self.server = MemoryService(self.engine, self.env, self.work)
        self.addCleanup(self.server.close)
        self.server.start()

    def put(self, relative, content):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content.encode("utf-8") if isinstance(content, str) else content)
        self.paths.add(relative)
        return path

    def run_cli(self, *arguments, env=None, cwd=None):
        try:
            return invoke(
                self.binary, arguments, env=env or self.env, cwd=cwd or self.work,
            )
        except subprocess.TimeoutExpired as error:
            command = [str(self.binary), *map(str, arguments)]
            self.fail(f"命令超时：{shlex.join(command)}\n{error}")

    def settle_result(self, process, accepted):
        started = process.test_started
        retries = 0
        retry_timeout = ""
        can_retry = (
            len(process.args) > 1 and process.args[1] in ("find", "def", "file")
            and process.returncode in (0, 1)
        )
        while can_retry and not accepted(process) and time.monotonic() - started < 2:
            time.sleep(min(0.02, max(0, 2 - (time.monotonic() - started))))
            remaining = 2 - (time.monotonic() - started)
            if remaining <= 0:
                break
            try:
                process = invoke(
                    process.args[0], process.args[1:],
                    env=process.test_env, cwd=process.test_cwd, timeout=remaining,
                )
            except subprocess.TimeoutExpired:
                retry_timeout = f"末次更新重试用尽 2 秒预算；保留上一条真实响应：{shlex.join(process.args)}\n"
                break
            retries += 1
            can_retry = process.returncode in (0, 1)
        elapsed = time.monotonic() - started
        if len(process.args) > 1 and process.args[1] in ("find", "def", "file"):
            RESULT_TIMES.append(elapsed)
        if retries:
            UPDATE_RETRIES.append((self.id(), retries, elapsed))
            print(
                f"\n  update-wait {self.id()}: retries={retries} latency_ms={elapsed * 1000:.3f}",
                flush=True,
            )
        process.test_status = retry_timeout
        if not accepted(process):
            for service in ACTIVE_SERVICES:
                if service.env["RS_ROOT"] == process.test_env["RS_ROOT"]:
                    service.log_on_close = True
            try:
                status = invoke(
                    self.engine, ("status",), env=process.test_env,
                    cwd=process.test_cwd, timeout=2,
                )
                process.test_status += (
                    f"status rc={status.returncode}\nstdout={brief(status.stdout)}\n"
                    f"stderr={brief(status.stderr)}"
                )
            except subprocess.TimeoutExpired:
                process.test_status += "status 超时"
            if len(process.args) > 2 and process.args[1] == "find" and process.args[2].isascii():
                arguments = process.args[1:]
                probes = (
                    ("fast-before", arguments),
                    ("context-fallback", [*arguments, "-C", "1"]),
                    ("files", ["file", ".", "-n", "0"]),
                    ("fast-after", arguments),
                )
                for label, arguments in probes:
                    try:
                        probe = invoke(
                            process.args[0], arguments, env=process.test_env,
                            cwd=process.test_cwd, timeout=2,
                        )
                        process.test_status += (
                            f"\nprobe {label} rc={probe.returncode}\nstdout={brief(probe.stdout)}\n"
                            f"stderr={brief(probe.stderr)}"
                        )
                    except subprocess.TimeoutExpired:
                        process.test_status += f"\nprobe {label} 超时"
                root = Path(process.test_env["RS_ROOT"])
                emitted = {line.partition(":")[0] for line in process.stdout.splitlines()}
                relative_paths = {".rsignore", "keep.txt"} | {
                    path for path in self.paths if path.startswith("burst/") and path not in emitted
                }
                for relative in sorted(relative_paths):
                    path = root / relative
                    if not path.exists():
                        continue
                    try:
                        before = path.stat()
                        with path.open("rb") as source:
                            content = source.read(256)
                        after = path.stat()
                        process.test_status += (
                            f"\nfixture {relative!r}: size={before.st_size}/{after.st_size} "
                            f"mtime_ns={before.st_mtime_ns}/{after.st_mtime_ns} "
                            f"ctime_ns={before.st_ctime_ns}/{after.st_ctime_ns} "
                            f"dev={before.st_dev} ino={before.st_ino} content={content!r}"
                        )
                    except OSError as error:
                        process.test_status += f"\nfixture {relative!r}: stat/read error={error}"
        return process

    def assert_process(self, process, stdout, returncode=0):
        process = self.settle_result(
            process, lambda candidate: candidate.returncode == returncode and candidate.stdout == stdout,
        )
        detail = (
            f"command={shlex.join(process.args)}\nRS_ROOT={self.env['RS_ROOT']}\n"
            f"rc={process.returncode}, expected rc={returncode}\n"
            f"stdout={brief(process.stdout)}\nexpected={brief(stdout)}\n"
            f"stderr={brief(process.stderr)}\n{process.test_status}"
        )
        self.assertEqual(process.returncode, returncode, detail)
        self.assertTrue(process.stdout == stdout, detail)

    def oracle(self, word, *, paths=None, **options):
        return literal_records(self.root, self.paths if paths is None else paths, word, **options)

    def assert_find(self, word, *arguments, paths=None, case=False, and_words=(),
                    or_words=(), limit=200):
        records = self.oracle(
            word, paths=paths, case=case, and_words=and_words, or_words=or_words,
        )
        shown = records if limit == 0 else records[:limit]
        self.assert_process(
            self.run_cli("find", word, *arguments), text_output(shown),
            0 if records else 1,
        )
        return records

    def json_rows(self, process, *, expected=None, positions=None):
        def decode(candidate):
            rows = []
            for raw in candidate.stdout.splitlines():
                item = json.loads(raw)
                if not isinstance(item, dict) or not {"path", "line", "text"}.issubset(item):
                    raise ValueError(f"JSON 字段不完整：{raw[:500]}")
                if not isinstance(item["path"], str) or type(item["line"]) is not int:
                    raise ValueError(f"JSON path/line 类型错误：{raw[:500]}")
                if item["line"] <= 0 or not isinstance(item["text"], str):
                    raise ValueError(f"JSON line/text 错误：{raw[:500]}")
                rows.append((item["path"], item["line"], item["text"]))
            return rows

        def accepted(candidate):
            if candidate.returncode != 0:
                return False
            try:
                rows = decode(candidate)
            except (ValueError, TypeError):
                return False
            return (
                (expected is None or rows == expected)
                and (positions is None or [(path, line) for path, line, _ in rows] == positions)
            )

        process = self.settle_result(process, accepted)
        self.assertEqual(process.returncode, 0, brief(process.stderr))
        rows = decode(process)
        if expected is not None:
            self.assertEqual(rows, expected)
        if positions is not None:
            self.assertEqual([(path, line) for path, line, _ in rows], positions)
        return rows

    def many_lines(self):
        for relative in ("z/last.txt", "a/first.txt", "middle.txt"):
            self.put(relative, "".join(f"LIMIT_TOKEN row {number:03d}\n" for number in range(111)))
        return self.oracle("LIMIT_TOKEN")

    def test_literal_ascii_case_and_short_terms(self):
        self.put("a.txt", "AlphaTOKEN\nalphatoken\nALPHATOKEN\nother x X xy XY\n")
        self.put("nested/b.py", "mixed AlphaToken\n")
        for word in ("alphatoken", "x", "xy"):
            with self.subTest(word=word):
                self.assert_find(word)
        self.assert_find("alphatoken", "-s", case=True)
        self.assert_find("AlphaTOKEN", "--case", case=True)

    def test_ascii_folding_does_not_fold_non_ascii(self):
        self.put("unicode.txt", "Ä TOKEN\nä token\nΣ\nσ\n")
        for word in ("Ä", "ä", "Σ", "σ"):
            with self.subTest(word=word):
                self.assert_find(word)

    def test_utf8_substrings_paths_and_unterminated_last_line(self):
        self.put("中文 目录/文件.txt", "前缀重建索引后缀\n索引索引\n末行索引")
        self.put("z 文件.md", "中文与ASCII混合 NEEDLE\n")
        self.assert_find("索引")
        self.assert_find("中文与ascii")
        self.assert_find("末行")

    def test_identifier_substrings_and_multiple_tokens_on_one_line_are_unique(self):
        self.put(
            "z/identifiers.c",
            "prefixResolveRequest42Suffix ResolveRequest42_other __ResolveRequest42\n"
            "not a match\nResolveRequest42\n",
        )
        self.put(
            "a/identifiers.py",
            "leftResolveRequest42Right anotherResolveRequest42Suffix\n"
            "lowerresolverequest42tail\n",
        )
        for word in ("ResolveRequest42", "solveRequest"):
            with self.subTest(word=word):
                records = self.assert_find(word, "-n", "0", limit=0)
                self.assert_process(
                    self.run_cli("find", word, "-c", "-n", "1"), f"{len(records)}\n",
                )
                self.json_rows(
                    self.run_cli("find", word, "--json", "-n", "0"), expected=records,
                )
        self.assert_find("ResolveRequest42", "-s", case=True)

    def test_long_identifier_substrings_cross_256_byte_boundaries(self):
        rng = random.Random(256128)
        token = "".join(rng.choice("abcdefghijklmnopqrstuvwxyz0123456789_") for _ in range(960))
        self.put("z/long-token.txt", token + "\n" + token + " " + token + "\n")
        self.put("a/decoy.txt", "x" * 1100 + "\n")
        for start, length in ((240, 32), (480, 96), (704, 128)):
            with self.subTest(start=start, length=length):
                word = token[start:start + length]
                self.assertEqual(len(word.encode("ascii")), length)
                self.assertNotEqual(start // 256, (start + length - 1) // 256)
                records = self.assert_find(word, "-n", "0", limit=0)
                self.assertEqual([(path, line) for path, line, _ in records], [
                    ("z/long-token.txt", 1), ("z/long-token.txt", 2),
                ])
                self.assert_process(self.run_cli("find", word, "-c"), f"{len(records)}\n")
                self.json_rows(
                    self.run_cli("find", word, "--json", "-n", "0"), expected=records,
                )

    def test_utf8_crlf_prefix_and_prepend_recompute_line_offsets(self):
        relative = "中文目录/offsets.txt"
        original = (
            "首行说明\r\n第二行中文前缀\r\n中文前缀 OffsetToken42 first match\n"
            "间隔行\r\nOffsetToken42 tail\n"
        ).encode("utf-8")
        self.put(relative, original)
        self.put("a/earlier.txt", "OffsetToken42 sorted first\n")
        records = self.assert_find("OffsetToken42", "-n", "0", limit=0)
        self.assertEqual([line for path, line, _ in records if path == relative], [3, 5])
        self.json_rows(
            self.run_cli("find", "OffsetToken42", "--json", "-n", "0"), expected=records,
        )
        prefix = "新增首行中文\r\n前插第二行\r\n最后一行前缀\r\n".encode("utf-8")
        self.put(relative, prefix + original)
        records = self.assert_find("OffsetToken42", "-n", "0", limit=0)
        self.assertEqual([line for path, line, _ in records if path == relative], [6, 8])
        self.json_rows(
            self.run_cli("find", "OffsetToken42", "--json", "-n", "0"), expected=records,
        )
        self.assert_process(self.run_cli("find", "OffsetToken42", "-c"), f"{len(records)}\n")

    def test_text_path_line_sorting_and_spaces(self):
        self.put("z source.txt", "SORT\nSORT second\n")
        self.put("a dir/a:b.txt", "zero\nSORT: content with : colons\nSORT end")
        self.put("a dir/a-a.txt", "SORT first\n")
        self.assert_find("sort")

    def test_json_escapes_and_preserves_short_text(self):
        self.put('a dir/quote"file.txt', 'JSON_TAG "quote" \\ slash\t标签\nJSON_TAG tail')
        self.put("z.txt", "before\nJSON_TAG\n")
        self.json_rows(
            self.run_cli("find", "JSON_TAG", "--json", "-n", "0"),
            expected=self.oracle("JSON_TAG"),
        )

    def test_default_limit_200_and_unlimited_zero(self):
        records = self.many_lines()
        self.assert_process(self.run_cli("find", "LIMIT_TOKEN"), text_output(records[:200]))
        self.assert_process(self.run_cli("find", "LIMIT_TOKEN", "-n", "0"), text_output(records))
        self.assert_process(self.run_cli("find", "LIMIT_TOKEN", "--limit", "0"), text_output(records))

    def test_global_limit_and_thread_consistency(self):
        records = self.many_lines()
        for threads in (1, 2, 8):
            with self.subTest(threads=threads):
                self.assert_process(
                    self.run_cli("find", "LIMIT_TOKEN", "-j", threads, "--limit", "13"),
                    text_output(records[:13]),
                )
                self.json_rows(
                    self.run_cli("find", "LIMIT_TOKEN", "-j", threads, "-n", "13", "--json"),
                    expected=records[:13],
                )

    def test_count_ignores_limit(self):
        records = self.many_lines()
        for option in ("-c", "--count"):
            with self.subTest(option=option):
                self.assert_process(
                    self.run_cli("find", "LIMIT_TOKEN", "-n", "1", option),
                    f"{len(records)}\n",
                )

    def test_files_are_unique_sorted_and_limit_counts_files(self):
        self.many_lines()
        expected = sorted(self.paths)
        for option in ("-l", "--files"):
            with self.subTest(option=option):
                self.assert_process(
                    self.run_cli("find", "LIMIT_TOKEN", option, "-n", "2"),
                    "".join(path + "\n" for path in expected[:2]),
                )
        self.assert_process(
            self.run_cli("find", "LIMIT_TOKEN", "--files", "-n", "0"),
            "".join(path + "\n" for path in expected),
        )

    def test_count_by_file_uses_unique_lines(self):
        self.put("z.txt", "COUNT_TAG COUNT_TAG\nCOUNT_TAG\n")
        self.put("a dir/a.txt", "COUNT_TAG\nnone\nCOUNT_TAG COUNT_TAG COUNT_TAG\nCOUNT_TAG\n")
        counts = Counter(path for path, _, _ in self.oracle("COUNT_TAG"))
        self.assert_process(
            self.run_cli("find", "COUNT_TAG", "--count-by-file"),
            "".join(f"{counts[path]} {path}\n" for path in sorted(counts)),
        )

    def test_output_mode_combinations_match_token_and_context_fallback(self):
        word = "ModePriorityToken99"
        for relative, count in (("z.txt", 3), ("a/first.txt", 1), ("m.txt", 2)):
            self.put(relative, "heading\n" + (word + " " + word + "\n") * count + "tail\n")
        records = self.assert_find(word, "-n", "0", limit=0)
        counts = Counter(path for path, _, _ in records)
        outputs = {
            "-c": f"{len(records)}\n",
            "--count-by-file": "".join(f"{counts[path]} {path}\n" for path in sorted(counts)),
            "--files": sorted(counts)[0] + "\n",
        }
        modes = ("--files", "--count-by-file", "-c")
        for size in (1, 2, 3):
            for options in permutations(modes, size):
                with self.subTest(options=options):
                    selected = next(mode for mode in ("-c", "--count-by-file", "--files") if mode in options)
                    fast = self.run_cli("find", word, *options, "-n", "1")
                    fallback = self.run_cli("find", word, *options, "-n", "1", "-C", "1")
                    self.assert_process(fast, outputs[selected])
                    self.assert_process(fallback, outputs[selected])
                    if options == ("--files",):
                        self.assertIn("词元行偏移", fast.stderr)
                        self.assertRegex(fallback.stderr, "内存候选|实时扫描")
                        print(
                            f"\n  token-diagnostic {self.id()}: {fast.stderr.strip()}\n"
                            f"  fallback-diagnostic: {fallback.stderr.strip()}",
                            flush=True,
                        )

    def test_or_reverse_match_order_and_unique_line_counts(self):
        self.put("or.txt", "early early late early\nearly only\nlate only\nnone\nlate early late\n")
        records = self.oracle("late", or_words=("early",))
        self.assert_find("late", "--or", "early", or_words=("early",))
        self.assert_find("early", "--or", "late", or_words=("late",))
        for word, other in (("late", "early"), ("early", "late")):
            with self.subTest(word=word):
                self.assert_process(
                    self.run_cli("find", word, "--or", other, "-c", "-n", "1"),
                    f"{len(records)}\n",
                )
        self.assert_find("late", "--or", "early", "--or", "early", or_words=("early", "early"))
        self.json_rows(
            self.run_cli("find", "late", "--or", "early", "--json"), expected=records,
        )

    def test_or_multiple_terms_and_global_limit(self):
        self.put("z.txt", "THIRD\nBASE SECOND THIRD\n")
        self.put("a.txt", "SECOND\nBASE\nTHIRD SECOND\n")
        self.assert_find(
            "BASE", "--or", "SECOND", "--or", "THIRD", "-n", "3",
            or_words=("SECOND", "THIRD"), limit=3,
        )

    def test_and_rejects_early_candidates_before_applying_limit(self):
        self.put("a.txt", "BASE only\n" * 350 + "BASE yes REQUIRED\nBASE REQUIRED yes again\n")
        self.put("z.txt", "BASE REQUIRED\nBASE\nREQUIRED\n")
        self.assert_find("BASE", "--and", "REQUIRED", "-n", "1", and_words=("REQUIRED",), limit=1)
        self.assert_process(
            self.run_cli("find", "BASE", "--and", "REQUIRED", "-c", "-n", "1"), "3\n",
        )

    def test_multiple_and_terms_are_on_the_same_line(self):
        self.put("and.txt", "BASE RED\nBLUE\nBASE BLUE\nBASE RED BLUE\nbase red blue\n")
        self.assert_find(
            "BASE", "--and", "RED", "--and", "BLUE", and_words=("RED", "BLUE"),
        )
        self.assert_find(
            "BASE", "--and", "RED", "--and", "BLUE", "-s",
            and_words=("RED", "BLUE"), case=True,
        )
        self.assert_find("BASE", "--and", "missing", and_words=("missing",))

    def test_2500_occurrences_on_one_line_do_not_drop_next_line(self):
        self.put("repeated.txt", "REPEAT_TOKEN " * 2500 + "\nREPEAT_TOKEN second\n")
        self.assert_process(self.run_cli("find", "REPEAT_TOKEN", "-c"), "2\n")
        rows = self.json_rows(
            self.run_cli("find", "REPEAT_TOKEN", "--json", "-n", "0"),
            positions=[("repeated.txt", 1), ("repeated.txt", 2)],
        )
        self.assertTrue(all("REPEAT_TOKEN" in text for _, _, text in rows))
        self.assertEqual(rows[-1][2], "REPEAT_TOKEN second")

    def test_literal_across_buffer_boundaries_and_long_lines(self):
        sizes = (4096, 16384, 65536, 131072, 1048576)
        for size in sizes:
            self.put(f"boundary-{size:08d}.txt", b"x" * (size - 4) + b"BOUNDARY_NEEDLE" + b"y" * 31 + b"\nBOUNDARY_NEEDLE tail")
        expected = [(path, line) for path, line, _ in self.oracle("BOUNDARY_NEEDLE")]
        self.assert_process(self.run_cli("find", "BOUNDARY_NEEDLE", "-c"), f"{len(expected)}\n")
        rows = self.json_rows(
            self.run_cli("find", "BOUNDARY_NEEDLE", "--json", "-n", "0"), positions=expected,
        )
        self.assertTrue(all("BOUNDARY_NEEDLE" in text for _, _, text in rows))

    def test_very_long_search_term_crosses_buffer_boundaries(self):
        needle = "LONG_BEGIN_" + "q" * 5000 + "_LONG_END"
        self.put("long-query.txt", "x" * (65536 - 2000) + needle + "\n" + needle)
        self.assert_process(self.run_cli("find", needle, "-c"), "2\n")
        self.assert_process(self.run_cli("find", needle, "-n", "1", "-c"), "2\n")

    def test_utf8_crosses_buffer_boundary(self):
        self.put("utf8-boundary.txt", b"x" * 65535 + "界面索引\n次行索引".encode("utf-8"))
        self.assert_process(self.run_cli("find", "索引", "-c"), "2\n")
        rows = self.json_rows(
            self.run_cli("find", "界面索引", "--json"), positions=[("utf8-boundary.txt", 1)],
        )
        self.assertIn("界面索引", rows[0][2])

    def test_ere_character_classes_optional_groups_and_alternation(self):
        self.put("regex.txt", "tail\nprefixtail\nfoobaz\nfoobarbaz\nfooquxbaz\nleft7\nright42\nname_12\nAB09\n  key23\n\tkey7\nwrong\n")
        patterns = (
            (r"^(prefix)?tail$", r"^(prefix)?tail$"),
            (r"foo(bar)?baz", r"foo(bar)?baz"),
            (r"^(left|right)[[:digit:]]+$", r"^(left|right)[0-9]+$"),
            (r"^[[:alpha:]_]+[[:digit:]]{2}$", r"^[A-Za-z_]+[0-9]{2}$"),
            (r"^[[:blank:]]*key[[:digit:]]+$", r"^[ \t]*key[0-9]+$"),
        )
        for ere, python_pattern in patterns:
            with self.subTest(ere=ere):
                expected = regex_records(self.root, self.paths, python_pattern)
                self.assert_process(self.run_cli("find", ere, "-e", "-n", "0"), text_output(expected))
                self.assert_process(self.run_cli("find", ere, "--regex", "-c"), f"{len(expected)}\n")

    def test_ere_anchors_empty_lines_and_unterminated_line(self):
        self.put("anchors.txt", "\nSTART\nnotSTART\nEND")
        for expression in (r"^$", r"^START$", r"END$", r"^", r"$"):
            with self.subTest(expression=expression):
                expected = regex_records(self.root, self.paths, expression)
                self.assert_process(
                    self.run_cli("find", expression, "-e", "-n", "0"),
                    text_output(expected), 0 if expected else 1,
                )

    def test_regex_switch_case_and_line_uniqueness(self):
        self.put("literal-regex.txt", "foo[ab]\nfooa fooa foob\nFOOA\n")
        self.assert_find("foo[ab]")
        for case in (False, True):
            with self.subTest(case=case):
                options = ("-s",) if case else ()
                expected = regex_records(self.root, self.paths, r"foo[ab]", case=case)
                self.assert_process(
                    self.run_cli("find", "foo[ab]", "-e", *options), text_output(expected),
                )
                self.assert_process(
                    self.run_cli("find", "foo[ab]", "-e", *options, "-c"), f"{len(expected)}\n",
                )

    def test_regex_long_line_crosses_read_buffer(self):
        self.put("long-regex.txt", b"x" * 65534 + b"foo42bar\nfoo7bar\n")
        self.assert_process(self.run_cli("find", r"foo[[:digit:]]+bar", "-e", "-c"), "2\n")

    def test_live_add_edit_same_size_preserved_mtime_move_and_delete(self):
        self.assert_process(self.run_cli("find", "LIVE_OLD"), "", 1)
        source = self.put("new project/original.txt", "LIVE_OLD\n")
        self.assert_find("LIVE_OLD")
        stamp = source.stat()
        source.write_bytes(b"LIVE_NEW\n")
        os.utime(source, ns=(stamp.st_atime_ns, stamp.st_mtime_ns))
        self.assertEqual(source.stat().st_size, stamp.st_size)
        self.assertEqual(source.stat().st_mtime_ns, stamp.st_mtime_ns)
        self.assert_find("LIVE_OLD")
        self.assert_find("LIVE_NEW")
        self.assert_find("LIVE_NEW", "--no-cache")
        destination = self.root / "moved project/renamed.txt"
        destination.parent.mkdir()
        source.rename(destination)
        self.paths = {"moved project/renamed.txt"}
        self.assert_find("LIVE_NEW")
        self.assert_process(self.run_cli("file", "original.txt"), "", 1)
        self.assert_process(self.run_cli("file", "renamed.txt"), "moved project/renamed.txt\n")
        destination.unlink()
        self.paths.clear()
        self.assert_find("LIVE_NEW")
        self.assert_process(self.run_cli("file", "renamed.txt"), "", 1)

    def test_open_write_handles_refresh_all_files_before_close(self):
        self.server.close()
        contents = {
            f"open writers/file-{number}.txt": (
                f"heading {number}\nOPEN_OLD_TOKEN payload\nOPEN_STABLE_TOKEN tail\n"
            )
            for number in range(6)
        }
        for relative, content in contents.items():
            self.put(relative, content)
        self.server.start()
        self.assert_find("OPEN_OLD_TOKEN", "-n", "0", limit=0)
        with ExitStack() as stack:
            handles = {
                relative: stack.enter_context((self.root / relative).open(
                    "r+", encoding="utf-8", newline="",
                ))
                for relative in contents
            }
            for phase, transform, preserve_mtime, words in (
                ("prepend", lambda text: "中文前插\r\nnew heading\n" + text, False,
                 ("OPEN_OLD_TOKEN", "OPEN_STABLE_TOKEN")),
                ("same-size-preserved-mtime", lambda text: text.replace("payload", "updated"), True,
                 ("OPEN_OLD_TOKEN", "updated")),
                ("old-to-new", lambda text: text.replace("OPEN_OLD_TOKEN", "OPEN_NEW_TOKEN"), False,
                 ("OPEN_NEW_TOKEN", "OPEN_STABLE_TOKEN")),
            ):
                with self.subTest(phase=phase):
                    for relative, handle in handles.items():
                        stamp = (self.root / relative).stat()
                        contents[relative] = transform(contents[relative])
                        handle.seek(0)
                        handle.truncate(0)
                        handle.write(contents[relative])
                        handle.flush()
                        if preserve_mtime:
                            os.utime(self.root / relative, ns=(stamp.st_atime_ns, stamp.st_mtime_ns))
                            actual = (self.root / relative).stat()
                            self.assertEqual(actual.st_size, stamp.st_size)
                            self.assertEqual(actual.st_mtime_ns, stamp.st_mtime_ns)
                    for word in words:
                        records = self.assert_find(word, "-n", "0", limit=0)
                        self.assertEqual(len(records), len(handles))
                        self.json_rows(
                            self.run_cli("find", word, "--json", "-n", "0"), expected=records,
                        )
                    self.assertTrue(all(not handle.closed for handle in handles.values()))
            self.assert_find("OPEN_OLD_TOKEN")
            self.assertTrue(all(not handle.closed for handle in handles.values()))

    def test_live_directory_move_and_deletion(self):
        self.put("old/sub/source.c", "int live_move(void) { return 1; }\n")
        self.assert_process(self.run_cli("file", "source.c"), "old/sub/source.c\n")
        (self.root / "old").rename(self.root / "new")
        self.paths = {"new/sub/source.c"}
        self.assert_find("live_move")
        self.assert_process(self.run_cli("def", "live_move"), "new/sub/source.c:1:func\tint live_move(void) { return 1; }\n")
        (self.root / "new/sub/source.c").unlink()
        (self.root / "new/sub").rmdir()
        (self.root / "new").rmdir()
        self.assert_process(self.run_cli("def", "live_move"), "", 1)

    def test_start_detaches_from_launcher_and_stops_without_disk_state(self):
        self.server.close()
        self.put("daemon.txt", "DaemonStartToken42\n")
        before = self.tree_snapshot()

        def stop_daemon():
            stopped = invoke(self.engine, ("stop",), env=self.env, cwd=self.work, timeout=5)
            self.assertIn(stopped.returncode, (0, 2), brief(stopped.stderr))

        self.addCleanup(stop_daemon)
        launcher = self.run_cli("start")
        self.assertEqual(launcher.returncode, 0, brief(launcher.stdout + launcher.stderr))
        pid = re.search(r"\bpid=([1-9]\d*)\b", launcher.stdout)
        self.assertIsNotNone(pid, brief(launcher.stdout))
        daemon_pid = pid.group(1)
        deadline = time.monotonic() + 30
        status = self.run_cli("status")
        while status.returncode != 0 and time.monotonic() < deadline:
            time.sleep(0.02)
            status = self.run_cli("status")
        self.assertEqual(status.returncode, 0, brief(status.stdout + status.stderr))
        self.assertRegex(status.stdout, rf"\bpid={daemon_pid}\b")
        cold = re.search(r"\bcold=(\d+(?:\.\d+)?)s\b", status.stdout)
        self.assertIsNotNone(cold, brief(status.stdout))
        self.assertGreaterEqual(float(cold.group(1)), 0)
        self.assert_find("DaemonStartToken42")
        duplicate = self.run_cli("start")
        self.assertEqual(duplicate.returncode, 2, brief(duplicate.stdout + duplicate.stderr))
        self.assert_find("DaemonStartToken42")
        status = self.run_cli("status")
        self.assertEqual(status.returncode, 0, brief(status.stdout + status.stderr))
        self.assertRegex(status.stdout, rf"\bpid={daemon_pid}\b")
        self.assertFalse(any(path.is_socket() for path in self.work.rglob("*")))
        self.assertEqual(self.tree_snapshot(), before)
        stopped = self.run_cli("stop")
        self.assertEqual(stopped.returncode, 0, brief(stopped.stdout + stopped.stderr))
        deadline = time.monotonic() + 2
        status = self.run_cli("status")
        while status.returncode == 0 and time.monotonic() < deadline:
            time.sleep(0.02)
            status = self.run_cli("status")
        self.assertEqual(status.returncode, 2, brief(status.stdout + status.stderr))
        self.assertEqual(self.tree_snapshot(), before)
        print(f"\n  detached-start {self.id()}: pid={daemon_pid} launcher exited, duplicate=2, stopped-status=2, no disk state", flush=True)

    def test_service_restart_rebuilds_from_current_sources_without_disk_state(self):
        self.put("a/source.c", "int restart_helper(void) { return 1; }\nRESTART_OLD\n")
        self.put("b/deleted.txt", "RESTART_OLD\n")
        self.put("moved/original.txt", "RESTART_MOVE\n")
        self.assert_find("RESTART_OLD")
        self.server.close()
        stopped = self.run_cli("status")
        self.assertNotEqual(stopped.returncode, 0, stopped.stdout)
        self.put("a/source.c", "int restart_helper(void) { return 2; }\nRESTART_NEW\n")
        (self.root / "b/deleted.txt").unlink()
        self.paths.remove("b/deleted.txt")
        (self.root / "moved").rename(self.root / "renamed")
        self.paths.remove("moved/original.txt")
        self.paths.add("renamed/original.txt")
        self.put("new/deep/added.txt", "RESTART_NEW\n")
        self.put("all.rbi", b"broken index\x00")
        self.paths.remove("all.rbi")
        before = self.tree_snapshot()
        self.server.start()
        self.assert_find("RESTART_OLD")
        self.assert_find("RESTART_NEW")
        self.assert_find("RESTART_MOVE")
        self.assert_process(
            self.run_cli("def", "restart_helper"),
            "a/source.c:1:func\tint restart_helper(void) { return 2; }\n",
        )
        self.server.close()
        self.assertEqual(self.tree_snapshot(), before)
        self.server.start()
        self.assert_find("RESTART_NEW")
        self.assertEqual(self.tree_snapshot(), before)

    def test_two_roots_have_independent_services_and_stop(self):
        self.put("one.txt", "ROOT_ONE\nSHARED_TOKEN\n")
        second_root = self.work / "second workspace"
        second_root.mkdir()
        (second_root / "two.txt").write_text("ROOT_TWO\nSHARED_TOKEN\n", encoding="utf-8")
        second_env = self.env.copy()
        second_env["RS_ROOT"] = str(second_root)
        second = MemoryService(self.engine, second_env, self.work)
        self.addCleanup(second.close)
        second.start()
        self.assert_find("ROOT_ONE")
        self.assert_process(self.run_cli("find", "ROOT_TWO"), "", 1)
        self.assert_process(
            self.run_cli("find", "SHARED_TOKEN", env=second_env), "two.txt:2:SHARED_TOKEN\n",
        )
        self.assert_process(self.run_cli("find", "ROOT_ONE", env=second_env), "", 1)
        second.close()
        self.assert_find("SHARED_TOKEN")
        self.assertEqual(self.run_cli("status").returncode, 0)
        self.assertNotEqual(self.run_cli("status", env=second_env).returncode, 0)

    def test_same_root_namespaces_have_independent_services_and_stop(self):
        self.put("Makefile", "NAMESPACE_SHARED_TOKEN\n")
        self.put("LICENSE", "NAMESPACE_SHARED_TOKEN\n")
        expected = "LICENSE:1:NAMESPACE_SHARED_TOKEN\nMakefile:1:NAMESPACE_SHARED_TOKEN\n"
        namespaces = []
        for namespace in ("contract namespace α", "contract namespace α other"):
            env = dict(self.env, RS_NAMESPACE=namespace)
            service = MemoryService(self.engine, env, self.work)
            self.addCleanup(service.close)
            namespaces.append((env, service))
        with ThreadPoolExecutor(max_workers=2) as executor:
            list(executor.map(lambda entry: entry[1].start(), namespaces))
        environments = [self.env, *(env for env, _ in namespaces)]
        pids = set()
        for env in environments:
            status = self.run_cli("status", env=env)
            self.assertEqual(status.returncode, 0, brief(status.stdout + status.stderr))
            pid = re.search(r"\bpid=([1-9]\d*)\b", status.stdout)
            self.assertIsNotNone(pid, brief(status.stdout))
            pids.add(pid.group(1))
            self.assert_process(self.run_cli("find", "NAMESPACE_SHARED_TOKEN", env=env), expected)
            self.assert_process(self.run_cli("file", "", "--json", "-n", "0", env=env),
                                '{"path":"LICENSE"}\n{"path":"Makefile"}\n')
            duplicate = self.run_cli("start", env=env)
            self.assertEqual(duplicate.returncode, 2, brief(duplicate.stdout + duplicate.stderr))
        self.assertEqual(len(pids), len(environments))
        empty_env = dict(self.env, RS_NAMESPACE="")
        empty_status = self.run_cli("status", env=empty_env)
        self.assertEqual(empty_status.returncode, 0, brief(empty_status.stderr))
        self.assertRegex(empty_status.stdout, rf"\bpid={self.server.process.pid}\b")
        self.assertEqual(self.run_cli("start", env=empty_env).returncode, 2)

        added = self.put("new/notice.txt", "NAMESPACE_NEW_TOKEN\n")
        for env in environments:
            self.assert_process(self.run_cli("find", "NAMESPACE_NEW_TOKEN", env=env),
                                "new/notice.txt:1:NAMESPACE_NEW_TOKEN\n")
            self.assert_process(self.run_cli("file", "notice.txt", env=env), "new/notice.txt\n")
        added.unlink()
        self.paths.remove("new/notice.txt")
        for env in environments:
            self.assert_process(self.run_cli("find", "NAMESPACE_NEW_TOKEN", env=env), "", 1)
            self.assert_process(self.run_cli("file", "notice.txt", env=env), "", 1)

        first_env, first = namespaces[0]
        second_env, second = namespaces[1]
        first.close()
        self.assertEqual(self.run_cli("status", env=first_env).returncode, 2)
        self.put("after-stop.txt", "NAMESPACE_AFTER_STOP\n")
        for env in (self.env, second_env):
            self.assert_process(self.run_cli("find", "NAMESPACE_AFTER_STOP", env=env),
                                "after-stop.txt:1:NAMESPACE_AFTER_STOP\n")
        first.start()
        self.assert_process(self.run_cli("find", "NAMESPACE_AFTER_STOP", env=first_env),
                            "after-stop.txt:1:NAMESPACE_AFTER_STOP\n")
        self.assert_process(self.run_cli("file", "notice.txt", env=first_env), "", 1)
        self.server.close()
        self.assertEqual(self.run_cli("status").returncode, 2)
        self.assertEqual(self.run_cli("status", env=empty_env).returncode, 2)
        for env in (first_env, second_env):
            self.assert_process(self.run_cli("find", "NAMESPACE_SHARED_TOKEN", env=env), expected)
        second.close()
        self.assertEqual(self.run_cli("status", env=second_env).returncode, 2)
        self.assert_process(self.run_cli("find", "NAMESPACE_SHARED_TOKEN", env=first_env), expected)

    def test_same_namespace_different_roots_have_independent_services(self):
        namespace = "shared namespace across roots"
        first_env = dict(self.env, RS_NAMESPACE=namespace)
        first = MemoryService(self.engine, first_env, self.work)
        self.addCleanup(first.close)
        second_root = self.work / "second namespace root"
        second_root.mkdir()
        self.put("Makefile", "FIRST_ROOT_TOKEN\n")
        (second_root / "LICENSE").write_text("SECOND_ROOT_TOKEN\n", encoding="utf-8")
        second_env = dict(first_env, RS_ROOT=str(second_root))
        second = MemoryService(self.engine, second_env, self.work)
        self.addCleanup(second.close)
        with ThreadPoolExecutor(max_workers=2) as executor:
            list(executor.map(lambda service: service.start(), (first, second)))
        self.assert_process(self.run_cli("file", "", "--json", "-n", "0", env=first_env),
                            '{"path":"Makefile"}\n')
        self.assert_process(self.run_cli("file", "", "--json", "-n", "0", env=second_env),
                            '{"path":"LICENSE"}\n')
        self.assert_process(self.run_cli("find", "FIRST_ROOT_TOKEN", env=second_env), "", 1)
        self.assert_process(self.run_cli("find", "SECOND_ROOT_TOKEN", env=first_env), "", 1)
        first.close()
        self.assertEqual(self.run_cli("status", env=first_env).returncode, 2)
        self.assert_process(self.run_cli("find", "SECOND_ROOT_TOKEN", env=second_env),
                            "LICENSE:1:SECOND_ROOT_TOKEN\n")
        self.assertEqual(self.run_cli("status").returncode, 0)

    def test_atomic_replace_and_recursive_burst_updates_match_global_oracle(self):
        for number in range(48):
            self.put(f"burst/branch-{number % 4}/file-{number:02d}.txt", f"BURST_OLD {number}\n")
        self.assert_find("BURST_OLD", "-n", "0", limit=0)
        for number in range(0, 48, 3):
            target = f"burst/branch-{number % 4}/file-{number:02d}.txt"
            staging = self.root / "burst/.atomic-staging.txt"
            staging.write_text(f"BURST_NEW {number}\nBURST_NEW second\n", encoding="utf-8")
            os.replace(staging, self.root / target)
        for number in range(1, 48, 5):
            target = f"burst/branch-{number % 4}/file-{number:02d}.txt"
            (self.root / target).unlink()
            self.paths.remove(target)
        (self.root / "burst/branch-2").rename(self.root / "burst/renamed-2")
        self.paths = {path.replace("burst/branch-2/", "burst/renamed-2/") for path in self.paths}
        for number in range(12):
            self.put(f"new tree/deep/{number}/added.txt", "BURST_NEW added\n")
        records = self.oracle("BURST_NEW")
        self.assert_find("BURST_OLD", "-n", "0", limit=0)
        self.assert_find("BURST_NEW", "-j", "8", "-n", "0", limit=0)
        self.json_rows(self.run_cli("find", "BURST_NEW", "--json", "-n", "0"), expected=records)
        self.assert_process(self.run_cli("find", "BURST_NEW", "-c", "-n", "1"), f"{len(records)}\n")
        self.assert_process(
            self.run_cli("file", ".txt", "-n", "0"),
            "".join(path + "\n" for path in sorted(self.paths)),
        )

    def test_line_numbers_extensions_and_binary_transitions_update_live(self):
        target = self.put("changing.c", "int transition_helper(void) { return 1; }\nTRANSITION_TOKEN\n")
        self.assert_find("TRANSITION_TOKEN")
        self.put("changing.c", "heading\nsecond\nint transition_helper(void) { return 2; }\nTRANSITION_TOKEN\n")
        self.assert_find("TRANSITION_TOKEN")
        self.assert_process(
            self.run_cli("def", "transition_helper"),
            "changing.c:3:func\tint transition_helper(void) { return 2; }\n",
        )
        target.rename(self.root / "changing.bin")
        self.paths.clear()
        self.assert_find("TRANSITION_TOKEN")
        self.assert_process(self.run_cli("file", "changing"), "", 1)
        (self.root / "changing.bin").rename(target)
        self.paths.add("changing.c")
        self.assert_find("TRANSITION_TOKEN")
        target.write_bytes(b"TRANSITION_TOKEN\x00\n")
        self.assert_process(self.run_cli("find", "TRANSITION_TOKEN"), "", 1)
        self.assert_process(self.run_cli("def", "transition_helper"), "", 1)
        self.put("changing.c", "int transition_helper(void) { return 3; }\nTRANSITION_TOKEN\n")
        self.assert_find("TRANSITION_TOKEN")
        self.assert_process(
            self.run_cli("def", "transition_helper"),
            "changing.c:1:func\tint transition_helper(void) { return 3; }\n",
        )

    def test_missing_index_directory_is_not_created(self):
        self.put("new project/fresh.txt", "NO_INDEX_TOKEN\n")
        self.assertFalse(self.index_dir.exists())
        self.assert_find("NO_INDEX_TOKEN")
        self.assert_process(self.run_cli("file", "fresh.txt"), "new project/fresh.txt\n")
        self.assertFalse(self.index_dir.exists())
        self.assertFalse((self.home / "cache").exists())
        self.assertFalse((self.home / ".aicode").exists())

    def test_bad_rbi_is_ignored_and_queries_do_not_write_cache(self):
        self.put("keep.txt", "BAD_INDEX_SAFE\n")
        self.put("all.rbi", b"not an index\x00\xff")
        self.put("core.rbi", b"BXBI truncated")
        self.index_dir.mkdir()
        bad = self.index_dir / "all.rbi"
        bad.write_bytes(b"BXBI\x00broken index payload")
        env = self.env.copy()
        env["RSXBI_IDX"] = str(bad)
        before = self.tree_snapshot()
        for arguments in (
            ("find", "BAD_INDEX_SAFE"),
            ("find", "BAD_INDEX_SAFE", "--no-cache"),
            ("file", "keep.txt"),
        ):
            with self.subTest(arguments=arguments):
                output = "keep.txt\n" if arguments[0] == "file" else "keep.txt:1:BAD_INDEX_SAFE\n"
                self.assert_process(self.run_cli(*arguments, env=env, cwd=self.root), output)
        self.assertEqual(self.tree_snapshot(), before)

    def tree_snapshot(self):
        snapshot = {}
        for directory, directories, files in os.walk(self.work):
            directories.sort()
            for name in directories:
                path = Path(directory) / name
                snapshot[str(path.relative_to(self.work)) + "/"] = None
            for name in sorted(files):
                path = Path(directory) / name
                stamp = path.stat()
                snapshot[str(path.relative_to(self.work))] = (
                    stamp.st_size, stamp.st_mtime_ns, hashlib.sha256(path.read_bytes()).hexdigest(),
                )
        return snapshot

    def test_existing_relative_and_absolute_file_scopes_are_exact(self):
        selected = "scope folder/one.txt"
        self.put(selected, "SCOPE_TOKEN\n")
        self.put("scope folder/one.txt.extra.txt", "SCOPE_TOKEN\n")
        self.put("elsewhere/scope folder/one.txt", "SCOPE_TOKEN\n")
        for scope in (selected, "./" + selected, str(self.root / selected)):
            with self.subTest(scope=scope):
                self.assert_find("SCOPE_TOKEN", scope, paths={selected})

    def test_existing_relative_and_absolute_directory_scopes_are_exact(self):
        selected = {"scope folder/a.txt", "scope folder/nested/b.py"}
        for path in (*selected, "scope folder-other/decoy.txt", "other/scope folder/decoy.txt"):
            self.put(path, "SCOPE_TOKEN\n")
        for scope in ("scope folder", "./scope folder/", str(self.root / "scope folder")):
            with self.subTest(scope=scope):
                self.assert_find("SCOPE_TOKEN", scope, paths=selected)

    def test_nonexistent_scope_is_relative_path_substring_filter(self):
        self.put("one/myservice/a.txt", "FILTER_TOKEN\n")
        self.put("two/service-other/b.txt", "FILTER_TOKEN\n")
        self.put("two/unrelated/c.txt", "FILTER_TOKEN\n")
        selected = {"one/myservice/a.txt", "two/service-other/b.txt"}
        self.assertFalse((self.root / "service").exists())
        self.assert_find("FILTER_TOKEN", "service", paths=selected)
        self.assert_find("FILTER_TOKEN", "no-such-fragment", paths=set())

    def test_exclude_path_substring_before_limit_and_count(self):
        self.put("a/excluded.txt", "EXCLUDE_TOKEN\n" * 300)
        self.put("z/keep.txt", "EXCLUDE_TOKEN\nEXCLUDE_TOKEN\n")
        self.assert_find("EXCLUDE_TOKEN", "--exclude", "excluded", "-n", "1", paths={"z/keep.txt"}, limit=1)
        self.assert_process(
            self.run_cli("find", "EXCLUDE_TOKEN", "--exclude", "excluded", "-c", "-n", "1"), "2\n",
        )

    def test_supported_extensions_small_and_empty_files(self):
        extensions = (
            "c h cc cpp hpp cs py js mjs ts lua java kt go rs php sh bash md txt json xml "
            "yml yaml ini cfg conf proto sql gradle properties toml html css bat ps1"
        ).split()
        expected = set()
        for index, extension in enumerate(extensions):
            relative = f"sources/source-{index:02d}.{extension}"
            self.put(relative, b"x" if index % 2 else b"")
            expected.add(relative)
        for relative, content in (("one.TXT", b"x"), ("two.txt", b"xy"), ("empty.txt", b"")):
            self.put(relative, content)
            expected.add(relative)
        for relative in ("no-extension", "image.png", "archive.rbi", ".hidden.txt"):
            self.put(relative, "x")
        self.assert_process(
            self.run_cli("file", ".", "-n", "0"),
            "".join(path + "\n" for path in sorted(expected)),
        )
        self.assert_find("x", paths={path for path in expected if (self.root / path).stat().st_size})
        self.assert_process(self.run_cli("file", "empty.txt"), "empty.txt\n")

    def test_default_directory_ignores_and_dist_is_searchable(self):
        excluded = (
            ".git", ".hidden", "node_modules", "__pycache__", "build", "bin", "obj",
            "assets", "res", "generated", "decompile", "smali", "backup",
        )
        for directory in excluded:
            self.put(f"nested/{directory}/ignored.txt", "IGNORE_TOKEN\n")
        allowed = {"dist/keep.js", "plugin/dist/keep.js", "buildable/keep.txt", "src/keep.txt"}
        for relative in allowed:
            self.put(relative, "IGNORE_TOKEN\n")
        self.assert_find("IGNORE_TOKEN", paths=allowed)
        self.assert_process(
            self.run_cli("file", ".", "-n", "0"),
            "".join(path + "\n" for path in sorted(allowed)),
        )

    def test_rsignore_directory_wildcard_prefix_and_path_rules(self):
        rules = "\n# ignored comment\n  ignored_dir/  \n*.generated.txt\ntemp*\nprune/part\nlogs.txt/\n"
        self.put(".rsignore", rules)
        excluded = {
            "nested/ignored_dir/a.txt", "thing.generated.txt", "nested/temporary.txt",
            "prune/part/deep/a.txt", "logs.txt/a.txt",
        }
        allowed = {"src/keep.txt", "ignored_dir-stays/a.txt", "nested/logs.txt", "prune/other.txt"}
        for relative in excluded | allowed:
            self.put(relative, "RULE_TOKEN\n")
        self.assert_find("RULE_TOKEN", paths=allowed)
        self.assert_process(
            self.run_cli("file", ".", "-n", "0"),
            "".join(path + "\n" for path in sorted(allowed)),
        )

    def test_rsignore_edits_and_removal_take_effect_immediately(self):
        self.put("keep.txt", "RULE_LIVE\n")
        self.put("drop.txt", "RULE_LIVE\n")
        self.assert_find("RULE_LIVE")
        rules = self.put(".rsignore", "drop.txt\n")
        self.assert_find("RULE_LIVE", paths={"keep.txt"})
        rules.write_text("keep.txt\n", encoding="utf-8")
        self.assert_find("RULE_LIVE", paths={"drop.txt"})
        rules.unlink()
        self.paths.remove(".rsignore")
        self.assert_find("RULE_LIVE")

    def create_symlink(self, source, destination):
        try:
            os.symlink(source, destination)
        except io.UnsupportedOperation as error:
            self.skipTest(f"当前文件系统不支持软链：{error}")
        except OSError as error:
            if error.errno == errno.ENOSYS:
                self.skipTest(f"当前文件系统软链返回 ENOSYS：{error}")
            raise

    def test_symlink_files_directories_loops_and_external_targets_are_not_followed(self):
        self.put("real/keep.txt", "LINK_TOKEN\n")
        outside = self.work / "outside"
        outside.mkdir()
        (outside / "external.txt").write_text("EXTERNAL_ONLY LINK_TOKEN\n", encoding="utf-8")
        self.create_symlink(self.root / "real/keep.txt", self.root / "file-link.txt")
        self.create_symlink(self.root / "real", self.root / "dir-link")
        self.create_symlink(self.root, self.root / "real/parent-loop")
        self.create_symlink(outside, self.root / "external-link")
        self.create_symlink(self.work / "missing.txt", self.root / "dangling.txt")
        self.assert_find("LINK_TOKEN", paths={"real/keep.txt"})
        self.assert_process(self.run_cli("find", "EXTERNAL_ONLY"), "", 1)
        self.assert_process(self.run_cli("file", ".", "-n", "0"), "real/keep.txt\n")

    def test_explicit_symlink_scope_is_not_followed(self):
        self.put("real/keep.txt", "LINK_SCOPE\n")
        self.create_symlink(self.root / "real/keep.txt", self.root / "file-link.txt")
        self.create_symlink(self.root / "real", self.root / "dir-link")
        for scope in ("file-link.txt", "dir-link", "dir-link/keep.txt"):
            with self.subTest(scope=scope):
                self.assert_process(self.run_cli("find", "LINK_SCOPE", scope), "", 1)

    def test_nul_binary_content_is_not_searched(self):
        self.put("binary.txt", b"BINARY_MARKER\x00BINARY_MARKER\n")
        self.put("plain.txt", "PLAIN_MARKER\n")
        self.assert_process(self.run_cli("find", "BINARY_MARKER"), "", 1)
        self.assert_process(self.run_cli("file", "binary.txt"), "", 1)
        self.assert_find("PLAIN_MARKER", paths={"plain.txt"})

    def test_def_kind_exact_symbol_case_and_stop_words(self):
        self.put("a.py", "class LiveWidget:\n    def live_helper(self):\n        return live_helper()\n")
        self.put("b.c", "static int live_helper(int value) { return value; }\nint live_counter = 5;\nreturn live_helper();\nawait live_helper();\nif (live_helper()) {\n")
        expected = (
            "a.py:2:func\t    def live_helper(self):\n"
            "b.c:1:func\tstatic int live_helper(int value) { return value; }\n"
        )
        self.assert_process(self.run_cli("def", "live_helper"), expected)
        self.assert_process(self.run_cli("def", "LIVE_HELPER"), expected)
        for arguments, output, returncode in (
            (("LIVE_HELPER", "-s"), "", 1),
            (("live_helper", "-s"), expected, 0),
            (("live_helper", "--and", "static"),
             "b.c:1:func\tstatic int live_helper(int value) { return value; }\n", 0),
            (("live_helper", "--and", "no_such"), "", 1),
            (("live_helper", "--or", "LiveWidget"),
             "a.py:1:type\tclass LiveWidget:\n" + expected, 0),
        ):
            with self.subTest(arguments=arguments):
                self.assert_process(self.run_cli("def", *arguments), output, returncode)
        self.assert_process(self.run_cli("def", "LiveWidget"), "a.py:1:type\tclass LiveWidget:\n")
        self.assert_process(self.run_cli("def", "live_counter"), "", 1)
        self.assert_process(self.run_cli("def", "helper"), "", 1)
        self.assert_process(self.run_cli("def", "live_helper", "b.c"), expected.splitlines()[1] + "\n")

    def test_nested_kotlin_call_is_not_a_definition(self):
        self.put("ReadFlow1411_164848Test.kt", "\n\n\n    check(probe1411Compute(1).isNotEmpty())\n")
        self.put("ReadProbe1411_164848.kt", "\n\ninternal fun probe1411Compute(value: Int): String {\n"
                 "    return probe1411Offset(probe1411Double(value)).toString()\n}\n"
                 "internal fun entry() = probe1411Compute(17)\n")
        self.put("Helper.kt", "@Suppress(\"unused\") internal fun probe1411Offset(v: Int) = v + 12\n")
        self.json_rows(self.run_cli("def", "probe1411Compute", "-s", "--json"),
                       positions=[("ReadProbe1411_164848.kt", 3)])
        self.json_rows(self.run_cli("def", "probe1411Offset", "-s", "--json"),
                       positions=[("Helper.kt", 1)])
        self.assertEqual(len(self.assert_find("probe1411Compute", "-s", case=True)), 3)

    def check_budget_fallback(self):
        self.server.close()
        self.put("src/First.kt", "internal fun firstSymbol() = 1\n")
        self.put("src/Test.kt", "check(firstSymbol())\n")
        self.put("other/Skip.kt", "fun firstSymbol() = 2\n")
        if self.warm:
            self.server.start()
            self.assertIn("tokens=on", self.run_cli("status").stdout)
            self.assert_find("firstSymbol", "-s", case=True)
        for part in range(2):
            with (self.root / f"pressure{part}.txt").open("wb") as stream:
                for chunk in range(self.chunks):
                    stream.write(b"".join(b"w%1x%03x%04x\n" % (part, chunk, i) for i in range(65536)))
        if not self.warm:
            self.server.start(timeout=120 if self.chunks > 1 else 30)
        status = self.run_cli("status")
        self.assertEqual(status.returncode, 0, status.stderr)
        self.assertIn("tokens=fallback", status.stdout)
        self.assertIn("errors=0 watches_failed=0", status.stdout)
        print(f"\n  budget fallback warm={self.warm} rows={self.chunks * 131072}: {status.stdout.strip()}", flush=True)
        self.json_rows(self.run_cli("def", "firstSymbol", "src", "-s", "--json"), positions=[("src/First.kt", 1)])
        self.assert_process(self.run_cli("find", "firstSymbol", "src", "-s", "-c"), "2\n")
        self.assert_process(self.run_cli("file", "First.kt"), "src/First.kt\n")
        tail = f"w1{self.chunks - 1:03x}ffff"
        self.json_rows(self.run_cli("find", tail, "pressure1.txt", "-s", "--json"),
                       positions=[("pressure1.txt", self.chunks * 65536)])
        self.put("src/First.kt", "internal fun updatedSymbol() = 3\n")
        self.put("src/New.kt", "fun newSymbol() = updatedSymbol()\n")
        self.assert_process(self.run_cli("def", "firstSymbol", "src", "-s"), "", 1)
        self.assert_find("updatedSymbol", "src", "-s", case=True)
        (self.root / "src/New.kt").unlink()
        self.assert_process(self.run_cli("find", "newSymbol", "-s"), "", 1)
        (self.root / ".rsignore").write_text("pressure*.txt\n", encoding="utf-8")
        self.assert_process(self.run_cli("find", tail, "-s"), "", 1)
        self.assertIn("tokens=on", self.run_cli("status").stdout)
        self.assert_process(self.run_cli("find", "updatedSymbol", "-s", "-c"), "1\n")

    def test_def_global_default_limit_and_unlimited(self):
        signature = "int many_helpers(void) { return 0; }"
        self.put("z.c", (signature + "\n") * 8)
        self.put("a.c", (signature + "\n") * 205)
        expected = [
            f"{relative}:{number}:func\t{signature}\n"
            for relative, count in (("a.c", 205), ("z.c", 8))
            for number in range(1, count + 1)
        ]
        for arguments, limit in (((), 200), (("-n", "3"), 3), (("--limit", "0"), 0)):
            with self.subTest(arguments=arguments):
                selected = expected if limit == 0 else expected[:limit]
                self.assert_process(self.run_cli("def", "many_helpers", *arguments), "".join(selected))

    def test_file_default_limit_sorting_filter_and_unlimited(self):
        for number in reversed(range(213)):
            self.put(f"files/item-{number:03d}.txt", "")
        expected = sorted(self.paths)
        self.assert_process(self.run_cli("file", "item-"), "".join(path + "\n" for path in expected[:200]))
        self.assert_process(self.run_cli("file", "ITEM-", "-n", "3"), "".join(path + "\n" for path in expected[:3]))
        self.assert_process(self.run_cli("file", "item-", "-n", "0"), "".join(path + "\n" for path in expected))
        selected = [path for path in expected if "item-01" in path]
        self.assert_process(self.run_cli("file", "item-", "item-01", "-n", "0"), "".join(path + "\n" for path in selected))
        for excluded in ((), ("item-00",), ("item-00", "item-10")):
            arguments = [argument for fragment in excluded for argument in ("--exclude", fragment)]
            paths = [path for path in expected if not any(fragment in path for fragment in excluded)]
            with self.subTest(excluded=excluded):
                for limit in (3, 0):
                    shown = paths[:limit] if limit else paths
                    self.assert_process(
                        self.run_cli("file", "item-", *arguments, "-n", limit),
                        "".join(path + "\n" for path in shown),
                    )
                    process = self.run_cli("file", "item-", *arguments, "--json", "-n", limit)
                    self.assertEqual(process.returncode, 0, brief(process.stderr))
                    rows = [json.loads(line) for line in process.stdout.splitlines()]
                    self.assertEqual(rows, [{"path": path} for path in shown])
                for option in ("-c", "--count"):
                    self.assert_process(
                        self.run_cli("file", "item-", *arguments, option, "-n", "1"),
                        f"{len(paths)}\n",
                    )

    def test_empty_file_query_enumerates_current_paths_with_filters_and_limits(self):
        self.assert_process(self.run_cli("file", "", "--json", "-n", "0"), "", 1)
        self.assert_process(self.run_cli("file", "", "-c"), "0\n", 1)
        self.server.close()
        for relative, content in (("Makefile", "all:\n"), ("LICENSE", "license\n"),
                                  ("nested/Makefile", "target:\n"), ("empty.txt", "")):
            self.put(relative, content)
        self.server.start()
        for number in reversed(range(205)):
            self.put(f"files/item-{number:03d}.txt", "")
        expected = sorted(self.paths)
        for relative in ("no-extension", "image.png", "archive.rbi", ".hidden.txt"):
            self.put(relative, "excluded\n")
        self.put("binary.txt", b"excluded\x00\n")
        self.put("build/ignored.txt", "excluded\n")
        for options, paths in (((), expected[:200]), (("-n", "0"), expected),
                               (("-n", "3"), expected[:3]),
                               (("--exclude", "files/", "-n", "0"),
                                [path for path in expected if not path.startswith("files/")]),
                               (("nested", "-n", "0"), ["nested/Makefile"]),
                               (("LICENSE", "-n", "0"), ["LICENSE"])):
            with self.subTest(options=options):
                output = "".join(json.dumps({"path": path}, separators=(",", ":")) + "\n"
                                 for path in paths)
                self.assert_process(self.run_cli("file", "", "--json", *options), output)
        self.assert_process(self.run_cli("file", "", "-c", "-n", "1"), f"{len(expected)}\n")
        self.assert_process(self.run_cli("file", "", "-n", "0"),
                            "".join(path + "\n" for path in expected))
        (self.root / "LICENSE").unlink()
        (self.root / "nested/Makefile").rename(self.root / "nested/LICENSE")
        self.put("new/LICENSE", "new\n")
        expected.remove("LICENSE")
        expected.remove("nested/Makefile")
        expected.extend(("nested/LICENSE", "new/LICENSE"))
        self.assert_process(self.run_cli("file", "", "--json", "-n", "0"),
                            "".join(json.dumps({"path": path}, separators=(",", ":")) + "\n"
                                    for path in sorted(expected)))

    def test_known_extensionless_basenames_update_live_and_keep_filters(self):
        targets = {}
        for name in ("Makefile", "LICENSE"):
            targets[name] = self.put(name, "KNOWN_NAME_TOKEN\n")
        for name in ("makefile", "license", "GNUmakefile", "LICENSE-extra", "unknown"):
            self.put(name, "KNOWN_NAME_TOKEN\n")
        self.put(".hidden/Makefile", "KNOWN_NAME_TOKEN\n")
        self.put("build/LICENSE", "KNOWN_NAME_TOKEN\n")
        self.put("binary/Makefile", b"KNOWN_NAME_TOKEN\x00\n")
        oversized = self.root / "oversized/LICENSE"
        oversized.parent.mkdir()
        with oversized.open("wb") as source:
            source.truncate(256 * 1024 * 1024 + 1)
        self.assert_process(self.run_cli("file", "", "--json", "-n", "0"),
                            '{"path":"LICENSE"}\n{"path":"Makefile"}\n')
        self.assert_find("KNOWN_NAME_TOKEN", paths={"LICENSE", "Makefile"})
        for name, target in targets.items():
            with self.subTest(name=name):
                target.write_text("KNOWN_NAME_CHANGED\n", encoding="utf-8")
                self.assert_find("KNOWN_NAME_CHANGED", paths={name})
                target.write_bytes(b"KNOWN_NAME_CHANGED\x00\n")
                self.assert_process(self.run_cli("file", name, "-s", "-n", "0"), "", 1)
                self.assert_process(self.run_cli("find", "KNOWN_NAME_CHANGED"), "", 1)
                target.write_text("KNOWN_NAME_TOKEN\n", encoding="utf-8")
                self.assert_process(self.run_cli("file", name, "-s", "-n", "0"), name + "\n")
                target.unlink()
                self.assert_process(self.run_cli("file", name, "-s", "-n", "0"), "", 1)
        self.assert_process(self.run_cli("file", "", "--json", "-n", "0"), "", 1)

    def test_empty_find_and_def_queries_still_return_2(self):
        self.put("plain.txt", "present\n")
        for command in ("find", "def"):
            for options in ((), ("--json", "-n", "0"), ("-e",)):
                with self.subTest(command=command, options=options):
                    process = self.run_cli(command, "", *options)
                    self.assertEqual(process.returncode, 2, brief(process.stderr))
                    self.assertEqual(process.stdout, "")
                    self.assertIn("查询词不能为空", process.stderr)

    def test_context_before_after_and_combined(self):
        lines = ["zero", "one", "CONTEXT_HIT", "three", "four", "five"]
        self.put("context.txt", "\n".join(lines) + "\n")
        for options, numbers in (
            (("-C", "1"), (2, 3, 4)),
            (("-A", "2"), (3, 4, 5)),
            (("-B", "2"), (1, 2, 3)),
            (("-B", "1", "-A", "2"), (2, 3, 4, 5)),
        ):
            with self.subTest(options=options):
                expected = "".join(
                    f"context.txt{':' if number == 3 else '-'}{number}"
                    f"{':' if number == 3 else '-'}{lines[number - 1]}\n"
                    for number in numbers
                )
                self.assert_process(self.run_cli("find", "CONTEXT_HIT", *options), expected)

    def test_overlapping_context_is_not_duplicated(self):
        self.put("context.txt", "zero\none\nCONTEXT_HIT first\nshared\nCONTEXT_HIT second\nfive\nsix\n")
        expected = (
            "context.txt-2-one\ncontext.txt:3:CONTEXT_HIT first\n"
            "context.txt-4-shared\ncontext.txt:5:CONTEXT_HIT second\ncontext.txt-6-five\n"
        )
        self.assert_process(self.run_cli("find", "CONTEXT_HIT", "-C", "1"), expected)

    def test_color_and_no_color(self):
        self.put("color.txt", "COLOR_TOKEN middle COLOR_TOKEN\n")
        plain = text_output(self.oracle("COLOR_TOKEN"))
        self.assert_process(self.run_cli("find", "COLOR_TOKEN", "--no-color"), plain)
        env = self.env.copy()
        env.pop("NO_COLOR", None)
        colored = self.run_cli("find", "COLOR_TOKEN", "--color", env=env)
        self.assertEqual(colored.returncode, 0, colored.stderr)
        self.assertIn("\x1b[", colored.stdout)
        self.assertEqual(ANSI.sub("", colored.stdout), plain)

    def test_unmatched_exit_codes_for_each_output_mode(self):
        self.put("plain.txt", "present\n")
        for options in ((), ("--json",), ("--files",), ("--count-by-file",), ("-c",)):
            with self.subTest(options=options):
                self.assert_process(
                    self.run_cli("find", "not_present_734519", *options),
                    "0\n" if options == ("-c",) else "", 1,
                )
        self.assert_process(self.run_cli("def", "not_present_734519"), "", 1)
        self.assert_process(self.run_cli("file", "not_present_734519"), "", 1)

    def test_invalid_arguments_return_2(self):
        self.put("plain.txt", "present\n")
        invalid = (
            (), ("unknown-command",), ("find",), ("def",), ("file",),
            ("find", "present", "--unknown-option"),
            ("find", "[", "-e"),
            ("find", "present", "-n"),
            ("find", "present", "-n", "-1"),
            ("find", "present", "-n", "abc"),
            ("find", "present", "-n", "12oops"),
            ("find", "present", "-n", "999999999999999999999999"),
            ("find", "present", "--and"),
            ("find", "present", "--or"),
            ("find", "present", "--exclude"),
            ("find", "present", "-j"),
            ("find", "present", "-j", "-1"),
            ("find", "present", "-j", "oops"),
            ("find", "present", "-C"),
            ("find", "present", "-A", "-1"),
            ("find", "present", "-B", "oops"),
        )
        for arguments in invalid:
            with self.subTest(arguments=arguments):
                process = self.run_cli(*arguments)
                self.assertEqual(
                    process.returncode, 2,
                    f"{shlex.join(process.args)}\nrc={process.returncode}\n"
                    f"out={brief(process.stdout)}\nerr={brief(process.stderr)}",
                )

    def test_unavailable_root_returns_2(self):
        self.put("root-is-file.txt", "ROOT_TOKEN\n")
        for root in (self.work / "missing-root", self.root / "root-is-file.txt"):
            env = self.env.copy()
            env["RS_ROOT"] = str(root)
            for command in ("find", "def", "file"):
                with self.subTest(root=str(root), command=command):
                    process = self.run_cli(command, "ROOT_TOKEN", env=env)
                    self.assertEqual(process.returncode, 2, brief(process.stderr))

    def test_unreadable_file_returns_2_when_permissions_are_enforced(self):
        target = self.put("unreadable.txt", "READ_ERROR_TOKEN\n")
        target.chmod(0)
        try:
            if os.access(target, os.R_OK):
                self.skipTest("当前权限可读取 mode 000 文件，不能制造真实 EACCES")
            process = self.run_cli("find", "READ_ERROR_TOKEN", str(target))
            self.assertEqual(process.returncode, 2, brief(process.stderr))
        finally:
            target.chmod(0o600)

    def test_seeded_literal_differential_against_python(self):
        rng = random.Random(839461)
        vocabulary = ("alpha", "ALPHA", "beta", "gamma", "索引", "中文", "x", "xy", "Ä", "ä", "none")
        for number in range(9):
            lines = [" ".join(rng.choices(vocabulary, k=rng.randrange(1, 8))) for _ in range(29)]
            self.put(f"project {number % 3}/file-{number:02d}.txt", "\n".join(lines) + ("\n" if number % 2 else ""))
        cases = (
            ("alpha", (), (), False), ("alpha", (), (), True),
            ("x", (), (), False), ("xy", (), (), False), ("索引", (), (), False),
            ("中文", (), ("beta", "Ä"), False),
            ("alpha", ("beta", "gamma"), (), False),
            ("not_present_734519", (), (), False),
        )
        for word, required, alternatives, case in cases:
            with self.subTest(word=word, required=required, alternatives=alternatives, case=case):
                options = []
                for term in required:
                    options.extend(("--and", term))
                for term in alternatives:
                    options.extend(("--or", term))
                if case:
                    options.append("-s")
                records = self.oracle(word, and_words=required, or_words=alternatives, case=case)
                self.assert_process(
                    self.run_cli("find", word, *options, "-n", "0", "-j", "3"),
                    text_output(records), 0 if records else 1,
                )
                self.assert_process(
                    self.run_cli("find", word, *options, "-c", "-n", "1", "-j", "1"),
                    f"{len(records)}\n", 0 if records else 1,
                )

    def test_parallel_processes_match_the_same_oracle(self):
        self.many_lines()
        expected = text_output(self.oracle("LIMIT_TOKEN"))
        with ThreadPoolExecutor(max_workers=3) as executor:
            processes = list(executor.map(
                lambda _: self.run_cli("find", "LIMIT_TOKEN", "-n", "0", "-j", "2"), range(3),
            ))
        for process in processes:
            self.assert_process(process, expected)


class PeerCredentialContract(unittest.TestCase):
    """PRoot -0 下 geteuid/stat 被改写为 0，而跨 PRoot 客户端 SO_PEERCRED 是真实 UID。"""

    def test_real_peer_uid_accepted_when_euid_and_exe_owner_are_faked(self):
        compiler = os.environ.get("CC", "gcc")
        if not shutil.which(compiler):
            self.skipTest(f"C 编译器 {compiler} 不可用，跳过动态鉴权探针")
        with tempfile.TemporaryDirectory(prefix="peer-auth-") as tmp:
            work = Path(tmp)
            (work / "src").mkdir()
            (work / "src" / "a.c").write_text("int peer_auth_symbol(void) { return 1; }\n", encoding="utf-8")
            shim_c = work / "fakeeuid.c"
            shim_c.write_text(
                "#define _GNU_SOURCE\n"
                "#include <sys/socket.h>\n"
                "#include <sys/stat.h>\n"
                "#include <fcntl.h>\n"
                "#include <unistd.h>\n"
                "#include <stdio.h>\n"
                "#include <string.h>\n"
                "#include <stdlib.h>\n"
                "#include <sys/syscall.h>\n"
                "static unsigned int real_uid(void) {\n"
                "    FILE *f = fopen(\"/proc/self/status\", \"r\");\n"
                "    char line[256]; unsigned int uid = 0;\n"
                "    if (!f) return uid;\n"
                "    while (fgets(line, sizeof line, f)) {\n"
                "        if (!strncmp(line, \"Uid:\", 4)) { sscanf(line + 4, \"%u\", &uid); break; }\n"
                "    }\n"
                "    fclose(f); return uid;\n"
                "}\n"
                "uid_t geteuid(void) { return getenv(\"RS_TEST_FAKE_ROOT\") ? (uid_t)0 : (uid_t)syscall(SYS_geteuid); }\n"
                "int stat(const char *path, struct stat *st) {\n"
                "    int rc = (int)syscall(SYS_newfstatat, AT_FDCWD, path, st, 0);\n"
                "    if (rc == 0 && getenv(\"RS_TEST_FAKE_ROOT\")) st->st_uid = 0;\n"
                "    return rc;\n"
                "}\n"
                "int getsockopt(int fd, int level, int optname, void *optval, socklen_t *optlen) {\n"
                "    int rc = (int)syscall(SYS_getsockopt, fd, level, optname, optval, optlen);\n"
                "    if (rc == 0 && level == SOL_SOCKET && optname == SO_PEERCRED && getenv(\"RS_TEST_FAKE_ROOT\"))\n"
                "        ((struct ucred *)optval)->uid = real_uid();\n"
                "    return rc;\n"
                "}\n",
                encoding="utf-8",
            )
            dyn = work / "rslive-dyn"
            shim = work / "fakeeuid.so"
            source = Path(__file__).resolve().with_name("rslive.c")
            subprocess.run([compiler, "-O2", "-pthread", str(source), "-o", str(dyn)], check=True)
            subprocess.run([compiler, "-shared", "-fPIC", str(shim_c), "-o", str(shim)], check=True)
            root = work / "root"
            root.mkdir()
            (root / "a.c").write_text("int peer_auth_symbol(void) { return 1; }\n", encoding="utf-8")
            env = dict(os.environ, RS_ROOT=str(root), RS_NAMESPACE=f"peer-auth-{os.getpid()}")
            env.pop("LD_PRELOAD", None)
            server_env = dict(env, LD_PRELOAD=str(shim), RS_TEST_FAKE_ROOT="1")
            process = subprocess.Popen([str(dyn), "serve"], env=server_env, cwd=str(root),
                                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            try:
                deadline = time.monotonic() + 20
                last = None
                while time.monotonic() < deadline and process.poll() is None:
                    last = subprocess.run([str(dyn), "status"], env=env, cwd=str(root),
                                          capture_output=True, text=True, timeout=5)
                    if last.returncode == 0:
                        break
                    time.sleep(0.05)
                self.assertIsNotNone(last)
                self.assertEqual(last.returncode, 0, f"跨 PRoot 客户端 status 失败: {last.stdout} {last.stderr}")
                found = subprocess.run([str(dyn), "find", "peer_auth_symbol"], env=env, cwd=str(root),
                                       capture_output=True, text=True, timeout=10)
                self.assertEqual(found.returncode, 0, found.stderr)
                self.assertIn("a.c:1:", found.stdout)
            finally:
                if process.poll() is None:
                    subprocess.run([str(dyn), "stop"], env=env, cwd=str(root), capture_output=True, timeout=5)
                    try:
                        process.communicate(timeout=5)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.communicate(timeout=3)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("rslive", metavar="RSLIVE", help="已构建的 rslive 二进制路径")
    parser.add_argument("rs", metavar="RS", nargs="?", help="可选：同样验收 rs 包装入口")
    parser.add_argument("--limited-rslive", type=Path, help="用 1 MiB 词元预算编译的专项回归程序")
    parser.add_argument("--full-budget", action="store_true", help="在普通引擎上构造超过 768 MiB 的词典")
    arguments = parser.parse_args()
    engine = Path(arguments.rslive).expanduser().resolve()
    targets = [("Rslive", engine)]
    if arguments.rs:
        targets.append(("RsWrapper", Path(arguments.rs).expanduser().resolve()))
    for _, binary in targets:
        if not binary.is_file() or not os.access(binary, os.X_OK):
            parser.error(f"二进制不存在或不可执行：{binary}")
        print(f"target={binary} sha256={hashlib.sha256(binary.read_bytes()).hexdigest()}", flush=True)
    tests_parent = Path(__file__).resolve().parent / "测试"
    created_parent = not tests_parent.exists()
    tests_parent.mkdir(exist_ok=True)
    temporary = Path(tempfile.mkdtemp(prefix="test-rslive-", dir=str(tests_parent)))
    preserve_failure = False
    try:
        suite = unittest.TestSuite()
        for label, binary in targets:
            contract = type(label + "Tests", (LiveSearchContract,), {
                "binary": binary, "engine": engine, "sandbox": temporary / label,
            })
            suite.addTests(unittest.defaultTestLoader.loadTestsFromTestCase(contract))
        for label, binary, warm, chunks in (
            ("ColdBudget", arguments.limited_rslive, False, 1),
            ("WarmBudget", arguments.limited_rslive, True, 1),
            ("FullBudget", engine if arguments.full_budget else None, False, 192),
        ):
            if binary is None:
                continue
            contract = type(label, (LiveSearchContract,), {
                "binary": binary.resolve(), "engine": binary.resolve(), "sandbox": temporary / label,
                "warm": warm, "chunks": chunks,
            })
            suite.addTest(contract("check_budget_fallback"))
        suite.addTests(unittest.defaultTestLoader.loadTestsFromTestCase(PeerCredentialContract))
        result = unittest.TextTestRunner(verbosity=2).run(suite)
        preserve_failure = (
            not result.wasSuccessful() and os.environ.get("RSLIVE_TEST_KEEP_FAILURES") == "1"
        )
        print(f"subprocess invocations={INVOCATIONS}", flush=True)
        if STARTUP_TIMES:
            print(
                f"service starts={len(STARTUP_TIMES)} ready_ms "
                f"min={min(STARTUP_TIMES) * 1000:.3f} max={max(STARTUP_TIMES) * 1000:.3f}",
                flush=True,
            )
        if RESULT_TIMES:
            print(
                f"result checks={len(RESULT_TIMES)} max_latency_ms={max(RESULT_TIMES) * 1000:.3f} "
                f"checks_with_retry={len(UPDATE_RETRIES)}",
                flush=True,
            )
        return 0 if result.wasSuccessful() else 1
    finally:
        for service in list(reversed(ACTIVE_SERVICES)):
            try:
                service.close()
            except Exception as error:
                print(f"service cleanup error: {error}", file=sys.stderr, flush=True)
        if preserve_failure:
            print(f"retained_failure_fixture={temporary}", flush=True)
        else:
            shutil.rmtree(temporary)
        if created_parent and not preserve_failure:
            try:
                tests_parent.rmdir()
            except OSError:
                pass


if __name__ == "__main__":
    sys.exit(main())
