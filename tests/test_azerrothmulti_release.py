"""The checks before an AzeRRothMulti APK goes public (tools/release_azerrothmulti.py)."""
import gzip
import hashlib
import io
import json
import lzma
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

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

    @staticmethod
    def search(path):
        search = release.Search(); search.file(path, path.name); return search

    @staticmethod
    def tar(**files):
        out = io.BytesIO()
        with tarfile.open(fileobj=out, mode='w:gz') as archive:
            for name, data in files.items():
                entry = tarfile.TarInfo(name.replace('__', '/').replace('_dot_', '.')); entry.size = len(data); archive.addfile(entry, io.BytesIO(data))
        return out.getvalue()

    def test_an_ordinary_package_passes_and_every_part_of_it_was_read(self):
        inner = self.tar(server=b'program', readme=b'see BEGIN PUBLIC KEY')
        search = self.search(self.package(assets__bundle=inner, assets__log=gzip.compress(b'plain'), classes_dot_dex=b'x' * 9))
        self.assertEqual((search.found, search.holders, search.files), ([], {}, 1 + 3 + 2 + 1))

    def test_a_key_a_token_a_keystore_and_a_game_file_are_found_however_deep(self):
        token = b'ghp_' + b'a' * 36
        inner = self.tar(id_rsa=b'x' * 100 + KEY, **{'patch_dot_MPQ': b'MPQ'})
        search = self.search(self.package(assets__bundle=inner, assets__config=b'token=' + token, owner_dot_jks=b'k'))
        self.assertEqual(sorted(search.found), [('game file', 'app.apk!assets/bundle!patch.MPQ'), ('keystore', 'app.apk!owner.jks'),
                                                ('secret', 'app.apk!assets/bundle!id_rsa'), ('secret', 'app.apk!assets/config')])

    def test_what_is_found_passes_only_when_anyone_can_already_get_it(self):
        key, table, picture, mine = b'x' + KEY, b'WDBC table', b'BLP2 button', b'WDBC mine'
        tables = self.tar(**{'dbc__Spell_dot_dbc': table}); runtime = self.tar(libgnutls=key)
        content = self.tar(**{'data__server__tables_dot_tar_dot_gz': tables, 'data__server__New_dot_dbc': mine})
        path = self.package(**{'assets__server-runtime': runtime, 'assets__profiles__esteria-custom__server-content_dot_archive': content,
                               'assets__add-ons': self.tar(Button_dot_blp=picture), 'assets__other_dot_dbc': table})
        search = self.search(path); public = release.Public('owner/server', 'c' * 40)
        public.release('deps-server', [{'digest': 'sha256:' + hashlib.sha256(runtime).hexdigest()}, {'digest': None}, {}])
        with zipfile.ZipFile(self.root / 'add-on.zip', 'w') as archive:
            archive.writestr('Pad/Button.blp', picture)
        public.add_on(self.root / 'add-on.zip', 'the add-on')
        blob = hashlib.sha1(b'blob %d\0' % len(tables) + tables).hexdigest(); asked = []
        with mock.patch.object(release, 'anyone', lambda url: asked.append(url) or [{'name': 'tables.tar.gz', 'sha': blob}, {'name': 'New.dbc', 'sha': 'f' * 40}]):
            where = {place.rsplit('!', 1)[-1]: public.where(place, search.holders) for _, place in search.found}
        self.assertEqual(where, {'libgnutls': 'deps-server', 'Button.blp': 'the add-on', 'dbc/Spell.dbc': 'owner/server at cccccccccccc',
                                 'data/server/New.dbc': '', 'assets/other.dbc': ''})
        self.assertEqual(asked, ['https://api.github.com/repos/owner/server/contents/data/server?ref=' + 'c' * 40])

    def test_a_secret_across_two_reads_is_found(self):
        path = self.root / 'large'; path.write_bytes(b'.' * ((4 << 20) - 12) + KEY)
        self.assertEqual(self.search(path).found, [('secret', 'large')])

    def test_what_cannot_be_opened_is_refused(self):
        path = self.root / 'data.zst'; path.write_bytes(b'\x28\xb5\x2f\xfd' + b'x' * 20)
        with self.assertRaisesRegex(Exception, 'cannot-look-into'):
            self.search(path)

    def test_the_page_names_the_file_its_identity_and_its_sources(self):
        signed = dict(versionName='0.1.14', versionCode=14, apkBytes=605381435, apkSha256='a' * 64, certificateSha256='b' * 64)
        page = release.notes(signed, 'AzeRRothMulti-v14-arm64.apk', 'c' * 40, (release.ROOT / 'release-notes/14.md').read_text())
        for part in ('AzeRRothMulti-v14-arm64.apk', '605,381,435 bytes', 'a' * 64, 'b' * 64, 'tree/' + 'c' * 40, 'GPL-3.0', 'New in v14', 'Not proven yet', 'EsteriaWoW/tree/'):
            self.assertIn(part, page)
        self.assertTrue(all(tag in page for _, tag in release.SOURCES))
        self.assertIn('/releases/download/azerrothmulti-v14/AzeRRothMulti-v14-arm64.apk)** (605 MB)', page.splitlines()[0])

    def test_the_build_tools_are_exactly_the_kit_the_app_pins(self):
        files = {'environment/env.tar.gz': b'environment', 'downloads/lua-5.1.5.tar.gz': b'lua'}
        pinned = json.dumps({'files': {name: {'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()} for name, data in files.items()}}).encode()
        path = self.root / 'kit.zip'

        def kit(**changes):
            with zipfile.ZipFile(path, 'w') as archive:
                for name, data in (files | {'kit.json': pinned} | changes).items():
                    archive.writestr(name, data)
            return release.pinned_kit(path, pinned)
        self.assertEqual(set(kit()['files']), set(files))
        for changes in ({'extra.txt': b'x'}, {'kit.json': pinned + b' '}, {'environment/env.tar.gz': b'Environment'}):
            with self.assertRaisesRegex(Exception, 'kit'):
                kit(**changes)

    def test_a_package_of_the_environment_has_its_source_in_the_same_days_archive(self):
        binary = ('Package: gcc-13\nVersion: 13.3.0-6ubuntu2\nFilename: pool/g.deb\nSHA256: 00\nDescription: compiler\n more: text\n\n'
                  'Package: libstdc++6\nSource: gcc-14 (14.2.0-4)\nVersion: 14.2.0-4build1\n\nPackage: orphan\nVersion: 1\n')
        source = 'Package: gcc-13\nVersion: 13.3.0-6ubuntu2\nFormat: 3.0\n\nPackage: gcc-14\nVersion: 14.2.0-4\n'
        ubuntu = release.Ubuntu('20261029T000000Z')
        with mock.patch.object(ubuntu, 'fetch', lambda path: lzma.compress((binary if 'binary-arm64' in path else source).encode())):
            ubuntu.read()
        self.assertEqual([ubuntu.source('gcc-13', '13.3.0-6ubuntu2'), ubuntu.source('libstdc++6', '14.2.0-4build1')], [('gcc-13', '13.3.0-6ubuntu2'), ('gcc-14', '14.2.0-4')])
        self.assertEqual([ubuntu.source('orphan', '1'), ubuntu.source('gcc-13', '13')], [None, None])

    def test_the_page_of_the_build_tools(self):
        kit = json.loads((release.ROOT / 'app/src/main/assets/build-kit/kits/toolchain.kit.json').read_text())
        page = release.toolchain_notes(kit, 'AzeRRothMulti-build-tools.zip', 195113413, 'd' * 64, 'azerrothmulti-toolchain-' + kit['kitId'][:12], 'c' * 40)
        for part in ('/releases/download/azerrothmulti-toolchain-21cc6ddeae40/AzeRRothMulti-build-tools.zip)** (195 MB)', 'd' * 64, kit['kitId'], 'about 1 GB', 'Ubuntu 24.04.5',
                     '204 packages', '2026-10-29', 'Lua 5.1.5, 5.2.4, 5.3.6, 5.4.4', 'snapshot.ubuntu.com/ubuntu/20261029T000000Z/'):
            self.assertIn(part, page)

    def test_the_public_file_must_be_the_checked_one(self):
        apk = self.root / 'public.apk'; apk.write_bytes(b'signed')
        record = self.root / 'release.json'; facts = {'file': 'x.apk', 'bytes': 6, 'sha256': release.signing.digest(apk)}
        record.write_text(json.dumps(facts)); self.assertEqual(release.main(['readback', str(record), str(apk)]), 0)
        apk.write_bytes(b'Signed')
        with self.assertRaisesRegex(Exception, 'public-file-differs'):
            release.main(['readback', str(record), str(apk)])


if __name__ == '__main__':
    unittest.main()
