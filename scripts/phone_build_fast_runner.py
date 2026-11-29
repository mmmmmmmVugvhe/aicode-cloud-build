"""Bounded, user-requested fast build; isolated to its marked Gradle daemon."""
import json
import os
from pathlib import Path
import signal
import subprocess
import threading
import time
from phone_build_limits import available_memory_mib
from phone_build_runner import find_owned_daemons, mark_command, owned_daemon, stop_owned_daemons


def pressure():
    try:
        for line in Path('/proc/pressure/memory').read_text().splitlines():
            if line.startswith('some '):
                return float(next(x.split('=')[1] for x in line.split() if x.startswith('avg10=')))
    except (OSError, ValueError, StopIteration):
        pass
    return 100.0


def thermal():
    try:
        return int(Path('/sys/class/power_supply/battery/temp').read_text())
    except (OSError, ValueError):
        return 1000


def pin(pid, marker, cpus, nice):
    if not owned_daemon(pid, marker):
        return
    for task in (Path('/proc') / str(pid) / 'task').iterdir():
        try:
            os.sched_setaffinity(int(task.name), set(cpus))
            os.setpriority(os.PRIO_PROCESS, int(task.name), nice)
        except ProcessLookupError:
            continue


def watch(done, stopped, marker, cpus, fallback, status):
    low = 0
    previous = None
    while not done.wait(3):
        memory, temperature, stall = available_memory_mib(), thermal(), pressure()
        low = low + 1 if memory < 512 else 0
        if low >= 3:
            stopped.set()
            print('持续极低内存：只停止本次已标记构建。', flush=True)
            stop_owned_daemons(marker)
            return
        if memory < 768 or temperature >= 420 or stall >= 15:
            selected, nice, mode = fallback, 19, 'conservative'
        elif memory < 1024 or temperature >= 405 or stall >= 8:
            selected, nice, mode = cpus[:1], 15, 'balanced'
        else:
            selected, nice, mode = cpus, 10, 'fast'
        pids = find_owned_daemons(marker)
        try:
            for pid in pids:
                pin(pid, marker, selected, nice)
        except (OSError, ValueError) as error:
            stopped.set()
            print(f'本次构建限额设置失败，安全停止：{error}', flush=True)
            stop_owned_daemons(marker)
            return
        sample = dict(sampleEpoch=time.time(), mode=mode, pids=pids, cpus=selected,
                      nice=nice, availableMiB=memory, batteryDeciC=temperature,
                      memoryPressure=stall, marker=marker)
        temporary = status.with_suffix('.tmp')
        temporary.write_text(json.dumps(sample))
        temporary.replace(status)
        if mode != previous:
            print('RESOURCE_STATUS=' + json.dumps(sample), flush=True)
            previous = mode


def watch_safely(done, stopped, marker, cpus, fallback, status):
    try:
        watch(done, stopped, marker, cpus, fallback, status)
    except Exception as error:
        stopped.set()
        stop_owned_daemons(marker)
        print(f'构建保护中断，已停止本次构建：{error}', flush=True)


def child_limits(cpus):
    os.setpriority(os.PRIO_PROCESS, 0, 10)
    os.sched_setaffinity(0, set(cpus))
    Path('/proc/self/oom_score_adj').write_text('500')


def run(command, env, cpus, fallback, log_path):
    command, marker = mark_command(command)
    done, stopped = threading.Event(), threading.Event()
    started = time.time()
    print('BUILD_JVM_MARKER=' + marker, flush=True)
    print('BUILD_COMMAND=' + json.dumps(command), flush=True)
    with log_path.open('w') as log:
        with subprocess.Popen(command, cwd=log_path.parents[2], env=env,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True, preexec_fn=lambda: child_limits(cpus)) as child:
            monitor = threading.Thread(target=watch_safely,
                args=(done, stopped, marker, cpus, fallback,
                      log_path.with_name('fast-resources-1343.json')), daemon=True)
            monitor.start()
            try:
                for line in child.stdout:
                    print(line, end='', flush=True)
                    log.write(line)
                    log.flush()
                code = child.wait()
            except KeyboardInterrupt:
                stop_owned_daemons(marker)
                child.send_signal(signal.SIGINT)
                raise
            finally:
                done.set()
                monitor.join(timeout=8)
    print(f'BUILD_FINISHED elapsedSeconds={time.time()-started:.1f} exitCode={code}', flush=True)
    return 3 if stopped.is_set() else code
