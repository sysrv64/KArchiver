import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('fuzz_run', Path(__file__).with_name('run.py'))
run = importlib.util.module_from_spec(spec)
spec.loader.exec_module(run)

class RunnerTests(unittest.TestCase):
    def test_fails_closed(self):
        self.assertEqual(run.classify(0, False, 20, 20, []), 'PASS')
        self.assertEqual(run.classify(0, False, 19, 20, []), 'INCOMPLETE')
        self.assertEqual(run.classify(0, False, None, 20, []), 'INCOMPLETE')
        self.assertEqual(run.classify(0, False, 100, 20, ['failure']), 'FAIL')
        self.assertEqual(run.classify(124, True, None, 20, []), 'INCOMPLETE')
        self.assertEqual(run.classify(77, False, None, 20, []), 'FAIL')

    def test_runs_only_final_counts(self):
        self.assertIsNone(run.completed_runs('#234 NEW cov: 2'))
        self.assertEqual(run.completed_runs('#300 DONE cov: 12\nDone 300 runs in 2 second(s)'), 300)
        self.assertEqual(run.completed_runs('Done 100 runs in 1 second(s)'), 100)

    def test_seeds_deterministic_and_all_encoders_selected(self):
        with tempfile.TemporaryDirectory() as temp:
            a, b = Path(temp) / 'a', Path(temp) / 'b'
            run.seed_dir(a); run.seed_dir(b)
            d = lambda p: {str(f.relative_to(p)): hashlib.sha256(f.read_bytes()).hexdigest() for f in p.rglob('*') if f.is_file()}
            self.assertEqual(d(a), d(b))
            self.assertEqual({f.read_bytes()[0] for f in (a/'archive_roundtrip').iterdir()}, set(range(len(run.FORMATS))))
            self.assertTrue(all(f.stat().st_size <= run.MAX_LEN['archive_read'] for f in (a/'archive_read').iterdir()))

    def test_production_dependencies(self):
        self.assertTrue(run.lock_matches())

if __name__ == '__main__': unittest.main()
