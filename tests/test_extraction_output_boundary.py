"""Check that the Android ordinary extraction dispatcher owns no output mkdirs.

The native writer performs directory creation. This source check does not
replace the Android JNI round-trip tests for absent destination directories.
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
OPERATIONS = (
    ROOT / "app" / "src" / "main" / "java" / "com" / "kerneldroid"
    / "karchiver" / "data" / "ArchiveRepositoryOps.kt"
)


class ExtractionOutputBoundaryTest(unittest.TestCase):
    def test_ordinary_dispatch_leaves_destination_creation_to_writer(self):
        body = OPERATIONS.read_text().split("private fun normalExtract(", 1)[1]
        normal, rest = body.split("private fun extractFilteredLocal(", 1)
        filtered = rest.split("private suspend fun FileSystemRepository.extractElevated(", 1)[0]
        for route in (normal, filtered):
            self.assertNotIn(".mkdir(", route)
            self.assertNotIn(".mkdirs(", route)
            self.assertNotIn("Files.createDirectories(", route)
        self.assertIn("RustBridge.extract(", normal)
        self.assertIn("RustBridge.extractFiltered(", filtered)


if __name__ == "__main__":
    unittest.main()
