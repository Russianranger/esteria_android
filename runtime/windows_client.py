#!/usr/bin/env python3
"""Run a server's own 32-bit Windows client (its Wow.exe) from the player's linked client folder.

Runs inside the app's Wine filesystem. The folder is only read: the client starts in a view of its
own, a folder of links to the client's files, with everything a client writes (WTF, Cache, Logs,
Errors, Screenshots, and any file it creates beside itself) kept in the app. In the view the realm
list names this device, and the app's AddOns stand beside the folder's own (a ConsolePort the folder
already has wins). Wine's x86 programs run through the packaged FEX translators and draw through DXVK,
which is installed into a Wine prefix used for nothing else; both are set up once and checked by a
marker, and an interrupted setup starts over, because the prefix holds nothing of the player's.

The client, its libraries and its helper programs run exactly as they are in the folder. The player
logs in: the account name is filled in and the server's one realm chosen, the password is typed through
the app's keyboard input. This program never receives it. A client that writes a crash report is over,
whatever windows it still shows: it is ended, and the report's facts, without names, go into
logs/client-report.log with what the client wrote about its connection, picture and sound.
Ends with 0 when the client closed normally, with 137 when it was killed from outside, else with 1 and the reason.

One JSON object per line on stdout; Wine's own messages go to stderr.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import time

FORMAT = 1
WINE, WINESERVER = Path('/opt/wine/bin/wine'), Path('/opt/wine/bin/wineserver')
TRANSLATORS = Path('/opt/wine/lib/wine/aarch64-windows')
TRANSLATOR_KEYS = (('x86', 'libwow64fex.dll'), ('amd64', 'libarm64ecfex.dll'))
STATE = ('WTF', 'Cache', 'Logs', 'Errors', 'Screenshots')
LOCALES = ('deDE', 'enGB', 'enUS', 'esES', 'frFR', 'koKR', 'zhCN', 'zhTW', 'enCN', 'enTW', 'esMX', 'ruRU')
REALM_FILES = ('realmlist.wtf', 'realmlistbn.wtf')
REALM_LIST = 'set realmlist 127.0.0.1\r\n'
SETTINGS_FILE = re.compile(r'.*\.(ini|cfg|conf|json|xml|yaml|yml|toml|txt)', re.I)
MAX_ENTRIES, MAX_SETTINGS_FILE = 8192, 1 << 20
SMALL_TREE_FILES, SMALL_TREE_BYTES = 500, 32 << 20
REPORT = 'client-report.log'
CLIENT_LOGS = (('connection', 'connection.log', 6000), ('picture', 'gx.log', 6000), ('sound', 'SESound.log', 4000))
CRITICAL = 'This application has encountered a critical error'
# Lines of a crash report that say who plays, and where on which machine.
PERSONAL = re.compile(r'\s*(?:SET\s+(?:accountName|accountList|realmName)\b|(?:User|Computer|Realm|Account|Character|Local Player|Player|Target|Pet|Guild|'
                      r'Current Object)\b[^:]*:)', re.I)
VIEW_RECORD = '.azm-view.json'
PREFIX_MARKER = '.azm-windows-prefix.json'
OVERRIDES = 'winemenubuilder,mshtml,mscoree=;winepulse.drv=;d3d9=n,b'


class ClientError(RuntimeError):
    pass


def require(condition, reason):
    if not condition:
        raise ClientError(reason)


def emit(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def entries(folder: Path) -> dict[str, Path]:
    """A folder's entries by lower-case name; two names that differ only in case cannot both be Windows files."""
    found = {}
    for path in sorted(folder.iterdir()):
        require(len(found) < MAX_ENTRIES, f'{folder.name} holds too many files')
        key = path.name.lower()
        require(key not in found, f'two files differ only in case: {path.name}')
        found[key] = path
    return found


def digest(path: Path) -> str:
    result = hashlib.sha256()
    with path.open('rb') as stream:
        while block := stream.read(1 << 20):
            result.update(block)
    return result.hexdigest()


def executable_kind(path: Path) -> str:
    """The client must be a 32-bit x86 Windows program; anything else is another kind of client."""
    with path.open('rb') as stream:
        head = stream.read(64)
        require(len(head) == 64 and head[:2] == b'MZ', f'{path.name} is not a Windows program')
        stream.seek(int.from_bytes(head[60:64], 'little')); header = stream.read(6)
    require(header[:4] == b'PE\0\0', f'{path.name} is not a Windows program')
    machine = int.from_bytes(header[4:6], 'little')
    require(machine == 0x14C, f'{path.name} is not a 32-bit x86 client (machine 0x{machine:04x})')
    return 'x86'


# ---------------------------------------------------------------- the view

class View:
    """A persistent folder of links the client starts in. Links are made anew at every start, so they
    always follow the folder; files the client itself wrote beside them stay."""

    def __init__(self, client: Path, work: Path, addons: Path | None, bundled: list[str]):
        self.client, self.root, self.state = client, work / 'view', work / 'state'
        self.addons, self.bundled = addons, bundled
        self.record_path, self.links, self.copied, self.left_out = work / VIEW_RECORD, 0, {}, []

    def prepare(self) -> dict:
        previous = {}
        if self.record_path.is_file():
            try:
                previous = json.loads(self.record_path.read_text()).get('copied', {})
            except (ValueError, AttributeError):
                previous = {}
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.clear(self.root)
        for name in STATE:
            (self.state / name).mkdir(mode=0o700, parents=True, exist_ok=True)
        top = entries(self.client)
        require('data' in top and top['data'].is_dir(), 'the client folder has no Data folder')
        for key, path in top.items():
            if key in {name.lower() for name in STATE} or key in REALM_FILES:
                continue
            if path.is_dir():
                if key == 'data': self.data(path)
                elif key == 'interface': self.interface(path)
                elif self.small(path): self.copy_tree(path, previous)
                else: self.link(self.root / path.name, path)
            elif SETTINGS_FILE.fullmatch(path.name) and path.stat().st_size <= MAX_SETTINGS_FILE:
                self.copy(path, path.name, previous)
            else:
                self.link(self.root / path.name, path)
        if self.addons is not None and not (self.root / 'Interface').exists():
            self.interface(None)
        for name in STATE:
            self.link(self.root / name, self.state / name)
        for name in REALM_FILES:
            (self.root / name).write_text(REALM_LIST, newline='')
        temporary = self.record_path.with_suffix('.new')
        temporary.write_text(json.dumps(dict(formatVersion=FORMAT, copied=self.copied), sort_keys=True)); os.replace(temporary, self.record_path)
        return dict(links=self.links, copied=len(self.copied), addOnsLeftOut=self.left_out)

    def clear(self, folder: Path) -> None:
        """Remove last start's links and the folders that held only links; real files stay."""
        for path in sorted(folder.iterdir()):
            if path.is_symlink():
                path.unlink()
            elif path.is_dir():
                self.clear(path)
                if not any(path.iterdir()):
                    path.rmdir()

    def link(self, name: Path, target: Path) -> None:
        self.links += 1
        require(self.links <= MAX_ENTRIES, 'the client folder needs too many links')
        if name.is_symlink() or name.is_file():
            name.unlink()  # a leftover the client made where the folder now has a file of its own
        name.symlink_to(target)

    def data(self, source: Path) -> None:
        """Data is a folder of links one level deep, and so is each language folder: their realm lists are ours."""
        target = self.root / 'Data'; target.mkdir(mode=0o700, exist_ok=True)
        for key, path in entries(source).items():
            if key in REALM_FILES:
                continue
            if path.is_dir() and key in {locale.lower() for locale in LOCALES}:
                language = target / path.name; language.mkdir(mode=0o700, exist_ok=True)
                for inner, file in entries(path).items():
                    if inner not in REALM_FILES:
                        self.link(language / file.name, file)
                for name in REALM_FILES:
                    (language / name).write_text(REALM_LIST, newline='')
            else:
                self.link(target / path.name, path)

    def interface(self, source: Path | None) -> None:
        target = self.root / 'Interface'; (target / 'AddOns').mkdir(mode=0o700, parents=True, exist_ok=True)
        own = set()
        for key, path in (entries(source).items() if source is not None else ()):
            if key == 'addons' and path.is_dir():
                for name, addon in entries(path).items():
                    own.add('consoleport' if name.startswith('consoleport') else name)
                    self.link(target / 'AddOns' / addon.name, addon)
            else:
                self.link(target / path.name, path)
        for name in self.bundled if self.addons is not None else ():
            # The folder's own AddOn wins; ConsolePort's modules belong together.
            if ('consoleport' if name.lower().startswith('consoleport') else name.lower()) in own:
                self.left_out.append(name); continue
            self.link(target / 'AddOns' / name, self.addons / name)

    @staticmethod
    def small(folder: Path) -> bool:
        files = size = 0
        for top, names, found in os.walk(folder):
            for name in found:
                info = os.stat(os.path.join(top, name), follow_symlinks=False)
                files += 1; size += info.st_size
                if files > SMALL_TREE_FILES or size > SMALL_TREE_BYTES or not stat.S_ISREG(info.st_mode):
                    return False
        return True

    def copy(self, source: Path, name: str, previous: dict) -> None:
        """A small file the client or a helper program may rewrite: its own copy, taken again only when the folder's changed."""
        info = source.stat(); identity = [info.st_size, info.st_mtime_ns]
        target = self.root / name; self.copied[name] = identity
        if target.is_file() and not target.is_symlink() and previous.get(name) == identity:
            return
        target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        temporary = target.with_name('.' + target.name + '.new')
        shutil.copyfile(source, temporary); os.replace(temporary, target)

    def copy_tree(self, source: Path, previous: dict) -> None:
        for top, _, found in os.walk(source):
            relative = Path(top).relative_to(self.client)
            (self.root / relative).mkdir(mode=0o700, parents=True, exist_ok=True)
            for name in found:
                self.copy(Path(top) / name, (relative / name).as_posix(), previous)


# ---------------------------------------------------------------- settings

def configure(state: Path, *, account: str, locale: str, screen: str, frame_cap: int, realm: str = '') -> None:
    """Config.wtf: what this device needs is set at every start; every other setting is the player's."""
    path = state / 'WTF/Config.wtf'
    lines = path.read_text(encoding='utf-8', errors='replace').splitlines() if path.is_file() else []
    first = not lines
    managed = {'realmList': '127.0.0.1', 'locale': locale, 'gxResolution': screen, 'gxWindow': '1', 'gxMaximize': '1', 'gxApi': 'D3D9',
               'readTOS': '1', 'readEULA': '1', 'readTerminationWithoutNotice': '1'}
    if account:
        managed['accountName'] = account
    if realm:
        # Without the name of a realm a client asks for one, in a list of one, before it shows the characters.
        managed['realmName'] = realm
    if frame_cap:
        managed |= {'maxFPS': str(frame_cap), 'maxFPSBk': str(frame_cap)}
    if first:
        # A first start would otherwise detect a desktop's quality for the translated client.
        managed |= {'hwDetect': '0', 'gxVSync': '0', 'gxMultisample': '1', 'shadowLevel': '1', 'extShadowQuality': '0', 'projectedTextures': '0',
                    'farclip': '350', 'environmentDetail': '0.5', 'groundEffectDensity': '16', 'weatherDensity': '1', 'Sound_NumChannels': '32'}
    kept = []
    for line in lines:
        found = re.fullmatch(r'\s*SET\s+(\S+)\s+"?.*', line, re.I)
        if found is None or found[1].lower() not in {name.lower() for name in managed}:
            kept.append(line)
    text = '\r\n'.join(kept + [f'SET {name} "{value}"' for name, value in managed.items()]) + '\r\n'
    temporary = path.with_name('.Config.wtf.new'); temporary.write_text(text, encoding='utf-8', newline=''); os.replace(temporary, path)


# ---------------------------------------------------------------- the prefix

def run_wine(arguments: list, environment: dict, timeout: float) -> int:
    with subprocess.Popen([str(WINE), *map(str, arguments)], env=environment, stdin=subprocess.DEVNULL, stdout=sys.stderr) as process:
        try:
            return process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            process.kill(); raise ClientError(f'Wine did not finish {arguments[0]} in time')


def wait_for_server(environment: dict, timeout: float) -> bool:
    try:
        return subprocess.run([str(WINESERVER), '-w'], env=environment, timeout=timeout, stdin=subprocess.DEVNULL, stdout=sys.stderr).returncode == 0
    except subprocess.TimeoutExpired:
        return False


def stop_server(environment: dict) -> None:
    subprocess.run([str(WINESERVER), '-k'], env=environment, stdin=subprocess.DEVNULL, stdout=sys.stderr, timeout=30)


def prepare_prefix(prefix: Path, layers: Path, environment: dict) -> dict:
    """A 64-bit prefix whose x86 programs use FEX and whose Direct3D 9 is DXVK."""
    wanted = dict(formatVersion=FORMAT, translators={name: digest(TRANSLATORS / name) for _, name in TRANSLATOR_KEYS},
                  layers={name: digest(layers / name / 'd3d9.dll') for name in ('x32', 'x64')},
                  wine=digest(WINE.resolve()))
    marker = prefix / PREFIX_MARKER
    if marker.is_file():
        try:
            if json.loads(marker.read_text()) == wanted:
                return dict(operation='reused')
        except ValueError:
            pass
    if prefix.exists():
        shutil.rmtree(prefix)
    emit(event='phase', phase='windows-prefix')
    began = time.monotonic(); prefix.mkdir(mode=0o700, parents=True)
    require(run_wine(['wineboot.exe', '-u'], environment, 900) == 0, 'Wine could not set up its prefix for Windows clients')
    windows = prefix / 'drive_c/windows'
    for architecture, name in TRANSLATOR_KEYS:
        shutil.copyfile(TRANSLATORS / name, windows / 'system32' / name)
        require(run_wine(['reg.exe', 'add', 'HKLM\\Software\\Microsoft\\Wow64\\' + architecture, '/ve', '/d', name, '/f'], environment, 120) == 0,
                'Wine did not take the x86 translator')
    for layer, folder in (('x32', 'syswow64'), ('x64', 'system32')):
        target = windows / folder / 'd3d9.dll'
        require(target.parent.is_dir(), 'the Wine prefix has no 32-bit system folder')
        target.unlink(missing_ok=True); shutil.copyfile(layers / layer / 'd3d9.dll', target)
    require(wait_for_server(environment, 120), 'Wine did not finish setting up its prefix')
    # An interrupted or short setup leaves a prefix that starts 64-bit programs only; it is made again next time.
    for folder in ('syswow64', 'system32'):
        require(all((windows / folder / name).is_file() for name in ('ntdll.dll', 'kernel32.dll', 'user32.dll')),
                'Wine did not finish its own system files (' + folder + ')')
    marker.write_text(json.dumps(wanted, sort_keys=True))
    return dict(operation='created', seconds=round(time.monotonic() - began, 1))


# ---------------------------------------------------------------- what a client says about its end

def crash_reports(state: Path, known=()) -> dict[str, int]:
    """The client's crash reports by name, with their size; those already known are not read again."""
    found = {}
    for path in (state / 'Errors').glob('*.txt'):
        if path.name in known:
            continue
        try:
            with path.open(encoding='utf-8', errors='replace') as stream:
                if CRITICAL in stream.read(4096):
                    found[path.name] = path.stat().st_size
        except OSError:
            continue
    return found


def crash_reason(text: str) -> str:
    """The report's own two lines: which error, and what happened where or what the client could not do."""
    error = re.search(r'^\s*(ERROR #\d+ [^\r\n]{0,80})', text, re.M)
    what = re.search(r'^\s*Exception:\s*([^\r\n]{1,120})', text, re.M) or re.search(r'^\s*Program:[^\n]*\n\s*(?!WoWBuild|Settings)(\w[^\r\n]{1,120})', text, re.M)
    return ', '.join(' '.join(found[1].split()) for found in (error, what) if found) or 'no reason given'


def without_names(text: str, account: str) -> str:
    """A crash report's facts: no line that names the player, and the names it gave taken out of the others."""
    names = [found[1] for found in re.finditer(r'^\s*(?:Local )?Player:\s*([^\s,]+)', text, re.M | re.I)] + ([account] if account else [])
    for name in names:
        text = re.sub(re.escape(name), '[name]', text, flags=re.I)
    return '\n'.join(line for line in text.splitlines() if not PERSONAL.match(line))


def shortened(path: Path, limit: int) -> str:
    text = path.read_text(encoding='utf-8', errors='replace').replace('\r', '')
    return text if len(text) <= limit else text[:limit // 2] + '\n[...]\n' + text[-limit // 2:]


def write_report(work: Path, state: Path, account: str, crash: str) -> None:
    """One small file for a support bundle: the crash of this start, if there was one, and what the client and Direct3D logged."""
    parts = []
    if crash:
        parts.append('== crash\n' + without_names((state / 'Errors' / crash).read_text(encoding='utf-8', errors='replace')[:200000], account)[:30000])
    layer = max((work / 'logs').glob('*_d3d9.log'), key=lambda path: path.stat().st_mtime, default=None)
    for title, path, limit in [(title, state / 'Logs' / name, limit) for title, name, limit in CLIENT_LOGS] + [('direct3d', layer, 6000)]:
        if path is not None and path.is_file():
            parts.append(f'== {title}\n' + shortened(path, limit))
    text = '\n'.join(parts) + '\n'
    (work / 'logs' / REPORT).write_text(re.sub(re.escape(account), '[name]', text, flags=re.I) if account else text, encoding='utf-8')


# ---------------------------------------------------------------- the client

def windows_path(path: Path) -> str:
    return 'Z:' + str(path).replace('/', '\\')


def client_environment(work: Path) -> dict:
    environment = dict(os.environ)
    logs = work / 'logs'; cache = work / 'dxvk-cache'
    for folder in (logs, cache):
        folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    environment |= {'WINEPREFIX': str(work / 'prefix'), 'WINEARCH': 'win64', 'WINEDLLOVERRIDES': OVERRIDES,
                    # Without it the client's x87 math (its camera and terrain code) is about a hundred times slower.
                    'FEX_X87REDUCEDPRECISION': '1', 'FEX_DISABLETELEMETRY': '1',
                    'DXVK_LOG_PATH': str(logs), 'DXVK_STATE_CACHE_PATH': str(cache), 'DXVK_HUD': environment.get('DXVK_HUD', '')}
    return environment


def run(arguments) -> int:
    client, work = arguments.client, arguments.work
    require(client.is_dir(), 'the client folder is not there')
    executable = entries(client).get(arguments.executable.lower())
    require(executable is not None and executable.is_file(), f'the client folder has no {arguments.executable}')
    executable_kind(executable)
    if arguments.executable_sha256:
        require(digest(executable) == arguments.executable_sha256, f'{executable.name} changed since it was confirmed')
    work.mkdir(mode=0o700, parents=True, exist_ok=True)
    began = time.monotonic()
    view = View(client, work, arguments.addons, arguments.addon)
    emit(event='phase', phase='windows-view', seconds=round(time.monotonic() - began, 1), **view.prepare())
    configure(view.state, account=arguments.account, locale=arguments.locale, screen=arguments.screen, frame_cap=arguments.frame_cap,
              realm=arguments.realm_name)
    environment = client_environment(work)
    emit(event='phase', phase='windows-prefix-ready', **prepare_prefix(work / 'prefix', arguments.layers, environment))
    if arguments.prepare_only:
        return 0
    (work / 'logs' / REPORT).unlink(missing_ok=True)
    earlier = crash_reports(view.state)
    process = subprocess.Popen([str(WINE), windows_path(view.root / executable.name), *arguments.argument], cwd=view.root, env=environment,
                               stdin=subprocess.DEVNULL, stdout=sys.stderr)
    stopping = [False]

    def stop(*_):
        stopping[0] = True
    for signum in (signal.SIGTERM, signal.SIGINT):
        signal.signal(signum, stop)
    emit(event='phase', phase='windows-client-started', executable=executable.name)
    started, looked, crash, size = time.monotonic(), time.monotonic(), '', -1
    while process.poll() is None and not stopping[0]:
        time.sleep(0.2)
        if time.monotonic() - looked < 2:
            continue
        looked = time.monotonic(); new = crash_reports(view.state, earlier)
        if new:
            # Written completely before the client's windows about it come up; the same size twice says so.
            if crash in new and new[crash] == size:
                break
            crash = max(new); size = new[crash]
    by_itself = process.poll() is not None
    if not by_itself:
        stop_server(environment)
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill(); process.wait(timeout=5)
    # Helper programs the client started end with it; Wine's own processes follow.
    if not wait_for_server(environment, 8):
        stop_server(environment)
    crash = max(crash_reports(view.state, earlier), default='')
    try:
        write_report(work, view.state, arguments.account, crash)
    except OSError as error:
        print(f'the client\'s report was not written: {error}', file=sys.stderr)
    emit(event='phase', phase='windows-client-exited', exitCode=process.returncode, stopped=stopping[0], crashed=bool(crash), seconds=round(time.monotonic() - started))
    if crash:
        text = (view.state / 'Errors' / crash).read_text(encoding='utf-8', errors='replace')[:20000]
        emit(event='failed', reason='client-crashed', detail=f'it crashed ({crash_reason(text)})')
        return 1
    if by_itself and process.returncode == -signal.SIGKILL:
        # Android takes the largest process first when memory runs short, and the app knows that by this number.
        return 128 + signal.SIGKILL
    if by_itself and process.returncode:
        emit(event='failed', reason='client-ended', detail=f'it ended by itself after {round(time.monotonic() - started)} s (exit code {process.returncode})')
    return 0 if process.returncode == 0 else 143 if stopping[0] else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--client', type=Path, required=True, help="the linked client folder")
    parser.add_argument('--executable', default='Wow.exe'); parser.add_argument('--executable-sha256', default='')
    parser.add_argument('--work', type=Path, required=True); parser.add_argument('--layers', type=Path, required=True)
    parser.add_argument('--addons', type=Path); parser.add_argument('--addon', action='append', default=[])
    parser.add_argument('--account', default=''); parser.add_argument('--realm-name', default='', help="the server's one realm")
    parser.add_argument('--locale', default='enUS', choices=LOCALES)
    parser.add_argument('--screen', default='1280x720'); parser.add_argument('--frame-cap', type=int, default=0)
    parser.add_argument('--argument', action='append', default=[]); parser.add_argument('--prepare-only', action='store_true')
    arguments = parser.parse_args()
    try:
        require(re.fullmatch('[A-Za-z0-9]{0,32}', arguments.account) and len(arguments.realm_name) <= 64 and arguments.realm_name.isprintable() and
                not set(arguments.realm_name) & set('"\\\\') and re.fullmatch(r'[0-9]{3,5}x[0-9]{3,5}', arguments.screen) and
                0 <= arguments.frame_cap <= 1000 and re.fullmatch(r'[A-Za-z0-9_.()\- ]{1,64}\.exe', arguments.executable, re.I) and
                all(re.fullmatch('[A-Za-z0-9_]{1,64}', name) for name in arguments.addon), 'invalid launch options')
        return run(arguments)
    except (ClientError, OSError, subprocess.SubprocessError) as error:
        emit(event='failed', reason=type(error).__name__, detail=str(error)[:1000])
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
