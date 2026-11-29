"""Limits for a phone build; this module never changes global settings."""
from pathlib import Path
import os

MIB = 1024 * 1024
JVM_LIMITS = (
    "-Xmx2048m -XX:MaxMetaspaceSize=512m -XX:+UseParallelGC "
    "-XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=1 "
    "-XX:ConcGCThreads=1 -XX:CICompilerCount=2"
)
MIN_AVAILABLE_MIB = 3584
LOW_MEMORY_MIN_MIB = 1536
LOW_MEMORY_JVM = (
    "-Xms64m -Xmx1024m -XX:MaxMetaspaceSize=320m -XX:+UseSerialGC "
    "-XX:ActiveProcessorCount=1 -XX:CICompilerCount=2 "
    "-XX:ReservedCodeCacheSize=96m "
    "-Djava.util.concurrent.ForkJoinPool.common.parallelism=1"
)


def available_memory_mib(path=Path('/proc/meminfo')):
    for line in path.read_text().splitlines():
        if line.startswith('MemAvailable:'):
            return int(line.split()[1]) // 1024
    raise RuntimeError('无法读取 MemAvailable，暂不启动编译。')


def efficient_cpus(allowed=None, root=Path('/sys/devices/system/cpu')):
    allowed = sorted(os.sched_getaffinity(0) if allowed is None else allowed)
    if not allowed:
        raise RuntimeError('无法确定允许使用的 CPU。')
    scores = []
    for cpu in allowed:
        base = root / f'cpu{cpu}'
        score = None
        for name in ('cpu_capacity', 'cpufreq/cpuinfo_max_freq'):
            try:
                score = int((base / name).read_text().strip())
                break
            except (OSError, ValueError):
                continue
        scores.append((score if score is not None else cpu, cpu))
    return [cpu for _, cpu in sorted(scores)[:2]]


def gradle_arguments(tasks, low_memory=False):
    jvm = LOW_MEMORY_JVM if low_memory else JVM_LIMITS
    return [
        *tasks,
        '--offline', '--no-daemon', '--no-parallel', '--max-workers=1',
        '--build-cache', '--configuration-cache',
        '-Pkotlin.incremental=true',
        '-Pkotlin.compiler.execution.strategy=in-process',
        f'-Dorg.gradle.jvmargs={jvm}',
    ]


def validate_tasks(tasks):
    blocked = ('org.gradle.jvmargs', 'org.gradle.workers.max',
               'kotlin.compiler.execution.strategy', 'ActiveProcessorCount')
    for value in tasks:
        if any(key in value for key in blocked):
            raise ValueError('请勿在手机入口中覆盖资源限额。')
        if value in ('--parallel', '--daemon', '--no-build-cache',
                     '--no-configuration-cache', '--refresh-dependencies',
                     '--rerun-tasks') or value.startswith('--max-workers'):
            raise ValueError(f'手机入口不接受强制重算或扩大并行的选项：{value}')
        task_name = value.rsplit(':', 1)[-1].lower()
        if task_name in ('assemble', 'assembledebug', 'assemblerelease',
                         'bundle', 'bundlerelease', 'build', 'test', 'check'):
            raise ValueError('请选择单个 ABI 和构建类型的任务，避免一次构建所有变体。')
        if task_name == 'clean':
            raise ValueError('手机入口不自动清缓存；需要清理时请单独确认原因。')
        if task_name.startswith(('install', 'uninstall')):
            raise ValueError('手机构建入口只产出文件，不安装或卸载应用。')


def prepare_child(cpus, nice_level=15):
    """Only affect the child and descendants, not AiCode or other jobs."""
    os.nice(nice_level)
    os.sched_setaffinity(0, set(cpus))
    try:
        Path('/proc/self/oom_score_adj').write_text('500')
    except OSError:
        pass
