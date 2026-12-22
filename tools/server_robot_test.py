#!/usr/bin/env python3
"""Play on a server recipe from nothing: the app's own helpers, a real database, a scripted player.

Runs inside the app's Ubuntu server runtime (the exact archive the APK carries) on native ARM64. It
stands in for the Android side only: it issues the same helper command lines, in the same order, that
EsteriaServer.java issues, and tools/robot_player.py is the player. A scenario is a list of releases
(programs, content and revision); each one after the first is a server update under the characters of
the one before.

For every release: database (first setup or update behind the undo copy), world data (composed, or
refreshed for the new revision), both servers, the player's visit, a clean stop. The player must stand
where it was left, after a restart and after every update. At the end a backup is made, the character
is changed, the backup is restored, and the player visits once more.

Prints JSON lines; never credentials.
"""
from __future__ import annotations

import argparse
import contextlib
import copy
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import struct
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from runtime import mysql_bootstrap as db, server_recipe as recipes  # noqa: E402
from tools import robot_player as robot  # noqa: E402

WORK, STATE = Path('/work'), Path('/work/state')
WORLD = Path('/esteria-world')
HELPERS = ROOT / 'runtime'
PYTHON = ['/usr/bin/python3', '-B', '-s', '-E']
NAME = 'Robotest'
WARDEN_PATIENCE = 20


def say(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def link(name: str, target: Path) -> None:
    """The app mounts the active release at a fixed path; here that path is a link."""
    path = Path(name)
    if path.is_symlink():
        path.unlink()
    path.symlink_to(target)


class Release:
    def __init__(self, text: str):
        fields = dict(part.split('=', 1) for part in text.split(','))
        self.programs, self.content, self.revision = Path(fields['programs']), Path(fields['content']), fields['revision']


class Device:
    def __init__(self, recipe: str, version: str, arguments):
        self.recipe = recipes.Recipe.load(Path(recipe)) if recipe.endswith('.json') else recipes.repository_recipe(recipe)
        # A server that asks a client to prove itself (Warden) waits ten minutes for the answer; in this test WARDEN_PATIENCE
        # seconds, so that the first visit shows whether the app's servers let a client without an answer stay.
        document = copy.deepcopy(self.recipe.document); document['configuration'].setdefault('environment', {}).setdefault(
            'AC_WARDEN_CLIENT_RESPONSE_DELAY', str(WARDEN_PATIENCE))
        self.recipe = recipes.Recipe(document)
        self.version, self.arguments = version, arguments
        self.release, self.report = None, dict(recipe=self.recipe.id, releases=[])
        for folder in ('mysql-sessions', 'setup-results', 'state'):
            (WORK / folder).mkdir(mode=0o700, parents=True, exist_ok=True)
        WORLD.mkdir(mode=0o700, exist_ok=True)

    def install(self, release: Release) -> None:
        """Installing a server release: mounts and the profile's selection document."""
        self.release = release
        link('/esteria-server-programs', release.programs); link('/esteria-server-content', release.content)
        db.atomic_json(STATE / 'server-recipe.json', dict(formatVersion=1, scope=recipes.SELECTION_SCOPE, serverRevision=release.revision,
                                                          recipe=self.recipe.document))

    def helper(self, *arguments, timeout: float = 7200, expect: int = 0) -> dict:
        began = time.monotonic()
        process = subprocess.Popen(PYTHON + [str(HELPERS / 'esteria_server.py'), *map(str, arguments)], stdin=subprocess.DEVNULL,
                                   stdout=subprocess.PIPE, text=True)
        result, failure = None, None
        for line in process.stdout:
            event = json.loads(line)
            if event['event'] == 'done': result = event['result']
            elif event['event'] == 'failed': failure = event
            elif event['event'] == 'phase': say(helper=arguments[0], phase=event['phase'], detail=str(event.get('detail', ''))[:200])
        code = process.wait(timeout=timeout)
        say(helper=arguments[0], exitCode=code, seconds=round(time.monotonic() - began, 1), failure=failure)
        require(code == expect, f'{arguments[0]} ended with {code}: {failure}')
        return result if expect == 0 else failure

    @contextlib.contextmanager
    def mysql(self):
        operation = secrets.token_hex(16); session = WORK / 'mysql-sessions' / operation
        process = subprocess.Popen(PYTHON + [str(HELPERS / 'mysql_service.py'), '--expected-version', self.version, '--operation-id', operation],
                                   stdin=subprocess.PIPE)
        try:
            deadline = time.monotonic() + 180
            while not (session / 'ready.json').exists():
                require(process.poll() is None and time.monotonic() < deadline, 'the database service did not become ready')
                time.sleep(0.1)
            yield
        finally:
            with contextlib.suppress(BrokenPipeError):
                process.stdin.write(b'shutdown\n'); process.stdin.close()
            require(process.wait(timeout=60) == 0, 'the database service did not stop cleanly')

    def prepare_database(self) -> dict:
        subprocess.run(PYTHON + [str(HELPERS / 'android_database_setup.py'), '--expected-version', self.version, '--operation-id',
                                 secrets.token_hex(16)], check=True, timeout=900)
        receipt = STATE / 'esteria-database.json'
        update = receipt.exists() and json.loads(receipt.read_text())['serverRevision'] != self.release.revision
        if update:
            self.helper('guard', '--state', STATE, '--action', 'begin', '--operation', 'update', '--target', self.release.revision)
        with self.mysql():
            result = self.helper('database', '--state', STATE, '--mysql-version', self.version, '--recipe', STATE / 'server-recipe.json')
        if update:
            self.helper('guard', '--state', STATE, '--action', 'finish')
        return result

    def world(self) -> dict:
        arguments = self.arguments
        if (WORLD / 'current').is_symlink():
            return self.helper('world', '--recipe', STATE / 'server-recipe.json', '--store', WORLD, '--refresh')
        return self.helper('world', '--recipe', STATE / 'server-recipe.json', '--store', WORLD, '--terrain-zip', arguments.data_zip, '--dbc', arguments.dbc)

    def stand_ins(self) -> dict:
        with self.mysql():
            return add_stand_ins(self.query)

    def visit(self, *, create: bool, stay: float = 0) -> dict:
        """One game session: database, servers, the player, and everything stopped as the app stops it."""
        generation = (WORLD / 'current').resolve(); link('/esteria-data', generation)
        with self.mysql():
            began = time.monotonic()
            servers = subprocess.Popen(PYTHON + [str(HELPERS / 'esteria_server.py'), 'run', '--recipe', str(STATE / 'server-recipe.json'),
                                                 '--state', str(STATE), '--data', '/esteria-data/data', '--world-generation', generation.name,
                                                 '--timeout', '1500', '--load', str(self.arguments.load)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
            phases, ready, memory = [], None, None
            try:
                for line in servers.stdout:
                    event = json.loads(line)
                    if event['event'] == 'phase': phases.append(event['phase'])
                    if event['event'] == 'failed': raise RuntimeError(f"the servers failed: {event.get('detail')}\n{event.get('log', '')[-4000:]}")
                    if event['event'] == 'ready': ready = round(time.monotonic() - began, 1); break
                require(ready is not None, 'the servers stopped before they were ready')
                say(servers='ready', seconds=ready, phases=phases)
                intent = json.loads((STATE / 'accounts/local-player.json').read_text())
                played = robot.play(intent, NAME, create=create, race=self.arguments.race, character_class=self.arguments.character_class, stay=stay)
                memory = server_memory()
            finally:
                with contextlib.suppress(BrokenPipeError):
                    servers.stdin.write('shutdown\n'); servers.stdin.close()
                rest = [json.loads(line) for line in servers.stdout if line.startswith('{')]
                code = servers.wait(timeout=90)
            stopped = {event['server']: event['exitCode'] for event in rest if event['event'] == 'stopped'}
            say(servers='stopped', exitCode=code, programs=stopped)
            # The helper answers for the save: 0 also when worldserver crashed after its last database was closed.
            require(code == 0 and stopped.get('authserver') == 0 and 'worldserver' in stopped, f'the servers did not stop cleanly: {code} {stopped}')
            row = self.character_row()
        require(row['online'] == 0, 'the character was not saved as logged out')
        return dict(readySeconds=ready, play=played, saved=row, memoryMiB=memory, undoCopyRemoved='undo-copy-removed' in phases,
                    worldserverExit=stopped['worldserver'])

    def ended_while_starting(self) -> dict:
        """Android ends an app's programs at any moment when memory runs short: here the world server, once it has marked
        its realm as not ready. The next visit shows that the server starts again all the same."""
        generation = (WORLD / 'current').resolve(); link('/esteria-data', generation)
        failed, marked = None, False
        with self.mysql():
            servers = subprocess.Popen(PYTHON + [str(HELPERS / 'esteria_server.py'), 'run', '--recipe', str(STATE / 'server-recipe.json'),
                                                 '--state', str(STATE), '--data', '/esteria-data/data', '--world-generation', generation.name,
                                                 '--timeout', '1500', '--load', str(self.arguments.load)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
            for line in servers.stdout:
                event = json.loads(line)
                require(event['event'] != 'ready', 'the world server was not ended while it started')
                if event['event'] == 'failed': failed = event; break
                if event.get('phase') != 'worldserver-starting': continue
                deadline = time.monotonic() + 120
                while not marked and time.monotonic() < deadline:
                    marked = self.query('SELECT flag & 1 FROM acore_auth.realmlist WHERE id=1') == ['1']; time.sleep(0.05)
                for status in Path('/proc').glob('[0-9]*/status'):
                    with contextlib.suppress(OSError):
                        if re.match(r'Name:\s+worldserver\n', status.read_text()): os.kill(int(status.parent.name), signal.SIGKILL)
            with contextlib.suppress(BrokenPipeError):
                servers.stdin.close()
            servers.stdout.read(); servers.wait(timeout=90)
        require(marked and failed is not None and 'SIGKILL' in failed['detail'], f'the world server ended otherwise: {marked} {failed}')
        return dict(realmMarkedNotReady=marked, said=failed['detail'])

    def serve(self, shared: Path, seconds: float) -> dict:
        """Hold the servers open for a real client; say what the database knows about its session, over and over."""
        shared.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(STATE / 'accounts/local-player.json', shared / 'account.json'); (shared / 'account.json').chmod(0o644)
        intent = json.loads((shared / 'account.json').read_text())
        generation = (WORLD / 'current').resolve(); link('/esteria-data', generation)
        seen, before = dict(sessionOnline=False, characterOnline=False), None
        with self.mysql():
            servers = subprocess.Popen(PYTHON + [str(HELPERS / 'esteria_server.py'), 'run', '--recipe', str(STATE / 'server-recipe.json'),
                                                 '--state', str(STATE), '--data', '/esteria-data/data', '--world-generation', generation.name,
                                                 '--timeout', '1500'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
            try:
                for line in servers.stdout:
                    event = json.loads(line)
                    require(event['event'] != 'failed', f"{event.get('detail')}\n{event.get('log', '')[-2000:]}")
                    if event['event'] == 'ready': break
                before = self.character_row(); say(serving=before, realm=event.get('realmName'))
                deadline = time.monotonic() + seconds
                while time.monotonic() < deadline and not (shared / 'stop').exists():
                    require(servers.poll() is None, 'the servers ended while the client played')
                    # Every accepted password gives the account a new session key; its hash only says that it is another one.
                    account = self.query("SELECT online, LEFT(SHA2(IFNULL(session_key, ''), 256), 16) FROM acore_auth.account "
                                         f"WHERE id={int(intent['accountId'])}")[0].split('\t')
                    character = self.character_row()
                    now = dict(sessionOnline=account[0] == '1', characterOnline=character['online'] == 1)
                    for key, value in now.items():
                        if value != seen.get(key + 'Now', False): seen[key + 'Now'] = value; say(client=key, now=value)
                        if value and not seen[key]: seen[key] = True; say(reached=key)
                    now |= dict(login=account[1], position=[character[axis] for axis in 'xyz'], realm=event.get('realmName', ''))
                    (shared / 'world.new').write_text(json.dumps(now)); os.replace(shared / 'world.new', shared / 'world.json')
                    (shared / 'ready').write_text('ready')
                    time.sleep(2)
                time.sleep(25)  # the server lets a closed client's character stand for a moment before it saves it
            finally:
                with contextlib.suppress(BrokenPipeError):
                    servers.stdin.write('shutdown\n'); servers.stdin.close()
                servers.stdout.read(); code = servers.wait(timeout=90)
            after = self.character_row()
        return dict(exitCode=code, reached=seen, before=before, after=after, walked=round(robot.distance(before, after), 1))

    @staticmethod
    def query(sql: str) -> list[str]:
        return query(sql)

    def character_row(self) -> dict:
        rows = self.query(f"SELECT map,position_x,position_y,position_z,level,online,money FROM acore_characters.characters WHERE name='{NAME}'")
        require(len(rows) == 1, 'the character is not in the database exactly once')
        values = rows[0].split('\t')
        return dict(map=int(values[0]), x=float(values[1]), y=float(values[2]), z=float(values[3]), level=int(values[4]), online=int(values[5]),
                    money=int(values[6]))


def query(sql: str) -> list[str]:
    password = db.read_secret(STATE / 'accounts/database-secret')
    with db.option_file(STATE, 'esteria', password) as options, db.Mysql(Path('/usr/bin/mysql'), options) as connection:
        return connection.query(sql)


def add_stand_ins(query) -> dict:
    """Give every creature model of the server that the public game data does not know a stand-in display.

    AzerothCore does not survive a creature_model_info row whose display is missing from its data. On a
    device the server's own Data folder or the player's client has them; a CI machine has neither. The
    stand-ins go where servers add such rows themselves: the *_dbc tables."""
    raw = ((WORLD / 'current').resolve() / 'data/dbc/CreatureDisplayInfo.dbc').read_bytes()
    magic, records, fields, size, _ = struct.unpack_from('<4s4I', raw)
    require(magic == b'WDBC' and fields == 16 and size == 64, 'the display table has another format')
    known = dict(struct.unpack_from('<2I', raw, 20 + index * size) for index in range(records))
    wanted = {int(row) for row in query('SELECT DisplayID FROM acore_world.creature_model_info')}
    present = {int(row) for row in query('SELECT ID FROM acore_world.creaturedisplayinfo_dbc')}
    missing = sorted(wanted - set(known) - present)
    for first in range(0, len(missing), 500):
        rows = ','.join(f'({display},{known[49]},1,255)' for display in missing[first:first + 500])
        query(f'INSERT INTO acore_world.creaturedisplayinfo_dbc (ID,ModelID,CreatureModelScale,CreatureModelAlpha) VALUES {rows}')
    return dict(models=len(wanted), standIns=len(missing))


def server_memory() -> dict:
    """Resident and peak memory of both servers and MySQL, from their own process records."""
    found = {}
    for status in Path('/proc').glob('[0-9]*/status'):
        with contextlib.suppress(OSError):
            text = status.read_text(); name = re.search(r'^Name:\s+(\S+)', text, re.M)[1]
            if name in ('authserver', 'worldserver', 'mysqld'):
                found[name] = {key: int(re.search(rf'^{field}:\s+(\d+) kB', text, re.M)[1]) >> 10 for key, field in (('now', 'VmRSS'), ('peak', 'VmHWM'))}
    return found


def same_place(expected: dict, observed: dict, what: str) -> None:
    require(expected['map'] == observed['map'] and robot.distance(expected, observed) < 3,
            f'{what}: the character stands at {observed}, not at {expected}')


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--recipe', required=True); parser.add_argument('--mysql-version', required=True)
    parser.add_argument('--release', action='append', required=True, type=Release, help='programs=DIR,content=DIR,revision=COMMIT; repeat for updates')
    parser.add_argument('--data-zip', type=Path, required=True); parser.add_argument('--dbc', default='snapshot')
    parser.add_argument('--load', type=int, default=0, help='how much the servers may take (esteria_server.py --load)')
    parser.add_argument('--race', type=int, default=1); parser.add_argument('--character-class', type=int, default=1)
    parser.add_argument('--stand-ins', action='store_true', help="stand-ins for the server's own creature models, for runs without its Data folder")
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--serve', type=Path, help='afterwards hold the servers open for a real client and exchange its progress in this folder')
    parser.add_argument('--serve-seconds', type=float, default=5400)
    arguments = parser.parse_args()
    device = Device(arguments.recipe, arguments.mysql_version, arguments)
    stood, succeeded = None, False
    try:
        for index, release in enumerate(arguments.release):
            device.install(release)
            say(step='release', index=index, revision=release.revision)
            database, world = device.prepare_database(), device.world()
            row = dict(revision=release.revision, database={key: database.get(key) for key in
                       ('operation', 'appliedUpdates', 'tables', 'account', 'dbimportSeconds', 'history')},
                       world={key: world.get(key) for key in ('operation', 'terrainFiles', 'serverMaps', 'seconds')}, visits=[])
            if arguments.stand_ins:
                row['standIns'] = device.stand_ins(); say(step='stand-ins', result=row['standIns'])
            device.report['releases'].append(row)
            for number in range(2 if index == 0 else 1):
                if number:
                    row['endedWhileStarting'] = device.ended_while_starting(); say(step='ended-while-starting', result=row['endedWhileStarting'])
                visit = device.visit(create=stood is None, stay=WARDEN_PATIENCE + 20 if stood is None else 0)
                row['visits'].append(visit)
                if stood is not None:
                    same_place(stood, visit['play']['entered'], 'after the restart' if len(row['visits']) > 1 else 'after the update')
                stood = visit['play']['left'] | dict(map=visit['play']['entered']['map'])
                same_place(stood, visit['saved'], 'after the logout')
                require(any(visit['play']['creatures'].values()), 'the server knows none of the asked creatures')
                say(step='visit', result=visit)
        if arguments.serve is not None:
            device.report['client'] = device.serve(arguments.serve, arguments.serve_seconds)
            succeeded = device.report['client']['reached']['characterOnline']
            return 0 if succeeded else 1
        say(step='backup-and-restore')
        with device.mysql():
            saved = device.helper('backup', '--state', STATE, '--mysql-version', device.version)
            device.query(f"UPDATE acore_characters.characters SET money=1234567, position_x=position_x+500 WHERE name='{NAME}'")
        device.helper('guard', '--state', STATE, '--action', 'begin', '--operation', 'restore', '--target', device.release.revision)
        with device.mysql():
            restored = device.helper('restore', '--state', STATE, '--mysql-version', device.version, '--recipe', STATE / 'server-recipe.json',
                                     '--backup', saved['id'])
        device.helper('guard', '--state', STATE, '--action', 'finish')
        visit = device.visit(create=False)
        same_place(stood, visit['play']['entered'], 'after the restore')
        require(visit['saved']['money'] != 1234567, 'the restore did not bring the old character back')
        device.report['restore'] = dict(backup={key: saved[key] for key in ('characterCount', 'accountCount', 'bytes')},
                                        restored=restored['characterCount'], visit=visit)
        succeeded = True
        return 0
    finally:
        device.report['succeeded'] = succeeded
        arguments.report.write_text(json.dumps(device.report, indent=2, sort_keys=True) + '\n')
        logs = arguments.report.parent / 'logs'; logs.mkdir(exist_ok=True)
        for path in (STATE / 'logs/servers').glob('*'):
            if path.is_file():
                shutil.copyfile(path, logs / path.name)
        os.sync()


if __name__ == '__main__':
    raise SystemExit(main())
