import gzip
import hashlib
import io
import json
import tarfile
import tempfile
import unittest
from pathlib import Path

from tools import esteria_profile_bundle as bundle


def write(root, name, data):
    path = root / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data if isinstance(data, bytes) else data.encode())
    return path


def server_tree(root):
    for name in ('LICENSE', 'AUTHORS'):
        write(root, name, name + ' text')
    write(root, 'data/sql/base/db_world/creature.sql', 'CREATE TABLE creature (guid INT);')
    write(root, 'data/sql/updates/db_world/2026_01_01_00.sql', 'UPDATE creature SET guid = 1;')
    write(root, 'data/sql/updates/pending_db_world/rev_1.sql', 'CREATE TABLE perks (id INT);')
    write(root, 'data/sql/archive/db_world/old.sql', 'unused')
    write(root, 'data/sql/updates/README.md', 'notes')
    write(root, 'modules/mod-playerbots/LICENSE', 'AGPL')
    write(root, 'modules/mod-playerbots/data/sql/playerbots/base/playerbots.sql', 'CREATE TABLE bots (id INT);')
    write(root, 'modules/mod-worgoblin-high-elf/lua_scripts/racials.lua', 'print(1)')
    write(root, 'src/server/game/LuaEngine/LICENSE', 'GPL')
    items = gzip.compress(b'INSERT INTO item_template VALUES (1);')
    dbc = write(root, 'data/server/manastorm/Manastorm.dbc', b'WDBC')
    gz = write(root, 'data/server/manastorm/items-20261117.sql.gz', items)
    write(root, 'data/server/manastorm/README.md', 'manastorm')
    write(root, 'data/server/manastorm/SHA256SUMS',
          f'{hashlib.sha256(items).hexdigest()}  items-20261117.sql.gz\n{hashlib.sha256(b"WDBC").hexdigest()}  Manastorm.dbc\n')
    payload = io.BytesIO()
    with tarfile.open(fileobj=payload, mode='w:gz') as archive:
        for name, data in (('dbc/Spell.dbc', b'WDBC1'), ('dbc-continuations/Spell.dbc1-esteria', b'WDBC2')):
            info = tarfile.TarInfo(name); info.size = len(data); archive.addfile(info, io.BytesIO(data))
    archive_path = write(root, 'data/server/esteria-dbc-20261117.tar.gz', payload.getvalue())
    write(root, 'data/server/README.md', 'snapshot')
    write(root, 'data/server/manifest.json', json.dumps(dict(schema=1, snapshot='2026-11-17', mmap_version=20,
          dbc_archive=archive_path.name, sha256=hashlib.sha256(payload.getvalue()).hexdigest(),
          files={'dbc/Spell.dbc': {}, 'dbc-continuations/Spell.dbc1-esteria': {}})))


class EsteriaBundleTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(); self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def test_content_follows_the_esteria_image_recipe(self):
        server = self.root / 'server'; server_tree(server)
        work = self.root / 'work'; work.mkdir()
        selected, summary = bundle.content_files(server, work)
        self.assertIn('data/sql/updates/pending_db_world/rev_1.sql', selected)
        self.assertIn('modules/mod-playerbots/data/sql/playerbots/base/playerbots.sql', selected)
        self.assertIn(bundle.MANASTORM_ITEMS, selected)
        self.assertEqual(selected[bundle.MANASTORM_ITEMS].read_bytes(), b'INSERT INTO item_template VALUES (1);')
        self.assertIn('lua_scripts/racials.lua', selected)
        self.assertIn('data/server/esteria-dbc-20261117.tar.gz', selected)
        self.assertIn('data/sql/archive/db_world/old.sql', selected)
        self.assertNotIn('data/sql/updates/README.md', selected)
        self.assertEqual((summary['pendingWorldUpdates'], summary['dbcFiles'], summary['mmapVersion']), (1, 2, 20))

    def test_changed_manastorm_or_dbc_bundle_is_refused(self):
        server = self.root / 'server'; server_tree(server)
        (server / 'data/server/manastorm/Manastorm.dbc').write_bytes(b'XDBC')
        with self.assertRaisesRegex(ValueError, 'Manastorm.dbc checksum'):
            bundle.content_files(server, self.root)
        server_tree(server)
        manifest = json.loads((server / 'data/server/manifest.json').read_text())
        manifest['files']['dbc/Extra.dbc'] = {}
        (server / 'data/server/manifest.json').write_text(json.dumps(manifest))
        work = self.root / 'work2'; work.mkdir()
        with self.assertRaisesRegex(ValueError, 'members differ'):
            bundle.content_files(server, work)

    def test_archives_are_normalized_and_read_back(self):
        files = {'bin/tool': write(self.root, 'tool', b'\x7fELF\x02\x01' + b'\x00' * 12 + (183).to_bytes(2, 'little')),
                 'etc/tool.conf.dist': write(self.root, 'tool.conf.dist', 'A = 1')}
        result = bundle.write_archive(self.root / 'out.tar.gz', files, lambda n: n.startswith('bin/'))
        self.assertEqual(result['entries'], 2)
        self.assertEqual(result['files']['bin/tool']['mode'], 0o555)
        self.assertEqual(result['files']['bin/tool']['elfMachine'], 183)
        self.assertEqual(result['files']['etc/tool.conf.dist']['mode'], 0o444)
        with tarfile.open(self.root / 'out.tar.gz') as archive:
            members = archive.getmembers()
        self.assertTrue(all(m.isreg() and m.uid == m.gid == m.mtime == 0 and not m.uname for m in members))
        self.assertEqual(sorted(m.name for m in members), sorted(files))

    def test_notices_cover_the_server_modules_and_eluna(self):
        server = self.root / 'server'; server_tree(server)
        names = set(bundle.notices(server))
        self.assertTrue({'notices/EsteriaWoW/LICENSE', 'notices/modules/mod-playerbots/LICENSE', 'notices/Eluna/LICENSE'} <= names)

    def test_unsafe_archive_paths_are_refused(self):
        for name in ('../escape', '/absolute', 'a\\b'):
            with self.assertRaises(ValueError):
                bundle.safe(name)


class ArchiveLimitTests(unittest.TestCase):
    def test_installed_archives_bound_each_file_and_debug_archives_allow_large_debug_information(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            big = write(root, 'big.debug', b'x' * 2048)
            original = bundle.MAX_FILE
            bundle.MAX_FILE = 1024
            try:
                with self.assertRaisesRegex(ValueError, 'file too large'):
                    bundle.write_archive(root / 'installed.tar.gz', {'bin/big': big})
                row = bundle.write_archive(root / 'debug.tar.gz', {'debug/big.debug': big}, maximum=bundle.MAX_DEBUG_FILE)
                self.assertEqual(row['files']['debug/big.debug']['bytes'], 2048)
            finally:
                bundle.MAX_FILE = original


class NativeSmokeTests(unittest.TestCase):
    def test_dbimport_is_smoked_with_help_because_it_loads_its_configuration_for_version(self):
        import sys
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for name, accepted in (('authserver', '--version'), ('dbimport', '--help')):
                program = write(root, name, '#!' + sys.executable + '\nimport sys\n'
                                'ok = sys.argv[1:] == [%r]\nprint("ok" if ok else "Config::LoadFile: Failed open file")\n'
                                'raise SystemExit(0 if ok else 1)\n' % accepted)
                program.chmod(0o755)
                self.assertEqual(bundle.smoke(program)['argument'], accepted)
            (root / 'dbimport').write_text('#!' + sys.executable + '\nraise SystemExit(1)\n')
            with self.assertRaisesRegex(ValueError, 'dbimport --help failed'):
                bundle.smoke(root / 'dbimport')


if __name__ == '__main__':
    unittest.main()
