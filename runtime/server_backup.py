#!/usr/bin/env python3
"""Backups of accounts and characters, and the undo copy that surrounds a risky database step.

Two mechanisms, for two needs:

* A **backup** is a logical dump of the accounts and characters (and the playerbots database when
  it holds anything), small and independent of the MySQL files. One is made before every server
  update and before every restore, and whenever the owner asks. It carries the app's own account
  record and a short list of the characters inside it, so a restore can be previewed and an exported
  copy can be brought back into another installation. The world database is the server's own content
  and is never part of it.
* The **undo copy** is the database folder itself, copied while MySQL is stopped, with the records
  that name its server revision. A server update or a restore runs only behind it: until the step
  reports success the copy is "pending", and whatever interrupts it (an SQL error, Android ending the
  app) is undone by putting the folder back, byte for byte. After success it stays until the servers
  have started on the new database once.

Character names, accounts and credentials stay in these private files: nothing here prints them.
"""
from __future__ import annotations

import contextlib
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import stat
import subprocess
import time

if __package__:
    from . import mysql_bootstrap as db
else:
    import mysql_bootstrap as db

SCOPE = 'azerrothmulti-character-backup'
GUARD_SCOPE = 'azerrothmulti-database-undo'
FORMAT = 1
MYSQL, MYSQLDUMP = Path('/usr/bin/mysql'), Path('/usr/bin/mysqldump')
REQUIRED = ('acore_auth', 'acore_characters')
OPTIONAL = ('acore_playerbots',)
FOLDER, GUARD = 'backups', 'update-undo'
RECEIPT, JOURNAL = 'esteria-database.json', 'accounts/local-player.json'
GUARDED = (RECEIPT, JOURNAL)
REASONS = ('manual', 'before-update', 'before-restore', 'imported')
AUTOMATIC = ('before-update', 'before-restore')
KEEP_AUTOMATIC = 6
IDENTIFIER = re.compile(r'[0-9]{8}-[0-9]{6}-[0-9a-f]{8}')
MAX_SQL = 16 << 30
MAX_MANIFEST = 1 << 20
MAX_LISTED = 60
SPACE_MARGIN = 512 << 20
COMPLETED = b'-- Dump completed'


class BackupError(RuntimeError):
    pass


def require(condition, reason):
    if not condition:
        raise BackupError(reason)


def identity(path: Path) -> dict:
    digest, count = hashlib.sha256(), 0
    with path.open('rb') as stream:
        while block := stream.read(1 << 20):
            digest.update(block); count += len(block)
    return dict(bytes=count, sha256=digest.hexdigest())


def client(executable: Path, options: Path, socket: Path | None) -> list[str]:
    return [str(executable), f'--defaults-file={options}', *(
        ['--protocol=SOCKET', f'--socket={socket}'] if socket else
        ['--protocol=TCP', '--host=127.0.0.1', f'--port={db.PORT}'])]


def environment() -> dict:
    return {'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8', 'LC_ALL': 'C.UTF-8', 'MYSQL_TEST_LOGIN_FILE': os.devnull}


def error_summary(raw: bytes) -> str:
    """MySQL's error numbers only: its text can quote rows."""
    codes = re.findall(rb'(?:ERROR|error:?) ?\(?([0-9]{4,5})\)?', raw)
    return 'MySQL error ' + ', '.join(sorted({code.decode() for code in codes})) if codes else 'no MySQL error number'


# ---------------------------------------------------------------- backups

def table_count(connection, name: str) -> int:
    return int(connection.query("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + name + "'")[0])


def dump(name: str, target: Path, options: Path, socket: Path | None, *, timeout: float) -> dict:
    """One database as compressed SQL; the uncompressed text is counted and hashed as well."""
    command = client(MYSQLDUMP, options, socket) + [
        '--single-transaction', '--quick', '--skip-lock-tables', '--no-tablespaces', '--set-gtid-purged=OFF', '--hex-blob',
        '--routines', '--events', '--triggers', '--skip-dump-date', '--default-character-set=utf8mb4', name]
    deadline = time.monotonic() + timeout
    digest, count, last = hashlib.sha256(), 0, b''
    with target.open('xb') as raw, open(target.with_suffix('.err'), 'xb+') as errors:
        os.chmod(target, 0o600)
        process = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=errors, env=environment())
        try:
            with gzip.GzipFile(filename='', fileobj=raw, mode='wb', compresslevel=5, mtime=0) as packed:
                while block := process.stdout.read(1 << 20):
                    require(time.monotonic() < deadline, f'backing up {name} took too long')
                    digest.update(block); count += len(block); last = (last + block)[-256:]
                    require(count <= MAX_SQL, f'{name} is larger than a backup may be')
                    packed.write(block)
            code = process.wait(timeout=30)
        finally:
            if process.poll() is None:
                process.kill(); process.wait(timeout=10)
            process.stdout.close()
        raw.flush(); os.fsync(raw.fileno())
        errors.seek(0); problem = errors.read(1 << 16)
    target.with_suffix('.err').unlink()
    require(code == 0, f'mysqldump could not read {name} (exit {code}, {error_summary(problem)})')
    require(COMPLETED in last, f'the dump of {name} is incomplete')
    return identity(target) | dict(file=target.name, sqlBytes=count, sqlSha256=digest.hexdigest())


def characters(connection, account: int | None) -> dict:
    """What the preview shows: the owner's characters first, random bots left out."""
    own = str(int(account or 0))
    rows = connection.query(
        'SELECT c.name,c.race,c.class,c.level,c.money,c.totaltime,IF(c.account=' + own + ',1,0) '
        'FROM acore_characters.characters c LEFT JOIN acore_auth.account a ON a.id=c.account '
        "WHERE a.username IS NULL OR a.username NOT LIKE 'RNDBOT%' "
        'ORDER BY (c.account=' + own + ') DESC, c.level DESC, c.guid LIMIT ' + str(MAX_LISTED))
    listed = []
    for row in rows:
        name, race, character_class, level, money, played, mine = row.split('\t')
        listed.append(dict(name=name[:48], race=int(race), **{'class': int(character_class)}, level=int(level), money=int(money),
                           playedSeconds=int(played), mine=mine == '1'))
    return dict(characters=listed, characterCount=int(connection.query('SELECT COUNT(*) FROM acore_characters.characters')[0]),
                accountCount=int(connection.query('SELECT COUNT(*) FROM acore_auth.account')[0]))


def account_record(state: Path) -> tuple[bytes | None, int | None]:
    path = state / JOURNAL
    if not path.is_file() or path.is_symlink():
        return None, None
    raw = path.read_bytes()
    require(len(raw) <= 8192, 'the account record exceeds its bound')
    try:
        number = json.loads(raw).get('accountId')
    except (ValueError, AttributeError):
        number = None
    return raw, number if type(number) is int else None


def create(state: Path, connection, options: Path, socket: Path | None, *, reason: str, recipe: str, revision: str, version: str,
           uuid: str, progress=lambda name: None, timeout: float = 3600) -> dict:
    """Dump the accounts and characters into a new backup folder; an interrupted one is never listed."""
    require(reason in REASONS, 'unknown backup reason')
    root = state / FOLDER; root.mkdir(mode=0o700, exist_ok=True)
    for leftover in root.glob('.partial-*'):
        shutil.rmtree(leftover, ignore_errors=True)
    identifier = time.strftime('%Y%m%d-%H%M%S', time.gmtime()) + '-' + secrets.token_hex(4)
    partial = root / ('.partial-' + identifier); partial.mkdir(mode=0o700)
    try:
        names = list(REQUIRED) + [name for name in OPTIONAL if table_count(connection, name) > 0]
        require(all(table_count(connection, name) > 0 for name in REQUIRED), 'there are no accounts and characters to back up yet')
        record, number = account_record(state)
        described = characters(connection, number)
        databases = {}
        for name in names:
            progress(name)
            databases[name] = dump(name, partial / (name + '.sql.gz'), options, socket, timeout=timeout) | dict(tables=table_count(connection, name))
        manifest = dict(formatVersion=FORMAT, scope=SCOPE, id=identifier, createdAt=int(time.time()), reason=reason, recipe=recipe,
                        serverRevision=revision, mysqlVersion=version, mysqlUuid=uuid, databases=databases, account=None, **described)
        if record is not None:
            private(partial / 'account.json', record)
            manifest['account'] = identity(partial / 'account.json') | dict(file='account.json')
        db.atomic_json(partial / 'backup.json', manifest)
        for path in partial.iterdir():
            descriptor = os.open(path, os.O_RDONLY)
            try: os.fsync(descriptor)
            finally: os.close(descriptor)
        db.sync_directory(partial)
        os.rename(partial, root / identifier); db.sync_directory(root)
    except BaseException:
        shutil.rmtree(partial, ignore_errors=True)
        raise
    prune(root, keep=identifier)
    return manifest


def private(path: Path, raw: bytes) -> None:
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, 'wb') as stream:
        stream.write(raw); stream.flush(); os.fsync(stream.fileno())


def prune(root: Path, keep: str) -> None:
    """The newest automatic backups stay; the owner's own and imported ones are never removed here."""
    automatic = []
    for path in root.iterdir():
        if IDENTIFIER.fullmatch(path.name) and path.is_dir() and not path.is_symlink():
            with contextlib.suppress(BackupError, OSError, ValueError):
                if read(path)['reason'] in AUTOMATIC:
                    automatic.append(path)
    for path in sorted(automatic, key=lambda item: item.name)[:-KEEP_AUTOMATIC]:
        if path.name != keep:
            shutil.rmtree(path, ignore_errors=True)


def read(folder: Path) -> dict:
    """A backup's manifest, checked for shape (its files are hashed by verify)."""
    path = folder / 'backup.json'
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= MAX_MANIFEST, 'the backup has no readable manifest')
    try:
        manifest = json.loads(path.read_text(encoding='utf-8'))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise BackupError('the backup has no readable manifest') from error
    require(type(manifest) is dict and manifest.get('formatVersion') == FORMAT and manifest.get('scope') == SCOPE and
            manifest.get('reason') in REASONS and type(manifest.get('recipe')) is str and type(manifest.get('databases')) is dict and
            re.fullmatch('[0-9a-f]{40}', str(manifest.get('serverRevision'))), 'this is not a backup this version reads')
    require(set(REQUIRED) <= set(manifest['databases']) <= set(REQUIRED + OPTIONAL), 'the backup holds other databases than expected')
    return manifest


def verify(folder: Path) -> dict:
    manifest = read(folder)
    rows = [(name + '.sql.gz', row) for name, row in manifest['databases'].items()]
    if manifest.get('account') is not None:
        rows.append(('account.json', manifest['account']))
    for name, row in rows:
        path = folder / name
        require(type(row) is dict and row.get('file') == name and path.is_file() and not path.is_symlink() and
                identity(path) == dict(bytes=row['bytes'], sha256=row['sha256']), f'the backup file {name} is missing or damaged')
    return manifest


def load(folder: Path, name: str, row: dict, options: Path, socket: Path | None, log: Path, *, timeout: float) -> None:
    """Feed one dump to mysql; the text must have the recorded length and hash to the last byte."""
    command = client(MYSQL, options, socket) + ['--binary-mode', '--default-character-set=utf8mb4', '--database=' + name]
    deadline = time.monotonic() + timeout
    digest, count = hashlib.sha256(), 0
    with log.open('xb+') as errors, gzip.open(folder / (name + '.sql.gz'), 'rb') as packed:
        process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=errors, env=environment())
        broken = False
        try:
            while block := packed.read(1 << 20):
                require(time.monotonic() < deadline, f'restoring {name} took too long')
                digest.update(block); count += len(block)
                require(count <= row['sqlBytes'], f'the dump of {name} is longer than recorded')
                try:
                    process.stdin.write(block)
                except BrokenPipeError:
                    broken = True
                    break
            with contextlib.suppress(BrokenPipeError):
                process.stdin.close()
            code = process.wait(timeout=max(30, deadline - time.monotonic()))
        finally:
            if process.poll() is None:
                process.kill(); process.wait(timeout=10)
        errors.seek(0); problem = errors.read(1 << 16)
    log.unlink()
    require(code == 0 and not broken, f'mysql refused the dump of {name} (exit {code}, {error_summary(problem)})')
    require(count == row['sqlBytes'] and digest.hexdigest() == row['sqlSha256'], f'the dump of {name} differs from its record')


def recreate(connection, name: str, collation: str) -> None:
    require(name in db.DATABASES and re.fullmatch('[a-z0-9_]{1,64}', collation), 'unexpected database')
    connection.query(f'DROP DATABASE IF EXISTS `{name}`', timeout=600)
    connection.query(f'CREATE DATABASE `{name}` CHARACTER SET utf8mb4 COLLATE {collation}')


# ---------------------------------------------------------------- the undo copy

@contextlib.contextmanager
def stopped_engine(state: Path):
    """Hold the database service's own lock: MySQL cannot start while its files are copied or moved."""
    descriptor = os.open(state / '.mysql-service.lock', os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
    try:
        require(stat.S_ISREG(os.fstat(descriptor).st_mode), 'the database service lock is not a regular file')
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise BackupError('stop the database first') from error
        yield
    finally:
        os.close(descriptor)


def guard(state: Path) -> dict | None:
    """The undo copy's record, or None. A copy that never finished has no record."""
    path = state / GUARD / 'undo.json'
    if not path.is_file():
        return None
    record = json.loads(path.read_text())
    require(record.get('scope') == GUARD_SCOPE and record.get('phase') in ('pending', 'rolling-back', 'complete'),
            'the undo copy has an unreadable record')
    return record


def tree(root: Path):
    for folder, names, files in os.walk(root):
        for name in sorted(names) + sorted(files):
            path = Path(folder) / name
            require(not path.is_symlink(), 'the database folder holds a link')
            yield path


def guard_begin(state: Path, *, operation: str, target: str, progress=lambda copied, total: None) -> dict:
    """Copy the stopped database folder and its records; publish the copy only when it is complete."""
    with stopped_engine(state):
        source, undo, partial = state / 'database', state / GUARD, state / (GUARD + '.partial')
        require(source.is_dir() and not source.is_symlink(), 'there is no database to protect')
        current = guard(state)
        require(current is None or current['phase'] == 'complete', 'an interrupted step must be undone first')
        shutil.rmtree(partial, ignore_errors=True)
        if undo.exists():
            discard(state, undo)
        require(not partial.exists() and not undo.exists(), 'an old undo copy could not be removed')
        paths = list(tree(source))
        total = sum(path.stat().st_size for path in paths if path.is_file())
        free = shutil.disk_usage(state).free
        require(free >= total + SPACE_MARGIN, f'not enough free storage to protect the database: {(total + SPACE_MARGIN) >> 20} MiB needed, '
                f'{free >> 20} MiB free')
        partial.mkdir(mode=0o700)
        try:
            (partial / 'database').mkdir(mode=0o700)
            copied, reported = 0, 0
            for path in paths:
                target_path = partial / 'database' / path.relative_to(source)
                if path.is_dir():
                    target_path.mkdir(mode=0o700); continue
                require(stat.S_ISREG(path.lstat().st_mode), 'the database folder holds something other than files')
                with path.open('rb') as incoming, target_path.open('xb') as outgoing:
                    os.fchmod(outgoing.fileno(), stat.S_IMODE(path.stat().st_mode))
                    while block := incoming.read(4 << 20):
                        outgoing.write(block); copied += len(block)
                        if copied - reported >= 64 << 20:
                            reported = copied; progress(copied, total)
                    outgoing.flush(); os.fsync(outgoing.fileno())
            records = {}
            for name in GUARDED:
                path = state / name
                if path.is_file() and not path.is_symlink():
                    private(partial / Path(name).name, path.read_bytes()); records[name] = Path(name).name
            record = dict(formatVersion=FORMAT, scope=GUARD_SCOPE, phase='pending', operation=operation, target=target,
                          startedAt=int(time.time()), bytes=copied, files=sum(path.is_file() for path in paths), records=records)
            db.atomic_json(partial / 'undo.json', record)
            db.sync_directory(partial / 'database'); db.sync_directory(partial)
            os.rename(partial, undo); db.sync_directory(state)
        except BaseException:
            shutil.rmtree(partial, ignore_errors=True)
            raise
        return record


def guard_rollback(state: Path, *, finished: bool = False) -> dict:
    """Put the copied folder and records back. Safe to repeat after any interruption.

    With ``finished``, also after an update that succeeded: its copy is kept until the new servers ran once,
    so a version that does not start can be left again without losing anything."""
    with stopped_engine(state):
        undo = state / GUARD
        record = guard(state)
        update = record is not None and record['phase'] == 'complete' and record['operation'] == 'update'
        require(record is not None and record['phase'] in ('pending', 'rolling-back') or finished and update, 'there is nothing to undo')
        if record['phase'] != 'rolling-back':
            record = record | dict(phase='rolling-back'); db.atomic_json(undo / 'undo.json', record)
        copy, live, discarded = undo / 'database', state / 'database', undo / 'discarded'
        if copy.is_dir():
            shutil.rmtree(discarded, ignore_errors=True)
            if live.exists():
                os.rename(live, discarded)
            os.rename(copy, live); db.sync_directory(undo); db.sync_directory(state)
        require(live.is_dir(), 'the database folder is missing after the undo')
        for name in GUARDED:
            path = state / name
            if name in record['records']:
                saved = undo / record['records'][name]
                temporary = path.with_name('.' + path.name + '.' + secrets.token_hex(6))
                private(temporary, saved.read_bytes()); os.replace(temporary, path)
            else:
                path.unlink(missing_ok=True)
            db.sync_directory(path.parent)
        discard(state, undo)
        return record


def discard(state: Path, undo: Path) -> None:
    """The record goes first: without it whatever is left of the copy means nothing."""
    (undo / 'undo.json').unlink(missing_ok=True); db.sync_directory(undo)
    shutil.rmtree(undo, ignore_errors=True); db.sync_directory(state)


def guard_finish(state: Path) -> None:
    """The step succeeded: nothing undoes it any more, but the copy stays until the servers ran once."""
    record = guard(state)
    if record is not None and record['phase'] == 'pending':
        db.atomic_json(state / GUARD / 'undo.json', record | dict(phase='complete'))


def guard_discard(state: Path) -> bool:
    """After the servers started on the new database: the finished step's copy is no longer needed."""
    record = guard(state)
    if record is None or record['phase'] != 'complete':
        return False
    discard(state, state / GUARD)
    return True
