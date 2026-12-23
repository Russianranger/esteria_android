"""The checks before an AzeRRothMulti APK goes public (tools/release_azerrothmulti.py)."""
import gzip
import io
import json
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path

from tools import release_azerrothmulti as release

KEY = b'-----BEGIN ' + b'RSA PRIVATE KEY-----\nMIIE'  # apart, so that this file does not look like one


class PublicRelease(unittest.TestCase):
    def setUp(self):
        space = tempfile.TemporaryDirectory(); self.addCleanup(space.cleanup); self.root = Path(space.name)

    def package(self, **files):
        path = self.root / 'app.apk'
        with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as archive:
            for name, data in files.items():
                archive.writestr(name.replace('__', '/').replace('_dot_', '.'), data)
        return path

    def found(self, path):
        found, seen = [], {'files': 0, 'bytes': 0}
        release.search(path, path.name, found, seen); return found, seen

    @staticmethod
    def tar(**files):
        out = io.BytesIO()
        with tarfile.open(fileobj=out, mode='w:gz') as archive:
            for name, data in files.items():
                entry = tarfile.TarInfo(name.replace('_dot_', '.')); entry.size = len(data); archive.addfile(entry, io.BytesIO(data))
        return out.getvalue()

    def test_an_ordinary_package_passes_and_every_part_of_it_was_read(self):
        inner = self.tar(server=b'program', readme=b'see BEGIN PUBLIC KEY')
        found, seen = self.found(self.package(assets__bundle=inner, assets__log=gzip.compress(b'plain'), classes_dot_dex=b'x' * 9))
        self.assertEqual((found, seen['files']), ([], 1 + 3 + 2 + 1))

    def test_a_key_a_token_a_keystore_and_a_game_file_are_found_however_deep(self):
        token = b'ghp_' + b'a' * 36
        inner = self.tar(id_rsa=b'x' * 100 + KEY, **{'patch_dot_MPQ': b'MPQ'})
        found, _ = self.found(self.package(assets__bundle=inner, assets__config=b'token=' + token, owner_dot_jks=b'k'))
        self.assertEqual(sorted(place.split(' ')[0] for place in found), ['game', 'keystore', 'secret', 'secret'])
        self.assertTrue(any('assets/bundle!id_rsa' in place for place in found) and any('assets/config' in place for place in found))
        self.assertFalse(any('a' * 10 in place for place in found), 'the token itself was printed')

    def test_a_secret_across_two_reads_is_found(self):
        path = self.root / 'large'; path.write_bytes(b'.' * ((4 << 20) - 12) + KEY)
        self.assertEqual(len(self.found(path)[0]), 1)

    def test_what_cannot_be_opened_is_refused(self):
        path = self.root / 'data.zst'; path.write_bytes(b'\x28\xb5\x2f\xfd' + b'x' * 20)
        with self.assertRaisesRegex(Exception, 'cannot-look-into'):
            self.found(path)

    def test_the_page_names_the_file_its_identity_and_its_sources(self):
        signed = dict(versionName='0.1.14', versionCode=14, apkBytes=605381435, apkSha256='a' * 64, certificateSha256='b' * 64)
        page = release.notes(signed, 'AzeRRothMulti-v14-arm64.apk', 'c' * 40, (release.ROOT / 'release-notes/14.md').read_text())
        for part in ('AzeRRothMulti-v14-arm64.apk', '605,381,435 bytes', 'a' * 64, 'b' * 64, 'tree/' + 'c' * 40, 'GPL-3.0', 'New in v14', 'Not proven yet', 'EsteriaWoW/tree/'):
            self.assertIn(part, page)
        self.assertTrue(all(tag in page for _, tag in release.SOURCES))
        self.assertIn('/releases/download/azerrothmulti-v14/AzeRRothMulti-v14-arm64.apk)** (605 MB)', page.splitlines()[0])

    def test_the_public_file_must_be_the_checked_one(self):
        apk = self.root / 'public.apk'; apk.write_bytes(b'signed')
        record = self.root / 'release.json'; facts = {'file': 'x.apk', 'bytes': 6, 'sha256': release.signing.digest(apk)}
        record.write_text(json.dumps(facts)); self.assertEqual(release.main(['readback', str(record), str(apk)]), 0)
        apk.write_bytes(b'Signed')
        with self.assertRaisesRegex(Exception, 'public-file-differs'):
            release.main(['readback', str(record), str(apk)])


if __name__ == '__main__':
    unittest.main()
