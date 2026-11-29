#!/usr/bin/env python3
"""Run only the pure Kotlin subagent guard tests from cached jars; no Gradle or network."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from phone_build_limits import available_memory_mib, efficient_cpus, prepare_child

ROOT = Path(__file__).resolve().parents[1]
CACHE = Path.home() / '.gradle/caches/modules-2/files-2.1'
SOURCES = [
    ROOT / 'app/src/main/java/com/aicode/feature/agent/domain/workflow/SubagentNudgeGuard.kt',
    ROOT / 'app/src/test/java/com/aicode/feature/agent/domain/workflow/SubagentNudgeGuardTest.kt',
]
OUT = ROOT / '.gradle/phone-build/orchestration-tests'
FLAGS = ['-XX:ActiveProcessorCount=2', '-XX:+UseSerialGC', '-XX:ReservedCodeCacheSize=64m']


def cached(group, name, version):
    matches = sorted((CACHE / group / name / version).glob(f'*/{name}-{version}.jar'))
    if not matches:
        raise RuntimeError(f'缺少已缓存依赖：{name}:{version}；不会联网下载')
    return matches[0]


def run_java(java, args, heap, metaspace, cpus):
    return subprocess.run(
        [java, f'-Xmx{heap}m', f'-XX:MaxMetaspaceSize={metaspace}m', *FLAGS, *map(str, args)],
        cwd=ROOT, capture_output=True, text=True, timeout=120,
        preexec_fn=lambda: prepare_child(cpus),
    )


def main():
    available = available_memory_mib()
    if available < 1024:
        print(json.dumps({'status': 'blocked', 'availableMiB': available, 'reason': '轻量测试至少保留1GiB空闲内存'}, ensure_ascii=False))
        return 2
    java = shutil.which('java')
    if not java:
        raise RuntimeError('当前环境没有可用的 Java；未启动任何构建')
    deps = [cached('org.jetbrains.kotlin', name, version) for name, version in [
        ('kotlin-compiler-embeddable', '2.2.21'), ('kotlin-stdlib', '2.2.21'),
        ('kotlin-script-runtime', '2.2.21'), ('kotlin-reflect', '1.6.10'),
        ('kotlin-daemon-embeddable', '2.2.21'),
    ]]
    deps += [cached('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.8.0'),
             cached('org.jetbrains', 'annotations', '23.0.0')]
    junit = cached('junit', 'junit', '4.13.2')
    hamcrest = cached('org.hamcrest', 'hamcrest-core', '1.3')
    OUT.mkdir(parents=True, exist_ok=True)
    artifact = OUT / 'guard-tests.jar'
    cpus = efficient_cpus()
    compile_result = run_java(java, [
        '-cp', os.pathsep.join(map(str, deps)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-no-reflect', '-jvm-target', '17',
        '-classpath', os.pathsep.join(map(str, [deps[1], junit, hamcrest, deps[-1]])),
        '-d', artifact, *SOURCES,
    ], 256, 128, cpus)
    (OUT / 'compile.log').write_text(compile_result.stdout + compile_result.stderr)
    if compile_result.returncode:
        print((compile_result.stdout + compile_result.stderr)[-8000:])
        return compile_result.returncode
    result = run_java(java, [
        '-cp', os.pathsep.join(map(str, [artifact, deps[1], junit, hamcrest])),
        'org.junit.runner.JUnitCore',
        'com.aicode.feature.agent.domain.workflow.SubagentNudgeGuardTest',
    ], 96, 64, cpus)
    (OUT / 'tests.log').write_text(result.stdout + result.stderr)
    match = re.search(r'OK \((\d+) tests?\)', result.stdout)
    report = {'passed': int(match.group(1)) if result.returncode == 0 and match else 0,
              'exitCode': result.returncode, 'cpus': cpus,
              'sourceSha256': {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in SOURCES},
              'gradleStarted': False, 'networkUsed': False, 'apkBuilt': False}
    (OUT / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2))
    print(result.stdout + result.stderr)
    print(json.dumps(report, ensure_ascii=False))
    return 0 if match and result.returncode == 0 else 1


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as exc:
        print(str(exc), file=sys.stderr)
        raise SystemExit(1)
