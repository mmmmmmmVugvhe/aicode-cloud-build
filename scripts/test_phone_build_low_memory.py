"""Small process-level checks; never start Gradle or touch another job."""
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import os
import subprocess
import sys
import threading
import unittest
from unittest.mock import patch

import build_phone
import phone_build_limits as limits
import phone_build_runner as runner


class LowMemoryPhoneBuildTest(unittest.TestCase):
    def test_explicit_mode_has_independent_limits(self):
        self.assertEqual(limits.MIN_AVAILABLE_MIB, 3584)
        self.assertEqual(limits.LOW_MEMORY_MIN_MIB, 1536)
        args = build_phone.parse_args(['--low-memory'])
        self.assertTrue(args.low_memory)
        command = limits.gradle_arguments(args.tasks, True)
        self.assertIn('-Dorg.gradle.jvmargs=' + limits.LOW_MEMORY_JVM, command)
        self.assertIn('--no-daemon', command)
        self.assertIn('--max-workers=1', command)
        self.assertNotIn('debug', ' '.join(command).lower())

    def test_low_memory_still_has_a_start_gate(self):
        with patch.object(build_phone, 'available_memory_mib', return_value=1200), \
             patch.object(build_phone, 'efficient_cpus', return_value=[0, 1]), \
             patch.object(build_phone, 'command_for', return_value=([], {})), \
             patch.object(build_phone, 'run_build') as run:
            self.assertEqual(build_phone.main(['--low-memory']), 2)
            run.assert_not_called()

    def test_low_memory_dispatches_one_cpu(self):
        with patch.object(build_phone, 'available_memory_mib', return_value=1800), \
             patch.object(build_phone, 'efficient_cpus', return_value=[0, 1]), \
             patch.object(build_phone, 'command_for', return_value=(['gradle'], {})), \
             patch.object(build_phone, 'run_build', return_value=0) as run:
            self.assertEqual(build_phone.main(['--low-memory']), 0)
            run.assert_called_once_with(['gradle'], {}, [0], True)

    def test_larger_low_memory_heap_requires_more_free_memory(self):
        for heap, available in ((1280, 2200), (1536, 2500)):
            options = ['--low-memory', '--low-memory-heap-mib', str(heap)]
            with self.subTest(heap=heap), \
                 patch.object(build_phone, 'available_memory_mib', return_value=available), \
                 patch.object(build_phone, 'efficient_cpus', return_value=[0, 1]), \
                 patch.object(build_phone, 'command_for', return_value=(['-Dorg.gradle.jvmargs=' + limits.LOW_MEMORY_JVM], {})), \
                 patch.object(build_phone, 'run_build') as run:
                self.assertEqual(build_phone.main(options), 2)
                run.assert_not_called()

    def test_larger_heap_keeps_one_cpu_and_other_limits(self):
        for heap in (1280, 1536):
            options = ['--low-memory', '--low-memory-heap-mib', str(heap)]
            with self.subTest(heap=heap), \
                 patch.object(build_phone, 'available_memory_mib', return_value=3000), \
                 patch.object(build_phone, 'efficient_cpus', return_value=[0, 1]), \
                 patch.object(build_phone, 'command_for', return_value=(['-Dorg.gradle.jvmargs=' + limits.LOW_MEMORY_JVM], {})), \
                 patch.object(build_phone, 'run_build', return_value=0) as run:
                self.assertEqual(build_phone.main(options), 0)
                command, env, cpus, low = run.call_args.args
                self.assertIn(f'-Xmx{heap}m', command[0])
                self.assertIn('-XX:ActiveProcessorCount=1', command[0])
                self.assertEqual(cpus, [0])
                self.assertTrue(low)

    def test_pressure_guard_requires_sustained_low_memory(self):
        class Clock:
            def __init__(self): self.count = 0
            def wait(self, timeout):
                self.count += 1
                return self.count > 4
        stopped = threading.Event()
        with patch.object(runner, 'stop_owned_daemons') as stop:
            runner.watch_memory(Clock(), stopped, 'unique', lambda: 400)
            stop.assert_called_once_with('unique')
            self.assertTrue(stopped.is_set())

    def test_cleanup_only_targets_exact_marked_process(self):
        marker = '-Daicode.phoneBuild=test-' + os.urandom(8).hex()
        cls = 'org.gradle.launcher.daemon.bootstrap.GradleDaemon'
        owned = subprocess.Popen([sys.executable, '-c', 'import time;time.sleep(20)', marker, cls])
        other = subprocess.Popen([sys.executable, '-c', 'import time;time.sleep(20)', marker + '-other', cls])
        try:
            self.assertTrue(runner.owned_daemon(owned.pid, marker))
            self.assertFalse(runner.owned_daemon(other.pid, marker))
            runner.stop_owned_daemons(marker)
            self.assertIsNotNone(owned.wait(timeout=3))
            self.assertIsNone(other.poll())
        finally:
            for child in (owned, other):
                if child.poll() is None: child.terminate()
                child.wait()

    def test_full_runner_starts_from_workspace_filesystem(self):
        # Exercise the real project log directory and /tmp lock, not just /tmp logs.
        cpus = limits.efficient_cpus()[:1]
        command = [sys.executable, '-c', 'print("PHONE_RUNNER_SMOKE_OK")',
                   '-Dorg.gradle.jvmargs=-Xmx1024m']
        self.assertEqual(build_phone.run_build(command, os.environ.copy(), cpus, True), 0)
        self.assertIn('PHONE_RUNNER_SMOKE_OK',
                      (build_phone.ROOT / '.gradle/phone-build/latest.log').read_text())

    def test_real_child_uses_one_cpu_and_does_not_change_parent(self):
        cpus = limits.efficient_cpus()[:1]
        parent = (os.getpriority(os.PRIO_PROCESS, 0), os.sched_getaffinity(0))
        code = ('import json,os;print(json.dumps({"nice":os.getpriority(os.PRIO_PROCESS,0),'
                '"cpus":sorted(os.sched_getaffinity(0))}))')
        command = [sys.executable, '-c', code, '-Dorg.gradle.jvmargs=-Xmx1024m']
        with TemporaryDirectory() as directory:
            log = Path(directory) / '.gradle/phone-build/latest.log'
            log.parent.mkdir(parents=True)
            self.assertEqual(runner.run_low_memory(command, os.environ.copy(), cpus, log), 0)
            data = json.loads(log.read_text().splitlines()[0])
            self.assertGreaterEqual(data['nice'], 19)
            self.assertEqual(data['cpus'], cpus)
        self.assertEqual(parent, (os.getpriority(os.PRIO_PROCESS, 0), os.sched_getaffinity(0)))


if __name__ == '__main__':
    unittest.main()
