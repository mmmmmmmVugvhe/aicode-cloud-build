#!/usr/bin/env python3
"""Explicit fast retry: preserved beta variant/cache/signing, no installation."""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import sys
import time
from build_phone import ROOT, command_for
from phone_build_limits import available_memory_mib, efficient_cpus
from phone_build_fast_runner import run, thermal

JVM = ('-Xms128m -Xmx3072m -XX:MaxMetaspaceSize=768m -XX:+UseParallelGC '
       '-XX:ActiveProcessorCount=3 -XX:ParallelGCThreads=2 '
       '-XX:CICompilerCount=2 -XX:ReservedCodeCacheSize=128m '
       '-Djava.util.concurrent.ForkJoinPool.common.parallelism=2')


def fast_cpus():
    allowed = os.sched_getaffinity(0)
    def capacity(cpu):
        path = Path(f'/sys/devices/system/cpu/cpu{cpu}/cpu_capacity')
        return int(path.read_text()) if path.exists() else cpu
    return sorted(allowed, key=capacity, reverse=True)[:3]


def command():
    tasks = [':app:assembleArmsoloBeta', '-PAICODE_VERSION_CODE=1343',
             '-PAICODE_VERSION_NAME=1.3.43', '--stacktrace']
    cmd, env = command_for(tasks)
    cmd = [f'-Dorg.gradle.jvmargs={JVM}' if x.startswith('-Dorg.gradle.jvmargs=')
           else '--max-workers=1' if x.startswith('--max-workers=') else x for x in cmd]
    return cmd, env


def main():
    os.chdir(ROOT)
    directory = ROOT / '.gradle/phone-build'
    directory.mkdir(parents=True, exist_ok=True)
    result = directory / 'result-1343-fast.json'
    cpus, fallback = fast_cpus(), efficient_cpus()[:1]
    plan = dict(versionCode=1343, variant='armsoloBeta', cpus=cpus, workers=1,
                heapMiB=3072, metaspaceMiB=768, minimumFreeMiB=2560,
                noClean=True, noInstall=True, jvm=JVM)
    print('FAST_PLAN=' + json.dumps(plan), flush=True)
    key = hashlib.sha256(str(ROOT).encode()).hexdigest()[:16]
    with (Path('/tmp') / f'aicode-phone-build-{key}.lock').open('a+') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        available = available_memory_mib()
        deadline = time.monotonic() + 120
        while (available < 2560 or thermal() >= 400) and time.monotonic() < deadline:
            result.write_text(json.dumps(dict(state='waiting_resources', **plan,
                availableMiB=available, batteryDeciC=thermal(), installed=False)))
            print(f'WAIT_FOR_RESOURCES availableMiB={available} batteryDeciC={thermal()}', flush=True)
            time.sleep(5)
            available = available_memory_mib()
        if available < 2560 or thermal() >= 400:
            result.write_text(json.dumps(dict(state='blocked_resources', **plan,
                availableMiB=available, batteryDeciC=thermal(), installed=False)))
            print('资源仍不足以安全启动此档，未启动 Gradle。', flush=True)
            return 2
        started = time.time()
        result.write_text(json.dumps(dict(state='running', startedEpoch=started, **plan)))
        cmd, env = command()
        code = run(cmd, env, cpus, fallback, directory / 'fast-1343.log')
        result.write_text(json.dumps(dict(state='finished', exitCode=code,
            startedEpoch=started, finishedEpoch=time.time(), installed=False, **plan), indent=2))
        print('PHONE_BUILD_RESULT=' + result.read_text(), flush=True)
        return code


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (OSError, RuntimeError, ValueError) as error:
        print(f'快速构建入口未成功：{error}', file=sys.stderr, flush=True)
        raise SystemExit(2)
