import hashlib
import io
import json
import os
import struct
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'runtime'))
import esteria_server as helper  # noqa: E402


def write(root, name, data):
    path = root / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data if isinstance(data, bytes) else data.encode())
    return path


def map_header():
    return b'MAPS' + struct.pack('<II', 9, 12340) + b'\x00' * 32


def mmtile_header(version=20):
    return struct.pack('<III', 0x4D4D4150, 7, version) + b'\x00' * 32


class EsteriaServerHelperTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(); self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.programs = self.root / 'programs'; self.content = self.root / 'content'
        lock = {'schema': 1, 'sources': {'server': {'commit': 'c' * 40}, 'client': {'commit': 'a' * 40}},
                'compatibility': {'quest_log_slots': 1000}}
        write(self.programs, 'provenance/sources.lock.json', json.dumps(lock))
        for name in ('authserver', 'worldserver', 'dbimport'):
            write(self.programs, f'etc/{name}.conf.dist',
                  '# template\nLoginDatabaseInfo = "127.0.0.1;3306;acore;acore;acore_auth"\nDataDir = "."\nLogsDir = ""\n'
                  'WorldServerPort = 8085\nUpdates.EnableDatabases = 7\n')
        write(self.programs, 'etc/modules/playerbots.conf.dist', 'AiPlayerbot.Enabled = 1\nAiPlayerbot.MaxRandomBots = 50\n')
        payload = io.BytesIO(); files = {}
        with tarfile.open(fileobj=payload, mode='w:gz') as archive:
            map_dbc = b'WDBC' + struct.pack('<4I', 3, 1, 4, 1) + struct.pack('<3I', 0, 1, 1171) + b'\x00'
            for name, data in (('dbc/Spell.dbc', b'WDBC' + b'\x01' * 16), ('dbc-continuations/Spell.dbc1-esteria', b'WDBC' + b'\x02' * 8),
                               ('dbc/Map.dbc', map_dbc)):
                info = tarfile.TarInfo(name); info.size = len(data); archive.addfile(info, io.BytesIO(data))
                files[name] = dict(size=len(data), sha256=hashlib.sha256(data).hexdigest())
        write(self.content, 'data/server/esteria-dbc-20261117.tar.gz', payload.getvalue())
        write(self.content, 'data/server/manifest.json', json.dumps(dict(schema=1, snapshot='2026-11-17', mmap_version=20,
              dbc_archive='esteria-dbc-20261117.tar.gz', sha256=hashlib.sha256(payload.getvalue()).hexdigest(), files=files)))
        self.patches = [unittest.mock.patch.object(helper, 'PROGRAMS', self.programs),
                        unittest.mock.patch.object(helper, 'CONTENT', self.content)]
        for patch in self.patches:
            patch.start(); self.addCleanup(patch.stop)
        self.terrain = self.root / 'stock-world/data'
        write(self.terrain, 'maps/0003238.map', map_header())
        write(self.terrain, 'vmaps/000.vmtree', b'VMAP_4.8' + b'\x00' * 8)
        write(self.terrain, 'mmaps/0003238.mmtile', mmtile_header())
        write(self.terrain, 'mmaps/000.mmap', b'\x00' * 28)
        write(self.terrain, 'Cameras/FlyBy.m2', b'MD20' + b'\x00' * 12)
        write(self.terrain, 'dbc/Spell.dbc', b'WDBC stock client DBC that must not be used')

    def test_overlay_replaces_template_keys_and_appends_the_rest(self):
        text = helper.overlay('A = 1\n# note\nB = "x"\n', {'B': '"y"', 'C': 3})
        self.assertIn('B = "y"', text); self.assertIn('C = 3', text); self.assertIn('A = 1', text)
        with self.assertRaises(helper.Failure):
            helper.overlay('A = 1\nA = 2\n', {'A': 3})

    def test_world_is_terrain_plus_the_esteria_dbc_snapshot(self):
        store = self.root / 'world'
        receipt = helper.compose_world(store, terrain_dir=self.terrain)
        current = (store / 'current').resolve()
        self.assertEqual(current.name, receipt['generation'])
        self.assertEqual((current / 'data/dbc/Spell.dbc').read_bytes(), b'WDBC' + b'\x01' * 16)
        self.assertTrue((current / 'data/dbc-continuations/Spell.dbc1-esteria').is_file())
        self.assertTrue((current / 'data/mmaps/0003238.mmtile').is_file())
        self.assertEqual(receipt['terrainFiles'], 5)
        self.assertEqual((receipt['serverMaps'], receipt['serverMapsWithoutTerrain']), (3, [1, 1171]))
        self.assertEqual(receipt['inputs']['terrain']['source']['kind'], 'prepared-world-data')
        self.assertEqual((self.terrain / 'maps/0003238.map').stat().st_nlink, 1)  # copied, not linked
        self.assertEqual(helper.verify_world(current)['generation'], receipt['generation'])
        (self.terrain / 'maps/0003238.map').read_bytes()  # source untouched
        again = helper.compose_world(store, terrain_dir=self.terrain)
        self.assertEqual(again['generation'], receipt['generation'])
        (current / 'data/maps/0003238.map').write_bytes(map_header() + b'extra')
        with self.assertRaisesRegex(helper.Failure, 'changed'):
            helper.verify_world(current)

    def test_an_own_map_pack_is_linked_and_still_checked(self):
        store = self.root / 'world'
        receipt = helper.compose_world(store, terrain_dir=self.terrain, link=True, source_kind='esteria-map-pack')
        current = (store / 'current').resolve()
        self.assertEqual(receipt['inputs']['terrain']['source']['kind'], 'esteria-map-pack')
        self.assertTrue(os.path.samefile(current / 'data/maps/0003238.map', self.terrain / 'maps/0003238.map'))
        self.assertEqual(helper.verify_world(current)['generation'], receipt['generation'])
        # The app mounts the generation as /esteria-data and passes its own name.
        mounted = self.root / 'esteria-data'; mounted.symlink_to(current, target_is_directory=True)
        self.assertEqual(helper.verify_world(mounted, receipt['generation'])['generation'], receipt['generation'])
        with self.assertRaisesRegex(helper.Failure, 'generation name required'):
            helper.verify_world(mounted)
        with self.assertRaisesRegex(helper.Failure, 'unexpected Esteria world data receipt'):
            helper.verify_world(mounted, 'e' * 64)
        write(self.terrain, 'mmaps/0003239.mmtile', mmtile_header(19))
        with self.assertRaisesRegex(helper.Failure, 'mmap version 20'):
            helper.compose_world(self.root / 'other-world', terrain_dir=self.terrain, link=True, source_kind='esteria-map-pack')

    def test_wrong_terrain_formats_are_refused_before_publishing(self):
        write(self.terrain, 'mmaps/0003239.mmtile', mmtile_header(19))
        store = self.root / 'world'
        with self.assertRaisesRegex(helper.Failure, 'mmap version 20'):
            helper.compose_world(store, terrain_dir=self.terrain)
        self.assertFalse((store / 'current').exists())
        self.assertEqual(list((store / 'staging').iterdir()), [])

    def test_only_the_official_v20_archive_is_imported(self):
        archive = self.root / 'Data.zip'
        with zipfile.ZipFile(archive, 'w') as terrain:
            terrain.writestr('maps/0003238.map', map_header())
        with self.assertRaisesRegex(helper.Failure, 'official AzerothCore client-data v20.0'):
            helper.compose_world(self.root / 'world', terrain_zip=archive)

    def test_configuration_is_private_and_uses_the_local_endpoints(self):
        state = self.root / 'state'
        write(state, 'accounts/database-secret', 'ab' * 32 + '\n')
        os.chmod(state / 'accounts/database-secret', 0o600)
        written = helper.configure(state, Path('/esteria-data/data'), {'Rate.XP.Kill': 2})
        world = (state / 'config/worldserver.conf').read_text()
        self.assertIn('DataDir = "/esteria-data/data"', world)
        self.assertIn('Updates.EnableDatabases = 0', world)
        self.assertIn('Rate.XP.Kill = 2', world)
        self.assertIn('Eluna.Enabled = 1', world)
        bots = (state / 'config/modules/playerbots.conf').read_text()
        self.assertIn('AiPlayerbot.MaxRandomBots = 0', bots)
        self.assertIn('acore_playerbots', bots)
        self.assertEqual(oct((state / 'config/worldserver.conf').stat().st_mode & 0o777), '0o600')
        self.assertEqual(set(written), {'authserver.conf', 'worldserver.conf', 'modules/playerbots.conf'})

    def configured_state(self):
        state = self.root / 'state'
        write(state, 'accounts/database-secret', 'ab' * 32 + '\n')
        os.chmod(state / 'accounts/database-secret', 0o600)
        write(self.programs, 'etc/worldserver.conf.dist',
              '# template\nLoginDatabaseInfo = "127.0.0.1;3306;acore;acore;acore_auth"\nDataDir = "."\nLogsDir = ""\n'
              'WorldServerPort = 8085\nUpdates.EnableDatabases = 7\nRate.XP.Kill = 1\nMotd = "Welcome"\nCloseIdleConnections = 1\n')
        write(self.programs, 'etc/modules/mod_azeroth_plex.conf.dist',
              'AzerothPlex.Enable = 1\nAzerothPlex.Port = 8086\nAzerothPlex.BindAddress = 0.0.0.0\n')
        write(self.programs, 'etc/modules/mod_battlemon.conf.dist',
              'Battlemon.Enable = 1\nBattlemon.Sidecar.Enable = 0\nBattlemon.Sidecar.Bind = 0.0.0.0\n')
        write(self.programs, 'etc/modules/classless_wildcard.conf.dist', 'ClasslessWildcard.Enable = 1\nClasslessWildcard.MaxSpells = 40\n')
        return state

    def test_module_listeners_stay_on_this_device_and_stale_files_go(self):
        state = self.configured_state()
        write(state, 'config/modules/removed_module.conf', 'Removed.Enable = 1\n')
        written = helper.configure(state, Path('/esteria-data/data'))
        plex = (state / 'config/modules/mod_azeroth_plex.conf').read_text()
        self.assertIn('AzerothPlex.BindAddress = "127.0.0.1"', plex)
        self.assertNotIn('0.0.0.0', plex)
        self.assertIn('AzerothPlex.Enable = 1', plex)
        self.assertIn('Battlemon.Sidecar.Bind = "127.0.0.1"', (state / 'config/modules/mod_battlemon.conf').read_text())
        self.assertIn('ClasslessWildcard.MaxSpells = 40', (state / 'config/modules/classless_wildcard.conf').read_text())
        self.assertFalse((state / 'config/modules/removed_module.conf').exists())
        self.assertIn('modules/classless_wildcard.conf', written)
        # Every start renders again; files whose text is unchanged are not replaced.
        before = {name: (state / 'config' / name).stat().st_ino for name in written}
        self.assertEqual(helper.configure(state, Path('/esteria-data/data')), written)
        self.assertEqual({name: (state / 'config' / name).stat().st_ino for name in written}, before)

    def test_every_value_configure_writes_is_managed_or_left_to_the_owner(self):
        policy = helper.world_settings.Policy.load(helper.policy_path())
        self.assertEqual(helper.policy_path(), Path(helper.__file__).resolve().parents[1] / 'config/esteria-world-config-policy.json')
        logs, data = self.root / 'logs', Path('/esteria-data/data')
        written = set(helper.world_settings_for(self.root, data, logs, 'ab' * 32))
        written |= set(helper.module_settings_for('playerbots.conf.dist', 'AiPlayerbot.Enabled = 1\n', 'ab' * 32))
        listeners = helper.module_settings_for('any.conf.dist', 'AzerothPlex.BindAddress = 0.0.0.0\nAzerothPlex.Port = 8086\n'
                                               'Battlemon.Sidecar.Bind = 0.0.0.0\n  LauncherApi.Bind = "127.0.0.1"\n'
                                               '#Commented.Bind = 0.0.0.0\nSome.KeyBinding = 1\n', 'ab' * 32)
        self.assertEqual(listeners, {'AzerothPlex.BindAddress': '"127.0.0.1"', 'Battlemon.Sidecar.Bind': '"127.0.0.1"',
                                     'LauncherApi.Bind': '"127.0.0.1"'})
        written |= set(listeners)
        self.assertTrue(helper.OWNER_CHOICES <= written)
        for key in written - helper.OWNER_CHOICES:
            self.assertTrue(policy.protected(key), key)
        for key in helper.OWNER_CHOICES:
            self.assertFalse(policy.protected(key), key)
        # The Esteria profile's modules are the owner's to switch, unlike the stock profile's.
        stock = helper.world_settings.Policy.load(Path(helper.__file__).resolve().parents[1] / 'config/world-config-policy.json')
        for key in ('ClasslessWildcard.Enable', 'Battlemon.Enable', 'IndividualProgression.Enable', 'Transmogrification.Enable',
                    'EsteriaChat.Enable', 'AzerothPlex.Enable', 'ChallengeModes.Enable', 'WxlDbc.Enable'):
            self.assertFalse(policy.protected(key), key)
            self.assertTrue(stock.protected(key), key)
        for key in ('CloseIdleConnections', 'MaxCoreStuckTime', 'AzerothPlex.BindAddress', 'AzerothPlex.Port',
                    'Battlemon.Sidecar.Bind', 'LauncherApi.Bind', 'ChatTransmitter.ElunaDatabaseInfo', 'Logger.root'):
            self.assertTrue(policy.protected(key), key)
        self.assertEqual(policy.launch_defaults, {})

    def test_owner_settings_reach_only_keys_the_files_define(self):
        state = self.configured_state()
        helper.configure(state, Path('/esteria-data/data'))
        document = state / helper.SETTINGS_NAME
        document.write_text(json.dumps(dict(formatVersion=1, scope='esteria-world-config-overrides', settings=[
            dict(file='worldserver.conf', key='Rate.XP.Kill', value='3'),
            dict(file='modules/classless_wildcard.conf', key='ClasslessWildcard.Enable', value='0'),
            dict(file='modules/classless_wildcard.conf', key='ClasslessWildcard.MaxSpells', value='60'),
            dict(file='worldserver.conf', key='Motd', value='Hello from the Thor'),
            dict(file='worldserver.conf', key='DataDir', value='/elsewhere'),
            dict(file='worldserver.conf', key='CloseIdleConnections', value='1'),
            dict(file='modules/mod_azeroth_plex.conf', key='AzerothPlex.BindAddress', value='0.0.0.0'),
            dict(file='worldserver.conf', key='ClasslessWildcard.Enable', value='0'),
            dict(file='modules/unknown.conf', key='Unknown.Enable', value='1'),
        ])))
        reserved = {'AC_DISABLE_INTERACTIVE': '1', 'AC_MOTD': 'kept'}
        environment, applied, refused = helper.owner_settings(document, state / 'config', reserved)
        self.assertEqual(environment, {'AC_RATE_XP_KILL': '3', 'AC_CLASSLESS_WILDCARD_ENABLE': '0',
                                       'AC_CLASSLESS_WILDCARD_MAX_SPELLS': '60'})
        self.assertEqual(applied, ['Rate.XP.Kill', 'ClasslessWildcard.Enable', 'ClasslessWildcard.MaxSpells'])
        self.assertEqual(refused, ['DataDir', 'CloseIdleConnections', 'AzerothPlex.BindAddress', 'ClasslessWildcard.Enable',
                                   'Unknown.Enable', 'Motd'])
        self.assertEqual(helper.owner_settings(None, state / 'config', reserved), ({}, [], []))
        self.assertEqual(helper.owner_settings(state / 'absent.json', state / 'config', reserved), ({}, [], []))
        document.write_text('not json')
        self.assertEqual(helper.owner_settings(document, state / 'config', reserved), ({}, [], ['document']))

    def test_a_realm_left_unready_does_not_stop_every_later_start(self):
        class Connection:
            def __init__(self, flag):
                self.flag, self.asked = flag, []

            def __enter__(self):
                return self

            def __exit__(self, *_):
                return False

            def query(self, sql):
                self.asked.append(sql)
                if sql.startswith(helper.realm.ROW_SQL):
                    return [helper.realm.EXPECTED_ROW]
                return [str(self.flag & 1)] if sql.startswith('SELECT COUNT') else []
        for flag, change in ((0, False), (2, False), (1, True), (3, True)):
            connection = Connection(flag)
            with unittest.mock.patch.object(helper.db, 'read_secret', lambda _: 'ab' * 32), \
                    unittest.mock.patch.object(helper.db, 'option_file', lambda *_: Connection(0)), \
                    unittest.mock.patch.object(helper.db, 'Mysql', lambda *_: connection):
                self.assertEqual(helper.ready_realm(self.root), 'already-local' + ('-and-ready' if change else ''))
            self.assertEqual([sql for sql in connection.asked if '`flag`=' in sql],
                             ['UPDATE `acore_auth`.`realmlist` SET `flag`=`flag` & ~1 WHERE `id`=1'] if change else [])

    def test_run_takes_the_settings_document(self):
        calls = []
        with unittest.mock.patch.object(helper, 'run_servers', lambda *args: calls.append(args) or 0), \
                unittest.mock.patch.object(sys, 'argv', ['esteria_server.py', 'run', '--state', '/work/state', '--data',
                                                         '/esteria-data/data', '--world-settings', '/work/state/world-overrides.json']):
            self.assertEqual(helper.main(), 0)
        self.assertEqual(calls, [(Path('/work/state'), Path('/esteria-data/data'), 600, None, Path('/work/state/world-overrides.json'))])


import unittest.mock  # noqa: E402

if __name__ == '__main__':
    unittest.main()
