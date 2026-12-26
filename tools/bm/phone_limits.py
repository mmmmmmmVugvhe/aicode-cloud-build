"""Apply limits only to the build process and its children."""
import fcntl
import hashlib
import os
from pathlib import Path
import tempfile


def _is_android_host():
    return "android" in os.uname().release.lower() or os.path.exists("/system/build.prop")


def efficient_cpus():
    allowed = sorted(os.sched_getaffinity(0))
    if not _is_android_host():
        return allowed
    capacity = {}
    for cpu in allowed:
        for name in ("cpu_capacity", "cpufreq/cpuinfo_max_freq"):
            path = Path(f"/sys/devices/system/cpu/cpu{cpu}/{name}")
            if path.is_file():
                capacity[cpu] = int(path.read_text())
                break
    return sorted(allowed, key=lambda cpu: (capacity.get(cpu, 0), cpu))[:2]


def available_memory_kib():
    try:
        for line in Path("/proc/meminfo").read_text().splitlines():
            if line.startswith("MemAvailable:"):
                return int(line.split()[1])
    except OSError:
        pass
    return 0


def recommended_workers(cpus=None, memory_kib=None):
    cpus = efficient_cpus() if cpus is None else list(cpus)
    memory_kib = available_memory_kib() if memory_kib is None else memory_kib
    return 2 if len(cpus) >= 2 and memory_kib >= 3584 * 1024 else 1


def apply():
    cpus = efficient_cpus()
    memory_kib = available_memory_kib()
    if _is_android_host():
        os.sched_setaffinity(0, cpus)
        if os.getpriority(os.PRIO_PROCESS, 0) < 15:
            os.setpriority(os.PRIO_PROCESS, 0, 15)
    return {"cpus": sorted(os.sched_getaffinity(0)), "nice": os.getpriority(os.PRIO_PROCESS, 0),
            "workers": recommended_workers(cpus, memory_kib),
            "memory_available_kib": memory_kib}


def lock(output):
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    locks = Path(tempfile.gettempdir()) / "bm-build-locks"
    locks.mkdir(exist_ok=True)
    name = hashlib.sha256(str(output.resolve()).encode()).hexdigest()
    handle = (locks / (name + ".lock")).open("a")
    try:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        handle.close()
        raise RuntimeError(f"构建正在进行：{output}") from None
    except OSError:
        handle.close()
        raise
    return handle
