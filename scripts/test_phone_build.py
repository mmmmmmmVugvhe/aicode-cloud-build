"""Low-cost checks: no Gradle, APK installation, or full compilation."""
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import os
import subprocess
import sys
import unittest
from unittest.mock import patch

import build_phone
import phone_build_limits as limits


class PhoneBuildTest(unittest.TestCase):
    def test_memory_uses_available_not_swap(self):
        with TemporaryDirectory() as root:
            path = Path(root) / 'meminfo'
            path.write_text('MemFree: 512000 kB\nMemAvailable: 2097152 kB\nSwapFree: 99999999 kB\n')
            self.assertEqual(limits.available_memory_mib(path), 2048)

    def test_selects_only_allowed_efficient_cpus(self):
        with TemporaryDirectory() as root:
            for cpu, score in ((0, 100), (1, 100), (4, 400), (7, 800)):
                path = Path(root) / f'cpu{cpu}/cpu_capacity'
                path.parent.mkdir(parents=True)
                path.write_text(str(score))
            self.assertEqual(limits.efficient_cpus([7, 4, 1], Path(root)), [1, 4])

    def test_low_memory_never_launches_gradle(self):
        with patch.object(build_phone, 'available_memory_mib', return_value=1024), \
             patch.object(build_phone, 'efficient_cpus', return_value=[0]), \
             patch.object(build_phone, 'command_for', return_value=([], {})), \
             patch.object(build_phone, 'run_build') as run:
            self.assertEqual(build_phone.main([]), 2)
            run.assert_not_called()

    def test_task_and_version_are_preserved(self):
        tasks = [':app:assembleArmsoloBeta', '-PAICODE_VERSION_CODE=1342']
        command = limits.gradle_arguments(tasks)
        self.assertEqual(command[:2], tasks)
        self.assertIn('--offline', command)
        self.assertIn('--no-parallel', command)
        self.assertIn('--max-workers=1', command)
        self.assertNotIn('debug', ' '.join(command).lower())

    def test_existing_version_and_explicit_version_are_preserved(self):
        with TemporaryDirectory() as root:
            path = Path(root) / 'app/build/outputs/apk/armsolo/beta/output-metadata.json'
            path.parent.mkdir(parents=True)
            path.write_text(json.dumps({'elements': [
                {'versionCode': 1342, 'versionName': '1.3.42'}]}))
            with patch.object(build_phone, 'ROOT', Path(root)):
                args = build_phone.retain_beta_version([':app:assembleArmsoloBeta'])
                self.assertIn('-PAICODE_VERSION_CODE=1342', args)
                self.assertIn('-PAICODE_VERSION_NAME=1.3.42', args)
                explicit = [':app:assembleArmsoloBeta', '-PAICODE_VERSION_CODE=1343',
                            '-PAICODE_VERSION_NAME=1.3.43']
                self.assertEqual(build_phone.retain_beta_version(explicit), explicit)

    def test_rejects_heavy_overrides_and_installation(self):
        for args in (['clean'], [':app:clean'], ['--rerun-tasks'],
                     ['build'], [':app:assembleRelease'],
                     ['--parallel'], ['--max-workers=8'],
                     ['-Dorg.gradle.jvmargs=-Xmx8g'],
                     [':app:installArmsoloBeta'], [':app:uninstallAll']):
            with self.subTest(args=args), self.assertRaises(ValueError):
                limits.validate_tasks(args)

    def test_rejects_environment_limit_override(self):
        with patch.dict(os.environ, {'_JAVA_OPTIONS': '-Xmx8g'}), \
             self.assertRaises(RuntimeError):
            build_phone.command_for([':app:assembleArmsoloBeta'])

    def test_real_child_limits_do_not_change_parent(self):
        cpus = limits.efficient_cpus()
        before = (os.getpriority(os.PRIO_PROCESS, 0), os.sched_getaffinity(0))
        code = ('import os,json;from pathlib import Path;'
                'print(json.dumps([os.getpriority(os.PRIO_PROCESS,0),'
                'sorted(os.sched_getaffinity(0)),'
                'Path("/proc/self/oom_score_adj").read_text().strip()]))')
        child = subprocess.run([sys.executable, '-c', code], text=True,
                               capture_output=True, check=True,
                               preexec_fn=lambda: limits.prepare_child(cpus))
        nice, affinity, oom = json.loads(child.stdout)
        self.assertGreaterEqual(nice, 15)
        self.assertEqual(affinity, cpus)
        self.assertEqual(oom, '500')
        self.assertEqual(before, (os.getpriority(os.PRIO_PROCESS, 0),
                                  os.sched_getaffinity(0)))


if __name__ == '__main__':
    unittest.main()
