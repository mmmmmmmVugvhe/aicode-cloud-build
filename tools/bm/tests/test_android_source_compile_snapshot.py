import os
from pathlib import Path
import sys
import tempfile
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))

from android_source_compile import _input_digest_with_snapshot, _stat_snapshot_matches


class InputDigestSnapshotTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.dependencies = self.root / "dependencies"
        self.dependencies.mkdir()
        self.jar = self.dependencies / "library.jar"
        self.jar.write_bytes(b"alpha")

    def snapshot(self):
        return _input_digest_with_snapshot([], [self.dependencies], command=[], options={})

    def test_unchanged_file_and_directory_metadata_matches(self):
        _, snapshot = self.snapshot()
        self.assertIn(str(self.dependencies), snapshot)
        self.assertIn(str(self.jar), snapshot)
        self.assertTrue(_stat_snapshot_matches(snapshot))

    def test_same_size_rewrite_with_restored_mtime_invalidates_snapshot(self):
        _, snapshot = self.snapshot()
        original = self.jar.stat()
        time.sleep(0.01)
        self.jar.write_bytes(b"bravo")
        os.utime(self.jar, ns=(original.st_atime_ns, original.st_mtime_ns))
        current = self.jar.stat()
        self.assertEqual(current.st_size, original.st_size)
        self.assertEqual(current.st_mtime_ns, original.st_mtime_ns)
        self.assertNotEqual(current.st_ctime_ns, original.st_ctime_ns)
        self.assertFalse(_stat_snapshot_matches(snapshot))

    def test_added_dependency_invalidates_directory_snapshot(self):
        _, snapshot = self.snapshot()
        (self.dependencies / "new.jar").write_bytes(b"bravo")
        self.assertFalse(_stat_snapshot_matches(snapshot))


if __name__ == "__main__":
    unittest.main()
