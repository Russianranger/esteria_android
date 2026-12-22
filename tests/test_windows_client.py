import json
import struct
import sys
import tempfile
import unittest
import unittest.mock
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'runtime'))
import windows_client as client  # noqa: E402


def program(machine=0x14C):
    return b'MZ' + bytes(58) + struct.pack('<I', 64) + b'PE\0\0' + struct.pack('<H', machine) + bytes(64)


class WindowsClientTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(); self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve(); self.folder, self.work = self.root / 'FTA client', self.root / 'work'
        for name, data in {'Wow.exe': program(), 'WarcraftXL.dll': b'x', 'd3d9.dll': b'proxy', 'WarcraftXL.ini': b'[a]\nb=1\n', 'realmlist.wtf': b'set realmlist play.example.org',
                           'Data/common.MPQ': b'c', 'Data/patch-ZB.MPQ': b'z', 'Data/realmlist.wtf': b'elsewhere', 'Data/enUS/locale-enUS.MPQ': b'l',
                           'Data/enUS/realmlist.wtf': b'set realmlist play.example.org', 'Data/Custom/big.bin': b'b', 'Fonts/FRIZQT__.TTF': b'f',
                           'Interface/AddOns/AIO_Client/AIO.lua': b'a', 'Interface/AddOns/ConsolePort/ConsolePort.toc': b'own', 'Interface/Icons/x.blp': b'i',
                           'WTF/Config.wtf': b'SET realmList "play.example.org"', 'Cache/WDB/x': b'1', 'Tools/helper.exe': program(), 'Tools/settings.json': b'{}'}.items():
            path = self.folder / name; path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(data)
        self.addons = self.root / 'addons'
        for name in ('ConsolePort', 'ConsolePortUI', 'EsteriaController'):
            (self.addons / name).mkdir(parents=True); (self.addons / name / (name + '.toc')).write_text('x')
        self.before = self.snapshot()

    def snapshot(self):
        return {path.relative_to(self.folder).as_posix(): path.read_bytes() for path in self.folder.rglob('*') if path.is_file()}

    def view(self):
        view = client.View(self.folder, self.work, self.addons, ['ConsolePort', 'ConsolePortUI', 'EsteriaController'])
        return view, view.prepare()

    def test_the_view_is_the_folder_with_this_devices_realm_and_its_own_state(self):
        view, summary = self.view(); root = view.root
        self.assertEqual((root / 'Wow.exe').resolve(), self.folder / 'Wow.exe')
        self.assertEqual((root / 'Data/patch-ZB.MPQ').read_bytes(), b'z')
        self.assertEqual((root / 'Data/Custom/big.bin').read_bytes(), b'b')
        for name in ('realmlist.wtf', 'Data/enUS/realmlist.wtf'):
            self.assertEqual((root / name).read_bytes(), b'set realmlist 127.0.0.1\r\n')
        self.assertFalse((root / 'Data/realmlist.wtf').exists())
        # Everything a client writes stays in the app; the folder's own settings are not used.
        for name in client.STATE:
            self.assertEqual((root / name).resolve(), self.work / 'state' / name)
        self.assertFalse((root / 'WTF/Config.wtf').exists())
        # The folder's own ConsolePort wins as a whole; the rest of the app's AddOns join.
        self.assertEqual((root / 'Interface/AddOns/ConsolePort/ConsolePort.toc').read_bytes(), b'own')
        self.assertFalse((root / 'Interface/AddOns/ConsolePortUI').exists())
        self.assertTrue((root / 'Interface/AddOns/EsteriaController/EsteriaController.toc').is_file())
        self.assertEqual(summary['addOnsLeftOut'], ['ConsolePort', 'ConsolePortUI'])
        self.assertTrue((root / 'Interface/Icons/x.blp').is_file())

    def test_what_programs_write_never_reaches_the_folder(self):
        view, _ = self.view(); root = view.root
        (root / 'WarcraftXL.ini').write_text('changed'); (root / 'Tools/settings.json').write_text('{"a": 1}')
        (root / 'WarcraftXL.log').write_text('log'); (root / 'Errors/crash.txt').write_text('crash')
        self.assertEqual(self.snapshot(), self.before)
        view, _ = self.view()  # the next start keeps them
        self.assertEqual(((root / 'WarcraftXL.ini').read_text(), (root / 'WarcraftXL.log').read_text()), ('changed', 'log'))
        self.assertEqual((root / 'Tools/settings.json').read_text(), '{"a": 1}')
        (self.folder / 'WarcraftXL.ini').write_text('[a]\nb=22\n')  # the server's update brings a new one
        (self.folder / 'Data/patch-ZC.MPQ').write_bytes(b'n'); (self.folder / 'Data/patch-ZB.MPQ').unlink()
        self.view()
        self.assertEqual((root / 'WarcraftXL.ini').read_text(), '[a]\nb=22\n')
        self.assertTrue((root / 'Data/patch-ZC.MPQ').exists()); self.assertFalse((root / 'Data/patch-ZB.MPQ').is_symlink())

    def test_config_keeps_the_players_settings_and_sets_the_devices(self):
        view, _ = self.view()
        client.configure(view.state, account='EST0123456789ABCD', locale='enUS', screen='1920x1080', frame_cap=60)
        path = view.state / 'WTF/Config.wtf'; text = path.read_text()
        for line in ('SET realmList "127.0.0.1"', 'SET accountName "EST0123456789ABCD"', 'SET gxResolution "1920x1080"', 'SET maxFPS "60"', 'SET farclip "350"'):
            self.assertIn(line, text)
        path.write_text(text.replace('SET farclip "350"', 'SET farclip "777"').replace('"127.0.0.1"', '"elsewhere"') + 'SET Sound_MasterVolume "0.5"\r\n')
        client.configure(view.state, account='EST0123456789ABCD', locale='enUS', screen='1280x720', frame_cap=0)
        text = path.read_text()
        self.assertIn('SET farclip "777"', text); self.assertIn('SET Sound_MasterVolume "0.5"', text)
        self.assertEqual(text.count('realmList'), 1); self.assertIn('SET realmList "127.0.0.1"', text)
        self.assertIn('SET gxResolution "1280x720"', text); self.assertNotIn('1920x1080', text); self.assertIn('SET maxFPS "60"', text)

    def test_the_servers_realm_is_chosen_and_follows_its_name(self):
        view, _ = self.view()
        for name in ('AzerothCore', 'From the Ashes', 'Пепел'):
            client.configure(view.state, account='EST0123456789ABCD', locale='enUS', screen='1280x720', frame_cap=0, realm=name)
            text = (view.state / 'WTF/Config.wtf').read_text(encoding='utf-8')
            self.assertEqual([line for line in text.splitlines() if 'realmName' in line], [f'SET realmName "{name}"'])
        client.configure(view.state, account='', locale='enUS', screen='1280x720', frame_cap=0)  # an unknown name changes nothing
        self.assertIn('SET realmName "Пепел"', (view.state / 'WTF/Config.wtf').read_text(encoding='utf-8'))

    def test_a_crash_report_says_what_happened_and_not_who_played(self):
        view, _ = self.view(); state, errors = view.state, view.state / 'Errors'
        (errors / 'notes.txt').write_text('nothing critical'); (errors / 'old Crash.txt').write_text('x\n' + client.CRITICAL)
        earlier = client.crash_reports(state)
        self.assertEqual(set(earlier), {'old Crash.txt'})
        report = ('World of WarCraft (build 12340)\r\n\r\nExe:      Z:\\work\\view\\Wow.exe\r\nUser:     somebody\r\nComputer: THOR\r\n\r\n' + client.CRITICAL + ':\r\n\r\n'
                  'ERROR #132 (0x85100084) Fatal Exception\r\nProgram:\tZ:\\work\\view\\Wow.exe\r\nException:\t0xC000001D (ILLEGAL_INSTRUCTION) at 0023:02EE4360\r\n'
                  'Realm: Ashes [127.0.0.1:8085]\r\nLocal Zone: Northshire\r\nLocal Player: Zaphod, 0000000000000001, (1,2,3)\r\nSET accountName "EST0123456789ABCD"\r\n'
                  'SET realmName "Ashes"\r\nSET gxApi "D3D9"\r\nEAX=878A62A9  zaphod\r\n')
        (errors / '2026-12-22 16.07.19 Crash.txt').write_text(report, newline='')
        self.assertEqual(set(client.crash_reports(state, earlier)), {'2026-12-22 16.07.19 Crash.txt'})
        self.assertEqual(client.crash_reason(report), 'ERROR #132 (0x85100084) Fatal Exception, 0xC000001D (ILLEGAL_INSTRUCTION) at 0023:02EE4360')
        self.assertEqual(client.crash_reason('ERROR #134 (0x85100086) Fatal Condition\r\nProgram:\tZ:\\work\\view\\Wow.exe\r\n\r\nFailed to open archive patch-3.MPQ.\r\n\r\nWoWBuild: 12340'),
                         'ERROR #134 (0x85100086) Fatal Condition, Failed to open archive patch-3.MPQ.')
        self.assertEqual(client.crash_reason('ERROR #1 x\r\nProgram:\tWow.exe\r\n\r\nWoWBuild: 12340'), 'ERROR #1 x')
        self.assertEqual(client.crash_reason('anything'), 'no reason given')
        (state / 'Logs/connection.log').write_text('12/22 GRUNT: state: LOGIN_STATE_AUTHENTICATED est0123456789abcd\r\n'); (state / 'Logs/gx.log').write_text('x' * 20000)
        (self.work / 'logs').mkdir()
        client.write_report(self.work, state, 'EST0123456789ABCD', '2026-12-22 16.07.19 Crash.txt')
        text = (self.work / 'logs' / client.REPORT).read_text(encoding='utf-8')
        for part in ('== crash', 'ILLEGAL_INSTRUCTION', 'Local Zone: Northshire', 'SET gxApi "D3D9"', 'EAX=878A62A9', '== connection', 'LOGIN_STATE_AUTHENTICATED', '== picture'):
            self.assertIn(part, text)
        for part in ('zaphod', 'somebody', 'thor', 'est0123456789abcd', 'ashes', 'old crash'):
            self.assertNotIn(part, text.lower())
        self.assertLess(len(text), 8000)
        client.write_report(self.work, state, '', '')  # nothing crashed: only the client's own logs
        self.assertNotIn('== crash', (self.work / 'logs' / client.REPORT).read_text(encoding='utf-8'))

    def test_only_a_32_bit_windows_program_starts_and_only_the_confirmed_one(self):
        self.assertEqual(client.executable_kind(self.folder / 'Wow.exe'), 'x86')
        (self.folder / 'Wow.exe').write_bytes(program(0xAA64))
        with self.assertRaisesRegex(client.ClientError, 'not a 32-bit x86 client'):
            client.executable_kind(self.folder / 'Wow.exe')
        (self.folder / 'Wow.exe').write_bytes(b'#!/bin/sh\n')
        with self.assertRaisesRegex(client.ClientError, 'not a Windows program'):
            client.executable_kind(self.folder / 'Wow.exe')
        (self.folder / 'Wow.exe').write_bytes(program())
        output = []
        arguments = ['windows_client.py', '--client', str(self.folder), '--work', str(self.work), '--layers', '/nowhere', '--executable-sha256', 'a' * 64]
        with unittest.mock.patch.object(sys, 'argv', arguments), unittest.mock.patch.object(client, 'emit', lambda **row: output.append(row)):
            self.assertEqual(client.main(), 1)
        self.assertIn('changed since it was confirmed', output[-1]['detail'])
        json.dumps(output)


if __name__ == '__main__':
    unittest.main()
