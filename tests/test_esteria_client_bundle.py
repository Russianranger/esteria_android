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

    def test_the_client_build_must_turn_off_interface_signature_checks(self):
        cache = ('# This is the CMakeCache file.\n'
                 'WOWDECOMP_DISABLE_SIGNATURE_CHECKS:BOOL=ON\n'
                 'WOWDECOMP_QUEST_LOG_SLOTS:STRING=1000\n'
                 'WOWDECOMP_EXTENDED_LIMITS:BOOL=ON\n'
                 'WOWDECOMP_RETAIL_ASSETS:BOOL=ON\n'
                 'WOWCLIENT_CRASH_LOG:BOOL=ON\n').encode()
        bundle.require_build_options(cache)
        with self.assertRaisesRegex(ValueError, 'WOWDECOMP_DISABLE_SIGNATURE_CHECKS=OFF'):
            bundle.require_build_options(cache.replace(b'CHECKS:BOOL=ON', b'CHECKS:BOOL=OFF'))
        with self.assertRaisesRegex(ValueError, 'WOWDECOMP_DISABLE_SIGNATURE_CHECKS=None'):
            bundle.require_build_options(cache.replace(b'WOWDECOMP_DISABLE_SIGNATURE_CHECKS:BOOL=ON\n', b''))
        with self.assertRaisesRegex(ValueError, 'WOWDECOMP_QUEST_LOG_SLOTS=25'):
            bundle.require_build_options(cache.replace(b'=1000', b'=25'))

    def test_only_two_translator_files_differ_from_the_stock_revision(self):
        self.assertEqual(bundle.DERIVED_SHADER_FILES, {'tools/bls/archive.py', 'tools/bls/emitter.py'})
        self.assertTrue(all(name.removeprefix('tools/') in bundle.TRANSLATOR for name in bundle.DERIVED_SHADER_FILES))

    def test_the_standard_client_is_the_same_client_for_an_unmodified_server(self):
        raw, lock = bundle.load_client_lock(layout=bundle.STANDARD)
        sources = json.loads(bundle.STANDARD.source_lock.read_bytes())
        self.assertEqual(lock['sourceRevision'], sources['sources']['client']['commit'])
        self.assertEqual(lock['artifactName'], 'client-ARM64-standard-' + lock['sourceRevision'])
        bundle.client.fetch_sources.load_lock(bundle.STANDARD.source_lock)
        self.assertEqual(sources['compatibility'], dict(bundle.COMPATIBILITY, container_slots=36, quest_log_slots=25))
        self.assertEqual(raw, bundle.encoded(lock))
        cache = b''.join(b'WOWDECOMP_%s=%s\n' % pair for pair in (
            (b'DISABLE_SIGNATURE_CHECKS:BOOL', b'ON'), (b'QUEST_LOG_SLOTS:STRING', b'25'), (b'CONTAINER_SLOTS:STRING', b'36'),
            (b'EXTENDED_LIMITS:BOOL', b'ON'), (b'RETAIL_ASSETS:BOOL', b'ON')))
        bundle.require_build_options(cache, bundle.STANDARD)
        with self.assertRaisesRegex(ValueError, 'WOWDECOMP_CONTAINER_SLOTS=254'):
            bundle.require_build_options(cache.replace(b'=36', b'=254'), bundle.STANDARD)
        with self.assertRaisesRegex(ValueError, 'WOWDECOMP_QUEST_LOG_SLOTS=25'):
            bundle.require_build_options(cache)


if __name__ == '__main__':
    unittest.main()
