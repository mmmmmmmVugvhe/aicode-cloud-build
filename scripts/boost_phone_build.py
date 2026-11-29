#!/usr/bin/env python3
"""Adapt one explicitly identified build's CPU affinity; never change global limits."""
import argparse
import json
import os
from pathlib import Path
import time


def read_number(path, divisor=1):
    try:
        return float(Path(path).read_text().strip()) / divisor
    except (OSError, ValueError):
        return None


def pressure(kind):
    try:
        first = Path('/proc/pressure/' + kind).read_text().splitlines()[0]
        return float(next(s.split('=')[1] for s in first.split() if s.startswith('avg10=')))
    except (OSError, ValueError, StopIteration, IndexError):
        return None


def metrics():
    memory = next(s for s in Path('/proc/meminfo').read_text().splitlines() if s.startswith('MemAvailable:'))
    return {'availableMiB': int(memory.split()[1]) // 1024,
            'batteryC': read_number('/sys/class/power_supply/battery/temp', 10),
            'memoryPressure': pressure('memory'), 'cpuPressure': pressure('cpu')}


def idle_ticks():
    out = {}
    for line in Path('/proc/stat').read_text().splitlines():
        parts = line.split()
        if parts and parts[0].startswith('cpu') and parts[0][3:].isdigit():
            values = list(map(int, parts[1:9]))
            out[int(parts[0][3:])] = (sum(values), values[3] + values[4])
    return out


def select_cpu(candidates):
    before = idle_ticks()
    time.sleep(.3)
    after = idle_ticks()
    def idle(cpu):
        total = after[cpu][0] - before[cpu][0]
        return (after[cpu][1] - before[cpu][1]) / max(total, 1)
    return max(candidates, key=idle)


def identity(pid, marker):
    proc = Path('/proc') / str(pid)
    try:
        args = (proc / 'cmdline').read_bytes().split(b'\0')
        expected = ('-XX:ErrorFile=/tmp/aicode-phone-' + marker + '-%p.log').encode()
        if b'org.gradle.launcher.daemon.bootstrap.GradleDaemon' not in args or expected not in args:
            return None
        fields = (proc / 'stat').read_text().rsplit(')', 1)[1].split()
        return fields[19] if fields[0] != 'Z' else None
    except (OSError, IndexError):
        return None


def pin(pid, cpu):
    updated = 0
    for thread in (Path('/proc') / str(pid) / 'task').iterdir():
        try:
            os.sched_setaffinity(int(thread.name), {cpu})
            updated += 1
        except ProcessLookupError:
            pass
    return updated


def can_boost(m, active):
    if any(m[key] is None for key in ('batteryC', 'memoryPressure', 'cpuPressure')):
        return False
    return (m['availableMiB'] >= (1024 if active else 1536)
            and m['batteryC'] < (41 if active else 39.5)
            and m['memoryPressure'] < (2 if active else 1)
            and m['cpuPressure'] < (80 if active else 70))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--pid', type=int, required=True)
    parser.add_argument('--marker', required=True)
    parser.add_argument('--status', type=Path, required=True)
    args = parser.parse_args()
    start = identity(args.pid, args.marker)
    if start is None:
        raise SystemExit('Target does not match this build')
    original = sorted(os.sched_getaffinity(args.pid))
    if len(original) != 1:
        raise SystemExit('Expected the existing single-core build')
    cpus = []
    for cpu in os.sched_getaffinity(0):
        capacity = read_number(f'/sys/devices/system/cpu/cpu{cpu}/cpu_capacity')
        if capacity is not None:
            cpus.append((cpu, capacity))
    largest = max(value for _, value in cpus)
    small = min(value for _, value in cpus)
    candidates = [cpu for cpu, value in cpus if small < value < largest]
    if not candidates:
        raise SystemExit('No separate middle-performance CPU; leaving affinity unchanged')
    target = select_cpu(candidates)
    active = False
    last_mode = None
    try:
        while identity(args.pid, args.marker) == start:
            m = metrics()
            active = can_boost(m, active)
            cpu = target if active else original[0]
            count = pin(args.pid, cpu)
            record = {'pid': args.pid, 'mode': 'faster-single-core' if active else 'efficient-single-core',
                      'cpu': cpu, 'threadsPinned': count, 'sampleEpoch': time.time(), **m}
            args.status.write_text(json.dumps(record, indent=2))
            if record['mode'] != last_mode:
                print(json.dumps(record), flush=True)
                last_mode = record['mode']
            time.sleep(5)
    finally:
        if identity(args.pid, args.marker) == start:
            pin(args.pid, original[0])
    print('BUILD_ENDED: affinity controller exited', flush=True)


if __name__ == '__main__':
    main()
