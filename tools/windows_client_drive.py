#!/usr/bin/env python3
"""Play with a real 32-bit Wow.exe through the app's own runner, in the app's Wine filesystem.

Starts a display like the app's, runs runtime/windows_client.py on the client folder exactly as the app
does, and then does what a player does: waits for the login screen, types the password, chooses the
character, walks, leaves. The server side of the test (tools/server_robot_test.py --serve) says from the
database what the client really reached; pictures are kept for people. Prints JSON lines, never the
password.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import rfb  # noqa: E402

RETURN, ESCAPE, ALT, F4 = 0xFF0D, 0xFF1B, 0xFFE9, 0xFFC1


def say(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--client', type=Path, required=True); parser.add_argument('--work', type=Path, required=True)
    parser.add_argument('--layers', type=Path, required=True); parser.add_argument('--shared', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True); parser.add_argument('--screen', default='800x600')
    parser.add_argument('--login-timeout', type=float, default=900); parser.add_argument('--world-timeout', type=float, default=1500)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True); args.work.mkdir(parents=True, exist_ok=True)
    intent = json.loads((args.shared / 'account.json').read_text())
    os.environ |= {'DISPLAY': ':8', 'HOME': '/tmp/home', 'PATH': '/opt/wine/bin:/usr/bin:/bin', 'LANG': 'C.UTF-8', 'WINEESYNC': '0', 'WINEFSYNC': '0',
                   'WINEDEBUG': '-all,err+all', 'WINE_ANDROID_PRIVATE_PE_COPY': '1', 'VK_ICD_FILENAMES': '/usr/share/vulkan/icd.d/lvp_icd.aarch64.json'}
    Path('/tmp/home').mkdir(exist_ok=True)
    display_log = (args.output / 'display.log').open('wb')
    server = subprocess.Popen(['/usr/bin/Xtigervnc', ':8', '-geometry', args.screen, '-depth', '24', '-rfbport', '5908', '-localhost', '-SecurityTypes', 'None',
                               '-nolisten', 'tcp', '-ac', '-noreset'], stdout=display_log, stderr=subprocess.STDOUT)
    for _ in range(100):
        try: display = rfb.Display(5908); break
        except OSError: time.sleep(0.2)
    else: raise SystemExit('the display did not start')
    say(display=[display.width, display.height])
    errors = (args.output / 'wine.log').open('wb')
    helper = subprocess.Popen(['/usr/bin/python3', '-B', '-s', '-E', str(Path(__file__).resolve().parents[1] / 'runtime/windows_client.py'),
                               '--client', str(args.client), '--work', str(args.work), '--layers', str(args.layers), '--account', intent['username'],
                               '--screen', args.screen, '--frame-cap', '30'], stdout=subprocess.PIPE, stderr=errors, text=True)
    events = []

    def follow():
        for line in helper.stdout:
            events.append(json.loads(line)); say(client=events[-1])
    threading.Thread(target=follow, daemon=True).start()
    started, pictures = time.monotonic(), 0

    def picture(name: str) -> None:
        nonlocal pictures
        pictures += 1; (args.output / f'{pictures:02d}-{name}.png').write_bytes(display.png())

    def world() -> dict:
        try: return json.loads((args.shared / 'world.json').read_text())
        except (OSError, ValueError): return {}

    def busy() -> bool:
        """Whether the picture is more than one flat colour."""
        return len(set(display.picture()[::4001])) > 24

    def wait(what: str, condition, timeout: float, every=None, interval: float = 5) -> bool:
        limit, last = time.monotonic() + timeout, 0.0
        while time.monotonic() < limit:
            if helper.poll() is not None: raise SystemExit(f'the client ended while waiting for {what}: {events[-1:]}')
            if condition(): say(reached=what, seconds=round(time.monotonic() - started)); return True
            if every and time.monotonic() - last > 60: last = time.monotonic(); every()
            time.sleep(interval)
        return False
    try:
        if not wait('client-started', lambda: any(event.get('phase') == 'windows-client-started' for event in events), 900):
            raise SystemExit('the client was not started')
        if not wait('first-picture', busy, args.login_timeout): raise SystemExit('the client drew nothing')
        picture('first')
        # The login screen keeps animating; give it time, then type. The account name is filled in and the
        # password field has the focus, as the app relies on. Try again while the server saw no login.
        attempts = 0

        def sign_in():
            nonlocal attempts
            attempts += 1; picture(f'before-login-{attempts}')
            for _ in range(24): display.press(0xFF08)
            display.type(intent['password'].lower()); display.press(RETURN)
        time.sleep(30)
        if not wait('logged-in', lambda: world().get('sessionOnline') is True, args.login_timeout, every=sign_in):
            picture('no-login'); raise SystemExit('the server saw no login')
        time.sleep(30); picture('characters')

        def choose(): display.press(RETURN); picture('entering')
        if not wait('in-world', lambda: world().get('characterOnline') is True, args.world_timeout, every=choose):
            picture('no-world'); raise SystemExit('the character never entered the world')
        time.sleep(60); picture('world')
        for _ in range(6): display.press(ord('w'), hold=2.0)
        time.sleep(10); picture('walked')
        display.press(ALT, F4)
        wait('client-closed', lambda: helper.poll() is not None, 90, interval=1) if helper.poll() is None else None
    except SystemExit as failed:
        say(failed=str(failed)); picture('failed') if server.poll() is None else None
        return 1
    finally:
        if helper.poll() is None:
            helper.terminate()
            try: helper.wait(timeout=40)
            except subprocess.TimeoutExpired: helper.kill()
        say(clientExit=helper.returncode)
        (args.shared / 'stop').write_text('done')
        display.close(); server.terminate()
        for log in (args.work / 'logs').glob('*'):
            (args.output / log.name).write_bytes(log.read_bytes()[-200000:])
        for log in sorted((args.work / 'state/Errors').glob('*.txt'))[-2:]:
            (args.output / ('crash-' + log.name.replace(' ', '_'))).write_bytes(log.read_bytes()[:60000])
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
