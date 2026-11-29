#!/usr/bin/env python3
"""Build the same beta APK with phone-specific limits and cache reuse."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
from phone_build_limits import (
    JVM_LIMITS, MIN_AVAILABLE_MIB, LOW_MEMORY_JVM, LOW_MEMORY_MIN_MIB,
    available_memory_mib,
    efficient_cpus, gradle_arguments, prepare_child, validate_tasks,
)

ROOT = Path(__file__).resolve().parents[1]


def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--dry-run', action='store_true', help='检查限额，不启动 Gradle')
    parser.add_argument('--low-memory', action='store_true',
                        help='显式低内存模式：1 CPU、1GiB 堆、持续内存保护')
    parser.add_argument('--low-memory-heap-mib', type=int, choices=(1024, 1280, 1536), default=1024,
                        help='低内存堆上限；1280/1536MiB 档分别要求 2304/2688MiB 可用内存')
    parser.add_argument('tasks', nargs=argparse.REMAINDER)
    args = parser.parse_args(argv)
    if not args.low_memory and args.low_memory_heap_mib != 1024:
        parser.error('--low-memory-heap-mib 需要同时使用 --low-memory')
    if args.tasks[:1] == ['--']:
        args.tasks = args.tasks[1:]
    args.tasks = args.tasks or [':app:assembleArmsoloBeta']
    validate_tasks(args.tasks)
    return args


def retain_beta_version(tasks):
    if ':app:assembleArmsoloBeta' not in tasks:
        return list(tasks)
    metadata = ROOT / 'app/build/outputs/apk/armsolo/beta/output-metadata.json'
    if not metadata.is_file():
        return list(tasks)
    data = json.loads(metadata.read_text())
    elements = data.get('elements') or []
    if not elements:
        return list(tasks)
    result = list(tasks)
    for key, field in (('AICODE_VERSION_CODE', 'versionCode'),
                       ('AICODE_VERSION_NAME', 'versionName')):
        if not any(arg.startswith(f'-P{key}=') for arg in result):
            value = elements[0].get(field)
            if value is not None:
                result.append(f'-P{key}={value}')
    return result


def command_for(tasks, low_memory=False):
    env = os.environ.copy()
    resource_flags = ('-Xmx', 'ActiveProcessorCount', 'ParallelGCThreads',
                      'ConcGCThreads', 'CICompilerCount', 'org.gradle.jvmargs',
                      'ForkJoinPool.common.parallelism')
    for key in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'GRADLE_OPTS'):
        if any(flag in env.get(key, '') for flag in resource_flags):
            raise RuntimeError(f'{key} 含资源覆盖参数，请先为本次命令移除该覆盖。')
    if not env.get('JAVA_HOME') or not (Path(env['JAVA_HOME']) / 'bin/java').exists():
        java = shutil.which('java')
        if not java:
            raise RuntimeError('找不到 Java；请先配置本项目现有 JDK。')
        env['JAVA_HOME'] = str(Path(java).resolve().parents[1])
    command = ['sh', str(ROOT / 'gradlew'), *gradle_arguments(tasks, low_memory)]
    # Reuse the verified ARM aapt2 if the container SDK only has a placeholder.
    cached_aapt2 = Path.home() / '.cache/aicode-phone-build/aapt2'
    override = os.environ.get('PHONE_AAPT2')
    if not override and cached_aapt2.is_file():
        override = str(cached_aapt2)
    if override:
        path = Path(override).resolve(strict=True)
        if not os.access(path, os.X_OK):
            raise RuntimeError('PHONE_AAPT2 必须指向现有可执行文件。')
        command.append(f'-Pandroid.aapt2FromMavenOverride={path}')
    return command, env


def run_build(command, env, cpus, low_memory=False):
    log_dir = ROOT / '.gradle/phone-build'
    log_dir.mkdir(parents=True, exist_ok=True)
    lock_key = hashlib.sha256(str(ROOT).encode()).hexdigest()[:16]
    # Android workspace FUSE rejects flock (ENOSYS); /tmp supports it.
    lock_path = Path('/tmp') / f'aicode-phone-build-{lock_key}.lock'
    with lock_path.open('a+') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError('已有本项目的手机构建在运行，不再叠加一个。')
        if low_memory:
            from phone_build_runner import run_low_memory
            return run_low_memory(command, env, cpus, log_dir / 'latest.log')
        started = time.monotonic()
        with (log_dir / 'latest.log').open('w') as log:
            with subprocess.Popen(command, cwd=ROOT, env=env, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, text=True,
                                  preexec_fn=lambda: prepare_child(cpus)) as child:
                try:
                    for line in child.stdout:
                        print(line, end='', flush=True)
                        log.write(line)
                        log.flush()
                    result = child.wait()
                except KeyboardInterrupt:
                    child.send_signal(2)
                    raise
        print(f'耗时 {time.monotonic() - started:.1f}s；日志 {log_dir / "latest.log"}')
        return result


def main(argv=None):
    try:
        args = parse_args(sys.argv[1:] if argv is None else argv)
        args.tasks = retain_beta_version(args.tasks)
        available = available_memory_mib()
        cpus = efficient_cpus()[:1] if args.low_memory else efficient_cpus()
        required = LOW_MEMORY_MIN_MIB if args.low_memory else MIN_AVAILABLE_MIB
        jvm = LOW_MEMORY_JVM if args.low_memory else JVM_LIMITS
        if args.low_memory and args.low_memory_heap_mib != 1024:
            required = {1280: 2304, 1536: 2688}[args.low_memory_heap_mib]
            jvm = LOW_MEMORY_JVM.replace('-Xmx1024m', f'-Xmx{args.low_memory_heap_mib}m')
        command, env = command_for(args.tasks, True) if args.low_memory else command_for(args.tasks)
        if args.low_memory:
            command = [f'-Dorg.gradle.jvmargs={jvm}' if a.startswith('-Dorg.gradle.jvmargs=') else a
                       for a in command]
        plan = {'availableMiB': available, 'requiredMiB': required,
                'canStart': available >= required, 'cpus': cpus,
                'mode': 'low-memory' if args.low_memory else 'normal',
                'workers': 1, 'nice': 19 if args.low_memory else 15, 'jvm': jvm,
                'sameTasks': args.tasks, 'offline': True,
                'clean': False, 'install': False}
        print(json.dumps(plan, ensure_ascii=False, indent=2), flush=True)
        if args.dry_run:
            return 0
        if available < required:
            raise RuntimeError(f'可用内存不足 {required}MiB，本次不启动编译。稍后再试或使用电脑构建。')
        if args.low_memory:
            return run_build(command, env, cpus, True)
        return run_build(command, env, cpus)
    except (ValueError, RuntimeError, OSError) as error:
        print(f'手机构建入口：{error}', file=sys.stderr)
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
