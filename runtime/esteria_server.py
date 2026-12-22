#!/usr/bin/env python3
"""Esteria profile guest helper: database, world data, configuration and the two servers.

Runs inside the shared Ubuntu server runtime under PRoot. The Esteria programs are mounted at
/esteria-server-programs, the Esteria content at /esteria-server-content, the profile's private
work directory at /work (MySQL state in /work/state, laid out by mysql_bootstrap.py).

It follows EsteriaWoW's own image recipe (apps/docker/Dockerfile, compose.server.yml):
dbimport creates and updates the auth, characters and world databases once, with every update
the server ships (released, pending, custom, module SQL); the servers then run with updates
disabled, and mod-playerbots maintains its own database at world server start. The stock
profile's helpers and their pins are not used for any of this.

Every command prints one JSON object per line on stdout. Credentials never appear in
arguments, output or logs; the private MySQL option and configuration files are mode 0600.

The owner's server settings from the app (world-overrides.json, passed with run --world-settings)
reach the worldserver as AzerothCore environment overrides: keys the rendered files define and
config/esteria-world-config-policy.json leaves open, module files included. The files themselves
keep the templates with Esteria's values, so they remain the defaults the app shows.
"""
from __future__ import annotations

import argparse
import contextlib
import errno
import gzip
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import selectors
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tarfile
import time
import uuid
import zipfile

if __package__:
    from . import mysql_bootstrap as db, provision_local_realm as realm, provision_local_account as account
    from . import world_config_overrides as world_settings
    from .owned_process_group import OwnedGroup
else:
    import mysql_bootstrap as db
    import provision_local_realm as realm
    import provision_local_account as account
    import world_config_overrides as world_settings
    from owned_process_group import OwnedGroup

SCOPE = 'esteria-profile'
PROGRAMS = Path('/esteria-server-programs')
CONTENT = Path('/esteria-server-content')
MYSQL = Path('/usr/bin/mysql')
AUTH_PORT, WORLD_PORT = 3724, 8085
TERRAIN = ('maps', 'vmaps', 'mmaps', 'Cameras')
# The official AzerothCore v20.0 terrain archive EsteriaWoW's prepare_data.py installs.
OFFICIAL_TERRAIN_SHA256 = 'a3d4df635ae6c2c8f08052c32a79e0f806955150ad36b014a823dd08a32a4610'
MAP_MAGIC, MAP_VERSION, CLIENT_BUILD = b'MAPS', 9, 12340
VMAP_MAGIC = b'VMAP_4.8'
MMAP_MAGIC, MMAP_VERSION = 0x4D4D4150, 20
MAX_TERRAIN_FILES = 200_000
MAX_TERRAIN_BYTES = 64 << 30
LOG_LIMIT = 256 << 10
# Module listeners stay on this device: the client reaches them at 127.0.0.1, and the templates
# would otherwise bind some of them to every network the handheld joins. A module setting that
# names its listener's address (AzerothPlex.BindAddress, Battlemon.Sidecar.Bind, LauncherApi.Bind
# in the pinned modules) is matched by name, whatever the module's file is called.
LOOPBACK = '"127.0.0.1"'
LISTENER_BIND = re.compile(r'^[ \t]*([A-Za-z0-9_.]+(?:Bind|BindAddress|BindIP))[ \t]*=', re.M)
# Keys configure() writes that remain the owner's choice in server settings (the policy leaves them
# open); every other key it writes is reserved by config/esteria-world-config-policy.json.
OWNER_CHOICES = frozenset({
    'vmap.enableLOS', 'vmap.enableHeight', 'MoveMaps.Enable',
    'AiPlayerbot.RandomBotAutologin', 'AiPlayerbot.MinRandomBots', 'AiPlayerbot.MaxRandomBots',
    'AiPlayerbot.RandomBotAccountCount', 'AiPlayerbot.RandomBotMaps'})
SETTINGS_NAME = 'world-overrides.json'


class Failure(Exception):
    pass


def require(condition, reason):
    if not condition:
        raise Failure(reason)


def emit(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def identity(path: Path) -> dict:
    digest, count = hashlib.sha256(), 0
    with path.open('rb') as stream:
        while block := stream.read(1 << 20):
            digest.update(block); count += len(block)
    return dict(bytes=count, sha256=digest.hexdigest())


def atomic_json(path: Path, value: dict) -> None:
    db.atomic_json(path, value)


def server_lock() -> dict:
    lock = json.loads((PROGRAMS / 'provenance/sources.lock.json').read_text())
    require(lock.get('schema') == 1 and lock['compatibility']['quest_log_slots'] == 1000,
            'Esteria programs must come from the Esteria profile lock')
    return lock


def bind_esteria_revision() -> str:
    """The shared realm/account helpers record a server revision; give them the profile's."""
    revision = server_lock()['sources']['server']['commit']
    require(re.fullmatch('[0-9a-f]{40}', revision), 'invalid server revision')
    realm.SERVER_REVISION = revision
    return revision


# ---------------------------------------------------------------- configuration

def quoted(value) -> str:
    text = str(value)
    require(not any(c in text for c in ('\x00', '\r', '\n', '"', '\\', ';')), 'unsupported configuration value')
    return '"' + text + '"'


def overlay(template: str, settings: dict) -> str:
    """Replace each key the template defines; append the ones it leaves to the defaults."""
    remaining, seen, lines = dict(settings), set(), []
    for line in template.splitlines():
        match = re.match(r'^\s*([A-Za-z0-9_.]+)\s*=', line)
        if match and match[1] in settings:
            require(match[1] not in seen, f'duplicate template key {match[1]}')
            seen.add(match[1]); line = f'{match[1]} = {remaining.pop(match[1])}'
        lines.append(line)
    if remaining:
        lines.append('')
        lines.append('# Esteria profile settings the template leaves to their defaults.')
        lines.extend(f'{key} = {value}' for key, value in sorted(remaining.items()))
    return '\n'.join(lines) + '\n'


def write_private(path: Path, text: str) -> None:
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    temporary = path.with_name('.' + path.name + '.' + uuid.uuid4().hex)
    with temporary.open('x', encoding='utf-8') as stream:
        os.chmod(temporary, 0o600); stream.write(text); stream.flush(); os.fsync(stream.fileno())
    os.replace(temporary, path)


def write_private_if_changed(path: Path, text: str) -> None:
    """Every start renders the configuration again; unchanged files are left as they are."""
    with contextlib.suppress(OSError, UnicodeDecodeError):
        if path.is_file() and not path.is_symlink() and path.stat().st_size == len(text.encode()) and \
                path.read_text(encoding='utf-8') == text:
            return
    write_private(path, text)


def database_info(password: str, name: str) -> str:
    require(re.fullmatch('[A-Za-z0-9]{16,128}', password), 'unexpected database credential format')
    return f'"127.0.0.1;{db.PORT};esteria;{password};{name}"'


def common_settings(state: Path, logs: Path, password: str) -> dict:
    return {'LoginDatabaseInfo': database_info(password, 'acore_auth'),
            'SourceDirectory': quoted(CONTENT), 'MySQLExecutable': quoted(MYSQL), 'LogsDir': quoted(logs),
            'Database.Reconnect.Attempts': 20, 'Database.Reconnect.Seconds': 3}


def world_settings_for(state: Path, data: Path, logs: Path, password: str) -> dict:
    """The worldserver.conf values Esteria writes over the template."""
    return common_settings(state, logs, password) | {
        'WorldDatabaseInfo': database_info(password, 'acore_world'),
        'CharacterDatabaseInfo': database_info(password, 'acore_characters'),
        'DataDir': quoted(data), 'RealmID': 1, 'WorldServerPort': WORLD_PORT, 'BindIP': quoted('127.0.0.1'),
        'Updates.EnableDatabases': 0, 'Console.Enable': 0, 'Ra.Enable': 0, 'SOAP.Enabled': 0,
        'PidFile': quoted(state / 'run/worldserver.pid'), 'vmap.enableLOS': 1, 'vmap.enableHeight': 1,
        'MoveMaps.Enable': 1, 'Eluna.Enabled': 1, 'Eluna.ScriptPath': quoted(CONTENT / 'lua_scripts'),
        'Appender.Console': '"1,3,0"', 'MaxCoreStuckTime': 0}


def module_settings_for(template: str, text: str, password: str) -> dict:
    """The values Esteria writes over one module template (named as installed, *.conf.dist)."""
    settings = {key: LOOPBACK for key in LISTENER_BIND.findall(text)}
    if template == 'playerbots.conf.dist':
        settings |= {'PlayerbotsDatabaseInfo': database_info(password, 'acore_playerbots'),
                     'AiPlayerbot.RandomBotAutologin': 0, 'AiPlayerbot.MinRandomBots': 0, 'AiPlayerbot.MaxRandomBots': 0,
                     'AiPlayerbot.RandomBotAccountCount': 0, 'AiPlayerbot.CommandServerPort': 0,
                     'AiPlayerbot.RandomBotMaps': quoted('65535')}
    return settings


def configure(state: Path, data: Path, overrides: dict | None = None) -> dict:
    """Write authserver.conf, worldserver.conf and every module's .conf into state/config.

    The files hold the templates with Esteria's values only; the owner's server settings reach the
    worldserver at each start as AzerothCore overrides (run --world-settings), so these files stay the
    defaults the app's settings screen shows."""
    password = db.read_secret(state / 'accounts/database-secret')
    logs, config = state / 'logs/servers', state / 'config'
    logs.mkdir(mode=0o700, parents=True, exist_ok=True)
    base = common_settings(state, logs, password)
    auth = base | {'RealmServerPort': AUTH_PORT, 'BindIP': quoted('127.0.0.1'), 'Updates.EnableDatabases': 0,
                   'PidFile': quoted(state / 'run/authserver.pid'), 'Appender.Console': '"1,3,0"'}
    world = world_settings_for(state, data, logs, password)
    world |= dict(overrides or {})
    (state / 'run').mkdir(mode=0o700, exist_ok=True)
    written = {}
    for name, settings in (('authserver', auth), ('worldserver', world)):
        text = overlay((PROGRAMS / 'etc' / f'{name}.conf.dist').read_text(), settings)
        write_private_if_changed(config / f'{name}.conf', text); written[name + '.conf'] = hashlib.sha256(text.encode()).hexdigest()
    modules = PROGRAMS / 'etc/modules'
    for template in sorted(modules.glob('*.conf.dist')) if modules.is_dir() else []:
        source = template.read_text()
        text = overlay(source, module_settings_for(template.name, source, password))
        target = config / 'modules' / template.name[:-len('.dist')]
        write_private_if_changed(target, text); written['modules/' + target.name] = hashlib.sha256(text.encode()).hexdigest()
    # A module the installed programs no longer ship leaves no file behind for the settings screen.
    if (config / 'modules').is_dir():
        for stale in sorted((config / 'modules').glob('*.conf')):
            if 'modules/' + stale.name not in written and stale.is_file() and not stale.is_symlink():
                stale.unlink()
    return written


def policy_path() -> Path:
    """The Esteria policy packaged beside this helper; in the repository it lives in config/."""
    here = Path(__file__).resolve().parent
    packaged = here / 'world-config-policy.json'
    return packaged if packaged.is_file() else here.parent / 'config/esteria-world-config-policy.json'


def owner_settings(document: Path | None, configurations: Path, reserved) -> tuple[dict, list, list]:
    """The owner's server settings as AzerothCore environment overrides for the worldserver.

    Only keys the rendered files define and the Esteria policy leaves open are applied; a name the
    session already sets itself (reserved) stays Esteria's. A missing or unreadable document starts the
    servers with the files alone. Returns (environment, applied keys, refused keys)."""
    if document is None or not Path(document).exists():
        return {}, [], []
    try:
        policy = world_settings.Policy.load(policy_path())
        environment, applied, refused = world_settings.environment(Path(document), configurations, policy)
    except (world_settings.Rejected, ValueError, OSError, KeyError, TypeError):
        return {}, [], ['document']
    for key in list(applied):
        name = world_settings.env_name(key)
        if name in reserved:
            environment.pop(name, None); applied.remove(key); refused.append(key)
    return environment, applied, refused


# ---------------------------------------------------------------- database

def run_logged(command: list[str], log: Path, *, cwd: Path, env: dict, timeout: float) -> int:
    with log.open('xb') as output:
        os.chmod(log, 0o600)
        child = subprocess.Popen(command, cwd=cwd, env=env, umask=0o077, stdin=subprocess.DEVNULL,
                                 stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
        group = OwnedGroup(child)
        try:
            return group.wait(timeout=timeout)
        finally:
            group.stop()


def tail(path: Path, limit: int = 4000) -> str:
    try:
        data = path.read_bytes()[-limit:]
    except OSError:
        return ''
    return re.sub(r'esteria;[^;"]+;', 'esteria;<redacted>;', data.decode('utf-8', 'replace'))


def setup_database(state: Path, socket_path: Path | None, version: str, timeout: float) -> dict:
    revision = bind_esteria_revision()
    db.exact_version(version)
    receipt = db.verify(MYSQL, state, version)
    password = db.read_secret(state / 'accounts/database-secret')
    run = state / ('run/dbimport-' + uuid.uuid4().hex[:12])
    run.mkdir(mode=0o700, parents=True)
    logs = state / 'logs/servers'; logs.mkdir(mode=0o700, parents=True, exist_ok=True)
    settings = common_settings(state, logs, password) | {
        'WorldDatabaseInfo': database_info(password, 'acore_world'),
        'CharacterDatabaseInfo': database_info(password, 'acore_characters'),
        'TempDir': quoted(run), 'Updates.EnableDatabases': 7, 'Updates.AutoSetup': 1, 'Updates.Redundancy': 1,
        'Updates.AllowRehash': 1, 'Updates.ArchivedRedundancy': 0, 'Updates.AllowedModules': '"all"',
        'Updates.CleanDeadRefMaxCount': 3, 'Database.Reconnect.Attempts': 5}
    for label in ('Login', 'World', 'Character'):
        settings[label + 'Database.WorkerThreads'] = settings[label + 'Database.SynchThreads'] = 1
    configuration = run / 'dbimport.conf'
    write_private(configuration, overlay((PROGRAMS / 'etc/dbimport.conf.dist').read_text(), settings))
    log = run / 'dbimport.log'
    environment = {'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8', 'LC_ALL': 'C.UTF-8', 'AC_DISABLE_INTERACTIVE': '1',
                   'MYSQL_TEST_LOGIN_FILE': os.devnull}
    emit(event='phase', phase='dbimport')
    started = time.monotonic()
    code = run_logged([str(PROGRAMS / 'bin/dbimport'), '--config', str(configuration)], log, cwd=run, env=environment,
                      timeout=timeout)
    require(code == 0, f'dbimport failed (exit {code}): {tail(log)}')
    emit(event='phase', phase='realm-and-account', importSeconds=round(time.monotonic() - started, 1))
    with db.option_file(state, 'esteria', password) as options, db.Mysql(MYSQL, options, socket_path) as connection:
        counts = {}
        for name in ('acore_auth', 'acore_characters', 'acore_world'):
            counts[name] = int(connection.query(f'SELECT COUNT(*) FROM `{name}`.`updates`')[0])
            require(counts[name] > 0, f'{name} has no applied updates after dbimport')
        tables = {name: int(connection.query("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + name + "'")[0])
                  for name in ('acore_auth', 'acore_characters', 'acore_world')}
        realm_operation = realm.configure_row(connection)
        account_operation = account.configure_account(connection, state, receipt)
    result = dict(formatVersion=1, scope=SCOPE + '-database', serverRevision=revision, mysqlUuid=receipt['uuid'],
                  appliedUpdates=counts, tables=tables, realm=realm_operation, account=account_operation,
                  sqlPolicy='esteria-image-dbimport-all-updates', programs=identity(PROGRAMS / 'bin/dbimport'),
                  contentInventory=identity(CONTENT / 'metadata/content-inventory.json'),
                  dbimportLogSha256=identity(log)['sha256'], gameplayQualified=False)
    atomic_json(state / 'esteria-database.json', result)
    shutil.rmtree(run, ignore_errors=True)
    return result


# ---------------------------------------------------------------- world data

def check_terrain_file(kind: str, name: str, head: bytes) -> None:
    if kind == 'maps' and name.endswith('.map'):
        require(len(head) >= 12 and head[:4] == MAP_MAGIC and struct.unpack('<II', head[4:12]) == (MAP_VERSION, CLIENT_BUILD),
                f'maps/{name}: expected MAPS v9 for build 12340')
    elif kind == 'vmaps' and name.endswith(('.vmtree', '.vmtile', '.vmo')):
        require(head[:8] == VMAP_MAGIC, f'vmaps/{name}: expected VMAP_4.8')
    elif kind == 'mmaps' and name.endswith('.mmtile'):
        require(len(head) >= 12 and struct.unpack('<III', head[:12])[0] == MMAP_MAGIC and
                struct.unpack('<III', head[:12])[2] == MMAP_VERSION, f'mmaps/{name}: expected mmap version 20')
    elif kind == 'Cameras' and name.lower().endswith('.m2'):
        require(head[:4] == b'MD20', f'Cameras/{name}: expected MD20')


def safe_member(name: str) -> str:
    parts = PurePosixPath(name).parts
    require(name and not name.startswith('/') and '..' not in parts and '\\' not in name and len(name) <= 256,
            f'unsafe terrain path {name!r}')
    return name


def copy_terrain(source: Path, data: Path, progress, link: bool = False) -> dict:
    """Maps, vmaps, mmaps and Cameras from a prepared data directory; the source is only read.

    With link, files are hard-linked after their check (this profile's own immutable map pack, on
    the same storage); otherwise, and where a link is refused, they are copied. The stock world is
    always copied: a link would change its files' link counts, which its fast start records.
    """
    inventory, total = {}, 0
    for kind in TERRAIN:
        top = source / kind
        require(top.is_dir() and not top.is_symlink(), f'terrain source has no {kind}/')
        for path in sorted(top.rglob('*')):
            require(not path.is_symlink(), f'terrain links are refused: {path.name}')
            if not path.is_file():
                continue
            name = path.relative_to(source).as_posix(); safe_member(name)
            target = data / name; target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            digest, count = hashlib.sha256(), 0
            linked = False
            if link:
                with path.open('rb') as incoming:
                    head = incoming.read(16); check_terrain_file(kind, path.name, head)
                    digest.update(head); count += len(head)
                    while block := incoming.read(1 << 20):
                        digest.update(block); count += len(block)
                try:
                    os.link(path, target, follow_symlinks=False); linked = True
                except OSError as refused:
                    if refused.errno not in (errno.EXDEV, errno.EPERM, errno.EOPNOTSUPP, errno.ENOSYS, errno.EMLINK): raise
                    digest, count = hashlib.sha256(), 0
            if not linked:
                with path.open('rb') as incoming, target.open('xb') as outgoing:
                    head = incoming.read(16); check_terrain_file(kind, path.name, head)
                    digest.update(head); outgoing.write(head); count += len(head)
                    while block := incoming.read(1 << 20):
                        digest.update(block); outgoing.write(block); count += len(block)
            inventory[name] = dict(bytes=count, sha256=digest.hexdigest()); total += count
            require(len(inventory) <= MAX_TERRAIN_FILES and total <= MAX_TERRAIN_BYTES, 'terrain exceeds bounds')
            if len(inventory) % 500 == 0:
                progress(len(inventory), total)
    for kind in ('maps', 'vmaps', 'mmaps'):
        require(any(name.startswith(kind + '/') for name in inventory), f'terrain source has an empty {kind}/')
    return inventory


def extract_terrain(archive: Path, data: Path, progress) -> tuple[dict, dict]:
    archive_identity = identity(archive)
    require(archive_identity['sha256'] == OFFICIAL_TERRAIN_SHA256,
            'This is not the official AzerothCore client-data v20.0 Data.zip (SHA-256 differs)')
    inventory, total = {}, 0
    with zipfile.ZipFile(archive) as terrain:
        for member in terrain.infolist():
            parts = PurePosixPath(member.filename).parts
            if not parts or parts[0] not in TERRAIN or member.is_dir():
                continue
            name = safe_member(member.filename)
            require(member.file_size <= 1 << 30, f'{name}: member too large')
            target = data / name; target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            digest, count = hashlib.sha256(), 0
            with terrain.open(member) as incoming, target.open('xb') as outgoing:
                head = incoming.read(16); check_terrain_file(parts[0], PurePosixPath(name).name, head)
                digest.update(head); outgoing.write(head); count += len(head)
                while block := incoming.read(1 << 20):
                    digest.update(block); outgoing.write(block); count += len(block)
            require(count == member.file_size, f'{name}: size differs from the archive')
            inventory[name] = dict(bytes=count, sha256=digest.hexdigest()); total += count
            require(len(inventory) <= MAX_TERRAIN_FILES and total <= MAX_TERRAIN_BYTES, 'terrain exceeds bounds')
            if len(inventory) % 500 == 0:
                progress(len(inventory), total)
    return inventory, archive_identity


def install_dbc_snapshot(data: Path) -> tuple[dict, dict]:
    bundle = CONTENT / 'data/server'
    manifest = json.loads((bundle / 'manifest.json').read_text())
    require(manifest.get('schema') == 1 and manifest.get('mmap_version') == MMAP_VERSION, 'unexpected Esteria data manifest')
    archive = bundle / manifest['dbc_archive']
    require(identity(archive)['sha256'] == manifest['sha256'], 'Esteria DBC archive checksum differs')
    inventory = {}
    with tarfile.open(archive) as snapshot:
        for member in snapshot:
            if not member.isfile():
                continue
            require(member.name in manifest['files'], f'unexpected DBC archive member {member.name}')
            name = safe_member(member.name)
            target = data / name; target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            with snapshot.extractfile(member) as incoming, target.open('xb') as outgoing:
                shutil.copyfileobj(incoming, outgoing)
            expected = manifest['files'][name]
            row = identity(target)
            require(row['bytes'] == expected['size'] and row['sha256'] == expected['sha256'], f'{name}: differs from the manifest')
            inventory[name] = row
    require(set(inventory) == set(manifest['files']), 'Esteria DBC snapshot is incomplete')
    return inventory, dict(snapshot=manifest['snapshot'], archive=identity(archive), manifest=identity(bundle / 'manifest.json'),
                           files=len(inventory))


def compose_world(store: Path, *, terrain_dir: Path | None = None, terrain_zip: Path | None = None,
                  link: bool = False, source_kind: str = 'prepared-world-data') -> dict:
    """Publish a new world data generation: the pack's terrain plus the Esteria DBC snapshot."""
    require((terrain_dir is None) != (terrain_zip is None), 'choose one terrain source')
    require(source_kind in ('prepared-world-data', 'esteria-map-pack'), 'unknown terrain source kind')
    revision = server_lock()['sources']['server']['commit']
    for name in ('staging', 'generations'):
        (store / name).mkdir(mode=0o700, parents=True, exist_ok=True)
    staging = store / 'staging' / uuid.uuid4().hex
    data = staging / 'data'; data.mkdir(mode=0o700, parents=True)
    started = time.monotonic()
    progress = lambda files, size: emit(event='progress', phase='terrain', files=files, bytes=size)
    try:
        emit(event='phase', phase='dbc-snapshot')
        dbc, snapshot = install_dbc_snapshot(data)
        emit(event='phase', phase='terrain')
        if terrain_dir is not None:
            terrain = copy_terrain(terrain_dir, data, progress, link=link)
            source = dict(kind=source_kind, path=str(terrain_dir))
        else:
            terrain, archive_identity = extract_terrain(terrain_zip, data, progress)
            source = dict(kind='azerothcore-client-data-v20.0', archive=archive_identity)
        terrain_digest = hashlib.sha256(json.dumps(terrain, sort_keys=True).encode()).hexdigest()
        inputs = dict(formatVersion=1, profile='esteria-custom', serverRevision=revision, dbcSnapshot=snapshot,
                      terrain=dict(source=source, files=len(terrain), bytes=sum(r['bytes'] for r in terrain.values()),
                                   inventorySha256=terrain_digest),
                      formats=dict(maps='MAPS9/build12340', vmaps='VMAP_4.8', mmaps=MMAP_VERSION))
        key = hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()
        uncovered = maps_without_terrain(data / 'dbc' / 'Map.dbc', terrain)
        receipt = dict(formatVersion=1, scope=SCOPE + '-world-data', generation=key, inputs=inputs,
                       dbcFiles=dbc, terrainFiles=len(terrain), serverMaps=uncovered['serverMaps'],
                       serverMapsWithoutTerrain=uncovered['withoutTerrain'], worldQualified=False, gameplayQualified=False,
                       seconds=round(time.monotonic() - started, 1))
        (staging / 'terrain-inventory.json').write_text(json.dumps(terrain, sort_keys=True) + '\n')
        atomic_json(staging / 'receipt.json', receipt)
        final = store / 'generations' / key
        if final.exists():
            shutil.rmtree(staging)
        else:
            os.rename(staging, final)
        link = store / ('.current-' + uuid.uuid4().hex)
        os.symlink('generations/' + key, link)
        os.replace(link, store / 'current')
        db.sync_directory(store)
        return receipt
    except BaseException:
        shutil.rmtree(staging, ignore_errors=True)
        raise


def map_ids(path: Path) -> list[int]:
    """Map ids from a WDBC Map.dbc (field 0 of each record)."""
    raw = path.read_bytes()
    require(len(raw) >= 20 and raw[:4] == b'WDBC', 'Map.dbc is not a WDBC table')
    records, fields, size, strings = struct.unpack_from('<4I', raw, 4)
    require(fields >= 1 and size >= 4 and 20 + records * size + strings == len(raw), 'Map.dbc layout differs')
    return sorted(struct.unpack_from('<I', raw, 20 + index * size)[0] for index in range(records))


def maps_without_terrain(map_dbc: Path, terrain: dict) -> dict:
    """Server maps (from the DBC snapshot) that no terrain or model file names.

    Test and unused maps appear here too; a custom map listed here has no terrain in this pack.
    """
    if not map_dbc.is_file():
        return dict(serverMaps=None, withoutTerrain=None)
    covered = set()
    for name in terrain:
        kind, _, leaf = name.partition('/')
        found = (re.fullmatch(r'([0-9]{3,5})[0-9]{4}\.map', leaf) if kind == 'maps' else
                 re.fullmatch(r'([0-9]{3,5})(?:_[0-9]{2}_[0-9]{2}\.vmtile|\.vmtree)', leaf) if kind == 'vmaps' else None)
        if found: covered.add(int(found.group(1)))
    server = map_ids(map_dbc)
    return dict(serverMaps=len(server), withoutTerrain=[value for value in server if value not in covered][:512])


def verify_world(generation: Path, name: str | None = None) -> dict:
    """The published world data, checked before the servers read it.

    The app mounts the generation directory under a fixed name, so it passes the generation's own name,
    which the receipt must carry; without one the directory name is used.
    """
    name = generation.name if name is None else name
    require(re.fullmatch('[0-9a-f]{64}', name) is not None, 'Esteria world data generation name required')
    receipt = json.loads((generation / 'receipt.json').read_text())
    require(receipt.get('scope') == SCOPE + '-world-data' and receipt.get('generation') == name,
            'unexpected Esteria world data receipt')
    require(receipt['inputs']['serverRevision'] == server_lock()['sources']['server']['commit'],
            'world data was composed for another Esteria server revision')
    for name, row in receipt['dbcFiles'].items():
        path = generation / 'data' / name
        require(path.is_file() and path.stat().st_size == row['bytes'], f'{name} changed')
    terrain = json.loads((generation / 'terrain-inventory.json').read_text())
    require(hashlib.sha256(json.dumps(terrain, sort_keys=True).encode()).hexdigest() == receipt['inputs']['terrain']['inventorySha256'],
            'terrain inventory changed')
    for name, row in terrain.items():
        path = generation / 'data' / name
        require(path.is_file() and path.stat().st_size == row['bytes'], f'{name} changed')
    return receipt


# ---------------------------------------------------------------- servers

def listening(port: int) -> bool:
    with contextlib.closing(socket.socket(socket.AF_INET, socket.SOCK_STREAM)) as probe:
        probe.settimeout(0.5)
        return probe.connect_ex(('127.0.0.1', port)) == 0


class Server:
    def __init__(self, name: str, state: Path, environment: dict):
        self.name = name
        self.log = state / 'logs/servers' / f'{name}.console.log'
        self.output = self.log.open('ab')
        os.chmod(self.log, 0o600)
        self.child = subprocess.Popen([str(PROGRAMS / 'bin' / name), '-c', str(state / 'config' / f'{name}.conf')],
                                      cwd=state / 'run', env=environment, umask=0o077, stdin=subprocess.DEVNULL,
                                      stdout=self.output, stderr=subprocess.STDOUT, start_new_session=True)
        self.group = OwnedGroup(self.child)

    def alive(self) -> bool:
        return self.child.poll() is None

    def stop(self, timeout: float) -> int | None:
        if self.alive():
            with contextlib.suppress(ProcessLookupError):
                os.killpg(self.child.pid, signal.SIGTERM)
            deadline = time.monotonic() + timeout
            while self.alive() and time.monotonic() < deadline:
                time.sleep(0.2)
        code = self.child.poll()
        if code is None:
            self.group.stop(graceful_timeout=2, reap_timeout=5)
            code = self.child.poll()
        self.output.close()
        return code


def ready_realm(state: Path) -> str:
    """The app's realm as both servers need it to start; returns what had to be done.

    A world server marks its realm as not ready while it starts. One that is ended just then, as Android does when
    memory runs short, leaves the mark; the authserver marks every realm offline as well, finds none it may offer and
    ends, at this start and every later one."""
    password = db.read_secret(state / 'accounts/database-secret')
    with db.option_file(state, 'esteria', password) as options, db.Mysql(MYSQL, options) as connection:
        operation = realm.configure_row(connection)
        if connection.query('SELECT COUNT(*) FROM `acore_auth`.`realmlist` WHERE `id`=1 AND `flag` & 1') != ['0']:
            connection.query('UPDATE `acore_auth`.`realmlist` SET `flag`=`flag` & ~1 WHERE `id`=1')
            operation += '-and-ready'
    return operation


def run_servers(state: Path, data: Path, timeout: float, world_generation: str | None = None,
                settings: Path | None = None) -> int:
    """Start authserver, then worldserver; report readiness; stop both on 'shutdown' or EOF."""
    revision = bind_esteria_revision()
    generation = data.parent
    world = verify_world(generation, world_generation)
    # Every start renders the configuration from the installed templates and Esteria's values, so it
    # matches these programs; the owner's server settings then apply on top, to the worldserver only.
    configure(state, data)
    environment = {'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8', 'LC_ALL': 'C.UTF-8', 'AC_DISABLE_INTERACTIVE': '1',
                   'AC_CLOSE_IDLE_CONNECTIONS': '0', 'MYSQL_TEST_LOGIN_FILE': os.devnull,
                   'AC_MANASTORM_NATIVE_DBCPATH': str(CONTENT / 'data/server/manastorm/Manastorm.dbc')}
    owner, applied, refused = owner_settings(settings, state / 'config', environment)
    # Names only, never values: the support bundle keeps this log.
    emit(event='phase', phase='world-settings', applied=len(applied), keys=applied[:world_settings.MAX_REPORTED],
         refused=refused[:world_settings.MAX_REPORTED])
    emit(event='phase', phase='realm', detail=ready_realm(state))
    servers = []
    selector = selectors.DefaultSelector(); selector.register(sys.stdin, selectors.EVENT_READ)
    try:
        for name, port in (('authserver', AUTH_PORT), ('worldserver', WORLD_PORT)):
            emit(event='phase', phase=name + '-starting')
            server = Server(name, state, (environment | owner) if name == 'worldserver' else environment)
            servers.append(server)
            deadline = time.monotonic() + timeout
            while not listening(port):
                require(server.alive(), f'{name} exited during startup: {tail(server.log)}')
                require(time.monotonic() < deadline, f'{name} did not listen on {port} in time: {tail(server.log)}')
                if selector.select(0.5):
                    line = sys.stdin.readline()
                    if not line or line.strip() == 'shutdown':
                        emit(event='stopping', reason='requested-during-startup')
                        return 3
        emit(event='ready', serverRevision=revision, worldGeneration=world['generation'], worldSettingsApplied=len(applied))
        while all(server.alive() for server in servers):
            if selector.select(1.0):
                line = sys.stdin.readline()
                if not line or line.strip() == 'shutdown':
                    emit(event='stopping', reason='requested')
                    break
        else:
            failed = [server.name for server in servers if not server.alive()]
            emit(event='failed', reason='server-exited', servers=failed)
            return 4
        return 0
    finally:
        # The app allows a supervised process 30 seconds to stop before it is forced.
        for server in reversed(servers):
            code = server.stop(20 if server.name == 'worldserver' else 4)
            emit(event='stopped', server=server.name, exitCode=code)
        selector.close()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)
    database = commands.add_parser('database'); database.add_argument('--state', type=Path, required=True)
    database.add_argument('--socket', type=Path); database.add_argument('--timeout', type=float, default=7200)
    database.add_argument('--mysql-version', required=True)
    world = commands.add_parser('world'); world.add_argument('--store', type=Path, required=True)
    source = world.add_mutually_exclusive_group(required=True)
    source.add_argument('--terrain-dir', type=Path); source.add_argument('--terrain-zip', type=Path)
    world.add_argument('--link', action='store_true', help="hard-link this profile's own map pack instead of copying")
    configured = commands.add_parser('configure'); configured.add_argument('--state', type=Path, required=True)
    configured.add_argument('--data', type=Path, required=True)
    configured.add_argument('--overrides', type=Path, help='JSON object of worldserver values written into the file')
    servers = commands.add_parser('run'); servers.add_argument('--state', type=Path, required=True)
    servers.add_argument('--data', type=Path, required=True); servers.add_argument('--timeout', type=float, default=600)
    servers.add_argument('--world-generation', help="the world data generation's own name, when it is mounted under another")
    servers.add_argument('--world-settings', type=Path, help=f"the owner's server settings ({SETTINGS_NAME}) for this start")
    args = parser.parse_args()
    try:
        if args.command == 'database':
            emit(event='done', result=setup_database(args.state, args.socket, args.mysql_version, args.timeout))
        elif args.command == 'world':
            emit(event='done', result=compose_world(args.store, terrain_dir=args.terrain_dir, terrain_zip=args.terrain_zip,
                                                    link=args.link, source_kind='esteria-map-pack' if args.link else 'prepared-world-data'))
        elif args.command == 'configure':
            overrides = json.loads(args.overrides.read_text()) if args.overrides else {}
            require(isinstance(overrides, dict) and all(re.fullmatch('[A-Za-z0-9_.]{1,128}', k) for k in overrides),
                    'owner settings must be a flat object of configuration keys')
            emit(event='done', result=configure(args.state, args.data, overrides))
        else:
            return run_servers(args.state, args.data, args.timeout, args.world_generation, args.world_settings)
        return 0
    except (Failure, db.BootstrapError, OSError, ValueError, KeyError, zipfile.BadZipFile, tarfile.TarError,
            subprocess.SubprocessError, json.JSONDecodeError) as error:
        emit(event='failed', reason=type(error).__name__, detail=str(error)[:2000])
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
