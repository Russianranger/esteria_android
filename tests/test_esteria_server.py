import contextlib
import gzip
import hashlib
import io
import json
import os
import socket
import struct
import sys
import tarfile
import tempfile
import time
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'runtime'))
import esteria_server as helper  # noqa: E402
import server_recipe as recipes  # noqa: E402

REVISION = 'c' * 40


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
        self.selection = recipes.Selection(recipes.repository_recipe('esteria-custom'), REVISION)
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
        receipt = helper.compose_world(store, self.selection, terrain_dir=self.terrain)
        current = (store / 'current').resolve()
        self.assertEqual(current.name, receipt['generation'])
        self.assertEqual((current / 'data/dbc/Spell.dbc').read_bytes(), b'WDBC' + b'\x01' * 16)
        self.assertTrue((current / 'data/dbc-continuations/Spell.dbc1-esteria').is_file())
        self.assertTrue((current / 'data/mmaps/0003238.mmtile').is_file())
        self.assertEqual(receipt['terrainFiles'], 5)
        self.assertEqual((receipt['serverMaps'], receipt['serverMapsWithoutTerrain']), (3, [1, 1171]))
        self.assertEqual(receipt['inputs']['terrain']['source']['kind'], 'prepared-world-data')
        self.assertEqual((self.terrain / 'maps/0003238.map').stat().st_nlink, 1)  # copied, not linked
        self.assertEqual(helper.verify_world(current, self.selection)['generation'], receipt['generation'])
        (self.terrain / 'maps/0003238.map').read_bytes()  # source untouched
        again = helper.compose_world(store, self.selection, terrain_dir=self.terrain)
        self.assertEqual(again['generation'], receipt['generation'])
        (current / 'data/maps/0003238.map').write_bytes(map_header() + b'extra')
        with self.assertRaisesRegex(helper.Failure, 'changed'):
            helper.verify_world(current, self.selection)

    def test_an_own_map_pack_is_linked_and_still_checked(self):
        store = self.root / 'world'
        receipt = helper.compose_world(store, self.selection, terrain_dir=self.terrain, link=True, source_kind='esteria-map-pack')
        current = (store / 'current').resolve()
        self.assertEqual(receipt['inputs']['terrain']['source']['kind'], 'esteria-map-pack')
        self.assertTrue(os.path.samefile(current / 'data/maps/0003238.map', self.terrain / 'maps/0003238.map'))
        self.assertEqual(helper.verify_world(current, self.selection)['generation'], receipt['generation'])
        # The app mounts the generation as /esteria-data and passes its own name.
        mounted = self.root / 'esteria-data'; mounted.symlink_to(current, target_is_directory=True)
        self.assertEqual(helper.verify_world(mounted, self.selection, receipt['generation'])['generation'], receipt['generation'])
        with self.assertRaisesRegex(helper.Failure, 'generation name required'):
            helper.verify_world(mounted, self.selection)
        with self.assertRaisesRegex(helper.Failure, 'unexpected world data receipt'):
            helper.verify_world(mounted, self.selection, 'e' * 64)
        write(self.terrain, 'mmaps/0003239.mmtile', mmtile_header(19))
        with self.assertRaisesRegex(helper.Failure, 'mmap version 20'):
            helper.compose_world(self.root / 'other-world', self.selection, terrain_dir=self.terrain, link=True, source_kind='esteria-map-pack')

    def test_wrong_terrain_formats_are_refused_before_publishing(self):
        write(self.terrain, 'mmaps/0003239.mmtile', mmtile_header(19))
        store = self.root / 'world'
        with self.assertRaisesRegex(helper.Failure, 'mmap version 20'):
            helper.compose_world(store, self.selection, terrain_dir=self.terrain)
        self.assertFalse((store / 'current').exists())
        self.assertEqual(list((store / 'staging').iterdir()), [])

    def test_only_the_official_v20_archive_is_imported(self):
        archive = self.root / 'Data.zip'
        with zipfile.ZipFile(archive, 'w') as terrain:
            terrain.writestr('maps/0003238.map', map_header())
        with self.assertRaisesRegex(helper.Failure, 'official AzerothCore client-data v20.0'):
            helper.compose_world(self.root / 'world', self.selection, terrain_zip=archive)

    def test_configuration_is_private_and_uses_the_local_endpoints(self):
        state = self.root / 'state'
        write(state, 'accounts/database-secret', 'ab' * 32 + '\n')
        os.chmod(state / 'accounts/database-secret', 0o600)
        written = helper.configure(state, Path('/esteria-data/data'), self.selection, {'Rate.XP.Kill': 2})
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

    def test_a_crash_after_the_save_is_a_stop_and_one_before_it_is_not(self):
        # Two stand-in servers that listen, then end the way the case says when asked to stop.
        state = self.configured_state(); (state / 'run').mkdir(exist_ok=True)
        program = ('#!' + sys.executable + '\nimport os, pathlib, signal, socket, sys, time\n'
                   'name = pathlib.Path(sys.argv[0]).name; case = pathlib.Path(CASE).read_text(); log = pathlib.Path(LOG)\n'
                   'if name == "worldserver": log.write_text("Halting process...\\n")\n'
                   'server = socket.create_server(("127.0.0.1", PORTS[name]))\n'
                   'def stop(*_):\n'
                   '    if name == "worldserver" and case != "clean":\n'
                   '        if case == "saved": log.write_text("Halting process...\\nAll connections on DatabasePool \'acore_characters\' closed.\\n")\n'
                   '        signal.signal(signal.SIGSEGV, signal.SIG_DFL); os.kill(os.getpid(), signal.SIGSEGV)\n'
                   '    os._exit(0)\n'
                   'signal.signal(signal.SIGTERM, stop)\nwhile True: time.sleep(0.1)\n')
        ports = {}
        for name in ('authserver', 'worldserver'):
            with socket.create_server(('127.0.0.1', 0)) as probe: ports[name] = probe.getsockname()[1]
        logs = state / 'logs/servers'; logs.mkdir(parents=True, exist_ok=True)
        text = program.replace('CASE', repr(str(self.root / 'case'))).replace('LOG', repr(str(logs / 'Server.log'))).replace('PORTS', repr(ports))
        for name in ports:
            path = write(self.programs, 'bin/' + name, text); path.chmod(0o755)
        for case, code, saved in (('clean', 0, True), ('saved', 0, True), ('lost', 5, False)):
            (self.root / 'case').write_text(case); events = []
            requests = io.StringIO('shutdown\n')
            with contextlib.ExitStack() as stack:
                for name, value in dict(check_programs=lambda *_: None, database_receipt=lambda _: dict(serverRevision=REVISION), AUTH_PORT=ports['authserver'],
                                        verify_world=lambda *_: dict(generation='g'), configure=lambda *_, **__: None, WORLD_PORT=ports['worldserver'],
                                        owner_settings=lambda *_: ({}, [], []), ready_realm=lambda _: ('already-local', 'Ashes'), emit=lambda **event: events.append(event)).items():
                    stack.enter_context(unittest.mock.patch.object(helper, name, value))
                stack.enter_context(unittest.mock.patch.object(helper.sys, 'stdin', requests))
                selector = unittest.mock.Mock(); selector.select = lambda timeout: requests.tell() == 0 and any(event['event'] == 'ready' for event in events)
                stack.enter_context(unittest.mock.patch.object(helper.selectors, 'DefaultSelector', lambda: selector))
                self.assertEqual(helper.run_servers(state, Path('/esteria-data/data'), 20, self.selection), code, (case, events))
            stopped = {event['server']: event for event in events if event['event'] == 'stopped'}
            self.assertEqual((stopped['worldserver']['saved'], stopped['authserver']['saved']), (saved, True))
            self.assertEqual(next(event for event in events if event['event'] == 'ready')['realmName'], 'Ashes')
            self.assertEqual(stopped['worldserver']['exitCode'], 0 if case == 'clean' else -11)
            self.assertEqual(events[-1]['event'], 'failed' if case == 'lost' else 'stopped')

    def test_a_server_that_does_not_start_leaves_its_last_words(self):
        state = self.configured_state(); (state / 'run').mkdir(exist_ok=True); (state / 'logs/servers').mkdir(parents=True, exist_ok=True)
        program = '#!' + sys.executable + '\nimport os, signal, sys\nfor n in range(4000): print("loading", n)\nprint("Failed to find map files for starting areas", flush=True)\nEND\n'
        for end, said in (('sys.exit(1)', 'authserver exited during startup (exit code 1)'),
                          ('os.kill(os.getpid(), signal.SIGKILL)', 'authserver exited during startup (crashed: SIGKILL)')):
            write(self.programs, 'bin/authserver', program.replace('END', end)).chmod(0o755)
            with contextlib.ExitStack() as stack:
                for name, value in dict(check_programs=lambda *_: None, database_receipt=lambda _: dict(serverRevision=REVISION), AUTH_PORT=1,
                                        verify_world=lambda *_: dict(generation='g'), configure=lambda *_, **__: None, listening=lambda _: False,
                                        owner_settings=lambda *_: ({}, [], []), ready_realm=lambda _: ('already-local', 'Ashes'), emit=lambda **_: None).items():
                    stack.enter_context(unittest.mock.patch.object(helper, name, value))
                selector = unittest.mock.Mock(); selector.select = lambda timeout: time.sleep(0.05)
                stack.enter_context(unittest.mock.patch.object(helper.selectors, 'DefaultSelector', lambda: selector))
                with self.assertRaises(helper.Failure) as failed:
                    helper.run_servers(state, Path('/esteria-data/data'), 20, self.selection)
            self.assertEqual(str(failed.exception), said)
            self.assertTrue(failed.exception.log.endswith('loading 3999\nFailed to find map files for starting areas\n'))
            self.assertLessEqual(len(failed.exception.log), helper.LAST_WORDS)

    def test_a_port_that_answers_already_is_not_taken_for_the_server(self):
        state = self.configured_state(); (state / 'run').mkdir(exist_ok=True)
        with socket.create_server(('127.0.0.1', 0)) as other, contextlib.ExitStack() as stack:
            for name, value in dict(check_programs=lambda *_: None, database_receipt=lambda _: dict(serverRevision=REVISION), AUTH_PORT=other.getsockname()[1],
                                    verify_world=lambda *_: dict(generation='g'), configure=lambda *_, **__: None,
                                    owner_settings=lambda *_: ({}, [], []), ready_realm=lambda _: ('already-local', 'Ashes'), emit=lambda **_: None).items():
                stack.enter_context(unittest.mock.patch.object(helper, name, value))
            stack.enter_context(unittest.mock.patch.object(helper.selectors, 'DefaultSelector', unittest.mock.Mock()))
            with self.assertRaisesRegex(helper.Failure, 'Address already in use'):
                helper.run_servers(state, Path('/esteria-data/data'), 20, self.selection)

    def test_a_realm_left_unready_does_not_stop_every_later_start(self):
        for flag, change in (('0', False), ('2', False), ('1', True), ('3', True)):
            asked = []

            class Connection:
                def query(self, sql):
                    asked.append(sql)
                    if sql.startswith(helper.realm.ROW_SQL):
                        return [helper.realm.EXPECTED_ROW]
                    if sql.startswith('SELECT `name`'):
                        return ['Ashes']
                    return [str(int(flag) & 1)] if sql.startswith('SELECT COUNT') else []

            @contextlib.contextmanager
            def connected(state, socket_path):
                yield Connection(), None, None
            with unittest.mock.patch.object(helper, 'connected', connected):
                self.assertEqual(helper.ready_realm(self.root), ('already-local' + ('-and-ready' if change else ''), 'Ashes'))
            self.assertEqual([sql for sql in asked if '`flag`=' in sql],
                             ['UPDATE `acore_auth`.`realmlist` SET `flag`=`flag` & ~1 WHERE `id`=1'] if change else [])

    def test_the_log_says_what_a_load_leaves_the_servers(self):
        state, events = self.configured_state(), []
        write(self.programs, 'etc/modules/playerbots.conf.dist', 'Playerbots.MinRandomBots = 500\nPlayerbots.MaxRandomBots = 500\nPlayerbots.RandomBotAutologin = 1\n')
        for load, bots in ((0, 80), (1, 40), (3, 0)):
            events.clear()
            with unittest.mock.patch.object(helper, 'emit', lambda **event: events.append(event)):
                helper.configure(state, Path('/esteria-data/data'), self.selection, load=load)
            said, = [event for event in events if event.get('phase') == 'server-load']
            self.assertEqual(said['load'], load)
            self.assertIn(f'Playerbots.MaxRandomBots {bots}', said['detail'])

    def test_module_listeners_stay_on_this_device_and_stale_files_go(self):
        state = self.configured_state()
        write(state, 'config/modules/removed_module.conf', 'Removed.Enable = 1\n')
        written = helper.configure(state, Path('/esteria-data/data'), self.selection)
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
        self.assertEqual(helper.configure(state, Path('/esteria-data/data'), self.selection), written)
        self.assertEqual({name: (state / 'config' / name).stat().st_ino for name in written}, before)

    def test_every_value_configure_writes_is_managed_or_left_to_the_owner(self):
        policy = helper.world_settings.Policy.load(helper.policy_path())
        self.assertEqual(helper.policy_path(), Path(helper.__file__).resolve().parents[1] / 'config/esteria-world-config-policy.json')
        logs, data = self.root / 'logs', Path('/esteria-data/data')
        written = set(helper.world_settings_for(self.selection, 'Eluna.ScriptPath = "x"\n', self.root, data, logs, 'ab' * 32))
        written |= set(helper.module_settings_for(self.selection, 'playerbots.conf.dist', 'AiPlayerbot.Enabled = 1\n', self.root, data, 'ab' * 32))
        for name in ('fta', 'azerothcore'):
            other = recipes.Selection(recipes.repository_recipe(name), REVISION)
            values = {key: text for file in other.recipe.settings.values() for key, text in file.items()}
            # A value naming this installation is the app's; a plain one is a starting value the owner may change.
            self.assertTrue(all(policy.protected(key) for key, text in values.items() if '{' in text))
            defaults = {key for key in values if not policy.protected(key)}
            self.assertEqual(defaults, {
                'MapUpdate.Threads', 'MapUpdateInterval', 'NpcBot.WanderingBots.Continents.Count',
                *(f'Auctionator.{house}Seller.{key}' for house in ('Alliance', 'Horde', 'Neutral') for key in ('MaxAuctions', 'CycleMinutes'))}
                if name == 'fta' else set())
            written |= set(helper.world_settings_for(other, 'ALE.ScriptPath = "x"\nEluna.ScriptPath = "x"\n', self.root, data, logs, 'ab' * 32)) - defaults
        written |= {'ALE.Enabled', 'ALE.ScriptPath'}
        listeners = helper.module_settings_for(self.selection, 'any.conf.dist', 'AzerothPlex.BindAddress = 0.0.0.0\nAzerothPlex.Port = 8086\n'
                                               'Battlemon.Sidecar.Bind = 0.0.0.0\n  LauncherApi.Bind = "127.0.0.1"\n'
                                               '#Commented.Bind = 0.0.0.0\nSome.KeyBinding = 1\n', self.root, data, 'ab' * 32)
        self.assertEqual(listeners, {'AzerothPlex.BindAddress': '"127.0.0.1"', 'Battlemon.Sidecar.Bind': '"127.0.0.1"',
                                     'LauncherApi.Bind': '"127.0.0.1"'})
        written |= set(listeners)
        # A playerbots server nobody described: the module's names since its renaming, held to what the load allows.
        generic = recipes.Selection(recipes.repository_recipe('azerothcore'), REVISION)
        bots = 'Playerbots.RandomBotAutologin = 1\nPlayerbots.MinRandomBots = 500\nPlayerbots.MaxRandomBots = 500\nPlayerbots.RandomBotAccountCount = 200\nPlayerbots.CommandServerPort = 8888\n'
        written |= set(helper.module_settings_for(generic, 'playerbots.conf.dist', bots, self.root, data, 'ab' * 32, 3))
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
        helper.configure(state, Path('/esteria-data/data'), self.selection)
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

    def test_run_takes_the_recipe_and_the_settings_document(self):
        calls = []
        selection = write(self.root, 'state/server-recipe.json', json.dumps(dict(
            formatVersion=1, scope=recipes.SELECTION_SCOPE, serverRevision=REVISION, recipe=self.selection.recipe.document)))
        with unittest.mock.patch.object(helper, 'run_servers', lambda *args: calls.append(args) or 0), \
                unittest.mock.patch.object(sys, 'argv', ['esteria_server.py', 'run', '--recipe', str(selection), '--state', '/work/state', '--data',
                                                         '/esteria-data/data', '--world-settings', '/work/state/world-overrides.json']):
            self.assertEqual(helper.main(), 0)
        (state, data, timeout, chosen, generation, settings, load), = calls
        self.assertEqual((state, data, timeout, generation, settings, load), (Path('/work/state'), Path('/esteria-data/data'), 600, None,
                                                                               Path('/work/state/world-overrides.json'), 0))
        self.assertEqual((chosen.revision, chosen.recipe.id), (REVISION, 'esteria-custom'))

    def test_programs_must_be_the_revision_and_quest_capacity_of_the_profile(self):
        helper.check_programs(self.selection)
        with self.assertRaisesRegex(helper.Failure, 'another revision'):
            helper.check_programs(recipes.Selection(self.selection.recipe, 'd' * 40))
        with self.assertRaisesRegex(helper.Failure, 'quest capacity'):
            helper.check_programs(recipes.Selection(recipes.repository_recipe('fta'), REVISION))
        # A server built on the device names its commit itself.
        (self.programs / 'provenance/sources.lock.json').unlink()
        with self.assertRaisesRegex(helper.Failure, 'do not say'):
            helper.check_programs(self.selection)
        write(self.programs, 'provenance/server.json', json.dumps(dict(formatVersion=1, serverCommit=REVISION, questLogSlots=25)))
        helper.check_programs(recipes.Selection(recipes.repository_recipe('fta'), REVISION))

    def test_lua_engines_are_recognised_from_the_templates(self):
        write(self.content, 'lua_scripts/hello.lua', '-- hello')
        self.assertEqual(helper.automatic_settings('ALE.Enabled = false\nALE.ScriptPath = "lua_scripts"\nALE.BytecodeCache = true\n', 'ab' * 32),
                         {'ALE.Enabled': 'true', 'ALE.ScriptPath': f'"{self.content}/lua_scripts"'})
        self.assertEqual(helper.automatic_settings('Eluna.Enabled = 1\nEluna.ScriptPath = "lua_scripts"\n', 'ab' * 32),
                         {'Eluna.Enabled': 1, 'Eluna.ScriptPath': f'"{self.content}/lua_scripts"'})
        for prefix in ('AiPlayerbot', 'Playerbots'):  # the module renamed its settings in 2026
            bots = helper.automatic_settings(f'PlayerbotsDatabaseInfo = "x"\n{prefix}.RandomBotAccountCount = 200\n{prefix}.CommandServerPort = 8888\n', 'ab' * 32)
            self.assertEqual((set(bots), bots[prefix + '.CommandServerPort']),
                             ({'PlayerbotsDatabaseInfo', prefix + '.CommandServerPort', prefix + '.RandomBotAccountCount'}, 0))
        self.assertEqual(helper.automatic_settings('Rate.XP.Kill = 1\n', 'ab' * 32), {})

    def test_a_server_takes_what_the_device_has(self):
        """Limits by name for servers nobody described, steps down for every server, and never a raised value."""
        unknown = 'Playerbots.RandomBotAutologin = 1\nPlayerbots.MinRandomBots = 500\nPlayerbots.MaxRandomBots = 500\nMapUpdate.Threads = 6\nRate.XP.Kill = 1\n'
        self.assertEqual(helper.limited(unknown, {}, {}, 0), {'Playerbots.MinRandomBots': 80, 'Playerbots.MaxRandomBots': 80, 'MapUpdate.Threads': 2})
        self.assertEqual(helper.limited(unknown, {}, {}, 3), {'Playerbots.MinRandomBots': 0, 'Playerbots.MaxRandomBots': 0, 'MapUpdate.Threads': 1, 'Playerbots.RandomBotAutologin': 0})
        modest = 'AiPlayerbot.MinRandomBots = 0\nAiPlayerbot.MaxRandomBots = 10\nMapUpdate.Threads = 1\nNpcBot.WanderingBots.Continents.Count = 50\n'
        self.assertEqual(helper.limited(modest, {}, {}, 0), {})
        self.assertEqual(helper.limited(modest, {}, {}, 2), {})
        # A recipe's own values stand at the first load and step down after it.
        own = {'NpcBot.WanderingBots.Continents.Count': '400', 'MapUpdate.Threads': '4'}
        self.assertEqual(helper.limited('NpcBot.WanderingBots.Continents.Count = 3000\nMapUpdate.Threads = 4\n', dict(own), own, 0), own)
        self.assertEqual(helper.limited('NpcBot.WanderingBots.Continents.Count = 3000\nMapUpdate.Threads = 4\n', dict(own), own, 1),
                         {'NpcBot.WanderingBots.Continents.Count': 150, 'MapUpdate.Threads': 2})
        fta = recipes.Selection(recipes.repository_recipe('fta'), REVISION)
        text = 'Auctionator.NeutralSeller.MaxAuctions = 13000\nAuctionator.AllianceSeller.MaxAuctions = 12500\n'
        wanted = {load: helper.module_settings_for(fta, 'mod_auctionator.conf.dist', text, self.root, self.root, 'ab' * 32, load) for load in helper.LOADS}
        self.assertEqual([wanted[load]['Auctionator.NeutralSeller.MaxAuctions'] for load in helper.LOADS], ['2000', 1000, 500, 200])
        self.assertEqual([wanted[load]['Auctionator.AllianceSeller.MaxAuctions'] for load in helper.LOADS], ['1500', 1000, 500, 200])

    def test_the_esteria_recipe_writes_what_the_app_always_wrote(self):
        """The values of v11's fixed Esteria configuration, one by one."""
        state = self.root / 'state'
        write(self.programs, 'etc/worldserver.conf.dist', 'Eluna.Enabled = 0\nEluna.ScriptPath = "lua_scripts"\nConsole.Enable = 1\n')
        write(state, 'accounts/database-secret', 'ab' * 32 + '\n'); os.chmod(state / 'accounts/database-secret', 0o600)
        helper.configure(state, Path('/esteria-data/data'), self.selection)
        world = (state / 'config/worldserver.conf').read_text()
        for line in ('Eluna.Enabled = 1', f'Eluna.ScriptPath = "{self.content}/lua_scripts"', 'Console.Enable = 0', 'MoveMaps.Enable = 1',
                     f'WorldDatabaseInfo = "127.0.0.1;13306;esteria;{"ab" * 32};acore_world"', 'BindIP = "127.0.0.1"', 'MaxCoreStuckTime = 0', 'Warden.Enabled = 0'):
            self.assertIn(line + '\n', world)
        bots = (state / 'config/modules/playerbots.conf').read_text()
        for line in ('AiPlayerbot.RandomBotAutologin = 0', 'AiPlayerbot.MinRandomBots = 0', 'AiPlayerbot.MaxRandomBots = 0',
                     'AiPlayerbot.RandomBotAccountCount = 0', 'AiPlayerbot.CommandServerPort = 0', 'AiPlayerbot.RandomBotMaps = "65535"',
                     f'PlayerbotsDatabaseInfo = "127.0.0.1;13306;esteria;{"ab" * 32};acore_playerbots"', 'AiPlayerbot.Enabled = 1'):
            self.assertIn(line + '\n', bots)

    def test_an_update_composes_the_same_terrain_for_the_new_server(self):
        store = self.root / 'world'
        first = helper.compose_world(store, self.selection, terrain_dir=self.terrain)
        self.assertEqual(helper.refresh_world(store, self.selection)['operation'], 'current')
        inode = (store / 'current/data/maps/0003238.map').stat().st_ino
        newer = recipes.Selection(self.selection.recipe, 'd' * 40)
        fresh = helper.refresh_world(store, newer)
        self.assertEqual(fresh['operation'], 'refreshed')
        self.assertNotEqual(fresh['generation'], first['generation'])
        self.assertEqual(fresh['inputs']['terrain']['source'], first['inputs']['terrain']['source'])
        self.assertEqual((store / 'current/data/maps/0003238.map').stat().st_ino, inode)  # linked, nothing copied
        self.assertFalse((store / 'generations' / first['generation']).exists())
        helper.verify_world((store / 'current').resolve(), newer)
        with self.assertRaisesRegex(helper.Failure, 'another server revision'):
            helper.verify_world((store / 'current').resolve(), self.selection)
        with self.assertRaisesRegex(helper.Failure, 'another server recipe'):
            helper.refresh_world(store, recipes.Selection(recipes.repository_recipe('fta'), REVISION))

    def test_a_data_folder_brings_its_own_tables_and_may_lack_cameras(self):
        fta = recipes.Selection(recipes.repository_recipe('fta'), REVISION)
        folder = self.root / 'FTA data'
        map_dbc = b'WDBC' + struct.pack('<4I', 1, 1, 4, 1) + struct.pack('<I', 0) + b'\x00'
        for index in range(60):
            write(folder, f'DBC/Table{index}.dbc', b'WDBC' + bytes(16))
        write(folder, 'DBC/Map.dbc', map_dbc)
        write(folder, 'DBC/CharVariations.dbc', b'')  # empty in every 3.3.5a client, and so in every server's folder
        write(folder, 'DBC/component.wow-enUS.txt', b'x')
        write(folder, 'maps/0003238.map', map_header()); write(folder, 'vmaps/000.vmtree', b'VMAP_4.8' + bytes(8))
        write(folder, 'mmaps/0003238.mmtile', mmtile_header())
        store = self.root / 'world'
        receipt = helper.compose_world(store, fta, terrain_dir=folder, dbc='folder', dbc_dir=folder / 'dbc', source_kind='data-folder')
        self.assertEqual((receipt['terrainFiles'], len(receipt['dbcFiles'])), (3, 63))
        self.assertTrue((store / 'current/data/dbc/Map.dbc').is_file())
        helper.verify_world((store / 'current').resolve(), fta)
        again = helper.refresh_world(store, recipes.Selection(fta.recipe, 'd' * 40))
        self.assertEqual((again['inputs']['dbcSource'], len(again['dbcFiles'])), ('folder', 63))
        (folder / 'DBC/Table1.dbc').write_bytes(b'nope')
        with self.assertRaisesRegex(helper.Failure, 'not a DBC table'):
            helper.compose_world(self.root / 'other', fta, terrain_dir=folder, dbc='folder', dbc_dir=folder / 'dbc', source_kind='data-folder')
        with self.assertRaisesRegex(helper.Failure, 'choose one DBC source'):
            helper.compose_world(self.root / 'other', fta, terrain_dir=folder, dbc='folder')

    def source_zip(self, name, files, comment=b'', links=()):
        path = self.root / name
        with zipfile.ZipFile(path, 'w') as archive:
            archive.comment = comment
            for member, data in files.items():
                archive.writestr(member, data)
            for member, target in links:
                info = zipfile.ZipInfo(member); info.external_attr = 0o120777 << 16; archive.writestr(info, target)
        return path

    def test_content_comes_from_the_stored_source_and_its_submodules(self):
        generic = recipes.Selection(recipes.repository_recipe('azerothcore'), REVISION)
        main = self.source_zip('main.zip', {
            'server-ccc/data/sql/base/db_auth/a.sql': 'A', 'server-ccc/data/sql/base/db_characters/c.sql': 'C',
            'server-ccc/data/sql/base/db_world/w.sql': 'W', 'server-ccc/data/sql/updates/db_world/u.sql': 'U',
            'server-ccc/lua_scripts/hello.lua': '-- hi', 'server-ccc/src/main.cpp': 'int main;',
            'server-ccc/modules/mod-one/data/sql/db-world/m.sql': 'M', 'server-ccc/modules/mod-one/src/x.cpp': 'x'},
            comment=REVISION.encode(), links=[('server-ccc/data/sql/base/link.sql', '/etc/passwd')])
        module = self.source_zip('module.zip', {'mod-two-ddd/data/sql/db-characters/n.sql': 'N', 'mod-two-ddd/README.md': 'r'})
        output = self.root / 'server-content/one'
        result = helper.source_content(output, generic, main, [('modules/mod-two', module)])
        self.assertEqual((result['operation'], result['files']), ('unpacked', 7))
        found = sorted(path.relative_to(output).as_posix() for path in output.rglob('*') if path.is_file())
        self.assertEqual(found, ['data/sql/base/db_auth/a.sql', 'data/sql/base/db_characters/c.sql', 'data/sql/base/db_world/w.sql',
                                 'data/sql/updates/db_world/u.sql', 'lua_scripts/hello.lua', 'metadata/content.json',
                                 'modules/mod-one/data/sql/db-world/m.sql', 'modules/mod-two/data/sql/db-characters/n.sql'])
        self.assertTrue((output / 'data/sql/custom/db_auth').is_dir() and (output / 'data/sql/updates/pending_db_world').is_dir())
        self.assertEqual(helper.source_content(output, generic, main, [('modules/mod-two', module)])['operation'], 'reused')
        with self.assertRaisesRegex(helper.Failure, 'another commit'):
            helper.source_content(self.root / 'server-content/two', recipes.Selection(generic.recipe, 'd' * 40), main, [])
        with self.assertRaisesRegex(helper.Failure, 'no AzerothCore database files'):
            helper.source_content(self.root / 'server-content/three', generic, module, [])
        evil = self.source_zip('evil.zip', {'server/../../etc/x.sql': 'E'})
        with self.assertRaisesRegex(ValueError, 'unsafe file name'):
            helper.source_content(self.root / 'server-content/four', generic, evil, [])
        self.assertEqual([path.name for path in (self.root / 'server-content').iterdir()], ['one'])

    def test_a_published_server_finds_its_module_settings_through_its_install_folder(self):
        state = self.root / 'work/state'; (state / 'config/modules').mkdir(parents=True)
        (state / 'config/modules/mod_x.conf').write_text('X = 1')
        for _ in range(2):
            folder = helper.link_compiled_configuration(state)
            self.assertEqual(folder, self.root / 'work/stage/etc')
            self.assertEqual((folder / 'modules/mod_x.conf').read_text(), 'X = 1')
        self.assertEqual(os.readlink(folder), '../state/config')

    def test_a_recipe_places_files_and_unpacks_them_from_a_tar_too(self):
        """Esteria's image puts its Lua scripts and the packed Manastorm rows where the server looks for them."""
        esteria = recipes.Selection(recipes.repository_recipe('esteria-custom'), REVISION)
        path = self.root / 'main.tar.gz'
        files = {'data/sql/base/db_auth/a.sql': b'A', 'data/sql/base/db_characters/c.sql': b'C', 'data/sql/base/db_world/w.sql': b'W',
                 'data/sql/old/db_world/o.sql': b'O', 'data/server/manastorm/items-20261117.sql.gz': gzip.compress(b'old rows'),
                 'data/server/manastorm/items-20261220.sql.gz': gzip.compress(b'new rows'), 'data/server/manastorm/items-20260101.sql.gz': gzip.compress(b'older'),
                 'data/server/manifest.json': b'{}', 'modules/mod-worgoblin-high-elf/lua_scripts/AIO_Server/AIO.lua': b'-- aio',
                 'modules/mod-worgoblin-high-elf/lua_scripts/racials.lua': b'-- r', 'modules/mod-manastorm-endless/data/sql/db-world/x.sql': b'X'}
        with tarfile.open(path, 'w:gz', format=tarfile.PAX_FORMAT, pax_headers={'comment': REVISION}) as archive:
            for name, data in files.items():
                info = tarfile.TarInfo('EsteriaWoW-' + REVISION + '/' + name); info.size = len(data); archive.addfile(info, io.BytesIO(data))
        output = self.root / 'server-content/esteria'
        result = helper.source_content(output, esteria, path, [])
        rows = 'modules/mod-manastorm-endless/data/sql/db-world/base/0000_manastorm_items.sql'
        self.assertEqual((output / rows).read_bytes(), b'new rows')
        self.assertEqual((output / 'lua_scripts/AIO_Server/AIO.lua').read_bytes(), b'-- aio')
        self.assertTrue((output / 'data/server/manastorm/items-20261117.sql.gz').is_file())
        self.assertFalse((output / 'data/sql/old').exists())
        self.assertEqual(result['place'][rows], 'data/server/manastorm/items-*.sql.gz')
        self.assertEqual(helper.source_content(output, esteria, path, [])['operation'], 'reused')
        with tarfile.open(self.root / 'less.tar.gz', 'w:gz', format=tarfile.PAX_FORMAT, pax_headers={'comment': REVISION}) as archive:
            for name in list(files)[:3]:
                info = tarfile.TarInfo('EsteriaWoW-' + REVISION + '/' + name); info.size = 1; archive.addfile(info, io.BytesIO(b'x'))
        with self.assertRaisesRegex(helper.Failure, 'has nothing for lua_scripts'):
            helper.source_content(self.root / 'server-content/less', esteria, self.root / 'less.tar.gz', [])


import unittest.mock  # noqa: E402

if __name__ == '__main__':
    unittest.main()
