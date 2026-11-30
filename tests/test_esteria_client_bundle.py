"""Host checks for tools/esteria_client_bundle.py that need no artifact or checkout."""
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import esteria_client_bundle as bundle  # noqa: E402


class EsteriaClientBundleTest(unittest.TestCase):
    def test_the_client_lock_pins_the_profile_revision_and_one_artifact(self):
        raw, lock = bundle.load_client_lock()
        sources = json.loads(bundle.SOURCE_LOCK.read_bytes())
        self.assertEqual(lock['sourceRevision'], sources['sources']['client']['commit'])
        self.assertEqual(lock['buildId'], '%d.%d' % (lock['workflowRun'], lock['attempt']))
        self.assertEqual(sources['compatibility'], bundle.COMPATIBILITY)
        self.assertEqual(raw, bundle.encoded(lock))

    def test_a_lock_for_another_revision_is_refused(self):
        raw, lock = bundle.load_client_lock()
        other = bundle.ROOT / 'build' / 'test-client-lock.json'
        other.parent.mkdir(exist_ok=True)
        other.write_bytes(bundle.encoded(dict(lock, sourceRevision='0' * 40, artifactName='client-ARM64-' + '0' * 40)))
        try:
            with self.assertRaisesRegex(ValueError, 'esteria-client-lock-format'):
                bundle.load_client_lock(other)
        finally:
            other.unlink()

    def test_only_two_translator_files_differ_from_the_stock_revision(self):
        self.assertEqual(bundle.DERIVED_SHADER_FILES, {'tools/bls/archive.py', 'tools/bls/emitter.py'})
        self.assertTrue(all(name.removeprefix('tools/') in bundle.TRANSLATOR for name in bundle.DERIVED_SHADER_FILES))


if __name__ == '__main__':
    unittest.main()
