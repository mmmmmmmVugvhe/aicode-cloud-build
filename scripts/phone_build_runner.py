"""Run one explicitly requested low-memory build; never stop unrelated work."""
from pathlib import Path
import os
import signal
import subprocess
import sys
import threading
import time
import uuid

from phone_build_limits import available_memory_mib, prepare_child


def owned_daemon(pid, marker):
    try:
        fields = (Path('/proc') / str(pid) / 'stat').read_text().rsplit(')', 1)[1].split()
        if fields[0] == 'Z':
            return False
        args = (Path('/proc') / str(pid) / 'cmdline').read_bytes().split(b'\0')
        return (marker.encode() in args and
                b'org.gradle.launcher.daemon.bootstrap.GradleDaemon' in args)
    except (OSError, ValueError, IndexError):
        return False


def find_owned_daemons(marker):
    result = []
    for entry in Path('/proc').iterdir():
        if entry.name.isdigit() and owned_daemon(int(entry.name), marker):
            result.append(int(entry.name))
    return result


def stop_owned_daemons(marker):
    """Exact random JVM marker plus daemon class, no process-group signals."""
    owned = find_owned_daemons(marker)
    for sig, wait_seconds in ((signal.SIGTERM, 5), (signal.SIGKILL, 1)):
        for pid in owned:
            if owned_daemon(pid, marker):
                try:
                    os.kill(pid, sig)
                except ProcessLookupError:
                    pass
        end = time.monotonic() + wait_seconds
        while time.monotonic() < end and any(owned_daemon(p, marker) for p in owned):
            time.sleep(0.2)


def mark_command(command):
    # Gradle removes arbitrary -D properties from the daemon command line.
    # A unique JVM crash-log option survives and identifies only this build.
    marker = '-XX:ErrorFile=/tmp/aicode-phone-' + uuid.uuid4().hex + '-%p.log'
    result = list(command)
    for index, arg in enumerate(result):
        if arg.startswith('-Dorg.gradle.jvmargs='):
            result[index] = arg + ' ' + marker
            return result, marker
    raise RuntimeError('Missing private JVM marker; refusing to start.')


def watch_memory(done, stopped, marker, read_memory=available_memory_mib):
    low_count = 0
    while not done.wait(3):
        try:
            low_count = low_count + 1 if read_memory() < 512 else 0
        except OSError:
            continue
        if low_count >= 3:
            print('手机可用内存持续低于 512MiB，停止本次构建并保留缓存。',
                  file=sys.stderr, flush=True)
            stopped.set()
            stop_owned_daemons(marker)
            return


def run_low_memory(command, env, cpus, log_path):
    command, marker = mark_command(command)
    done, stopped = threading.Event(), threading.Event()
    started = time.monotonic()
    with log_path.open('w') as log:
        with subprocess.Popen(command, env=env, cwd=log_path.parents[2],
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True,
                              preexec_fn=lambda: prepare_child(cpus, 19)) as child:
            monitor = threading.Thread(target=watch_memory,
                                       args=(done, stopped, marker), daemon=True)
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
                monitor.join(timeout=7)
    print(f'低内存构建耗时 {time.monotonic()-started:.1f}s；日志 {log_path}', flush=True)
    return 3 if stopped.is_set() else code
