#!/usr/bin/env python3
"""Play through the app's own runner for servers' Windows clients, in the app's Wine filesystem.

Starts a display like the app's, runs runtime/windows_client.py on a client folder exactly as the app does,
and does what a player does: waits for the picture, types the password, walks, leaves with Alt+F4.

  standin  a 32-bit program of ours that behaves like a client (runtime/windows-client-probe/standin.c); it
           reports what it saw and did, so every step of the runner is checked, twice, without a game file
  play     a real client folder, against a server that tools/server_robot_test.py --serve holds open; the
           server's database says what the client reached. Two starts as the app makes them; only when neither
           reaches the world, other ways to run the same client, to learn what stops it. --rehearse takes the
           stand-in instead, with the robot player speaking to the server at its side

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

RETURN, BACKSPACE, ALT, F4, ESCAPE, TAB = 0xFF0D, 0xFF08, 0xFFE9, 0xFFC1, 0xFF1B, 0xFF09


def say(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def require(condition, reason):
    if not condition:
        raise SystemExit(reason)


# The runner as it is, with other values for the client's own environment: for finding out what stops a client.
WITH_ENVIRONMENT = '''
import json, sys
sys.path.insert(0, sys.argv.pop(1))
import windows_client as runner
other, plain = json.loads(sys.argv.pop(1)), runner.client_environment
runner.client_environment = lambda work: plain(work) | other
raise SystemExit(runner.main())
'''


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

    def sign_in(self, password: str, account: str = '') -> None:
        for text, end in ((account.lower(), TAB), (password.lower(), RETURN)):
            if not text: continue
            for _ in range(24): self.display.press(BACKSPACE)
            self.display.type(text); self.display.press(end)

    def close(self) -> None:
        self.display.close(); self.server.terminate()


class Client:
    """The runner's process and its events."""

    def __init__(self, args, account: str, extra=(), environment: dict | None = None, log: str = 'wine.log', realm: str = ''):
        self.events, self.began = [], time.monotonic()
        runner = Path(__file__).resolve().parents[1] / 'runtime/windows_client.py'
        start = [str(runner)] if not environment else ['-c', WITH_ENVIRONMENT, str(runner.parent), json.dumps(environment)]
        self.process = subprocess.Popen(['/usr/bin/python3', '-B', '-s', '-E', *start,
                                         '--client', str(args.client), '--work', str(args.work), '--layers', str(args.layers), '--account', account,
                                         '--screen', args.screen, '--frame-cap', '30', f'--realm-name={realm}', *extra],
                                        stdout=subprocess.PIPE, stderr=(args.output / log).open('ab'), text=True)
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
        client = Client(args, username, ['--addons', str(args.addons), '--addon', 'ConsolePort'] if args.addons else [], realm='From the Ashes')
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
        require(settings.count('SET realmName "From the Ashes"') == 1, 'the client was not told its realm')
        for name in ('Cache/WDB/creaturecache.wdb', 'Screenshots/shot.jpg', 'Errors/none.txt'):
            require((state / name).is_file(), f'{name} is not in the app')
        view = args.work / 'view'
        require((view / 'StandinExtras.log').is_file() and (view / 'StandinExtras.ini').read_text().startswith('[window]'), 'what a library writes was lost')
        if args.addons: require((view / 'Interface/AddOns/ConsolePort/ConsolePort.toc').is_file(), "the app's AddOns are missing")
        require('== crash' not in (args.work / 'logs/client-report.log').read_text(), 'a crash was reported for a client that closed normally')
    # One that crashes leaves a report and a window that waits; the runner ends it and says why, without names.
    crashed = Client(args, username)
    try:
        require(crashed.wait('picture', lambda: crashed.phase('windows-client-started') and screen.busy(), 300), 'the client drew nothing')
        time.sleep(2); screen.sign_in('crash'); code = crashed.process.wait(timeout=60); time.sleep(0.5)
    finally:
        crashed.end()
    failed = next((event for event in crashed.events if event.get('event') == 'failed'), {})
    require(code == 1 and 'ERROR #132' in failed.get('detail', '') and '02EE4360' in failed['detail'], f'the crash was not understood: {code} {crashed.events[-2:]}')
    report = (args.work / 'logs/client-report.log').read_text()
    require('ILLEGAL_INSTRUCTION' in report and not any(name in report.lower() for name in ('hiddenname', 'somebody', 'somewhere')), f'the report says {report[:800]}')
    require(fingerprint(args.client) == before, "the player's folder changed")
    logs = list((args.work / 'logs').glob('*_d3d9.log'))
    require(logs and 'DXVK: v1.10.3' in logs[0].read_text(errors='replace'), 'Direct3D did not go through the app\'s layer')
    say(passed=True, framesPerRun=[report['frames'] for report in reports], adapter=reports[0]['adapter'])


# ---------------------------------------------------------------- a real client

def changed(before: bytes, after: bytes) -> float:
    """How much of the picture is another one: the share of sampled points whose colour moved clearly."""
    points = range(0, min(len(before), len(after)) - 4, 4 * 97)
    return sum(1 for at in points if any(abs(before[at + part] - after[at + part]) > 24 for part in range(3))) / max(1, len(points))


def processes(name: str) -> list[int]:
    found = []
    for path in Path('/proc').glob('[0-9]*/comm'):
        try:
            if path.read_text().strip().lower() == name: found.append(int(path.parent.name))
        except OSError: pass
    return found


def movie() -> str:
    """The film the client plays now, if any: its files are open only while it plays them."""
    for path in Path('/proc').glob('[0-9]*/fd/*'):
        try: target = os.readlink(path)
        except OSError: continue
        if target.lower().endswith('.avi'): return Path(target).name
    return ''


def memory(name: str) -> dict:
    """The client's memory in MiB: resident now and at most, and its whole address space."""
    for process in processes(name):
        try: text = Path(f'/proc/{process}/status').read_text()
        except OSError: continue
        table = dict(line.split(':', 1) for line in text.splitlines() if ':' in line)
        if 'VmRSS' in table:
            return dict(resident=int(table['VmRSS'].split()[0]) >> 10, most=int(table['VmHWM'].split()[0]) >> 10, addresses=int(table['VmSize'].split()[0]) >> 10,
                        threads=int(table['Threads']))
    return {}


def busiest(name: str, seconds: float = 12) -> dict:
    """What the client's threads take of one processor each: its own thread is what a device's processor must carry."""
    def times():
        found = {}
        for process in processes(name):
            for path in Path(f'/proc/{process}/task').glob('*/stat'):
                try: head, tail = path.read_text().rsplit(')', 1)
                except OSError: continue
                fields = tail.split(); found[path.parent.name] = (head.split('(', 1)[1], int(fields[11]) + int(fields[12]))
        return found
    before, began = times(), time.monotonic(); time.sleep(seconds); after = times(); passed = time.monotonic() - began
    rows = [(round((ticks - before[thread][1]) / os.sysconf('SC_CLK_TCK') / passed * 100), title + ('' if thread not in map(str, processes(name)) else ' (first)'))
            for thread, (title, ticks) in after.items() if thread in before]
    return {f'{title} #{number}': share for number, (share, title) in enumerate(sorted(rows, reverse=True)[:9], 1) if share}


class Understudy:
    """Speaks to the server in a rehearsal, where the stand-in client cannot: the robot player's visit once a password was typed."""

    def __init__(self, intent: dict):
        self.intent, self.thread = intent, None

    def typed(self) -> None:
        if self.thread is None or not self.thread.is_alive():
            self.thread = threading.Thread(target=self.visit, daemon=True); self.thread.start()

    def visit(self) -> None:
        from tools import auth_protocol as auth, robot_player as robot
        time.sleep(10)
        with socket.create_connection(('127.0.0.1', 3724), timeout=30) as logon: _, key = auth.login(logon, self.intent)
        world = robot.World(self.intent['username'], key)
        try:
            world.wait(timeout=15)
            guid = robot.character(world, 'Robotest', create=False); place = robot.enter(world, guid)
            world.wait(timeout=20); robot.move(world, guid, place, seconds=4); world.wait(timeout=45); robot.leave(world)
        finally: world.close()


class Visit:
    """One start of the client: everything a player does, and what screen and server show of it, second by second."""

    def __init__(self, args, screen: Screen, intent: dict, title: str, *, extra=(), environment=None, patience: float, understudy: Understudy | None):
        self.args, self.screen, self.intent, self.title, self.understudy = args, screen, intent, title, understudy
        self.marks, self.pictures, self.spare, self.ending = {}, 0, 0, time.monotonic() + patience
        self.known = self.world().get('login')
        self.scene, self.scene_at, self.scenes = None, time.monotonic(), 0
        say(visit=title, options=list(extra), environment=environment or {})
        self.client = Client(args, intent['username'], extra, environment, f'wine-{title.replace(" ", "-")}.log', self.world().get('realm', ''))

    def mark(self, name: str, **more) -> None:
        if name not in self.marks:
            self.marks[name] = round(time.monotonic() - self.client.began, 1); say(visit=self.title, reached=name, seconds=self.marks[name], **more)

    def world(self) -> dict:
        try: return json.loads((self.args.shared / 'world.json').read_text())
        except (OSError, ValueError): return {}

    def accepted(self) -> bool:
        """The server took a password: it has another session key for the account than before."""
        now = self.world()
        return now.get('login', self.known) != self.known or now.get('sessionOnline') is True

    def picture(self, name: str, spare: bool = False) -> None:
        """Pictures for people; those of waiting only while there are few."""
        if self.pictures >= 48 or spare and self.spare >= 9: return
        self.pictures += 1; self.spare += spare; self.screen.picture(f'{self.title}-{name}'.replace(' ', '-'))

    def look(self) -> bytes:
        """The screen now; a picture that is mostly another one is a new scene, and kept."""
        now = self.screen.display.picture()
        if self.scene is None or changed(self.scene, now) > 0.45:
            self.scene, self.scene_at = now, time.monotonic(); self.scenes += 1
            say(visit=self.title, scene=self.scenes, seconds=round(time.monotonic() - self.client.began, 1)); self.picture(f'scene-{self.scenes}')
        return now

    def alive(self) -> bool: return self.client.process.poll() is None

    def until(self, condition, act, first: float, every: float, limit: float) -> bool:
        """Watch until something is reached; what the player does in the meantime comes first after a while, then now and then."""
        began = time.monotonic(); due, shown, number = began + first, began, 0
        while time.monotonic() < min(began + limit, self.ending):
            if condition(): return True
            if not self.alive(): say(visit=self.title, ended=self.client.events[-1:]); return False
            self.look()
            if time.monotonic() >= due: number += 1; act(number); due = time.monotonic() + every
            if time.monotonic() - shown > 75: shown = time.monotonic(); self.picture('meanwhile', spare=True); say(visit=self.title, memory=memory('wow.exe'), film=movie())
            time.sleep(1.5)
        return condition()

    def start(self) -> bool:
        """Until the client draws. A message box is no picture yet; Return answers it."""
        def answer(number): self.picture('no-picture-yet'); self.screen.display.press(RETURN)
        if not self.until(lambda: self.client.phase('windows-client-started') is not None, lambda number: None, 60, 60, 900): return False
        self.mark('client-started')
        if not self.until(self.screen.busy, answer, 90, 60, 600): return False
        self.mark('first-picture'); self.picture('first')
        return True

    def log_in(self) -> bool:
        seen = set()

        def act(number):
            # A first start plays its films. Escape ends one, but on the login screen it would end the client: once for each film.
            while (film := movie()) and film not in seen:
                seen.add(film); say(visit=self.title, film=film); self.picture('film'); self.screen.display.press(ESCAPE); time.sleep(8); self.look()
            if number == 2 or number > 3: self.screen.display.click(self.screen.display.width // 2, self.screen.display.height - 40)
            self.picture(f'login-{number}')
            # The name is filled in and the cursor stands in the password; the third time both are typed.
            self.screen.sign_in(self.intent['password'], self.intent['username'] if number % 3 == 0 else '')
            if self.understudy: self.understudy.typed()
            say(visit=self.title, typed=number); time.sleep(6); self.picture(f'typed-{number}')
        if not self.until(self.accepted, act, 25, 95, 1200): return False
        self.mark('password-accepted')

        def realm(number):
            # The app names the server's realm; should the client ask all the same, its first row and Okay are where they always are.
            self.picture('realms')
            if number > 1: self.screen.display.click(430, 180); time.sleep(3); self.screen.display.click(747, 569); time.sleep(3); self.picture('realm-chosen')
        if not self.until(lambda: self.world().get('sessionOnline') is True, realm, 40, 45, 600): return False
        self.mark('realm-entered'); return True

    def enter(self) -> bool:
        def choose(number): self.look(); self.picture('characters'); say(visit=self.title, memory=memory('wow.exe')); self.screen.display.press(RETURN)
        if not self.until(lambda: self.world().get('characterOnline') is True, choose, 25, 90, 900): return False
        self.mark('character-entered'); return True

    def place(self) -> list | None: return self.world().get('position')

    def walk(self) -> bool:
        """W until the server has the character somewhere else; the server saves its place every few seconds in this test."""
        origin = self.place(); began = time.monotonic()
        # The world is there when the loading picture went and another one has stood for a while.
        self.until(lambda: time.monotonic() - began > 45 and time.monotonic() - self.scene_at > 20, lambda number: None, 999, 999, 420)
        self.picture('world'); say(visit=self.title, memory=memory('wow.exe'), position=origin)

        def moved() -> bool:
            now = self.place()
            return bool(origin and now) and sum((a - b) ** 2 for a, b in zip(origin, now)) ** 0.5 > 4

        def act(number):
            if number in (3, 5): self.screen.display.press(ESCAPE); time.sleep(2)  # a chat line or a window may hold the keys
            for _ in range(2): self.screen.display.press(ord('w'), hold=2.5)
            time.sleep(2); self.picture(f'walk-{number}')
        if not self.until(moved, act, 0, 25, 420): return False
        self.mark('walked', origin=origin, now=self.place()); return True

    def leave(self) -> dict:
        """Alt+F4, as the app closes a client; forced only when that does not end it."""
        result = dict(visit=self.title, marks=self.marks, memory=memory('wow.exe'))
        try:
            if self.alive():
                self.screen.display.press(ALT, F4); asked = time.monotonic()
                while self.alive() and time.monotonic() - asked < 90: time.sleep(0.5)
                result['closedByAltF4'] = not self.alive(); result['closeSeconds'] = round(time.monotonic() - asked, 1)
                if self.alive(): self.picture('does-not-close')
        finally:
            result['exit'] = self.client.end()
        time.sleep(1)
        # What the client wrote about itself, for people; the account's name is nobody's business.
        state, name = self.args.work / 'state', self.title.replace(' ', '-')
        for path, limit in [(state / 'WTF/Config.wtf', 20000), *((path, 30000) for path in sorted((state / 'Logs').glob('*.log')))]:
            if path.is_file():
                text = path.read_text(errors='replace')[:limit]
                (self.args.output / f'client-{name}-{path.name}.txt').write_text('\n'.join(line for line in text.splitlines() if 'accountname' not in line.lower()) + '\n')
        result['events'] = [event for event in self.client.events if event.get('phase') == 'windows-client-exited' or event.get('event') == 'failed']
        for log in sorted((self.args.work / 'state/Errors').glob('*.txt'), key=lambda path: path.stat().st_mtime):
            target = self.args.output / f'crash-{log.name.replace(" ", "_")}'
            if not target.exists(): target.write_bytes(log.read_bytes()[:200000]); result.setdefault('crashReports', []).append(target.name)
        say(result=result); return result


def without_film(args) -> None:
    """The player's setting that a client writes after its first films; the runner keeps it."""
    path = args.work / 'state/WTF/Config.wtf'
    lines = [line for line in path.read_text(errors='replace').splitlines() if 'set movie ' not in line.lower()] if path.is_file() else []
    path.parent.mkdir(parents=True, exist_ok=True); path.write_text('\r\n'.join([*lines, 'SET movie "0"']) + '\r\n', newline='')


# Only when the client does not get into the world as the app starts it: what else it may need. For learning, not for the app.
# Title, whether the app's AddOns are there, other options, other values in the client's environment.
OTHER_WAYS = (
    ('no film', True, [], None),
    ('wine says more', True, [], {'WINEDEBUG': '+timestamp,+pid,err+all,fixme+all,+loaddll,+seh'}),
    ('no addons', False, [], None),
    ('careful translation', True, [], {'FEX_TSOENABLED': '1', 'FEX_VECTORTSOENABLED': '1', 'FEX_MEMCPYSETTSOENABLED': '1', 'FEX_MULTIBLOCK': '0',
                                       'FEX_X87REDUCEDPRECISION': '0', 'FEX_SMCCHECKS': 'full'}),
    ('wine draws', True, [], {'WINEDLLOVERRIDES': 'winemenubuilder,mshtml,mscoree=;winepulse.drv=;d3d9=b'}),
    ('opengl', True, ['--argument=-opengl'], None),
)


def play(args, screen: Screen) -> None:
    intent = json.loads((args.shared / 'account.json').read_text())
    understudy = Understudy(intent) if args.rehearse else None
    addons = [option for name in sorted(path.name for path in args.addons.iterdir() if path.is_dir()) for option in ('--addon', name)] if args.addons else []
    as_the_app = ['--addons', str(args.addons), *addons] if args.addons else []
    results, walked = [], False
    say(processors=os.cpu_count(), memory=Path('/proc/meminfo').read_text().split('\n')[0].split()[1], addons=addons[1::2])

    def visit(title, *, extra=as_the_app, environment=None, patience, stay=0.0, look_around=False) -> dict:
        # The server lets go of the last visit's character before the next one begins.
        limit = time.monotonic() + 180
        while time.monotonic() < limit:
            state = json.loads((args.shared / 'world.json').read_text())
            if not state['sessionOnline'] and not state['characterOnline']: break
            time.sleep(2)
        row = Visit(args, screen, intent, title, extra=extra, environment=environment, patience=patience, understudy=understudy)
        try:
            if row.start() and row.log_in() and row.enter() and row.walk():
                say(visit=title, busiest=busiest('wow.exe')); row.picture('walked')
                if look_around:
                    for key in 'cmb': screen.display.press(ord(key)); time.sleep(8); row.picture(f'key-{key}'); screen.display.press(ord(key)); time.sleep(3)
                if stay:
                    # A server throws a client out that does not answer its questions; it asks from half a minute on.
                    entered = time.monotonic()

                    def step(number): screen.display.press(ord('w' if number % 2 else 's'), hold=1.5)
                    stayed = not row.until(lambda: row.world().get('characterOnline') is not True, step, 20, 40, stay) and row.alive()
                    say(visit=title, stayed=stayed, seconds=round(time.monotonic() - entered)); row.marks['stayed'] = stayed; row.picture('stayed')
        except Exception as error:  # noqa: BLE001 - what one start shows must not cost the next one
            say(visit=title, error=f'{type(error).__name__}: {error}'[:400])
        result = row.leave(); results.append(result); time.sleep(6)
        return result
    first, way = visit('first', patience=args.patience, look_around=True), (as_the_app, None)
    if 'character-entered' not in first['marks']:
        limit, way = time.monotonic() + args.learning, None
        for title, addons_too, options, environment in OTHER_WAYS:
            if time.monotonic() > limit: break
            without_film(args); other = [*(as_the_app if addons_too else []), *options]
            row = visit(title, extra=other, environment=environment, patience=min(args.patience / 2, 1200), look_around=True)
            if 'character-entered' in row['marks']: way = (other, environment); break
    if way is not None:
        second = visit('second', extra=way[0], environment=way[1], patience=args.patience, stay=args.stay)
        walked = all('walked' in row['marks'] for row in (first, second))
    say(visits=[dict(visit=row['visit'], marks=row['marks'], exit=row['exit'], closed=row.get('closedByAltF4'), crashes=row.get('crashReports', [])) for row in results])
    (args.shared / 'stop').write_text('done')
    require(walked, 'the client did not play twice as the app starts it')
    say(passed=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('mode', choices=('standin', 'play'))
    parser.add_argument('--client', type=Path, required=True); parser.add_argument('--work', type=Path, required=True)
    parser.add_argument('--layers', type=Path, required=True); parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--shared', type=Path); parser.add_argument('--addons', type=Path); parser.add_argument('--screen', default='1280x720')
    parser.add_argument('--patience', type=float, default=2700, help='seconds one start of a real client may take')
    parser.add_argument('--learning', type=float, default=2400, help='seconds for other ways to run a client that does not get into the world')
    parser.add_argument('--stay', type=float, default=420, help='seconds the second visit stays in the world')
    parser.add_argument('--rehearse', action='store_true', help='the stand-in instead of a real client, the robot player beside it')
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
