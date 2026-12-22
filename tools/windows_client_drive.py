#!/usr/bin/env python3
"""Play through the app's own runner for servers' Windows clients, in the app's Wine filesystem.

Starts a display like the app's, runs runtime/windows_client.py on a client folder exactly as the app does,
and does what a player does: waits for the picture, types the password, walks, leaves with Alt+F4.

  standin  a 32-bit program of ours that behaves like a client (runtime/windows-client-probe/standin.c); it
           reports what it saw and did, so every step of the runner is checked, twice, without a game file
  play     a real client folder, against a server that tools/server_robot_test.py --serve holds open; the
           server's database says what the client reached

Pictures are kept for people. Prints JSON lines, never a password.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import rfb  # noqa: E402

RETURN, BACKSPACE, ALT, F4 = 0xFF0D, 0xFF08, 0xFFE9, 0xFFC1


def say(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def require(condition, reason):
    if not condition:
        raise SystemExit(reason)


class Screen:
    """The private display and its pictures."""

    def __init__(self, geometry: str, output: Path):
        self.output, self.count = output, 0
        os.environ |= {'DISPLAY': ':8', 'HOME': '/tmp/home', 'PATH': '/opt/wine/bin:/usr/bin:/bin', 'LANG': 'C.UTF-8', 'WINEESYNC': '0',
                       'WINEFSYNC': '0', 'WINEDEBUG': '-all,err+all', 'WINE_ANDROID_PRIVATE_PE_COPY': '1',
                       'VK_ICD_FILENAMES': '/usr/share/vulkan/icd.d/lvp_icd.aarch64.json'}
        Path('/tmp/home').mkdir(exist_ok=True)
        self.server = subprocess.Popen(['/usr/bin/Xtigervnc', ':8', '-geometry', geometry, '-depth', '24', '-rfbport', '5908', '-localhost', '-SecurityTypes',
                                        'None', '-nolisten', 'tcp', '-ac', '-noreset'], stdout=(output / 'display.log').open('wb'), stderr=subprocess.STDOUT)
        for _ in range(100):
            try: self.display = rfb.Display(5908); break
            except OSError: time.sleep(0.2)
        else: raise SystemExit('the display did not start')

    def picture(self, name: str) -> None:
        self.count += 1; (self.output / f'{self.count:02d}-{name}.png').write_bytes(self.display.png())

    def busy(self) -> bool:
        """Whether the picture is more than one flat colour."""
        return len(set(self.display.picture()[::4001])) > 24

    def sign_in(self, password: str) -> None:
        for _ in range(24): self.display.press(BACKSPACE)
        self.display.type(password.lower()); self.display.press(RETURN)

    def close(self) -> None:
        self.display.close(); self.server.terminate()


class Client:
    """The runner's process and its events."""

    def __init__(self, args, account: str, extra=()):
        self.events, self.began = [], time.monotonic()
        self.process = subprocess.Popen(['/usr/bin/python3', '-B', '-s', '-E', str(Path(__file__).resolve().parents[1] / 'runtime/windows_client.py'),
                                         '--client', str(args.client), '--work', str(args.work), '--layers', str(args.layers), '--account', account,
                                         '--screen', args.screen, '--frame-cap', '30', *extra],
                                        stdout=subprocess.PIPE, stderr=(args.output / 'wine.log').open('ab'), text=True)
        threading.Thread(target=self.follow, daemon=True).start()

    def follow(self) -> None:
        for line in self.process.stdout:
            self.events.append(json.loads(line)); say(client=self.events[-1])

    def phase(self, name: str) -> dict | None:
        return next((event for event in self.events if event.get('phase') == name), None)

    def wait(self, what: str, condition, timeout: float, every=None, interval: float = 1) -> bool:
        limit, last = time.monotonic() + timeout, 0.0
        while time.monotonic() < limit:
            if condition(): say(reached=what, seconds=round(time.monotonic() - self.began)); return True
            require(self.process.poll() is None, f'the client ended while waiting for {what}: {self.events[-1:]}')
            if every and time.monotonic() - last > 60: last = time.monotonic(); every()
            time.sleep(interval)
        return False

    def end(self) -> int:
        if self.process.poll() is None:
            self.process.terminate()
            try: self.process.wait(timeout=40)
            except subprocess.TimeoutExpired: self.process.kill()
        return self.process.returncode


def fingerprint(folder: Path) -> str:
    digest = hashlib.sha256()
    for path in sorted(folder.rglob('*')):
        digest.update(path.relative_to(folder).as_posix().encode() + (path.read_bytes() if path.is_file() else b'/'))
    return digest.hexdigest()


class Realm:
    """Answers the stand-in's login, and remembers who asked."""

    def __init__(self):
        self.asked = []
        self.listener = socket.create_server(('127.0.0.1', 3724)); threading.Thread(target=self.serve, daemon=True).start()

    def serve(self) -> None:
        while True:
            link, _ = self.listener.accept()
            with link: self.asked.append(link.recv(256).decode('ascii', 'replace').strip()); link.sendall(b'WELCOME\n')


def standin(args, screen: Screen) -> None:
    username, password = 'EST0123456789ABCD', 'ABCDEFGH23456789'
    realm, before, reports = Realm(), fingerprint(args.client), []
    prepared = Client(args, username, ['--prepare-only']); code = prepared.process.wait(timeout=1200); time.sleep(0.5)
    require(code == 0 and prepared.phase('windows-prefix-ready')['operation'] == 'created', f'the prefix was not prepared: {prepared.events[-1:]}')
    say(prefixSeconds=prepared.phase('windows-prefix-ready')['seconds'])
    for number in (1, 2):
        client = Client(args, username, ['--addons', str(args.addons), '--addon', 'ConsolePort'] if args.addons else [])
        try:
            require(client.wait('client-started', lambda: client.phase('windows-client-started'), 300), 'the client was not started')
            require(client.phase('windows-prefix-ready')['operation'] == 'reused', 'the prefix was made again')
            require(client.wait('picture', screen.busy, 300), 'the client drew nothing')
            screen.picture(f'login-{number}'); time.sleep(2)
            screen.sign_in(password)
            require(client.wait('logged-in', lambda: len(realm.asked) == number, 60), 'the realm was never asked')
            time.sleep(2)
            for _ in range(5): screen.display.press(ord('w')); time.sleep(0.2)
            time.sleep(2); screen.picture(f'world-{number}')
            asked = time.monotonic(); screen.display.press(ALT, F4)
            code = client.process.wait(timeout=60); time.sleep(0.5)
            say(closed=code, seconds=round(time.monotonic() - asked, 1))
            require(code == 0 and client.phase('windows-client-exited')['exitCode'] == 0, 'the client did not close normally')
        finally:
            client.end()
        state = args.work / 'state'
        report = json.loads((state / 'Logs/standin.json').read_text()); say(standin=report); reports.append(report)
        expected = dict(pointerBits=32, archive=True, language=True, library=True, realm='127.0.0.1', account=username, typed=password.lower(), entered=True,
                        steps=5, written=6, resolution=args.screen, frameCap='30')
        wrong = {key: report.get(key) for key, value in expected.items() if report.get(key) != value}
        require(not wrong, f'the client saw something else: {wrong}')
        require(realm.asked == [f'LOGIN {username}'] * number, f'the realm heard {realm.asked}')
        settings = (state / 'WTF/Config.wtf').read_text()
        require(settings.count('Sound_MasterVolume') == number and 'SET realmList "127.0.0.1"' in settings, "the player's settings did not stay")
        for name in ('Cache/WDB/creaturecache.wdb', 'Screenshots/shot.jpg', 'Errors/none.txt'):
            require((state / name).is_file(), f'{name} is not in the app')
        view = args.work / 'view'
        require((view / 'StandinExtras.log').is_file() and (view / 'StandinExtras.ini').read_text().startswith('[window]'), 'what a library writes was lost')
        if args.addons: require((view / 'Interface/AddOns/ConsolePort/ConsolePort.toc').is_file(), "the app's AddOns are missing")
    require(fingerprint(args.client) == before, "the player's folder changed")
    logs = list((args.work / 'logs').glob('*_d3d9.log'))
    require(logs and 'DXVK: v1.10.3' in logs[0].read_text(errors='replace'), 'Direct3D did not go through the app\'s layer')
    say(passed=True, framesPerRun=[report['frames'] for report in reports], adapter=reports[0]['adapter'])


def play(args, screen: Screen) -> None:
    intent = json.loads((args.shared / 'account.json').read_text())

    def world() -> dict:
        try: return json.loads((args.shared / 'world.json').read_text())
        except (OSError, ValueError): return {}
    client, attempts = Client(args, intent['username']), [0]
    try:
        require(client.wait('client-started', lambda: client.phase('windows-client-started'), 900), 'the client was not started')
        require(client.wait('first-picture', screen.busy, args.login_timeout), 'the client drew nothing')
        screen.picture('first'); time.sleep(30)

        def sign_in():
            attempts[0] += 1; screen.picture(f'before-login-{attempts[0]}'); screen.sign_in(intent['password'])
        require(client.wait('logged-in', lambda: world().get('sessionOnline') is True, args.login_timeout, every=sign_in, interval=5), 'the server saw no login')
        time.sleep(30); screen.picture('characters')

        def choose(): screen.display.press(RETURN); screen.picture('entering')
        require(client.wait('in-world', lambda: world().get('characterOnline') is True, args.world_timeout, every=choose, interval=5), 'the character never entered the world')
        time.sleep(60); screen.picture('world')
        for _ in range(6): screen.display.press(ord('w'), hold=2.0)
        time.sleep(10); screen.picture('walked')
        screen.display.press(ALT, F4)
        client.wait('client-closed', lambda: client.process.poll() is not None, 90)
    finally:
        say(clientExit=client.end()); (args.shared / 'stop').write_text('done')
        for log in sorted((args.work / 'state/Errors').glob('*.txt'))[-2:]:
            (args.output / ('crash-' + log.name.replace(' ', '_'))).write_bytes(log.read_bytes()[:60000])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('mode', choices=('standin', 'play'))
    parser.add_argument('--client', type=Path, required=True); parser.add_argument('--work', type=Path, required=True)
    parser.add_argument('--layers', type=Path, required=True); parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--shared', type=Path); parser.add_argument('--addons', type=Path); parser.add_argument('--screen', default='1280x720')
    parser.add_argument('--login-timeout', type=float, default=900); parser.add_argument('--world-timeout', type=float, default=1500)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True); args.work.mkdir(parents=True, exist_ok=True)
    screen = Screen(args.screen, args.output); say(display=[screen.display.width, screen.display.height])
    try:
        (standin if args.mode == 'standin' else play)(args, screen)
        return 0
    except SystemExit as failed:
        say(failed=str(failed)); screen.picture('failed')
        return 1
    finally:
        for log in (args.work / 'logs').glob('*'):
            (args.output / log.name).write_bytes(log.read_bytes()[-200000:])
        screen.close()


if __name__ == '__main__':
    raise SystemExit(main())
