#!/usr/bin/env python3
"""Guest helper for AzerothCore servers: database, world data, configuration, backups, the two servers.

Runs inside the shared Ubuntu server runtime under PRoot, for whichever server the active profile's
recipe names (server_recipe.py); Esteria was the first and gave the mounts their names. The server's
programs are mounted at /esteria-server-programs, its content at /esteria-server-content, the
profile's private work directory at /work (MySQL state in /work/state, laid out by mysql_bootstrap.py).

It follows AzerothCore's own way of running a server (EsteriaWoW's image recipe, apps/docker):
dbimport creates and updates the auth, characters and world databases, with every update the server
ships (released, pending, custom, module SQL); the servers then run with updates disabled, and
mod-playerbots maintains its own database at world server start. When the profile's server revision
changes, the same dbimport brings the prepared database forward: after a backup of the accounts and
characters, and behind an undo copy of the whole database (server_backup.py). The stock profile's
helpers and their pins are not used for any of this.

Every command prints one JSON object per line on stdout. Credentials and character names never appear
in arguments, output or logs; the private MySQL option and configuration files are mode 0600.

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
import stat
import struct
import subprocess
import sys
import tarfile
import time
import uuid
import zipfile
import zlib

if __package__:
    from . import mysql_bootstrap as db, provision_local_realm as realm, provision_local_account as account
    from . import server_backup as backup, server_recipe as recipes, source_archive, world_config_overrides as world_settings
    from .owned_process_group import OwnedGroup
else:
    import mysql_bootstrap as db
    import provision_local_realm as realm
    import provision_local_account as account
    import server_backup as backup
    import server_recipe as recipes
    import source_archive
    import world_config_overrides as world_settings
    from owned_process_group import OwnedGroup

SCOPE = 'esteria-profile'
PROGRAMS = Path('/esteria-server-programs')
CONTENT = Path('/esteria-server-content')
COMPILED_CONFIGURATION = Path('stage/etc')  # below /work, as -DCMAKE_INSTALL_PREFIX=/work/stage makes it
MYSQL = Path('/usr/bin/mysql')
AUTH_PORT, WORLD_PORT = 3724, 8085
TERRAIN = ('maps', 'vmaps', 'mmaps', 'Cameras')
SQL_DATABASES = ('acore_auth', 'acore_characters', 'acore_world')
DATABASE_RECEIPT, IMPORT_MARKER = 'esteria-database.json', 'database-import.json'
# The official AzerothCore v20.0 terrain archive EsteriaWoW's prepare_data.py installs.
OFFICIAL_TERRAIN_SHA256 = 'a3d4df635ae6c2c8f08052c32a79e0f806955150ad36b014a823dd08a32a4610'
MAP_MAGIC, MAP_VERSION, CLIENT_BUILD = b'MAPS', 9, 12340
VMAP_MAGIC = b'VMAP_4.8'
MMAP_MAGIC, MMAP_VERSION = 0x4D4D4150, 20
MAX_TERRAIN_FILES = 200_000
MAX_TERRAIN_BYTES = 64 << 30
LOG_LIMIT = 256 << 10
LAST_WORDS = 12_000  # characters of a failed program's log that go with its failure
# Module listeners stay on this device: the client reaches them at 127.0.0.1, and the templates
# would otherwise bind some of them to every network the handheld joins. A module setting that
# names its listener's address (AzerothPlex.BindAddress, Battlemon.Sidecar.Bind, LauncherApi.Bind
# in the pinned modules) is matched by name, whatever the module's file is called.
LOOPBACK = '"127.0.0.1"'
LISTENER_BIND = re.compile(r'^[ \t]*([A-Za-z0-9_.]+(?:Bind|BindAddress|BindIP))[ \t]*=', re.M)
# Keys configure() writes that remain the owner's choice in server settings (the policy leaves them
# open); every other key it writes is reserved by config/esteria-world-config-policy.json.
OWNER_CHOICES = frozenset({
    'vmap.enableLOS', 'vmap.enableHeight', 'MoveMaps.Enable', 'Warden.Enabled',
    'AiPlayerbot.RandomBotAutologin', 'AiPlayerbot.MinRandomBots', 'AiPlayerbot.MaxRandomBots',
    'AiPlayerbot.RandomBotAccountCount', 'AiPlayerbot.RandomBotMaps',
    'Playerbots.RandomBotAutologin', 'Playerbots.MinRandomBots', 'Playerbots.MaxRandomBots', 'Playerbots.RandomBotAccountCount'})
# How much a server may take from the device (--load): 0 what the recipe says, up to 3, the least. The app chooses it
# from the device's memory, and goes one step down when Android ended a session for memory. These settings decide
# memory and processor time in any AzerothCore server that has them, found by name in its own templates: at 0 they
# limit what a template asks for where the recipe says nothing, above 0 also what the recipe says. Nothing is raised.
LOADS = (0, 1, 2, 3)
LOAD_LIMITS = (
    (re.compile(r'(?:AiPlayerbot|Playerbots)\.(?:Min|Max)RandomBots'), (80, 40, 20, 0)),
    (re.compile(r'NpcBot\.WanderingBots\.Continents\.Count'), (300, 150, 75, 0)),
    (re.compile(r'Auctionator\.(?:Alliance|Horde|Neutral)Seller\.MaxAuctions'), (2000, 1000, 500, 200)),
    (re.compile(r'MapUpdate\.Threads'), (2, 2, 1, 1)))
SETTINGS_NAME = 'world-overrides.json'


class Failure(Exception):
    """What went wrong; ``log``: the last words of the program that failed, from which the app reads the cause."""

    def __init__(self, reason, log: str = ''):
        super().__init__(reason)
        self.log = log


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


def check_programs(selection) -> None:
    """The mounted programs are the server revision the profile runs, with its client's quest capacity."""
    lock, built = PROGRAMS / 'provenance/sources.lock.json', PROGRAMS / 'provenance/server.json'
    require(lock.is_file() or built.is_file(), 'the server programs do not say which source they were built from')
    commits, slots = set(), set()
    if lock.is_file():
        document = json.loads(lock.read_text())
        commits.add(document['sources']['server']['commit']); slots.add(document['compatibility']['quest_log_slots'])
    if built.is_file():
        document = json.loads(built.read_text())
        commits.add(document.get('serverRevision', document['serverCommit'])); slots.add(document.get('questLogSlots', selection.recipe.quest_log_slots))
    require(commits == {selection.revision}, 'the server programs are another revision than the profile runs')
    require(slots == {selection.recipe.quest_log_slots}, "the server programs have another quest capacity than the profile's client")
    unpacked = CONTENT / 'metadata/content.json'
    if unpacked.is_file():
        require(json.loads(unpacked.read_text())['serverRevision'] == selection.revision, 'the server content is another revision than the profile runs')


def bind_revision(revision: str) -> str:
    """The shared realm/account helpers record a server revision; give them the profile's."""
    require(re.fullmatch('[0-9a-f]{40}', revision or ''), 'invalid server revision')
    realm.SERVER_REVISION = revision
    return revision


# ---------------------------------------------------------------- content from a stored source

def path_pattern(path: str) -> re.Pattern:
    """A recipe's content path: '*' stands for any characters of one name, and the path for all below it."""
    return re.compile('/'.join('[^/]*'.join(re.escape(piece) for piece in part.split('*')) for part in path.split('/')) + '(?:/(.*))?')


def content_names(name: str, include: list, place: list) -> list[str]:
    """Where a file of the source stands in the content: in its own place when the recipe includes it, and where it places it."""
    names = [name] if any(found[1] for pattern in include if (found := pattern.fullmatch(name))) else []
    for target, pattern in place:
        if found := pattern.fullmatch(name):
            names.append(target if found[1] is None else target + '/' + found[1])
    return names


def source_content(output: Path, selection, source: Path, parts: list, commit: str | None = None) -> dict:
    """The server's content folder (its SQL, Lua scripts and what else the recipe names) from the stored
    source this server is built from. Published complete or not at all; a finished folder is reused."""
    recipe, commit = selection.recipe, commit or selection.revision
    require(recipe.include, 'this recipe does not say which files of the source its server reads')
    require(recipe.revision(commit) == selection.revision, 'the stored source is another version than the profile runs')
    archives = [('', source)] + list(parts)
    record = dict(formatVersion=1, scope='azerrothmulti-server-content', recipe=recipe.id, serverRevision=selection.revision,
                  include=list(recipe.include), archives=[dict(path=path, **identity(archive)) for path, archive in archives]) | (
                      dict(place=recipe.place) if recipe.place else {})
    existing = output / 'metadata/content.json'
    if existing.is_file():
        saved = json.loads(existing.read_text())
        if {key: saved.get(key) for key in record} == record:
            return saved | dict(operation='reused')
    include = [path_pattern(item) for item in recipe.include]
    place = [(target, path_pattern(item)) for target, item in recipe.place.items()]
    output.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    staging = output.with_name('.' + output.name + '.' + uuid.uuid4().hex); staging.mkdir(mode=0o700)
    files, total, reported = 0, 0, 0
    try:
        placed = {}
        for prefix, path in archives:
            emit(event='phase', phase='content', detail=prefix or 'server')
            archive = source_archive.SourceArchive(path)
            # GitHub writes the commit into the archive: the source itself says what it is.
            require(prefix or archive.commit in (None, commit), 'the stored source is another commit than the profile runs')
            for member in archive.members():
                # Links are never part of what a server reads from its content.
                name = (prefix + '/' if prefix else '') + member.name
                targets, opened = content_names(name, include, place) if member.link is None else [], member.open
                if len(targets) > 1:
                    # A tar is read once through: a file with two places waits in between.
                    waiting = staging / '.member'
                    with member.open() as incoming, waiting.open('wb') as outgoing:
                        shutil.copyfileobj(incoming, outgoing, 1 << 20)
                    opened = lambda waiting=waiting: waiting.open('rb')
                for target_name in targets:
                    target = staging / target_name
                    if target_name != name:
                        # Of several files a pattern places in one spot, the last by name counts (they carry dates).
                        if placed.get(target_name, '') > name:
                            continue
                        placed[target_name] = name; target.unlink(missing_ok=True)
                    files += 1; total += member.size
                    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                    size = 0
                    with opened() as incoming, target.open('xb') as outgoing:
                        for block in source_archive.blocks(incoming, name.endswith('.gz') and not target_name.endswith('.gz')):
                            size += len(block); outgoing.write(block)
                            require(size <= 4 << 30, 'the server content exceeds its bounds')
                    total += size - member.size
                    require(files <= 200_000 and total <= 16 << 30, 'the server content exceeds its bounds')
                    if total - reported >= 64 << 20:
                        reported = total; emit(event='progress', phase='content', files=files, bytes=total)
        (staging / '.member').unlink(missing_ok=True)
        for target_name in recipe.place:
            require((staging / target_name).exists(), f'the stored source has nothing for {target_name} (the recipe takes it from {recipe.place[target_name]})')
        require((staging / 'data/sql/base/db_world').is_dir() and (staging / 'data/sql/base/db_auth').is_dir() and
                (staging / 'data/sql/base/db_characters').is_dir(), 'the stored source has no AzerothCore database files (data/sql/base)')
        # Update folders that hold nothing are not in an archive, but the updater wants them there.
        for name in ('db_auth', 'db_characters', 'db_world'):
            for folder in ('updates', 'custom', 'updates/pending_', 'archive'):
                (staging / 'data/sql' / (folder + name if folder.endswith('_') else folder + '/' + name)).mkdir(mode=0o700, parents=True, exist_ok=True)
        record |= dict(files=files, bytes=total)
        atomic_json(staging / 'metadata/content.json', record)
        if output.exists():
            shutil.rmtree(output)
        os.rename(staging, output); db.sync_directory(output.parent)
        return record | dict(operation='unpacked')
    except BaseException:
        shutil.rmtree(staging, ignore_errors=True)
        raise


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
        lines.append("# Settings of this app's profile that the template leaves to their defaults.")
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


def defined(template: str) -> set[str]:
    return set(re.findall(r'^[ \t]*([A-Za-z0-9_][A-Za-z0-9_.\-]*)[ \t]*=', template, re.M))


def template_value(template: str, key: str) -> str | None:
    found = re.search(r'^[ \t]*' + re.escape(key) + r'[ \t]*=[ \t]*"?([^"\r\n]*?)"?[ \t]*$', template, re.M)
    return found[1] if found else None


def limited(template: str, settings: dict, recipe: dict, load: int) -> dict:
    """The settings with this load's limits (LOAD_LIMITS); ``recipe``: the values that are the recipe's own."""
    limits = {}
    for key in defined(template) | set(settings):
        for pattern, limit in LOAD_LIMITS:
            if pattern.fullmatch(key) and (load or key not in recipe):
                value = str(settings.get(key, template_value(template, key) or ''))
                if re.fullmatch('[0-9]{1,9}', value) and int(value) > limit[load]:
                    limits[key] = limit[load]
    settings = settings | limits
    # Without random bots nothing logs them in; mod-playerbots was renamed once, so both names are known.
    for prefix in ('AiPlayerbot.', 'Playerbots.'):
        if settings.get(prefix + 'MaxRandomBots') == 0 and prefix + 'RandomBotAutologin' in defined(template) and prefix + 'RandomBotAutologin' not in recipe:
            settings[prefix + 'RandomBotAutologin'] = 0
    return settings


def automatic_settings(template: str, password: str) -> dict:
    """What any AzerothCore server needs here, for the keys its own templates define.

    A Lua engine finds the server's scripts in its content; mod-playerbots gets its database, as many
    random bots as the load allows (limited) with accounts to match, and opens no command port."""
    keys, settings = defined(template), {}
    scripts = CONTENT / 'lua_scripts'
    for engine, enabled in (('Eluna', 1), ('ALE', 'true')):
        if engine + '.ScriptPath' in keys and scripts.is_dir():
            settings[engine + '.ScriptPath'] = quoted(scripts)
            if engine + '.Enabled' in keys:
                settings[engine + '.Enabled'] = enabled
    if 'PlayerbotsDatabaseInfo' in keys:
        settings['PlayerbotsDatabaseInfo'] = database_info(password, 'acore_playerbots')
    for prefix in ('AiPlayerbot.', 'Playerbots.'):
        for key in ('RandomBotAccountCount', 'CommandServerPort'):  # 0: as many accounts as the bots need, and no port
            if prefix + key in keys:
                settings[prefix + key] = 0
    return settings


def recipe_settings(selection, name: str, *, state: Path, data: Path, password: str) -> dict:
    """The recipe's own values for one configuration file, placeholders expanded."""
    return {key: selection.recipe.expand(text, content=CONTENT, data=data, state=state,
                                         database_info=lambda database: database_info(password, database))
            for key, text in selection.recipe.settings.get(name, {}).items()}


def world_settings_for(selection, template: str, state: Path, data: Path, logs: Path, password: str, load: int = 0) -> dict:
    """The worldserver.conf values the app writes over the template."""
    recipe = recipe_settings(selection, 'worldserver.conf', state=state, data=data, password=password)
    return limited(template, common_settings(state, logs, password) | {
        'WorldDatabaseInfo': database_info(password, 'acore_world'),
        'CharacterDatabaseInfo': database_info(password, 'acore_characters'),
        'DataDir': quoted(data), 'RealmID': 1, 'WorldServerPort': WORLD_PORT, 'BindIP': quoted('127.0.0.1'),
        'Updates.EnableDatabases': 0, 'Console.Enable': 0, 'Ra.Enable': 0, 'SOAP.Enabled': 0,
        'PidFile': quoted(state / 'run/worldserver.pid'), 'vmap.enableLOS': 1, 'vmap.enableHeight': 1,
        'MoveMaps.Enable': 1, 'Appender.Console': '"1,3,0"', 'MaxCoreStuckTime': 0,
        # Warden asks the player's client to run checking code. The app's own client does not, and a recent AzerothCore
        # throws a client out that has not answered after ten minutes; here the player owns the server too.
        'Warden.Enabled': 0,
    } | automatic_settings(template, password) | recipe, recipe, load)


def module_settings_for(selection, template: str, text: str, state: Path, data: Path, password: str, load: int = 0) -> dict:
    """The values the app writes over one module template (named as installed, *.conf.dist)."""
    recipe = recipe_settings(selection, 'modules/' + template[:-len('.dist')], state=state, data=data, password=password)
    return limited(text, {key: LOOPBACK for key in LISTENER_BIND.findall(text)} | automatic_settings(text, password) | recipe, recipe, load)


def configure(state: Path, data: Path, selection, overrides: dict | None = None, load: int = 0) -> dict:
    """Write authserver.conf, worldserver.conf and every module's .conf into state/config.

    The files hold the templates with the app's and the recipe's values only; the owner's server settings
    reach the worldserver at each start as AzerothCore overrides (run --world-settings), so these files
    stay the defaults the app's settings screen shows."""
    password = db.read_secret(state / 'accounts/database-secret')
    logs, config = state / 'logs/servers', state / 'config'
    logs.mkdir(mode=0o700, parents=True, exist_ok=True)
    base = common_settings(state, logs, password)
    auth = base | {'RealmServerPort': AUTH_PORT, 'BindIP': quoted('127.0.0.1'), 'Updates.EnableDatabases': 0,
                   'PidFile': quoted(state / 'run/authserver.pid'), 'Appender.Console': '"1,3,0"'}
    auth |= recipe_settings(selection, 'authserver.conf', state=state, data=data, password=password)
    template = (PROGRAMS / 'etc/worldserver.conf.dist').read_text()
    world = world_settings_for(selection, template, state, data, logs, password, load)
    world |= dict(overrides or {})
    (state / 'run').mkdir(mode=0o700, exist_ok=True)
    written, loaded = {}, dict(world)
    for name, source, settings in (('authserver', (PROGRAMS / 'etc/authserver.conf.dist').read_text(), auth), ('worldserver', template, world)):
        text = overlay(source, settings)
        write_private_if_changed(config / f'{name}.conf', text); written[name + '.conf'] = hashlib.sha256(text.encode()).hexdigest()
    modules = PROGRAMS / 'etc/modules'
    for template in sorted(modules.glob('*.conf.dist')) if modules.is_dir() else []:
        source = template.read_text()
        settings = module_settings_for(selection, template.name, source, state, data, password, load)
        loaded |= settings
        text = overlay(source, settings)
        target = config / 'modules' / template.name[:-len('.dist')]
        write_private_if_changed(target, text); written['modules/' + target.name] = hashlib.sha256(text.encode()).hexdigest()
    # A module the installed programs no longer ship leaves no file behind for the settings screen.
    if (config / 'modules').is_dir():
        for stale in sorted((config / 'modules').glob('*.conf')):
            if 'modules/' + stale.name not in written and stale.is_file() and not stale.is_symlink():
                stale.unlink()
    # What the servers run with, by name and number, for the log.
    emit(event='phase', phase='server-load', load=load, detail=', '.join(
        f'{key} {value}' for key, value in sorted(loaded.items()) if any(pattern.fullmatch(key) for pattern, _ in LOAD_LIMITS))[:600])
    unknown = sorted(set(selection.recipe.settings) - set(written))
    if unknown:
        emit(event='phase', phase='recipe-files-missing', detail=', '.join(unknown)[:300])
    return written


def link_compiled_configuration(state: Path) -> Path:
    """AzerothCore as published looks for its modules' files where it was configured to be installed, not beside
    the worldserver.conf it is given. Every server here is built with one prefix (runtime/source_kit.py), whose
    configuration folder is a link to the profile's own; servers patched to look beside theirs ignore it."""
    folder = state.parent / COMPILED_CONFIGURATION
    folder.parent.mkdir(mode=0o700, exist_ok=True)
    target = os.path.relpath(state / 'config', folder.parent)
    if not folder.is_symlink() or os.readlink(folder) != target:
        folder.unlink(missing_ok=True); folder.symlink_to(target)
    return folder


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


def database_receipt(state: Path) -> dict | None:
    """The prepared database's record, or None before its first setup finished."""
    path = state / DATABASE_RECEIPT
    if not path.exists():
        return None
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 1 << 20, 'the database record is not a plain file')
    receipt = json.loads(path.read_text())
    require(receipt.get('formatVersion') == 1 and receipt.get('scope') == SCOPE + '-database' and
            re.fullmatch('[0-9a-f]{40}', receipt.get('serverRevision', '')), 'the database record is unreadable; preserving the database')
    return receipt


def error_lines(log: Path, limit: int = 1500) -> str:
    """The updater's own complaints: the file it could not apply, never credentials."""
    text = re.sub(r'\x1b\[[0-9;]*m', '', tail(log, 1 << 20))
    lines = [line for line in text.splitlines() if re.search(r'ERROR|Applying of file|failed|Failed', line)]
    text = '\n'.join(lines[-12:]) or tail(log, limit)
    return text[-limit:]


def sql_source(selection, run: Path, *, view: bool = False) -> Path:
    """The folder dbimport reads: the server's content, or a view of its SQL with the recipe's corrections.

    The view is folders of links to the content's own files. A file that names one of the recipe's database
    aliases is written out with the app's name in its place (always the same bytes, because the updater
    remembers each file by its hash), and a file the recipe skips is not there."""
    recipe = selection.recipe
    if not recipe.aliases and not recipe.skip and not view:
        return CONTENT
    view, rewritten, skipped = run / 'source', [], []
    names = {name.encode(): target.encode() for name, target in recipe.aliases.items()}
    pattern = re.compile(rb'(?<![A-Za-z0-9_])(' + b'|'.join(map(re.escape, sorted(names))) + rb')(?![A-Za-z0-9_])') if names else None
    for top in ('data/sql', 'modules'):
        for folder, _, files in os.walk(CONTENT / top):
            relative = Path(folder).relative_to(CONTENT)
            (view / relative).mkdir(mode=0o700, parents=True, exist_ok=True)
            for file in files:
                name = (relative / file).as_posix()
                if not file.endswith('.sql'):
                    continue
                if name in recipe.skip:
                    skipped.append(name); continue
                source = CONTENT / name
                text = source.read_bytes() if pattern is not None else b''
                if pattern is not None and any(alias in text for alias in names) and pattern.search(text):
                    with (view / name).open('xb') as target:
                        target.write(pattern.sub(lambda found: names[found[1]], text))
                    rewritten.append(name)
                else:
                    (view / name).symlink_to(source)
    if rewritten or skipped:
        emit(event='phase', phase='sql-corrections', detail=f'{len(rewritten)} files name another database, {len(skipped)} left out',
             rewritten=rewritten[:32], skipped=skipped[:32])
    return view


# MySQL's words for "that is not there": a column, a key's column, a table, a routine. Another file may bring it.
MISSING_OBJECT = frozenset({'1054', '1072', '1146', '1305'})
MAX_PASSES = 8


def statements(text: str) -> list[str]:
    """The SQL statements of a file, comments removed; enough of a splitter to see what each begins with."""
    found, current, delimiter = [], [], ';'
    token = re.compile(r"""(?P<comment>(?:--(?=\s|$)|\#)[^\n]*|/\*(?!!).*?\*/)|(?P<quoted>'(?:[^'\\]|\\.|'')*'|"(?:[^"\\]|\\.|"")*"|`[^`]*`)|"""
                       r"""(?P<delimiter>^[ \t]*DELIMITER[ \t]+(?P<word>\S+)[^\n]*$)""", re.S | re.M | re.I)
    position = 0

    def add(plain: str) -> None:
        *whole, rest = plain.split(delimiter)
        for part in whole:
            found.append(''.join(current) + part); current.clear()
        current.append(rest)
    for match in token.finditer(text):
        add(text[position:match.start()]); position = match.end()
        if match['quoted']: current.append(match['quoted'])
        elif match['delimiter']: delimiter = match['word']
        else: current.append(' ')
    add(text[position:]); found.append(''.join(current))
    return [' '.join(part.split()) for part in found if part.strip()]


def repeatable(text: str) -> bool:
    """Whether running these statements a second time leaves what the first run left.

    A failed update has run up to its failing statement, for good: the updater uses no transaction. It may
    only be run again when everything before that clears or replaces what it writes."""
    cleared = set()
    for statement in statements(text):
        head = statement[:400]
        if re.match(r'(SET|USE|SELECT|SHOW|DO|LOCK|UNLOCK|START|BEGIN|COMMIT)\b', head, re.I):
            continue
        name = re.match(r'(?:TRUNCATE(?: TABLE)?|DELETE(?: IGNORE)? FROM|DROP (?:TEMPORARY )?(?:TABLE|VIEW|PROCEDURE|FUNCTION|TRIGGER) IF EXISTS) `?(\w+)', head, re.I)
        if name:
            cleared.add(name[1].lower()); continue
        if re.match(r'(REPLACE|INSERT IGNORE|CREATE (TEMPORARY )?TABLE IF NOT EXISTS)\b', head, re.I):
            continue
        name = re.match(r'(?:INSERT INTO|CREATE (?:DEFINER ?= ?\S+ )?(?:TEMPORARY )?(?:TABLE|VIEW|PROCEDURE|FUNCTION|TRIGGER)) `?(\w+)', head, re.I)
        if name and (name[1].lower() in cleared or re.search(r'\bON DUPLICATE KEY UPDATE\b', statement, re.I)):
            continue
        # An assignment of plain values; "x = x + 1" and joins are not.
        if re.match(r'UPDATE `?\w+`?(?: AS)?(?: `?\w+`?)? SET ', head, re.I) and \
                not re.search(r"=\s*[`\w.]*[A-Za-z_`][\w`.]*\s*[-+*/|&]", statement.split(' WHERE ')[0], re.I):
            continue
        return False
    return True


def failed_updates(log: Path, source: Path) -> list[dict]:
    """The files dbimport could not apply, in order: where each lies, its database, and MySQL's error."""
    text = re.sub(r'\x1b\[[0-9;]*m', '', tail(log, 8 << 20))
    # The mysql client writes its error straight to the log, in the middle of the updater's buffered text.
    pattern = re.compile(r"ERROR (\d+)(?: \(\w+\))?(?: at line (\d+))?(?: in file: '[^']*')?: ([^\n]*)\n")
    errors = pattern.findall(text)
    rows = []
    for path, database in re.findall(r"Applying of file '([^'\n]+)' to database '(\w+)' failed", pattern.sub('', text)):
        path = Path(path)
        require(path.is_relative_to(source), 'the updater failed on a file outside the server\'s content')
        rows.append(dict(file=path.relative_to(source).as_posix(), database=database, code='', line=0, error=''))
    if len(errors) == len(rows):
        for row, (code, line, message) in zip(rows, errors):
            row.update(code=code, line=int(line or 0), error=message[:300])
    return rows


def may_run_again(row: dict, source: Path) -> bool:
    """An update that may find what it misses once the others are in, and does no harm by starting over."""
    if row['file'].startswith('data/sql/base/') or not row['line']:
        return False
    if row['code'] not in MISSING_OBJECT and not row['file'].startswith('modules/'):
        return False
    lines = (source / row['file']).read_text(encoding='utf-8', errors='replace').split('\n')
    # MySQL names the line the failed statement begins on; another one before it there would go unseen.
    return row['line'] <= len(lines) and not re.search(r';\s*[^\s#-]', lines[row['line'] - 1]) and repeatable('\n'.join(lines[:row['line'] - 1]))


def may_be_left_out(row: dict) -> bool:
    """World content of a module: the server runs without it. Characters, accounts and the core never go without."""
    return row['file'].startswith('modules/') and row['database'] == 'acore_world'


def run_dbimport(state: Path, socket_path: Path | None, password: str, timeout: float, selection) -> dict:
    """AzerothCore's own updater over the profile's three databases, from the mounted content.

    It runs in its dry-run mode, which applies everything, carries on past a file that fails and reports the
    failures at the end. Such a file often only came too early (it uses a table a later one creates), so the
    failed ones run again once the others are in. A module's world content that still fails is left out and
    recorded; anything else that fails ends the step, and the caller undoes it."""
    run = state / ('run/dbimport-' + uuid.uuid4().hex[:12])
    run.mkdir(mode=0o700, parents=True)
    logs = state / 'logs/servers'; logs.mkdir(mode=0o700, parents=True, exist_ok=True)
    source = sql_source(selection, run)
    settings = common_settings(state, logs, password) | {
        'WorldDatabaseInfo': database_info(password, 'acore_world'),
        'CharacterDatabaseInfo': database_info(password, 'acore_characters'),
        'TempDir': quoted(run), 'Updates.EnableDatabases': 7, 'Updates.AutoSetup': 1, 'Updates.Redundancy': 1,
        'Updates.AllowRehash': 1, 'Updates.ArchivedRedundancy': 0, 'Updates.AllowedModules': '"all"',
        'Updates.CleanDeadRefMaxCount': 3, 'Updates.ExceptionShutdownDelay': 0, 'Database.Reconnect.Attempts': 5}
    for label in ('Login', 'World', 'Character'):
        settings[label + 'Database.WorkerThreads'] = settings[label + 'Database.SynchThreads'] = 1
    configuration, template = run / 'dbimport.conf', (PROGRAMS / 'etc/dbimport.conf.dist').read_text()
    environment = {'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8', 'LC_ALL': 'C.UTF-8', 'AC_DISABLE_INTERACTIVE': '1',
                   'MYSQL_TEST_LOGIN_FILE': os.devnull}
    started, digests, again, left_out, late, mode = time.monotonic(), hashlib.sha256(), None, [], set(), ['--dry-run']
    try:
        for number in range(MAX_PASSES):
            write_private(configuration, overlay(template, settings | {'SourceDirectory': quoted(source)}))
            log = run / f'dbimport-{number}.log'
            emit(event='phase', phase='dbimport' if again is None else 'dbimport-again', detail='' if again is None else f'{len(again)} updates')
            code = run_logged([str(PROGRAMS / 'bin/dbimport'), *mode, '--config', str(configuration)], log, cwd=run, env=environment,
                              timeout=max(1, timeout - (time.monotonic() - started)))
            digests.update(log.read_bytes())
            if code != 0 and mode and re.search(r"unrecogni[sz]ed option", tail(log)):
                mode = []  # an updater from before that mode: it stops at the first failure
                continue
            failures = failed_updates(log, source)
            if code == 0 and not failures:
                break
            names = {row['file'] for row in failures}
            require(all(re.fullmatch(r"[^'\\]+", name) for name in names), 'an update has a name the app cannot handle')
            stopped = [row for row in failures if not may_be_left_out(row) and (names == again or not may_run_again(row, source))]
            if stopped or not failures or number == MAX_PASSES - 1:
                # The last complete log stays for the support bundle; the run folder holds the credentials and goes.
                with contextlib.suppress(OSError):
                    write_private(logs / 'dbimport-failed.log', tail(log, 1 << 20))
                reason = '; '.join(f"{row['file']} line {row['line']}: {row['error']}" for row in stopped[:3]) or error_lines(log)
                raise Failure(f"the server's database updater failed (exit {code}): {reason}")
            # The updater notes a failed file as applied in this mode; it is not.
            with connected(state, socket_path) as (connection, _, _):
                for row in failures:
                    connection.query(f"DELETE FROM `{row['database']}`.`updates` WHERE name='{PurePosixPath(row['file']).name}'")
            late |= names
            gone = failures if names == again else [row for row in failures if not may_run_again(row, source)]
            left_out += [{key: row[key] for key in ('file', 'line', 'error')} for row in gone]
            for row in gone:
                emit(event='phase', phase='update-left-out', detail=f"{row['file']} (line {row['line']}: {row['error']})")
            if gone and source == CONTENT:
                source = sql_source(selection, run, view=True)
            for row in gone:
                (source / row['file']).unlink()
            again = names - {row['file'] for row in gone}
            if not again:
                break
    finally:
        shutil.rmtree(run, ignore_errors=True)
    late = sorted(late - {row['file'] for row in left_out})
    if late:
        emit(event='phase', phase='updates-out-of-order', detail=', '.join(late)[:1000])
    return dict(seconds=round(time.monotonic() - started, 1), logSha256=digests.hexdigest(), late=late[:64], leftOut=left_out[:64])


def database_counts(connection) -> tuple[dict, dict]:
    counts = {}
    for name in SQL_DATABASES:
        counts[name] = int(connection.query(f'SELECT COUNT(*) FROM `{name}`.`updates`')[0])
        require(counts[name] > 0, f'{name} has no applied updates after dbimport')
    return counts, {name: backup.table_count(connection, name) for name in SQL_DATABASES}


def applied_names(connection) -> set[str]:
    """Names of the updates the accounts and characters databases say they have."""
    return {row for name in ('acore_auth', 'acore_characters') for row in connection.query(f'SELECT name FROM `{name}`.`updates`')}


def advance_account(state: Path, receipt: dict, previous: str, revision: str) -> None:
    """The app's own account record follows the database to the new server revision; nothing else in it changes."""
    path = state / backup.JOURNAL
    if not path.exists() or previous == revision:
        return
    bind_revision(previous)
    try:
        intent = account.read_intent(path, receipt)
    finally:
        bind_revision(revision)
    atomic_json(path, intent | {'serverRevision': revision})


@contextlib.contextmanager
def connected(state: Path, socket_path: Path | None):
    password = db.read_secret(state / 'accounts/database-secret')
    with db.option_file(state, 'esteria', password) as options, db.Mysql(MYSQL, options, socket_path) as connection:
        yield connection, options, password


def make_backup(state: Path, connection, options: Path, socket_path: Path | None, receipt: dict, *, reason: str,
                recipe: str, revision: str, version: str) -> dict:
    manifest = backup.create(state, connection, options, socket_path, reason=reason, recipe=recipe, revision=revision, version=version,
                             uuid=receipt['uuid'], progress=lambda name: emit(event='phase', phase='backup', detail=name))
    # Counts only: the names stay in the private manifest.
    emit(event='phase', phase='backup-ready', detail=manifest['id'])
    return manifest


def record_database(state: Path, selection, receipt: dict, connection, imported: dict, *, history: list, backup_id: str | None) -> dict:
    counts, tables = database_counts(connection)
    realm_operation = realm.configure_row(connection)
    account_operation = account.configure_account(connection, state, receipt)
    inventory = CONTENT / 'metadata/content-inventory.json'
    result = dict(formatVersion=1, scope=SCOPE + '-database', recipe=selection.recipe.id, serverRevision=selection.revision,
                  mysqlUuid=receipt['uuid'], appliedUpdates=counts, tables=tables, realm=realm_operation, account=account_operation,
                  sqlPolicy='azerothcore-dbimport-all-updates', programs=identity(PROGRAMS / 'bin/dbimport'),
                  contentInventory=identity(inventory) if inventory.is_file() else None,
                  dbimportSeconds=imported['seconds'], dbimportLogSha256=imported['logSha256'], history=history[-32:],
                  updatesOutOfOrder=imported['late'], updatesLeftOut=imported['leftOut'],
                  backup=backup_id, gameplayQualified=False)
    atomic_json(state / DATABASE_RECEIPT, result)
    return result


def setup_database(state: Path, socket_path: Path | None, version: str, timeout: float, selection) -> dict:
    """First setup, or the update of a prepared database to the server revision the profile now runs."""
    check_programs(selection)
    revision = bind_revision(selection.revision)
    db.exact_version(version)
    receipt = db.verify(MYSQL, state, version)
    previous = database_receipt(state)
    if previous is None:
        return first_setup(state, socket_path, version, timeout, selection, receipt)
    require(previous['mysqlUuid'] == receipt['uuid'], 'the prepared database belongs to another MySQL instance; preserving it')
    require(previous.get('recipe', selection.recipe.id) == selection.recipe.id, 'the prepared database belongs to another server recipe')
    if previous['serverRevision'] == revision:
        with connected(state, socket_path) as (connection, _, _):
            realm.configure_row(connection, verify_only=False)
            account.configure_account(connection, state, receipt, verify_only=True)
        return previous | dict(operation='already-prepared')
    undo = backup.guard(state)
    require(undo is not None and undo['phase'] == 'pending' and undo['target'] == revision,
            'a server update runs only behind an undo copy of the database')
    emit(event='phase', phase='update', detail=previous['serverRevision'][:8] + ' to ' + revision[:8])
    with connected(state, socket_path) as (connection, options, password):
        saved = make_backup(state, connection, options, socket_path, receipt, reason='before-update', recipe=selection.recipe.id,
                            revision=previous['serverRevision'], version=version)
    imported = run_dbimport(state, socket_path, password, timeout, selection)
    emit(event='phase', phase='realm-and-account', importSeconds=imported['seconds'])
    advance_account(state, receipt, previous['serverRevision'], revision)
    history = list(previous.get('history', [])) + [{'from': previous['serverRevision'], 'to': revision, 'at': int(time.time()), 'backup': saved['id'],
                                                    'updatesBefore': previous.get('appliedUpdates')}]
    with connected(state, socket_path) as (connection, _, _):
        return record_database(state, selection, receipt, connection, imported, history=history, backup_id=saved['id']) | dict(operation='updated')


def first_setup(state: Path, socket_path: Path | None, version: str, timeout: float, selection, receipt: dict) -> dict:
    marker = state / IMPORT_MARKER
    interrupted = json.loads(marker.read_text()) if marker.is_file() else None
    with connected(state, socket_path) as (connection, _, password):
        existing = {name: backup.table_count(connection, name) for name in SQL_DATABASES}
        if interrupted is not None and interrupted.get('phase') == 'importing':
            # The first import never finished, so nobody has played on it. Its files cannot run twice.
            require(not (state / backup.JOURNAL).exists(), 'an unfinished import has an account record; preserving the database')
            emit(event='phase', phase='restarting-interrupted-import')
            for name in SQL_DATABASES:
                backup.recreate(connection, name, selection.recipe.collation)
            existing = dict.fromkeys(SQL_DATABASES, 0)
        if not any(existing.values()):
            for name in SQL_DATABASES:
                connection.query(f'ALTER DATABASE `{name}` CHARACTER SET utf8mb4 COLLATE {selection.recipe.collation}')
            atomic_json(marker, dict(formatVersion=1, phase='importing', serverRevision=selection.revision, startedAt=int(time.time())))
    imported = run_dbimport(state, socket_path, password, timeout, selection)
    if marker.is_file():
        atomic_json(marker, dict(formatVersion=1, phase='imported', serverRevision=selection.revision))
    emit(event='phase', phase='realm-and-account', importSeconds=imported['seconds'])
    with connected(state, socket_path) as (connection, _, _):
        result = record_database(state, selection, receipt, connection, imported, history=[], backup_id=None)
    marker.unlink(missing_ok=True)
    return result | dict(operation='created')


def backup_database(state: Path, socket_path: Path | None, version: str, reason: str) -> dict:
    receipt = db.verify(MYSQL, state, version)
    prepared = database_receipt(state)
    require(prepared is not None, 'there are no accounts and characters to back up yet')
    with connected(state, socket_path) as (connection, options, _):
        manifest = make_backup(state, connection, options, socket_path, receipt, reason=reason, recipe=prepared.get('recipe', ''),
                               revision=prepared['serverRevision'], version=version)
    return dict(id=manifest['id'], characterCount=manifest['characterCount'], accountCount=manifest['accountCount'],
                bytes=sum(row['bytes'] for row in manifest['databases'].values()))


def restore_backup(state: Path, socket_path: Path | None, version: str, timeout: float, selection, name: str) -> dict:
    """Bring back a backup's accounts and characters, then this server's own updates on top of them.

    The current ones are backed up first, and the whole step runs behind an undo copy. A backup from an
    older revision (or another installation) is brought forward by the same updater that updates servers:
    its `updates` tables came with it."""
    require(backup.IDENTIFIER.fullmatch(name), 'unknown backup')
    check_programs(selection)
    revision = bind_revision(selection.revision)
    receipt = db.verify(MYSQL, state, version)
    prepared = database_receipt(state)
    require(prepared is not None and prepared['serverRevision'] == revision, 'prepare the server before restoring a backup')
    undo = backup.guard(state)
    require(undo is not None and undo['phase'] == 'pending' and undo['operation'] == 'restore', 'a restore runs only behind an undo copy of the database')
    folder = state / backup.FOLDER / name
    emit(event='phase', phase='backup-check')
    manifest = backup.verify(folder)
    require(manifest['recipe'] in ('', selection.recipe.id), f"this backup belongs to another server ({manifest['recipe']})")
    with connected(state, socket_path) as (connection, options, password):
        saved = make_backup(state, connection, options, socket_path, receipt, reason='before-restore', recipe=selection.recipe.id,
                            revision=revision, version=version)
        known = applied_names(connection) | {path.name for path in CONTENT.rglob('*.sql')}
        for database, row in manifest['databases'].items():
            emit(event='phase', phase='restore', detail=database)
            backup.recreate(connection, database, selection.recipe.collation)
            backup.load(folder, database, row, options, socket_path, state / f'run/restore-{uuid.uuid4().hex[:12]}.err', timeout=timeout)
        foreign = applied_names(connection) - known
        require(not foreign, f'this backup comes from a newer or different server version: {len(foreign)} of its database updates are '
                f'unknown to this server ({", ".join(sorted(foreign)[:3])})')
    if manifest.get('account') is not None:
        # The account record that belongs to the restored accounts; it now names this MySQL and this revision.
        document = json.loads((folder / 'account.json').read_text())
        require(type(document) is dict, "the backup's account record is unreadable")
        atomic_json(state / backup.JOURNAL, document | dict(serverRevision=revision, mysqlUuid=receipt['uuid'], mysqlVersion=receipt['version']))
    else:
        (state / backup.JOURNAL).unlink(missing_ok=True)
    imported = run_dbimport(state, socket_path, password, timeout, selection)
    emit(event='phase', phase='realm-and-account', importSeconds=imported['seconds'])
    with connected(state, socket_path) as (connection, _, _):
        result = record_database(state, selection, receipt, connection, imported, history=list(prepared.get('history', [])), backup_id=saved['id'])
    return dict(restored=name, savedFirst=saved['id'], serverRevision=result['serverRevision'], characterCount=manifest['characterCount'])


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


def child(source: Path, name: str) -> Path | None:
    """A data folder's own folder, whatever case a Windows copy gave it."""
    found = [path for path in source.iterdir() if path.name.lower() == name.lower()] if source.is_dir() else []
    require(len(found) <= 1, f'the data source has more than one {name} folder')
    return found[0] if found else None


def copy_terrain(source: Path, data: Path, progress, link: bool = False) -> dict:
    """Maps, vmaps, mmaps and Cameras from a prepared data directory; the source is only read.

    With link, files are hard-linked after their check (this profile's own immutable map pack, on
    the same storage); otherwise, and where a link is refused, they are copied. The stock world is
    always copied: a link would change its files' link counts, which its fast start records.
    """
    inventory, total = {}, 0
    for kind in TERRAIN:
        top = child(source, kind)
        if top is None and kind == 'Cameras':
            # Flight cameras are the one part a server runs without.
            emit(event='phase', phase='no-cameras', detail='the data source has no Cameras folder')
            continue
        require(top is not None and top.is_dir() and not top.is_symlink(), f'terrain source has no {kind}/')
        for path in sorted(top.rglob('*')):
            require(not path.is_symlink(), f'terrain links are refused: {path.name}')
            if not path.is_file():
                continue
            name = kind + '/' + path.relative_to(top).as_posix(); safe_member(name)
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


def copy_dbc(source: Path, data: Path, link: bool = False) -> tuple[dict, dict]:
    """The dbc folder (with any language folders) of a client extraction or of the owner's data folder."""
    if not source.exists():
        source = child(source.parent, source.name) or source
    require(source.is_dir() and not source.is_symlink(), 'the data source has no dbc folder')
    inventory, tables = {}, 0
    for path in sorted(source.rglob('*')):
        require(not path.is_symlink(), f'links are refused in the dbc folder: {path.name}')
        if not path.is_file():
            continue
        name = safe_member('dbc/' + path.relative_to(source).as_posix())
        require(path.stat().st_size <= 1 << 30 and len(inventory) < 4096, 'the dbc folder exceeds its bounds')
        if name.lower().endswith('.dbc'):
            with path.open('rb') as stream:
                head = stream.read(4)
            # Every 3.3.5a client has an empty CharVariations.dbc, which the extractors copy as it is.
            require(head in (b'WDBC', b''), f'{name}: not a DBC table')
            tables += head == b'WDBC' and '/' not in name[4:]
        target = data / name; target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        linked = False
        if link:
            with contextlib.suppress(OSError):
                os.link(path, target, follow_symlinks=False); linked = True
        if not linked:
            with path.open('rb') as incoming, target.open('xb') as outgoing:
                shutil.copyfileobj(incoming, outgoing, 1 << 20)
        inventory[name] = identity(target)
    # AzerothCore reads about 100 tables; a folder with a handful is not a server's.
    require(tables >= 60 and (data / 'dbc/Map.dbc').is_file(), f'the dbc folder is incomplete ({tables} tables)')
    digest = hashlib.sha256(json.dumps(inventory, sort_keys=True).encode()).hexdigest()
    return inventory, dict(kind='folder', files=len(inventory), inventorySha256=digest)


def extract_dbc(archive: Path, data: Path) -> tuple[dict, dict]:
    """The dbc folder of the official v20.0 archive (already checked by its hash)."""
    inventory = {}
    with zipfile.ZipFile(archive) as terrain:
        for member in terrain.infolist():
            parts = PurePosixPath(member.filename).parts
            if not parts or parts[0] != 'dbc' or member.is_dir():
                continue
            name = safe_member(member.filename)
            require(member.file_size <= 1 << 30, f'{name}: member too large')
            target = data / name; target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            with terrain.open(member) as incoming, target.open('xb') as outgoing:
                shutil.copyfileobj(incoming, outgoing, 1 << 20)
            inventory[name] = identity(target)
    require('dbc/Map.dbc' in inventory, 'the archive has no dbc folder')
    return inventory, dict(kind='azerothcore-client-data-v20.0', files=len(inventory))


def compose_world(store: Path, selection, *, terrain_dir: Path | None = None, terrain_zip: Path | None = None,
                  link: bool = False, source_kind: str = 'prepared-world-data', dbc: str = 'snapshot',
                  dbc_dir: Path | None = None, source: dict | None = None) -> dict:
    """Publish a new world data generation: terrain, plus the DBC tables the server reads.

    dbc: 'snapshot' (the server content's own archive), 'folder' or 'client' (dbc_dir), 'official-v20' (the archive)."""
    require((terrain_dir is None) != (terrain_zip is None), 'choose one terrain source')
    require(source_kind in ('prepared-world-data', 'esteria-map-pack', 'data-folder', 'refreshed'), 'unknown terrain source kind')
    require(dbc in recipes.DBC_SOURCES and (dbc in ('folder', 'client')) == (dbc_dir is not None), 'choose one DBC source')
    require(dbc != 'official-v20' or terrain_zip is not None, "the official DBC tables come with the official archive")
    for name in ('staging', 'generations'):
        (store / name).mkdir(mode=0o700, parents=True, exist_ok=True)
    staging = store / 'staging' / uuid.uuid4().hex
    data = staging / 'data'; data.mkdir(mode=0o700, parents=True)
    started = time.monotonic()
    progress = lambda files, size: emit(event='progress', phase='terrain', files=files, bytes=size)
    try:
        emit(event='phase', phase='dbc-tables')
        if dbc == 'snapshot':
            tables, snapshot = install_dbc_snapshot(data)
        elif dbc == 'official-v20':
            tables, snapshot = {}, None  # after the archive itself was checked, below
        else:
            tables, snapshot = copy_dbc(dbc_dir, data, link=link)
        emit(event='phase', phase='terrain')
        if terrain_dir is not None:
            terrain = copy_terrain(terrain_dir, data, progress, link=link)
            source = source or dict(kind=source_kind, path=str(terrain_dir))
        else:
            terrain, archive_identity = extract_terrain(terrain_zip, data, progress)
            source = dict(kind='azerothcore-client-data-v20.0', archive=archive_identity)
            if dbc == 'official-v20':
                tables, snapshot = extract_dbc(terrain_zip, data)
        terrain_digest = hashlib.sha256(json.dumps(terrain, sort_keys=True).encode()).hexdigest()
        inputs = dict(formatVersion=1, profile=selection.recipe.id, serverRevision=selection.revision, dbcSnapshot=snapshot,
                      dbcSource=dbc,
                      terrain=dict(source=source, files=len(terrain), bytes=sum(r['bytes'] for r in terrain.values()),
                                   inventorySha256=terrain_digest),
                      formats=dict(maps='MAPS9/build12340', vmaps='VMAP_4.8', mmaps=MMAP_VERSION))
        key = hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()
        uncovered = maps_without_terrain(data / 'dbc' / 'Map.dbc', terrain)
        receipt = dict(formatVersion=1, scope=SCOPE + '-world-data', generation=key, inputs=inputs,
                       dbcFiles=tables, terrainFiles=len(terrain), serverMaps=uncovered['serverMaps'],
                       serverMapsWithoutTerrain=uncovered['withoutTerrain'], worldQualified=False, gameplayQualified=False,
                       seconds=round(time.monotonic() - started, 1))
        (staging / 'terrain-inventory.json').write_text(json.dumps(terrain, sort_keys=True) + '\n')
        atomic_json(staging / 'receipt.json', receipt)
        final = store / 'generations' / key
        if final.exists():
            shutil.rmtree(staging)
        else:
            os.rename(staging, final)
        pointer = store / ('.current-' + uuid.uuid4().hex)
        os.symlink('generations/' + key, pointer)
        os.replace(pointer, store / 'current')
        db.sync_directory(store)
        return receipt
    except BaseException:
        shutil.rmtree(staging, ignore_errors=True)
        raise


def refresh_world(store: Path, selection) -> dict:
    """The current world data for the server revision the profile runs now.

    A server update brings its own DBC snapshot and wants world data composed for it; the terrain is
    the same files, linked from the generation that has them. Nothing happens when it already fits."""
    current = store / 'current'
    require(current.is_symlink(), 'no world data is installed yet')
    generation = store / os.readlink(current)
    receipt = json.loads((generation / 'receipt.json').read_text())
    inputs = receipt['inputs']
    require(inputs['profile'] == selection.recipe.id, 'the installed world data belongs to another server recipe')
    if inputs['serverRevision'] == selection.revision:
        return receipt | dict(operation='current')
    kind = inputs.get('dbcSource', 'snapshot')
    fresh = compose_world(store, selection, terrain_dir=generation / 'data', link=True, source_kind='refreshed',
                          source=inputs['terrain']['source'], dbc='snapshot' if kind == 'snapshot' else 'folder',
                          dbc_dir=None if kind == 'snapshot' else generation / 'data/dbc')
    if generation.name != fresh['generation']:
        # Its terrain lives on through the links; only the old DBC tables and records go.
        shutil.rmtree(generation, ignore_errors=True)
    return fresh | dict(operation='refreshed')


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


def verify_world(generation: Path, selection, name: str | None = None) -> dict:
    """The published world data, checked before the servers read it.

    The app mounts the generation directory under a fixed name, so it passes the generation's own name,
    which the receipt must carry; without one the directory name is used.
    """
    name = generation.name if name is None else name
    require(re.fullmatch('[0-9a-f]{64}', name) is not None, 'world data generation name required')
    receipt = json.loads((generation / 'receipt.json').read_text())
    require(receipt.get('scope') == SCOPE + '-world-data' and receipt.get('generation') == name,
            'unexpected world data receipt')
    require(receipt['inputs']['serverRevision'] == selection.revision,
            'the world data was composed for another server revision')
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
        self.started = time.time()
        self.saved_log = state / 'logs/servers/Server.log'
        self.log = state / 'logs/servers' / f'{name}.console.log'
        self.output = self.log.open('ab')
        os.chmod(self.log, 0o600)
        self.child = subprocess.Popen([str(PROGRAMS / 'bin' / name), '-c', str(state / 'config' / f'{name}.conf')],
                                      cwd=state / 'run', env=environment, umask=0o077, stdin=subprocess.DEVNULL,
                                      stdout=self.output, stderr=subprocess.STDOUT, start_new_session=True)
        self.group = OwnedGroup(self.child)

    def alive(self) -> bool:
        return self.child.poll() is None

    def ending(self) -> str:
        code = self.child.poll()
        if code is None:
            return 'still running'
        with contextlib.suppress(ValueError):
            if code < 0:
                return 'crashed: ' + signal.Signals(-code).name
        return f'exit code {code}'

    def saved(self, code: int | None) -> bool:
        """Whether everything was saved: a clean exit, or an end after worldserver had closed the characters
        database, its last step. Some servers crash after that, while they tidy up their own memory."""
        if code == 0 or self.name != 'worldserver':
            return True
        with contextlib.suppress(OSError):
            return self.saved_log.stat().st_mtime >= self.started - 2 and \
                "All connections on DatabasePool 'acore_characters' closed" in tail(self.saved_log)
        return False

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


def ready_realm(state: Path) -> tuple[str, str]:
    """The app's realm as both servers need it to start; returns what had to be done and the realm's name.

    A world server marks its realm as not ready while it starts. One that is ended just then, as Android does when
    memory runs short, leaves the mark; the authserver marks every realm offline as well, finds none it may offer and
    ends, at this start and every later one. A server's own files may also have changed the realm's address."""
    with connected(state, None) as (connection, _, _):
        operation = realm.configure_row(connection)
        if connection.query('SELECT COUNT(*) FROM `acore_auth`.`realmlist` WHERE `id`=1 AND `flag` & 1') != ['0']:
            connection.query('UPDATE `acore_auth`.`realmlist` SET `flag`=`flag` & ~1 WHERE `id`=1')
            operation += '-and-ready'
        name = connection.query('SELECT `name` FROM `acore_auth`.`realmlist` WHERE `id`=1')
    return operation, name[0] if name else ''


def run_servers(state: Path, data: Path, timeout: float, selection, world_generation: str | None = None,
                settings: Path | None = None, load: int = 0) -> int:
    """Start authserver, then worldserver; report readiness; stop both on 'shutdown' or EOF."""
    check_programs(selection)
    revision = bind_revision(selection.revision)
    prepared = database_receipt(state)
    require(prepared is not None and prepared['serverRevision'] == revision, 'the database is prepared for another server revision')
    undo = backup.guard(state)
    require(undo is None or undo['phase'] == 'complete', 'an interrupted database step must be undone first')
    generation = data.parent
    world = verify_world(generation, selection, world_generation)
    # Every start renders the configuration from the installed templates and the recipe's values, so it
    # matches these programs; the owner's server settings then apply on top, to the worldserver only.
    configure(state, data, selection, load=load)
    link_compiled_configuration(state)
    password = db.read_secret(state / 'accounts/database-secret')
    environment = {'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8', 'LC_ALL': 'C.UTF-8', 'AC_DISABLE_INTERACTIVE': '1',
                   'AC_CLOSE_IDLE_CONNECTIONS': '0', 'MYSQL_TEST_LOGIN_FILE': os.devnull}
    for key, text in selection.recipe.environment.items():
        environment[key] = selection.recipe.expand(text, content=CONTENT, data=data, state=state,
                                                   database_info=lambda database: database_info(password, database).strip('"'))
    owner, applied, refused = owner_settings(settings, state / 'config', environment)
    # Names only, never values: the support bundle keeps this log.
    emit(event='phase', phase='world-settings', applied=len(applied), keys=applied[:world_settings.MAX_REPORTED],
         refused=refused[:world_settings.MAX_REPORTED])
    operation, realm_name = ready_realm(state)
    emit(event='phase', phase='realm', detail=operation)
    servers = []
    selector = selectors.DefaultSelector(); selector.register(sys.stdin, selectors.EVENT_READ)
    outcome, unsaved = 1, []
    try:
        for name, port in (('authserver', AUTH_PORT), ('worldserver', WORLD_PORT)):
            emit(event='phase', phase=name + '-starting')
            # Another program's port would answer in this server's place, and the game would reach the wrong one.
            require(not listening(port), f'{name} cannot listen on {port}: Address already in use')
            server = Server(name, state, (environment | owner) if name == 'worldserver' else environment)
            servers.append(server)
            deadline = time.monotonic() + timeout
            while not listening(port):
                if not server.alive():
                    raise Failure(f'{name} exited during startup ({server.ending()})', tail(server.log, LAST_WORDS))
                if time.monotonic() >= deadline:
                    raise Failure(f'{name} did not listen on {port} in time', tail(server.log, LAST_WORDS))
                if selector.select(0.5):
                    line = sys.stdin.readline()
                    if not line or line.strip() == 'shutdown':
                        emit(event='stopping', reason='requested-during-startup')
                        outcome = 3
                        return outcome
        # The servers run on this database, so the copy from before its last update is no longer needed.
        if backup.guard_discard(state):
            emit(event='phase', phase='undo-copy-removed')
        emit(event='ready', serverRevision=revision, worldGeneration=world['generation'], worldSettingsApplied=len(applied), realmName=realm_name)
        while all(server.alive() for server in servers):
            if selector.select(1.0):
                line = sys.stdin.readline()
                if not line or line.strip() == 'shutdown':
                    emit(event='stopping', reason='requested')
                    break
        else:
            failed = [server for server in servers if not server.alive()]
            emit(event='failed', reason='server-exited', servers=[server.name for server in failed],
                 detail='; '.join(f'{server.name} {server.ending()}' for server in failed), log=tail(failed[0].log, LAST_WORDS))
            outcome = 4
            return outcome
        outcome = 0
    finally:
        # The app allows a supervised process 30 seconds to stop before it is forced.
        for server in reversed(servers):
            code = server.stop(20 if server.name == 'worldserver' else 4)
            saved = server.saved(code)
            emit(event='stopped', server=server.name, exitCode=code, saved=saved)
            if not saved:
                unsaved.append(server.name)
        selector.close()
    if unsaved:
        emit(event='failed', reason='stopped-without-saving', servers=unsaved)
        return 5
    return outcome


def guard_command(state: Path, action: str, operation: str | None, target: str | None) -> dict:
    """The undo copy around an update or a restore; MySQL must be stopped."""
    if action == 'begin':
        require(operation in ('update', 'restore') and re.fullmatch('[0-9a-f]{40}', target or ''), 'name the protected step and its server revision')
        emit(event='phase', phase='undo-copy')
        record = backup.guard_begin(state, operation=operation, target=target,
                                    progress=lambda copied, total: emit(event='progress', phase='undo-copy', bytes=copied, total=total))
        return dict(phase=record['phase'], bytes=record['bytes'])
    if action in ('rollback', 'revert'):
        emit(event='phase', phase='undo')
        record = backup.guard_rollback(state, finished=action == 'revert')
        return dict(phase='undone', operation=record['operation'], target=record['target'])
    if action == 'finish':
        backup.guard_finish(state)
        return dict(phase='complete')
    record = backup.guard(state)
    return dict(phase='none') if record is None else {key: record[key] for key in ('phase', 'operation', 'target')}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)

    def command(name, help_text, *, recipe=True, mysql=False):
        added = commands.add_parser(name, help=help_text)
        if recipe:
            added.add_argument('--recipe', type=Path, required=True, help="the active profile's recipe and server revision")
        if mysql:
            added.add_argument('--state', type=Path, required=True); added.add_argument('--socket', type=Path)
            added.add_argument('--mysql-version', required=True); added.add_argument('--timeout', type=float, default=10800)
        return added
    command('database', 'first setup, or the update to the profile\'s server revision', mysql=True)
    saved = command('backup', 'dump the accounts and characters', recipe=False, mysql=True)
    saved.add_argument('--reason', choices=('manual',), default='manual')
    restored = command('restore', 'bring back a backup', mysql=True); restored.add_argument('--backup', required=True)
    guarded = command('guard', 'the undo copy around a risky step (MySQL stopped)', recipe=False)
    guarded.add_argument('--state', type=Path, required=True); guarded.add_argument('--action', required=True, choices=('begin', 'rollback', 'revert', 'finish', 'status'))
    guarded.add_argument('--operation'); guarded.add_argument('--target')
    world = command('world', 'publish world data'); world.add_argument('--store', type=Path, required=True)
    source = world.add_mutually_exclusive_group(required=True)
    source.add_argument('--terrain-dir', type=Path); source.add_argument('--terrain-zip', type=Path)
    source.add_argument('--refresh', action='store_true', help='compose the installed terrain again for this server revision')
    world.add_argument('--link', action='store_true', help="hard-link this profile's own map pack instead of copying")
    world.add_argument('--dbc', choices=recipes.DBC_SOURCES, default='snapshot'); world.add_argument('--dbc-dir', type=Path)
    world.add_argument('--data-folder', action='store_true', help='the terrain is a data folder the owner chose')
    content = command('content', "unpack the server's content from its stored source"); content.add_argument('--output', type=Path, required=True)
    content.add_argument('--source', type=Path, required=True); content.add_argument('--part', action='append', default=[],
                                                                                    help="a submodule's or module's stored source: path=archive")
    content.add_argument('--commit', help='the server source\'s commit, when the version also covers modules of their own')
    configured = command('configure', 'write the configuration files'); configured.add_argument('--state', type=Path, required=True)
    configured.add_argument('--data', type=Path, required=True)
    configured.add_argument('--overrides', type=Path, help='JSON object of worldserver values written into the file')
    servers = command('run', 'run both servers until told to stop'); servers.add_argument('--state', type=Path, required=True)
    servers.add_argument('--data', type=Path, required=True); servers.add_argument('--timeout', type=float, default=600)
    servers.add_argument('--world-generation', help="the world data generation's own name, when it is mounted under another")
    servers.add_argument('--world-settings', type=Path, help=f"the owner's server settings ({SETTINGS_NAME}) for this start")
    for one in (configured, servers):
        one.add_argument('--load', type=int, choices=LOADS, default=0, help='how much the server may take: 0 what the recipe says, 3 the least')
    args = parser.parse_args()
    try:
        selection = recipes.Selection.load(args.recipe) if getattr(args, 'recipe', None) else None
        require(selection is None or selection.recipe.engine == 'azerothcore', 'this recipe is not run by this helper')
        if args.command == 'database':
            emit(event='done', result=setup_database(args.state, args.socket, args.mysql_version, args.timeout, selection))
        elif args.command == 'backup':
            emit(event='done', result=backup_database(args.state, args.socket, args.mysql_version, args.reason))
        elif args.command == 'restore':
            emit(event='done', result=restore_backup(args.state, args.socket, args.mysql_version, args.timeout, selection, args.backup))
        elif args.command == 'guard':
            emit(event='done', result=guard_command(args.state, args.action, args.operation, args.target))
        elif args.command == 'world':
            if args.refresh:
                emit(event='done', result=refresh_world(args.store, selection))
            else:
                kind = 'esteria-map-pack' if args.link else 'data-folder' if args.data_folder else 'prepared-world-data'
                emit(event='done', result=compose_world(args.store, selection, terrain_dir=args.terrain_dir, terrain_zip=args.terrain_zip,
                                                        link=args.link, source_kind=kind, dbc=args.dbc, dbc_dir=args.dbc_dir))
        elif args.command == 'content':
            parts = [(path, Path(archive)) for path, _, archive in (part.partition('=') for part in args.part)]
            require(all(re.fullmatch(r'[A-Za-z0-9_.\-]+(/[A-Za-z0-9_.\-]+){0,7}', path) and '..' not in path.split('/') for path, _ in parts),
                    'a submodule path is not a plain folder')
            emit(event='done', result=source_content(args.output, selection, args.source, parts, args.commit))
        elif args.command == 'configure':
            overrides = json.loads(args.overrides.read_text()) if args.overrides else {}
            require(isinstance(overrides, dict) and all(re.fullmatch('[A-Za-z0-9_.]{1,128}', k) for k in overrides),
                    'owner settings must be a flat object of configuration keys')
            emit(event='done', result=configure(args.state, args.data, selection, overrides, args.load))
        else:
            return run_servers(args.state, args.data, args.timeout, selection, args.world_generation, args.world_settings, args.load)
        return 0
    except (Failure, backup.BackupError, db.BootstrapError, OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile, tarfile.TarError,
            zlib.error, subprocess.SubprocessError) as error:
        emit(event='failed', reason=type(error).__name__, detail=str(error)[:2000], log=getattr(error, 'log', ''))
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
